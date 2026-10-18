package com.agentflow.backend.ai.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.metadata.EmptyUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;

import com.agentflow.backend.ai.browser.BrowserService;
import com.agentflow.backend.ai.model.AgentAiResponseMetadata;
import com.agentflow.backend.ai.trace.AgentToolTraceRecorder;
import com.agentflow.backend.ai.web.UrlReaderService;
import com.agentflow.backend.ai.web.search.SearchService;
import com.agentflow.backend.approval.service.AgentApprovalService;
import com.agentflow.backend.knowledge.service.KnowledgeSearchService;
import com.agentflow.backend.run.service.RunHeartbeatService;
import com.agentflow.backend.step.service.AgentStepService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openai.core.JsonField;
import com.openai.models.completions.CompletionUsage;

/** Actual ChatClient/advisor path, mocked ChatModel only. No Boot Context/.env/DB/MQ. */
class AgentAiMetadataTests {
	static Stream<Arguments> responses() {
		return Stream.of("stop", "length", "missing").flatMap(reason ->
				Stream.of(true, false).flatMap(hasUsage -> Stream.of(
						"构造器注入示例：class A { A(B dependency) {} }", "public Greeting")
						.map(text -> Arguments.of(reason, hasUsage, text))));
	}

	@ParameterizedTest @MethodSource("responses")
	void preservesMetadataWithoutEquatingExecutionSuccessWithAnswerQuality(String reason, boolean hasUsage, String text) {
		var model = mock(ChatModel.class);
		when(model.getOptions()).thenReturn(ToolCallingChatOptions.builder().build());
		var generation = "missing".equals(reason) ? new Generation(new AssistantMessage(text))
				: new Generation(new AssistantMessage(text), ChatGenerationMetadata.builder().finishReason(reason.toUpperCase()).build());
		var metadata = ChatResponseMetadata.builder();
		if (hasUsage) {
			var nativeUsage = CompletionUsage.builder().promptTokens(10).completionTokens(3).totalTokens(13).build();
			metadata.usage(new DefaultUsage(10, 3, 13, nativeUsage));
		}
		when(model.call(any(Prompt.class))).thenReturn(new ChatResponse(List.of(generation), metadata.build()));
		var search = mock(SearchService.class);
		var advisor = ToolCallingAdvisor.builder().toolCallingManager(ToolCallingManager.builder().build()).build();
		var service = new AgentAiService(ChatClient.builder(model).defaultAdvisors(advisor), search,
				mock(UrlReaderService.class), mock(KnowledgeSearchService.class), mock(BrowserService.class),
				mock(AgentApprovalService.class), mock(AiConfigurationGuard.class));
		var trace = new AgentToolTraceRecorder(7L, mock(AgentStepService.class), mock(RunHeartbeatService.class), 3, () -> {});
		var result = assertDoesNotThrow(() -> service.execute("QA DI", trace));
		assertEquals(text, result.resultText(), "Never truncate, rewrite or auto-continue the answer");
		assertEquals("missing".equals(reason) ? "unavailable" : reason, result.metadata().finishReason());
		assertEquals("length".equals(reason), result.metadata().outputLimitReached());
		assertEquals("length".equals(reason), result.metadata().diagnosticSummary().contains("WARNING"));
		assertEquals(hasUsage ? 10L : null, result.metadata().inputTokens());
		assertEquals(hasUsage ? 3L : null, result.metadata().outputTokens());
		assertEquals(hasUsage ? 13L : null, result.metadata().totalTokens());
		if (!hasUsage) assertTrue(result.metadata().diagnosticSummary().contains("unavailable"));
		verify(model, times(1)).call(any(Prompt.class));
		verifyNoInteractions(search);
	}

	@Test void nullAndEmptyFrameworkUsageAreNotReportedAsZeroTokens() {
		var response = mock(ChatResponse.class);
		var metadata = mock(ChatResponseMetadata.class);
		when(response.getMetadata()).thenReturn(metadata);
		assertNull(AgentAiResponseMetadata.from(response).totalTokens());
		when(metadata.getUsage()).thenReturn(new EmptyUsage());
		assertNull(AgentAiResponseMetadata.from(response).inputTokens());
		// DefaultUsage itself coerces absent tokens to zero; do not treat that as provider evidence.
		when(metadata.getUsage()).thenReturn(new DefaultUsage(null, null, null));
		assertNull(AgentAiResponseMetadata.from(response).totalTokens());
	}

	@Test void originalNullableSdkFieldsWinOverFrameworkComputedTotals() {
		var nativeUsage = CompletionUsage.builder().promptTokens(10).completionTokens(3)
				.totalTokens(JsonField.<Long>ofNullable(null)).build();
		var response = new ChatResponse(List.of(new Generation(new AssistantMessage("answer"))),
				ChatResponseMetadata.builder().usage(new DefaultUsage(10, 3, null, nativeUsage)).build());
		var actual = AgentAiResponseMetadata.from(response);
		assertEquals(10L, actual.inputTokens());
		assertEquals(3L, actual.outputTokens());
		assertNull(actual.totalTokens(), "Do not invent a provider-reported total of 13");
	}

	@Test void genuineProviderZeroUsageIsPreserved() {
		var nativeUsage = CompletionUsage.builder().promptTokens(0).completionTokens(0).totalTokens(0).build();
		var response = new ChatResponse(List.of(new Generation(new AssistantMessage("answer"))),
				ChatResponseMetadata.builder().usage(new DefaultUsage(0, 0, 0, nativeUsage)).build());
		assertEquals(0L, AgentAiResponseMetadata.from(response).totalTokens());
	}

	@Test void rawPartialUsageDoesNotCalculateTotalsOrLogArbitraryProviderFields() throws Exception {
		var value = new ObjectMapper().readTree("""
			{"choices":[{"finish_reason":"private-provider-text"}],
			 "usage":{"prompt_tokens":10,"completion_tokens":3},"private":"do not record"}
			""");
		var metadata = AgentAiResponseMetadata.fromJson(value);
		assertEquals("other", metadata.finishReason());
		assertNull(metadata.totalTokens());
		assertFalse(metadata.diagnosticSummary().contains("private"));
	}
}
