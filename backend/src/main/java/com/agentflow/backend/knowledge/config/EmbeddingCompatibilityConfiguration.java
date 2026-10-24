package com.agentflow.backend.knowledge.config;

import org.springframework.ai.model.openai.autoconfigure.OpenAiAutoConfigurationUtil;
import org.springframework.ai.model.openai.autoconfigure.OpenAiCommonProperties;
import org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingProperties;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.openai.http.okhttp.OpenAiHttpClientBuilderCustomizer;
import org.springframework.ai.openai.setup.OpenAiSetup;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import io.micrometer.observation.ObservationRegistry;
import com.agentflow.backend.knowledge.embedding.CompatibleOpenAiEmbeddingModel;

/** Model-specific response compatibility; other models retain Spring AI's auto-configuration. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({OpenAiCommonProperties.class, OpenAiEmbeddingProperties.class})
@ConditionalOnProperty(name = "spring.ai.openai.embedding.model", havingValue = "text-embedding-v4")
public class EmbeddingCompatibilityConfiguration {

	@Bean
	OpenAiEmbeddingModel compatibleEmbeddingModel(OpenAiCommonProperties common, OpenAiEmbeddingProperties embedding,
			ObjectProvider<OpenAiHttpClientBuilderCustomizer> customizers) {
		var resolved = OpenAiAutoConfigurationUtil.resolveCommonProperties(common, embedding);
		var client = OpenAiSetup.setupSyncClient(resolved.getBaseUrl(), resolved.getApiKey(), resolved.getCredential(),
				resolved.getMicrosoftDeploymentName(), resolved.getMicrosoftFoundryServiceVersion(), resolved.getOrganizationId(),
				resolved.isMicrosoftFoundry(), resolved.isGitHubModels(), resolved.getModel(), resolved.getTimeout(),
				resolved.getMaxRetries(), resolved.getProxy(), resolved.getCustomHeaders(), ObservationRegistry.NOOP,
				null, customizers.orderedStream().toList());
		return new CompatibleOpenAiEmbeddingModel(client, embedding.getMetadataMode(), embedding.toOptions());
	}
}
