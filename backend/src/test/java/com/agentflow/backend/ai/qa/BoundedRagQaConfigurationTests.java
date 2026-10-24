package com.agentflow.backend.ai.qa;

import static org.junit.jupiter.api.Assertions.*;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration;
import org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.PropertiesLoaderUtils;
import com.agentflow.backend.knowledge.config.EmbeddingCompatibilityConfiguration;

/** Configuration-only partial contexts; SDK construction makes no provider requests. */
class BoundedRagQaConfigurationTests {

	@Test void explicitValidSettingsCreateAnEmptySessionWithoutCallingEitherProvider() throws Exception {
		context().run(ctx -> {
			assertNull(ctx.getStartupFailure());
			var snapshot = ctx.getBean(RagQaBudget.class).snapshot();
			assertEquals(0, snapshot.chatApplicationAttempts()); assertEquals(0, snapshot.embeddingApplicationAttempts());
			assertEquals(0, snapshot.chatHttpAttempts()); assertEquals(0, snapshot.embeddingHttpAttempts());
			assertFalse(snapshot.stopped());
			assertEquals(Boolean.FALSE, ctx.getBean(org.springframework.ai.model.openai.autoconfigure.OpenAiChatProperties.class).getParallelToolCalls());
			assertInstanceOf(RagQaToolCallingManager.class, ctx.getBean(ToolCallingManager.class));
		});
	}

	@ParameterizedTest @ValueSource(strings = {"EMBEDDING_BASE_URL=", "EMBEDDING_API_KEY=", "EMBEDDING_MODEL=",
			"EMBEDDING_DIMENSIONS=1024", "EMBEDDING_BASE_URL=https://api.deepseek.com/v1",
			"spring.ai.openai.chat.max-retries=1", "spring.ai.openai.embedding.max-retries=1",
			"spring.ai.openai.chat.timeout=61s", "spring.ai.openai.embedding.timeout=61s",
			"spring.ai.openai.chat.max-tokens=257", "spring.ai.openai.embedding.encoding-format=base64",
			"spring.ai.openai.chat.tool-choice=required", "spring.profiles.active=bounded-qa,bounded-rag-qa"})
	void missingExplicitEmbeddingOrUnsafeOverridesRefuseStartup(String override) throws Exception {
		context().withPropertyValues(override).run(ctx -> assertNotNull(ctx.getStartupFailure()));
	}

	@Test void normalModeAndCalculatorQaDoNotCreateRagSessionOrTransport() {
		for (String profile : List.of("default", "bounded-qa")) {
			new ApplicationContextRunner().withUserConfiguration(BoundedRagQaConfiguration.class)
					.withPropertyValues("spring.profiles.active=" + profile).run(ctx -> {
				assertNull(ctx.getStartupFailure());
				assertTrue(ctx.getBeansOfType(RagQaBudget.class).isEmpty());
				assertTrue(ctx.getBeansOfType(RagQaHttpBoundary.class).isEmpty());
			});
		}
	}

	private ApplicationContextRunner context() throws Exception {
		var profile = PropertiesLoaderUtils.loadProperties(new ClassPathResource("application-bounded-rag-qa.properties"));
		return new ApplicationContextRunner()
				.withConfiguration(AutoConfigurations.of(OpenAiChatAutoConfiguration.class, OpenAiEmbeddingAutoConfiguration.class))
				.withUserConfiguration(BoundedRagQaConfiguration.class, EmbeddingCompatibilityConfiguration.class)
				.withBean(ToolCallingManager.class, () -> ToolCallingManager.builder().build())
				.withPropertyValues(profile.stringPropertyNames().stream().map(key -> key + "=" + profile.getProperty(key)).toArray(String[]::new))
				.withPropertyValues("spring.profiles.active=bounded-rag-qa", "AI_BASE_URL=https://api.deepseek.com/v1",
						"AI_API_KEY=local-chat-fake", "AI_MODEL=deepseek-flash",
						"EMBEDDING_BASE_URL=https://llm-local-test.cn-beijing.maas.aliyuncs.com/compatible-mode/v1",
						"EMBEDDING_API_KEY=local-embedding-fake", "EMBEDDING_MODEL=text-embedding-v4", "EMBEDDING_DIMENSIONS=1536");
	}
}
