package com.agentflow.backend.knowledge.embedding;

import java.util.ArrayList;
import com.openai.client.OpenAIClient;
import com.openai.core.JsonField;
import com.openai.core.RequestOptions;
import org.springframework.ai.document.MetadataMode;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.ai.embedding.EmbeddingResponseMetadata;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingOptions;

/**
 * Narrow v4 response mapper, retaining Spring AI options and the existing SDK/HTTP client.
 * Spring AI 2.0.1's private mapper calls Usage.promptTokens(), which requires an absent field.
 * The SDK's typed optional field API can read the same legitimate response without inventing it.
 */
public final class CompatibleOpenAiEmbeddingModel extends OpenAiEmbeddingModel {

	private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(CompatibleOpenAiEmbeddingModel.class);
	private final OpenAIClient client;

	public CompatibleOpenAiEmbeddingModel(OpenAIClient client, MetadataMode mode, OpenAiEmbeddingOptions options) {
		super(client, mode, options);
		this.client = client;
	}

	@Override public EmbeddingResponse call(EmbeddingRequest request) {
		var options = OpenAiEmbeddingOptions.builder().from(getOptions()).merge(request.getOptions()).build();
		if (request.getInstructions().isEmpty() || request.getInstructions().size() > ValidatedEmbeddingModel.MAX_INPUTS) {
			throw new IllegalArgumentException("Embedding requests require 1 to 10 inputs");
		}
		var response = client.embeddings().create(options.toOpenAiCreateParams(request.getInstructions()),
				RequestOptions.builder().timeout(options.getTimeout()).build());
		if (!options.getModel().equals(response.model())) throw invalid("model does not match the requested model");
		var usage = response._usage();
		Integer prompt = null;
		Integer total = null;
		if (!usage.isMissing() && !usage.isNull()) {
			var known = usage.asKnown().orElseThrow(() -> invalid("usage must be an object"));
			prompt = token(known._promptTokens());
			total = token(known._totalTokens());
		}
		var metadata = new EmbeddingResponseMetadata(response.model(), new ReportedEmbeddingUsage(prompt, total),
				java.util.Map.of("usageSource", "provider", "promptTokensAvailability",
						prompt == null ? "unavailable" : "reported", "totalTokensAvailability",
						total == null ? "unavailable" : "reported"));
		var results = new ArrayList<Embedding>();
		for (var item : response.data()) {
			var values = item.embedding();
			float[] vector = new float[values.size()];
			for (int i = 0; i < vector.length; i++) vector[i] = values.get(i).floatValue();
			results.add(new Embedding(vector, Math.toIntExact(item.index())));
		}
		if (options.getDimensions() == null) throw invalid("explicit dimensions required");
		var result = ValidatedEmbeddingModel.validate(new EmbeddingResponse(results, metadata),
				request.getInstructions().size(), options.getDimensions());
		log.info("EMBEDDING_RESPONSE model={} vectors={} dimensions={} promptTokens={} totalTokens={}",
				response.model(), results.size(), options.getDimensions(),
				prompt == null ? "unavailable" : prompt, total == null ? "unavailable" : total);
		return result;
	}

	private static Integer token(JsonField<Long> field) {
		if (field.isMissing() || field.isNull()) return null;
		long value = field.asKnown().orElseThrow(() -> invalid("usage token fields must be integers"));
		if (value < 0 || value > Integer.MAX_VALUE) throw invalid("usage token field out of range");
		return (int) value;
	}

	private static IllegalStateException invalid(String message) {
		return new IllegalStateException("Embedding response invalid: " + message);
	}
}
