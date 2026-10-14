package com.agentflow.backend.ai.service;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.server.ResponseStatusException;

class AiConfigurationGuardTests {

	@Test
	void missingChatKeyIsRejectedWithoutIncludingConfigurationValues() {
		ResponseStatusException error = assertThrows(ResponseStatusException.class,
				() -> new AiConfigurationGuard(new MockEnvironment()).requireChat());
		assertEquals(503, error.getStatusCode().value());
		assertTrue(error.getReason().startsWith("AI_API_KEY is not configured"));
	}

	@Test
	void configuredProviderDoesNotRequireNetworkAccess() {
		assertDoesNotThrow(() -> new AiConfigurationGuard(chatEnvironment()).requireChat());
	}

	@Test
	void embeddingUsesItsOwnCredentialsAndChecksMissingKey() {
		MockEnvironment environment = chatEnvironment()
				.withProperty("spring.ai.openai.embedding.api-key", "")
				.withProperty("spring.ai.openai.embedding.model", "embedding-model");
		ResponseStatusException error = assertThrows(ResponseStatusException.class,
				() -> new AiConfigurationGuard(environment).requireEmbedding());
		assertTrue(error.getReason().startsWith("EMBEDDING_API_KEY is not configured"));
	}

	@Test
	void blankModelAndUnsafeEndpointAreRejectedWithoutExposingValues() {
		MockEnvironment environment = chatEnvironment().withProperty("spring.ai.openai.chat.model", " ");
		assertThrows(ResponseStatusException.class, () -> new AiConfigurationGuard(environment).requireChat());
		environment.withProperty("spring.ai.openai.chat.model", "test-model")
				.withProperty("spring.ai.openai.base-url", "https://user:private-value@example.com/?token=secret");
		ResponseStatusException error = assertThrows(ResponseStatusException.class,
				() -> new AiConfigurationGuard(environment).requireChat());
		assertFalse(error.getReason().contains("private-value"));
		assertFalse(error.getReason().contains("secret"));
	}

	private MockEnvironment chatEnvironment() {
		return new MockEnvironment().withProperty("spring.ai.openai.api-key", "test-only-key")
				.withProperty("spring.ai.openai.base-url", "https://example.com")
				.withProperty("spring.ai.openai.chat.model", "test-model");
	}
}
