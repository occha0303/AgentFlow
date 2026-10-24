package com.agentflow.backend.ai.qa;

import java.net.URI;
import java.time.Duration;
import org.springframework.ai.model.openai.autoconfigure.OpenAiChatProperties;
import org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingProperties;
import org.springframework.ai.openai.http.okhttp.OpenAiHttpClientBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.context.annotation.Primary;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

/** Startup validation does not authenticate keys and does not authorize spending. */
@Configuration(proxyBeanMethods = false)
@Profile("bounded-rag-qa")
public class BoundedRagQaConfiguration {

	@Bean public RagQaBudget ragQaBudget() { return new RagQaBudget(true); }

	@Bean @Primary
	public ToolCallingManager ragQaToolCallingManager(RagQaBudget budget) {
		return new RagQaToolCallingManager(ToolCallingManager.builder()
				.maxCallsPerTool(1).maxTotalToolCalls(1).build(), budget);
	}

	@Bean(destroyMethod = "close")
	public RagQaHttpBoundary ragQaHttpBoundary(Environment env, RagQaBudget budget,
			OpenAiChatProperties chat, OpenAiEmbeddingProperties embedding) {
		if (env.acceptsProfiles(Profiles.of("bounded-qa"))) throw budget.reject("QA profiles are mutually exclusive");
		String chatBase = required(env, "AI_BASE_URL");
		String chatKey = required(env, "AI_API_KEY");
		String embeddingBase = required(env, "EMBEDDING_BASE_URL");
		String embeddingKey = required(env, "EMBEDDING_API_KEY");
		if (!"deepseek-flash".equals(required(env, "AI_MODEL"))
				|| !"text-embedding-v4".equals(required(env, "EMBEDDING_MODEL"))
				|| !"1536".equals(required(env, "EMBEDDING_DIMENSIONS"))
				|| !provider(chatBase, false) || !provider(embeddingBase, true)
				|| !"deepseek-flash".equals(chat.getModel()) || !"text-embedding-v4".equals(embedding.getModel())
				|| !Integer.valueOf(1536).equals(embedding.getDimensions())
				|| org.springframework.ai.openai.OpenAiEmbeddingOptions.EncodingFormat.FLOAT != embedding.getEncodingFormat()
				|| !Integer.valueOf(0).equals(chat.getMaxRetries()) || !Integer.valueOf(0).equals(embedding.getMaxRetries())
				|| !Integer.valueOf(256).equals(chat.getMaxTokens()) || chat.getMaxCompletionTokens() != null
				|| chat.getToolChoice() != null || !bounded(chat.getTimeout()) || !bounded(embedding.getTimeout())) {
			throw budget.reject("explicit independent providers, dimensions, Token/timeout/retry limits required");
		}
		return new RagQaHttpBoundary(budget, chatBase, chatKey, chat.getModel(), embeddingBase, embeddingKey);
	}

	@Bean public OpenAiHttpClientBuilderCustomizer ragQaHttpCustomizer(RagQaHttpBoundary boundary) {
		return builder -> builder.interceptor(boundary);
	}
	private static String required(Environment env, String name) {
		String value = env.getProperty(name);
		if (value == null || value.isBlank()) throw QaModelBudget.rejected("RAG QA requires explicit " + name);
		return value;
	}
	private static boolean bounded(Duration timeout) {
		return timeout != null && !timeout.isNegative() && !timeout.isZero() && timeout.compareTo(Duration.ofSeconds(60)) <= 0;
	}
	private static boolean provider(String base, boolean embedding) {
		try {
			URI uri = URI.create(base);
			String host = uri.getHost();
			return "https".equals(uri.getScheme()) && host != null && uri.getUserInfo() == null
					&& uri.getQuery() == null && uri.getFragment() == null && uri.getPort() == -1
					&& (embedding ? (host.endsWith(".cn-beijing.maas.aliyuncs.com") || "dashscope.aliyuncs.com".equals(host))
							&& "/compatible-mode/v1".equals(uri.getPath())
						: "api.deepseek.com".equals(host) && ("/v1".equals(uri.getPath()) || uri.getPath().isEmpty()));
		} catch (RuntimeException invalid) { return false; }
	}
}
