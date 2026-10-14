package com.agentflow.backend.ai.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;

import com.agentflow.backend.ai.browser.BrowserService;
import com.agentflow.backend.ai.trace.AgentToolTraceRecorder;
import com.agentflow.backend.ai.web.UrlReaderService;
import com.agentflow.backend.ai.web.search.SearchService;
import com.agentflow.backend.approval.service.AgentApprovalService;
import com.agentflow.backend.knowledge.service.KnowledgeSearchService;
import com.agentflow.backend.run.service.RunHeartbeatService;
import com.agentflow.backend.step.service.AgentStepService;

class AgentAiServiceTests {

	private final ChatModel model = mock(ChatModel.class);
	private final SearchService search = mock(SearchService.class);
	private final AgentToolTraceRecorder trace = new AgentToolTraceRecorder(7L,
			mock(AgentStepService.class), mock(RunHeartbeatService.class), 3, () -> { });

	@Test
	void toolLimitTerminationMustNotBecomeASuccessfulAnswer() {
		var calls = new AtomicInteger();
		when(model.call(any(Prompt.class))).thenAnswer(invocation -> {
			int call = calls.incrementAndGet();
			assertTrue(call <= 3, "The real Spring AI loop must stop at the configured tool limit");
			return multiplyResponse("call-" + call);
		});
		var service = service();
		IllegalStateException failure = assertThrows(IllegalStateException.class,
				() -> service.execute("12345 * 67", trace));
		assertEquals("Agent execution stopped: tool call limit exceeded", failure.getMessage());
		assertEquals(3, calls.get());
		verifyNoInteractions(search);
	}

	@Test
	void theTotalToolBudgetAlsoStopsExecution() {
		var calls = new AtomicInteger();
		when(model.call(any(Prompt.class))).thenAnswer(invocation -> {
			int call = calls.incrementAndGet();
			assertTrue(call <= 4);
			String tool = switch (call) {
				case 1, 4 -> "multiply";
				case 2 -> "add";
				default -> "subtract";
			};
			return toolResponse("call-" + call, tool);
		});
		assertEquals(AiFailureMessages.TOOL_CALL_LIMIT,
				assertThrows(IllegalStateException.class, () -> service().execute("QA math", trace)).getMessage());
		assertEquals(4, calls.get());
		verifyNoInteractions(search);
	}

	@Test
	void reachingButNotExceedingTheBudgetStillAllowsAFinalAnswer() {
		when(model.call(any(Prompt.class))).thenReturn(multiplyResponse("first"), multiplyResponse("second"),
				new ChatResponse(List.of(new Generation(new AssistantMessage("827115")))));
		assertEquals("827115", service().execute("12345 * 67", trace).resultText());
		verify(model, times(3)).call(any(Prompt.class));
	}

	@Test
	void aNormalCalculatorCallStillReturnsTheAnswerWithoutSearching() {
		when(model.call(any(Prompt.class))).thenReturn(multiplyResponse("one-call"),
				new ChatResponse(List.of(new Generation(new AssistantMessage("827115")))));
		var result = service().execute("12345 * 67", trace);
		assertEquals("827115", result.resultText());
		assertEquals(List.of("CalculatorTool"), result.usedTools());
		verify(model, times(2)).call(any(Prompt.class));
		verifyNoInteractions(search);
	}

	@Test
	void aNormalAnswerWithNoToolsOrFinishMetadataIsStillAccepted() {
		when(model.call(any(Prompt.class))).thenReturn(
				new ChatResponse(List.of(new Generation(new AssistantMessage("Spring Boot explanation")))));
		var result = service().execute("Explain Spring Boot", trace);
		assertEquals("Spring Boot explanation", result.resultText());
		assertTrue(result.usedTools().isEmpty());
		verify(model, times(1)).call(any(Prompt.class));
		verifyNoInteractions(search);
	}

	private AgentAiService service() {
		when(model.getOptions()).thenReturn(ToolCallingChatOptions.builder().build());
		// Smaller test-only budget reproduces the production framework's termination path.
		var advisor = ToolCallingAdvisor.builder().toolCallingManager(ToolCallingManager.builder()
				.maxCallsPerTool(2).maxTotalToolCalls(3).build()).build();
		return new AgentAiService(ChatClient.builder(model).defaultAdvisors(advisor), search,
				mock(UrlReaderService.class), mock(KnowledgeSearchService.class), mock(BrowserService.class),
				mock(AgentApprovalService.class), mock(AiConfigurationGuard.class));
	}

	private ChatResponse multiplyResponse(String id) {
		return toolResponse(id, "multiply");
	}

	private ChatResponse toolResponse(String id, String name) {
		return new ChatResponse(List.of(new Generation(AssistantMessage.builder().content("")
				.toolCalls(List.of(new AssistantMessage.ToolCall(id, "function", name,
						"{\"left\":12345,\"right\":67}"))).build())));
	}
}
