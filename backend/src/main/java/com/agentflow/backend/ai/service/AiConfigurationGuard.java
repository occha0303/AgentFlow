package com.agentflow.backend.ai.service;

import java.net.URI;

import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ResponseStatusException;

/** Checks local configuration without sending requests or exposing credentials. */
@Component
public class AiConfigurationGuard {

	private final Environment environment;

	public AiConfigurationGuard(Environment environment) {
		this.environment = environment;
	}

	public void requireChat() {
		requireProvider("chat", "AI_BASE_URL", "AI_API_KEY", "AI_MODEL");
	}

	public void requireEmbedding() {
		requireProvider("embedding", "EMBEDDING_BASE_URL", "EMBEDDING_API_KEY", "EMBEDDING_MODEL");
	}

	private void requireProvider(String kind, String urlVariable, String keyVariable, String modelVariable) {
		String prefix = "spring.ai.openai." + kind + ".";
		String key = environment.getProperty(prefix + "api-key",
				environment.getProperty("spring.ai.openai.api-key", ""));
		if (!StringUtils.hasText(key)) {
			throw unavailable(keyVariable + " is not configured. Set it in the local root .env or process environment.");
		}
		String model = environment.getProperty(prefix + "model", "");
		if (!StringUtils.hasText(model)) {
			throw unavailable(modelVariable + " must not be blank.");
		}
		String baseUrl = environment.getProperty(prefix + "base-url",
				environment.getProperty("spring.ai.openai.base-url", ""));
		try {
			URI uri = URI.create(baseUrl);
			if (!("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
					|| uri.getHost() == null || uri.getUserInfo() != null
					|| uri.getQuery() != null || uri.getFragment() != null) {
				throw new IllegalArgumentException();
			}
		} catch (IllegalArgumentException exception) {
			throw unavailable(urlVariable + " must be an HTTP(S) API base URL without credentials, query or fragment.");
		}
	}

	private ResponseStatusException unavailable(String reason) {
		return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, reason);
	}
}
