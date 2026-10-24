package com.agentflow.backend.knowledge.service;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.apache.tika.exception.WriteLimitReachedException;
import org.apache.tika.sax.BodyContentHandler;
import org.springframework.ai.document.Document;
import org.springframework.ai.reader.ExtractedTextFormatter;
import org.springframework.ai.reader.tika.TikaDocumentReader;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import com.agentflow.backend.knowledge.model.KnowledgeUploadResponse;
import com.agentflow.backend.ai.service.AiConfigurationGuard;
import com.knuddels.jtokkit.Encodings;
import com.knuddels.jtokkit.api.Encoding;
import com.knuddels.jtokkit.api.EncodingType;
import com.agentflow.backend.ai.qa.RagQaBudget;
import org.springframework.beans.factory.annotation.Autowired;
import org.jspecify.annotations.Nullable;

@Service
public class KnowledgeIngestionService {

	private static final long MAX_FILE_SIZE = 10 * 1024 * 1024;
	private static final int MAX_EXTRACTED_TEXT_CHARS = 2_000_000;
	private static final int CHUNK_SIZE = 800;
	private static final int MAX_CHUNKS = 1_000;
	private static final int MAX_DOCUMENT_TOKENS = CHUNK_SIZE * MAX_CHUNKS;
	// Encodings are thread-safe; reuse the same vocabulary across uploads.
	private static final Encoding TEXT_ENCODING = Encodings.newLazyEncodingRegistry().getEncoding(EncodingType.CL100K_BASE);
	private static final Set<String> ALLOWED_EXTENSIONS = Set.of("pdf", "docx", "txt", "md", "markdown");
	private static final Map<String, Set<String>> ALLOWED_CONTENT_TYPES = Map.of(
			"pdf", Set.of("application/pdf"),
			"docx", Set.of("application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
			"txt", Set.of("text/plain"),
			"md", Set.of("text/markdown", "text/plain"),
			"markdown", Set.of("text/markdown", "text/plain"));

	private final VectorStore knowledgeVectorStore;
	private final AiConfigurationGuard configurationGuard;
	private final TransactionTemplate ragTransactionTemplate;
	private final RagQaBudget ragQaBudget;

	public KnowledgeIngestionService(VectorStore knowledgeVectorStore, AiConfigurationGuard configurationGuard,
			@Qualifier("ragTransactionTemplate") TransactionTemplate ragTransactionTemplate) {
		this(knowledgeVectorStore, configurationGuard, ragTransactionTemplate, null);
	}

	@Autowired
	public KnowledgeIngestionService(VectorStore knowledgeVectorStore, AiConfigurationGuard configurationGuard,
			@Qualifier("ragTransactionTemplate") TransactionTemplate ragTransactionTemplate, @Nullable RagQaBudget ragQaBudget) {
		this.knowledgeVectorStore = knowledgeVectorStore;
		this.configurationGuard = configurationGuard;
		this.ragTransactionTemplate = ragTransactionTemplate;
		this.ragQaBudget = ragQaBudget;
	}

	public KnowledgeUploadResponse ingest(MultipartFile file) {
		if (ragQaBudget == null) return ingestFile(file);
		try (var scope = ragQaBudget.beginUpload(file == null ? 0 : file.getSize())) {
			var result = ingestFile(file);
			scope.succeeded();
			return result;
		}
	}

	private KnowledgeUploadResponse ingestFile(MultipartFile file) {
		String fileName = validateAndGetFileName(file);
		configurationGuard.requireEmbedding();
		String contentType = file.getContentType() == null ? "" : file.getContentType();
		String documentId = UUID.randomUUID().toString();
		List<Document> documents = readDocuments(file, fileName);
		List<Document> chunks = splitDocuments(addMetadata(documents, fileName, contentType, documentId));

		if (chunks.isEmpty()) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "The uploaded file contains no indexable text");
		}
		if (ragQaBudget != null) ragQaBudget.checkChunks(chunks.size());

