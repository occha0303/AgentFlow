package com.agentflow.backend.ai.model;

import java.util.Locale;
import java.util.Set;

import org.springframework.ai.chat.model.ChatResponse;

import com.fasterxml.jackson.databind.JsonNode;
import com.openai.models.completions.CompletionUsage;

/** Diagnostics only: stop does not certify answer quality; unknown usage is never zero-filled. */
public record AgentAiResponseMetadata(String finishReason, Long inputTokens, Long outputTokens,
		Long totalTokens, String usageScope) {

	private static final Set<String> REASONS = Set.of("stop", "length", "tool_calls", "function_call",
			"content_filter", "insufficient_system_resource", "aborted", "unavailable");

	public AgentAiResponseMetadata {
		finishReason = safeFinishReason(finishReason);
		inputTokens = nonnegative(inputTokens);
		outputTokens = nonnegative(outputTokens);
		totalTokens = nonnegative(totalTokens);
		usageScope = "run_http".equals(usageScope) ? "run_http" : "last_response";
	}

	public static AgentAiResponseMetadata unavailable() {
		return new AgentAiResponseMetadata(null, null, null, null, "last_response");
	}

	public static AgentAiResponseMetadata from(ChatResponse response) {
		if (response == null) return unavailable();
		var generation = response.getResult();
		String reason = generation == null || generation.getMetadata() == null ? null
				: generation.getMetadata().getFinishReason();
		var usage = response.getMetadata() == null ? null : response.getMetadata().getUsage();
		// DefaultUsage/EmptyUsage can replace missing values with 0 or calculate totals.
		// The installed OpenAI SDK retains the original, nullable fields in nativeUsage.
		if (usage != null && usage.getNativeUsage() instanceof CompletionUsage nativeUsage) {
			return new AgentAiResponseMetadata(reason, nativeUsage._promptTokens().asKnown().orElse(null),
					nativeUsage._completionTokens().asKnown().orElse(null),
					nativeUsage._totalTokens().asKnown().orElse(null), "last_response");
		}
		// Unsupported or framework-aggregated usage has no original field provenance.
		// QA uses the separately observed HTTP exchanges instead of fabricating counts.
		return new AgentAiResponseMetadata(reason, null, null, null, "last_response");
	}

	public static AgentAiResponseMetadata fromJson(JsonNode response) {
		if (response == null) return unavailable();
		JsonNode reason = response.path("choices").path(0).path("finish_reason");
		JsonNode usage = response.path("usage");
		return new AgentAiResponseMetadata(reason.isTextual() ? reason.textValue() : null,
				token(usage, "prompt_tokens"), token(usage, "completion_tokens"), token(usage, "total_tokens"),
				"last_response");
	}

	public boolean outputLimitReached() { return "length".equals(finishReason); }

	/** Bounded, non-sensitive values only; placed before the deliberately shortened answer preview. */
	public String diagnosticSummary() {
		return "Model: finish_reason=" + finishReason + "; usage_scope=" + usageScope
				+ "; input_tokens=" + display(inputTokens) + "; output_tokens=" + display(outputTokens)
				+ "; total_tokens=" + display(totalTokens) + ". "
				+ (outputLimitReached() ? "WARNING: output limit reached; answer may be incomplete. " : "");
	}

	private static String safeFinishReason(String value) {
		if (value == null || value.isBlank()) return "unavailable";
		String reason = value.toLowerCase(Locale.ROOT);
		// Never copy arbitrary provider text into application logs or persisted diagnostics.
		return REASONS.contains(reason) ? reason : "other";
	}

	private static Long token(JsonNode usage, String field) {
		JsonNode value = usage.path(field);
		return value.isIntegralNumber() && value.canConvertToLong() && value.longValue() >= 0 ? value.longValue() : null;
	}
	private static Long nonnegative(Long value) { return value == null || value < 0 ? null : value; }
	private static String display(Long value) { return value == null ? "unavailable" : value.toString(); }
}
