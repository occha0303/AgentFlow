package com.agentflow.backend.knowledge.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;
import org.springframework.ai.tokenizer.JTokkitTokenCountEstimator;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import com.agentflow.backend.ai.service.AiConfigurationGuard;
import com.knuddels.jtokkit.Encodings;
import com.knuddels.jtokkit.api.EncodingType;

class KnowledgeIngestionServiceTests {

	@Test
	void literalModelSpecialTokensAreIndexedAsOrdinaryDocumentText() {
		assertIndexedTextIsPreserved("Literal markers <|endoftext|> and <|fim_prefix|> are documentation, not model instructions.");
	}

	@Test
	void shortNonBlankChineseTextIsNotSilentlyDiscarded() {
		assertIndexedTextIsPreserved("你好🚀");
	}

	@Test
	void shortTailAfterAFullChunkIsNotSilentlyDiscarded() {
		assertIndexedTextIsPreserved("a ".repeat(800) + "尾");
	}

	@Test
	void tokenBoundariesDoNotCorruptEmojiOrChineseCharacters() {
		assertIndexedTextIsPreserved("🚀".repeat(801) + "中文知识库结束标记");
	}

	@Test
	void chunkBoundariesPreserveInteriorWhitespace() {
		assertIndexedTextIsPreserved("a ".repeat(750) + ".\n\n  The next paragraph keeps its spaces.\n" + "b ".repeat(850));
	}

	@Test
	void aReplacementCharacterAlreadyInTheDocumentIsPreserved() {
		assertIndexedTextIsPreserved("The original document contains \uFFFD and must remain unchanged.");
	}

	private void assertIndexedTextIsPreserved(String text) {
		Fixture fixture = new Fixture();
		var response = fixture.service.ingest(textFile("unicode.txt", text));
		ArgumentCaptor<List<Document>> chunks = ArgumentCaptor.captor();
		verify(fixture.store).add(chunks.capture());
		assertEquals(chunks.getValue().size(), response.chunkCount());
		String indexed = chunks.getValue().stream().map(Document::getText).collect(java.util.stream.Collectors.joining());
		assertEquals(text.strip(), indexed.strip());
		var encoding = Encodings.newLazyEncodingRegistry().getEncoding(EncodingType.CL100K_BASE);
		assertTrue(chunks.getValue().stream().allMatch(chunk -> encoding.countTokensOrdinary(chunk.getText()) <= 800));
		assertTrue(chunks.getValue().stream().allMatch(chunk -> "unicode.txt".equals(chunk.getMetadata().get("sourceFileName"))));
		assertEquals(chunks.getValue().size(), chunks.getValue().stream().map(Document::getId).distinct().count());
		assertEquals(text.codePoints().filter(character -> character == 0xFFFD).count(),
				indexed.codePoints().filter(character -> character == 0xFFFD).count(),
				"Token boundaries must not introduce replacement characters");
	}

	@Test
	void extractedTextLimitRejectsTheWholeDocumentBeforeIndexing() {
		Fixture fixture = new Fixture();
		var file = textFile("large-text.txt", "a".repeat(2_000_001));
		ResponseStatusException error = assertThrows(ResponseStatusException.class, () -> fixture.service.ingest(file));
		assertEquals(413, error.getStatusCode().value());
		assertTrue(error.getReason().contains("extracted text"));
		verifyNoInteractions(fixture.store, fixture.transactions);
	}

	@Test
	void denseTextExceedingTheTokenBudgetIsNotSentForEmbedding() {
		Fixture fixture = new Fixture();
		var file = textFile("dense-text.txt", "a ".repeat(800_001) + "The final marker must not be silently discarded.");
		ResponseStatusException error = assertThrows(ResponseStatusException.class, () -> fixture.service.ingest(file));
		assertEquals(413, error.getStatusCode().value());
		assertTrue(error.getReason().contains("token"));
		verifyNoInteractions(fixture.store, fixture.transactions);
	}

	@Test
	void punctuationCanExceedTheChunkBudgetEvenWithinTheTokenBudget() {
		Fixture fixture = new Fixture();
		String text = ("a ".repeat(740) + ".\n").repeat(1_001);
		assertTrue(new JTokkitTokenCountEstimator().estimate(text) < 800_000);
		ResponseStatusException error = assertThrows(ResponseStatusException.class,
				() -> fixture.service.ingest(textFile("many-chunks.txt", text)));
		assertEquals(413, error.getStatusCode().value());
		assertTrue(error.getReason().contains("chunks"));
		verifyNoInteractions(fixture.store, fixture.transactions);
	}

	@Test
	void splitterIterationLimitDoesNotGuaranteeBoundedFinalChunk() {
		// Document the actual Spring AI behavior that ingestion must guard against.
		var splitter = TokenTextSplitter.builder().withChunkSize(10).withMinChunkSizeChars(0)
				.withMinChunkLengthToEmbed(0).withMaxNumChunks(1).build();
		var chunks = splitter.apply(List.of(new Document("a ".repeat(100))));
		assertEquals(2, chunks.size());
		assertTrue(new JTokkitTokenCountEstimator().estimate(chunks.getLast().getText()) > 10);
	}

