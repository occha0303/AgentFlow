package com.agentflow.backend.knowledge.embedding;

import org.springframework.ai.chat.metadata.Usage;

/** Only provider-reported values. Null is unavailable, not zero or an estimate. */
public record ReportedEmbeddingUsage(Integer promptTokens, Integer totalTokens) implements Usage {

	@Override public Integer getPromptTokens() { return promptTokens; }
	@Override public Integer getCompletionTokens() { return null; }
	@Override public Integer getTotalTokens() { return totalTokens; }
	@Override public Object getNativeUsage() {
		var fields = new java.util.LinkedHashMap<String, Integer>();
		if (promptTokens != null) fields.put("prompt_tokens", promptTokens);
		if (totalTokens != null) fields.put("total_tokens", totalTokens);
		return java.util.Collections.unmodifiableMap(fields);
	}
}