		try {
			// PgVectorStore writes multiple JDBC batches; commit the complete file or roll back every batch.
			ragTransactionTemplate.executeWithoutResult(status -> knowledgeVectorStore.add(chunks));
		} catch (RuntimeException exception) {
			throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
					"Could not index the file. Verify PGvector and embedding model configuration.", exception);
		}

		return new KnowledgeUploadResponse(fileName, chunks.size(), "INDEXED");
	}

	private List<Document> splitDocuments(List<Document> documents) {
		long tokens = 0;
		for (Document document : documents) {
			// Uploaded marker strings such as <|endoftext|> are ordinary document text.
			tokens += TEXT_ENCODING.countTokensOrdinary(document.getText());
			if (tokens > MAX_DOCUMENT_TOKENS) {
				throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,
						"The extracted document exceeds 800000 tokens. Split the file into smaller documents.");
			}
		}
		List<Document> chunks = new ArrayList<>();
		for (Document document : documents) {
			String remaining = document.getText().strip();
			while (StringUtils.hasText(remaining)) {
				// A token may contain only part of a UTF-8 character. The bounded ordinary encoder
				// backs off incomplete characters and reports the exact safe original-text prefix.
				int end = TEXT_ENCODING.encodeOrdinary(remaining, CHUNK_SIZE).getLastProcessedCharacterIndex() + 1;
				String prefix = remaining.substring(0, end);
				int sentenceEnd = lastSentenceEnd(prefix);
				if (sentenceEnd >= 350) {
					end = sentenceEnd;
					// Cutting at punctuation can change tokenization, so recheck this shorter prefix.
					end = TEXT_ENCODING.encodeOrdinary(remaining.substring(0, end), CHUNK_SIZE)
							.getLastProcessedCharacterIndex() + 1;
				}
				if (end <= 0) {
					throw new IllegalStateException("Could not determine a safe document chunk boundary");
				}
				String content = remaining.substring(0, end);
				if (StringUtils.hasText(content)) {
					if (chunks.size() >= MAX_CHUNKS) {
						throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,
								"The document exceeds 1000 chunks. Split the file into smaller documents.");
					}
					// Never drop a non-blank short document or tail just because it is under ten characters.
					chunks.add(new Document(content, new HashMap<>(document.getMetadata())));
				}
				remaining = remaining.substring(end);
			}
		}
		return chunks;
	}

	private int lastSentenceEnd(String text) {
		for (int index = text.length() - 1; index >= 0; index--) {
			char character = text.charAt(index);
			if (character == '.' || character == '?' || character == '!' || character == '\n') {
				return index + 1;
			}
		}
		return -1;
	}

	private String validateAndGetFileName(MultipartFile file) {
		if (file == null || file.isEmpty()) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A non-empty file is required");
		}
		if (file.getSize() > MAX_FILE_SIZE) {
			throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "File size must not exceed 10 MB");
		}

		String fileName = sanitizeFileName(file.getOriginalFilename());
		String extension = extensionOf(fileName);
		if (!ALLOWED_EXTENSIONS.contains(extension)) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Only PDF, DOCX, TXT, and Markdown files are supported");
		}

		String contentType = normalizedContentType(file.getContentType());
		if (StringUtils.hasText(contentType) && !"application/octet-stream".equals(contentType)
				&& !ALLOWED_CONTENT_TYPES.get(extension).contains(contentType)) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "The file MIME type does not match its extension");
		}
		return fileName;
	}

	private List<Document> readDocuments(MultipartFile file, String fileName) {
		try {
			ByteArrayResource resource = new ByteArrayResource(file.getBytes()) {
				@Override
				public String getFilename() {
					return fileName;
				}
			};
			// Compressed documents can expand well beyond their upload size. Stop extraction instead of truncating.
			return new TikaDocumentReader(resource, new BodyContentHandler(MAX_EXTRACTED_TEXT_CHARS),
					ExtractedTextFormatter.defaults()).read();
		} catch (IOException | RuntimeException exception) {
			if (WriteLimitReachedException.isWriteLimitReached(exception)) {
				throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,
						"The file exceeds 2000000 extracted text characters. Split the file into smaller documents.");
			}
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "The file could not be parsed as text", exception);
		}
	}

	private List<Document> addMetadata(List<Document> documents, String fileName, String contentType,
			String documentId) {
		return documents.stream()
				.map(document -> {
					Map<String, Object> metadata = new HashMap<>(document.getMetadata());
					metadata.put("sourceFileName", fileName);
					metadata.put("contentType", contentType);
					metadata.put("documentId", documentId);
					return new Document(document.getText(), metadata);
				})
				.toList();
	}

	private String sanitizeFileName(String originalFileName) {
		if (!StringUtils.hasText(originalFileName)) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A file name is required");
		}
		String cleaned = StringUtils.cleanPath(originalFileName);
		String fileName = cleaned.substring(Math.max(cleaned.lastIndexOf('/'), cleaned.lastIndexOf('\\')) + 1);
		if (!StringUtils.hasText(fileName) || fileName.length() > 255 || fileName.contains("..")
				|| fileName.chars().anyMatch(Character::isISOControl)) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid file name");
		}
		return fileName;
	}

	private String extensionOf(String fileName) {
		int extensionStart = fileName.lastIndexOf('.');
		return extensionStart < 1 || extensionStart == fileName.length() - 1 ? ""
				: fileName.substring(extensionStart + 1).toLowerCase();
	}

	private String normalizedContentType(String contentType) {
		if (!StringUtils.hasText(contentType)) {
			return "";
		}
		int parameterStart = contentType.indexOf(';');
		return (parameterStart >= 0 ? contentType.substring(0, parameterStart) : contentType).trim().toLowerCase();
	}
}