	@Test
	void tenMiBFilePassesSizeValidationButUnsupportedExtensionStillFailsBeforeEmbedding() throws Exception {
		Fixture fixture = new Fixture();
		var file = spy(textFile("size-boundary.exe", "Only size validation is exercised."));
		when(file.getSize()).thenReturn(10L * 1024 * 1024);
		assertEquals(400, assertThrows(ResponseStatusException.class, () -> fixture.service.ingest(file))
				.getStatusCode().value());
		verify(file, never()).getBytes();
		verifyNoInteractions(fixture.guard, fixture.store, fixture.transactions);
	}

	@Test
	void fileLargerThanTenMiBIsRejectedBeforeBeingRead() throws Exception {
		Fixture fixture = new Fixture();
		var file = spy(textFile("too-large.txt", "Do not read the body."));
		when(file.getSize()).thenReturn(10L * 1024 * 1024 + 1);
		assertEquals(413, assertThrows(ResponseStatusException.class, () -> fixture.service.ingest(file))
				.getStatusCode().value());
		verify(file, never()).getBytes();
		verifyNoInteractions(fixture.guard, fixture.store, fixture.transactions);
	}

	@Test
	void successfulUploadCommitsAndPreservesSourceMetadata() {
		Fixture fixture = new Fixture();
		var response = fixture.service.ingest(textFile("handbook.txt", "AgentFlow employees have twenty days of annual leave."));
		assertEquals("INDEXED", response.status());
		assertEquals("handbook.txt", response.fileName());
		ArgumentCaptor<List<Document>> chunks = ArgumentCaptor.captor();
		verify(fixture.store).add(chunks.capture());
		assertEquals(response.chunkCount(), chunks.getValue().size());
		assertFalse(chunks.getValue().isEmpty());
		assertTrue(chunks.getValue().stream().allMatch(document ->
				"handbook.txt".equals(document.getMetadata().get("sourceFileName"))
				&& "text/plain".equals(document.getMetadata().get("contentType"))
				&& document.getMetadata().get("documentId") != null));
		verify(fixture.transactions).commit(fixture.status);
		verify(fixture.transactions, never()).rollback(any());
	}

	@Test
	void indexingFailureRollsBackBeforeReturningSafeError() {
		Fixture fixture = new Fixture();
		doThrow(new DataAccessResourceFailureException("internal connection details"))
				.when(fixture.store).add(anyList());
		ResponseStatusException error = assertThrows(ResponseStatusException.class,
				() -> fixture.service.ingest(textFile("handbook.txt", "AgentFlow knowledge indexing fixture.")));
		assertEquals(502, error.getStatusCode().value());
		assertFalse(error.getReason().contains("internal connection details"));
		verify(fixture.transactions).rollback(fixture.status);
		verify(fixture.transactions, never()).commit(any());
	}

	@Test
	void emptyTextDoesNotStartIndexingOrATransaction() {
		Fixture fixture = new Fixture();
		ResponseStatusException error = assertThrows(ResponseStatusException.class,
				() -> fixture.service.ingest(textFile("empty.txt", " \n \t ")));
		assertEquals(400, error.getStatusCode().value());
		verifyNoInteractions(fixture.store, fixture.transactions);
	}

	@Test
	void missingEmbeddingConfigurationDoesNotReadTheFileOrOpenATransaction() throws Exception {
		Fixture fixture = new Fixture();
		doThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Embedding is not configured"))
				.when(fixture.guard).requireEmbedding();
		var file = spy(textFile("handbook.txt", "Do not send this document to an unconfigured provider."));
		assertEquals(503, assertThrows(ResponseStatusException.class, () -> fixture.service.ingest(file))
				.getStatusCode().value());
		verify(file, never()).getBytes();
		verifyNoInteractions(fixture.store, fixture.transactions);
	}

	@Test
	void invalidFileIsRejectedBeforeEmbeddingOrATransaction() {
		Fixture fixture = new Fixture();
		assertEquals(400, assertThrows(ResponseStatusException.class,
				() -> fixture.service.ingest(textFile("invalid.exe", "not an accepted document")))
				.getStatusCode().value());
		verifyNoInteractions(fixture.guard, fixture.store, fixture.transactions);
	}

	private MockMultipartFile textFile(String name, String content) {
		return new MockMultipartFile("file", name, "text/plain", content.getBytes(StandardCharsets.UTF_8));
	}

	private static class Fixture {
		final VectorStore store = mock(VectorStore.class);
		final AiConfigurationGuard guard = mock(AiConfigurationGuard.class);
		final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
		final SimpleTransactionStatus status = new SimpleTransactionStatus();
		final KnowledgeIngestionService service;

		Fixture() {
			when(transactions.getTransaction(any())).thenReturn(status);
			service = new KnowledgeIngestionService(store, guard, new TransactionTemplate(transactions));
		}
	}
}
