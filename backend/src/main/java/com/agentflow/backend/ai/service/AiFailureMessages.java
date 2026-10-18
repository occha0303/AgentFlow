package com.agentflow.backend.ai.service;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.net.http.HttpTimeoutException;

import org.springframework.web.server.ResponseStatusException;
import org.springframework.ai.model.tool.ToolCallLimitExceededException;

import com.openai.errors.OpenAIServiceException;
import com.agentflow.backend.ai.qa.QaModelBudget.QaLimitException;
import com.agentflow.backend.ai.qa.QaModelHttpBoundary.ProviderHttpException;

/** Safe diagnostics: never persist the provider body, URL, key or user prompt. */
public final class AiFailureMessages {
	public static final String TOOL_CALL_LIMIT = "Agent execution stopped: tool call limit exceeded";

	private AiFailureMessages() { }

	public static String describeProviderFailure(Throwable exception) {
		Throwable cause = exception;
		for (int depth = 0; cause != null && depth < 20; depth++, cause = cause.getCause()) {
			if (cause instanceof QaLimitException limit) return limit.getMessage();
			if (cause instanceof ProviderHttpException provider) return "QA LLM provider returned HTTP " + provider.status() + ".";
			if (cause instanceof ToolCallLimitExceededException || TOOL_CALL_LIMIT.equals(cause.getMessage())) {
				return TOOL_CALL_LIMIT;
			}
			if (cause instanceof ResponseStatusException status && status.getStatusCode().value() == 503
					&& status.getReason() != null
					&& (status.getReason().startsWith("AI_") || status.getReason().startsWith("EMBEDDING_"))) {
				return status.getReason();
			}
			if (cause instanceof OpenAIServiceException status) {
				return switch (status.statusCode()) {
					case 400 -> "LLM rejected the request (400). Check the model and supported request options.";
					case 401 -> "LLM authentication failed (401). Check AI_API_KEY.";
					case 403 -> "LLM access denied (403). Check API permissions.";
					case 404 -> "LLM endpoint or model not found (404). Check AI_BASE_URL and AI_MODEL.";
					case 429 -> "LLM rate limit or quota reached (429).";
					default -> "LLM provider returned HTTP " + status.statusCode() + ".";
				};
			}
			if (cause instanceof SocketTimeoutException || cause instanceof HttpTimeoutException) {
				return "LLM request timed out. Check endpoint connectivity and AI_TIMEOUT.";
			}
			if (cause instanceof ConnectException || cause instanceof UnknownHostException) {
				return "LLM network connection failed. Check endpoint connectivity and DNS.";
			}
		}
		return null;
	}
}
