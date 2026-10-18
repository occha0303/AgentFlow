package com.agentflow.backend.ai.qa;

import org.springframework.ai.model.openai.autoconfigure.OpenAiChatProperties;
import org.springframework.ai.model.openai.autoconfigure.OpenAiCommonProperties;
import org.springframework.ai.openai.http.okhttp.OpenAiHttpClientBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/** Explicit opt-in only; a normal application startup has none of these beans. */
@Configuration(proxyBeanMethods = false)
@Profile("bounded-qa")
public class BoundedQaConfiguration {

	@Bean public QaModelBudget qaModelBudget() { return new QaModelBudget(); }

	@Bean(destroyMethod = "close")
	public QaModelHttpBoundary qaModelHttpBoundary(QaModelBudget budget,
			OpenAiCommonProperties common, OpenAiChatProperties chat) {
		if (!Integer.valueOf(0).equals(chat.getMaxRetries()) || chat.getTimeout() == null || chat.getTimeout().isZero()
				|| chat.getTimeout().isNegative() || chat.getTimeout().compareTo(java.time.Duration.ofSeconds(60)) > 0
				|| chat.getMaxTokens() == null || chat.getMaxTokens() < 1 || chat.getMaxTokens() > 256
				|| chat.getMaxCompletionTokens() != null || chat.getToolChoice() != null) {
			throw new IllegalStateException("bounded-qa requires SDK retry=0, timeout<=60s, max_tokens<=256 and automatic tool selection");
		}
		String base = chat.getBaseUrl() == null || chat.getBaseUrl().isBlank() ? common.getBaseUrl() : chat.getBaseUrl();
		return new QaModelHttpBoundary(budget, base);
	}

	/** Applied by Spring AI to both Chat and Embedding clients; non-chat requests fail closed. */
	@Bean public OpenAiHttpClientBuilderCustomizer qaModelHttpCustomizer(QaModelHttpBoundary boundary) {
		return builder -> builder.interceptor(boundary);
	}
}
