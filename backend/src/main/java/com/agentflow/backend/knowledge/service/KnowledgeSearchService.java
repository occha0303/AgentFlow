package com.agentflow.backend.knowledge.service;

import java.util.List;

import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import com.agentflow.backend.knowledge.model.KnowledgeResult;
import com.agentflow.backend.ai.service.AiConfigurationGuard;

@Service
public class KnowledgeSearchService {

	private static final int TOP_K = 5;

	private final VectorStore knowledgeVectorStore;
	private final AiConfigurationGuard configurationGuard;

	public KnowledgeSearchService(VectorStore knowledgeVectorStore, AiConfigurationGuard configurationGuard) {
		this.knowledgeVectorStore = knowledgeVectorStore;
		this.configurationGuard = configurationGuard;
	}

	public List<KnowledgeResult> search(String query) {
		if (!StringUtils.hasText(query)) {
			throw new IllegalArgumentException("KnowledgeSearchTool failed: search query must not be blank");
		}
		configurationGuard.requireEmbedding();

		try {
			return knowledgeVectorStore.similaritySearch(SearchRequest.builder().query(query.trim()).topK(TOP_K).build())
					.stream()
					.map(this::toKnowledgeResult)
					.toList();
		} catch (RuntimeException exception) {
			if (exception.getMessage() != null && exception.getMessage().startsWith("KnowledgeSearchTool failed:")) {
				throw exception;
			}
			throw new IllegalStateException("KnowledgeSearchTool failed: vector search is unavailable");
		}
	}

	private KnowledgeResult toKnowledgeResult(Document document) {
		Object sourceFileName = document.getMetadata().get("sourceFileName");
		return new KnowledgeResult(document.getText(), sourceFileName == null ? "Unknown source" : sourceFileName.toString());
	}
}
