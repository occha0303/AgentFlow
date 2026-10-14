package com.agentflow.backend.knowledge.controller;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import com.agentflow.backend.knowledge.service.KnowledgeIngestionService;

class KnowledgeCorsTests {
	private AnnotationConfigWebApplicationContext context;
	private MockMvc mvc;
	private KnowledgeIngestionService ingestion;

	@BeforeEach
	void setup() {
		context = new AnnotationConfigWebApplicationContext();
		context.setServletContext(new MockServletContext());
		context.register(MvcConfiguration.class);
		context.refresh();
		mvc = MockMvcBuilders.webAppContextSetup(context).build();
		ingestion = context.getBean(KnowledgeIngestionService.class);
	}

	@AfterEach
	void close() {
		context.close();
	}

	@Configuration(proxyBeanMethods = false)
	@EnableWebMvc
	static class MvcConfiguration {
		@Bean
		KnowledgeIngestionService ingestion() {
			return mock(KnowledgeIngestionService.class);
		}

		@Bean
		KnowledgeController controller(KnowledgeIngestionService ingestion) {
			return new KnowledgeController(ingestion);
		}
	}

	@ParameterizedTest
	@ValueSource(strings = { "http://localhost:5173", "http://127.0.0.1:5173" })
	void localVueCanPreflightUploads(String origin) throws Exception {
		mvc.perform(options("/api/knowledge/files")
				.header("Origin", origin)
				.header("Access-Control-Request-Method", "POST")
				.header("Access-Control-Request-Headers", "content-type"))
				.andExpect(status().isOk())
				.andExpect(header().string("Access-Control-Allow-Origin", origin));
		verifyNoInteractions(ingestion);
	}

	@Test
	void untrustedOriginCannotPreflightUploads() throws Exception {
		mvc.perform(options("/api/knowledge/files")
				.header("Origin", "https://untrusted.example")
				.header("Access-Control-Request-Method", "POST"))
				.andExpect(status().isForbidden())
				.andExpect(header().doesNotExist("Access-Control-Allow-Origin"));
		verifyNoInteractions(ingestion);
	}
}
