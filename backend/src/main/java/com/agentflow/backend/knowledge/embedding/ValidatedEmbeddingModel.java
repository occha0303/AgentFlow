package com.agentflow.backend.knowledge.embedding;

import java.util.ArrayList;
import java.util.Comparator;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;

/** PGvector boundary: reject malformed provider results before any JDBC writes. */
public final class ValidatedEmbeddingModel implements EmbeddingModel {

	public static final int MAX_INPUTS = 10;
	private final EmbeddingModel delegate;
	private final int dimensions;

	public ValidatedEmbeddingModel(EmbeddingModel delegate, int dimensions) {
		this.delegate = delegate;
		this.dimensions = dimensions;
	}

	@Override public EmbeddingResponse call(EmbeddingRequest request) {
		if (request.getInstructions().isEmpty() || request.getInstructions().size() > MAX_INPUTS) {
			throw new IllegalArgumentException("Embedding requests require 1 to 10 inputs; use the batching strategy");
		}
		return validate(delegate.call(request), request.getInstructions().size(), dimensions);
	}

	public static EmbeddingResponse validate(EmbeddingResponse response, int count, int dimensions) {
		if (response == null || response.getResults() == null || response.getResults().size() != count) {
			throw new IllegalStateException("Embedding result count does not match input count");
		}
		boolean[] indexes = new boolean[count];
		for (Embedding embedding : response.getResults()) {
			if (embedding == null || embedding.getIndex() == null || embedding.getIndex() < 0
					|| embedding.getIndex() >= count || indexes[embedding.getIndex()]) {
				throw new IllegalStateException("Embedding result indexes must uniquely match the inputs");
			}
			indexes[embedding.getIndex()] = true;
			if (embedding.getOutput() == null || embedding.getOutput().length != dimensions) {
				throw new IllegalStateException("Embedding vector dimension must equal " + dimensions);
			}
			for (float value : embedding.getOutput()) {
				if (!Float.isFinite(value)) throw new IllegalStateException("Embedding contains non-finite values");
			}
		}
		var ordered = new ArrayList<>(response.getResults());
		ordered.sort(Comparator.comparingInt(Embedding::getIndex));
		return new EmbeddingResponse(ordered, response.getMetadata());
	}

	@Override public String getEmbeddingContent(Document document) { return delegate.getEmbeddingContent(document); }
	@Override public float[] embed(Document document) { return embed(getEmbeddingContent(document)); }
	@Override public int dimensions() { return dimensions; }
}
