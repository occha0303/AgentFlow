package com.agentflow.backend.ai.service;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.PropertiesLoaderUtils;
import org.springframework.core.env.PropertiesPropertySource;
import org.springframework.mock.env.MockEnvironment;

/** Resolves public defaults only: no ConfigData imports, Spring context, credentials or network. */
class AiEndpointConfigurationTests {

	@Test
	void defaultOpenAiEndpointsIncludeTheApiVersionRequiredByTheSdk() throws IOException {
		MockEnvironment environment = applicationEnvironment();
		assertAll(
				() -> assertEquals("https://api.openai.com/v1", environment.getProperty("spring.ai.openai.base-url")),
				() -> assertEquals("https://api.openai.com/v1", environment.getProperty("spring.ai.openai.embedding.base-url")));
	}

	@Test
	void customProviderRootIsNotGivenAnOpenAiSpecificVersionPrefix() throws IOException {
		MockEnvironment environment = applicationEnvironment()
				.withProperty("AI_BASE_URL", "https://api.deepseek.com");
		assertAll(
				() -> assertEquals("https://api.deepseek.com", environment.getProperty("spring.ai.openai.base-url")),
				() -> assertEquals("https://api.deepseek.com", environment.getProperty("spring.ai.openai.embedding.base-url")));
	}

	@Test
	void explicitlyVersionedProviderBaseIsPreservedWithoutAnotherVersion() throws IOException {
		MockEnvironment environment = applicationEnvironment()
				.withProperty("AI_BASE_URL", "https://api.deepseek.com/v1");
		assertAll(
				() -> assertEquals("https://api.deepseek.com/v1", environment.getProperty("spring.ai.openai.base-url")),
				() -> assertEquals("https://api.deepseek.com/v1", environment.getProperty("spring.ai.openai.embedding.base-url")));
	}

	@Test
	void explicitEmbeddingEndpointRemainsIndependentOfTheChatProvider() throws IOException {
		MockEnvironment environment = applicationEnvironment()
				.withProperty("AI_BASE_URL", "https://api.deepseek.com")
				.withProperty("EMBEDDING_BASE_URL", "https://embedding.example.test/v1");
		assertAll(
				() -> assertEquals("https://api.deepseek.com", environment.getProperty("spring.ai.openai.base-url")),
				() -> assertEquals("https://embedding.example.test/v1", environment.getProperty("spring.ai.openai.embedding.base-url")));
	}

	private MockEnvironment applicationEnvironment() throws IOException {
		var properties = PropertiesLoaderUtils.loadProperties(new ClassPathResource("application.properties"));
		var environment = new MockEnvironment();
		environment.getPropertySources().addLast(new PropertiesPropertySource("application-defaults-under-test", properties));
		return environment;
	}
}
