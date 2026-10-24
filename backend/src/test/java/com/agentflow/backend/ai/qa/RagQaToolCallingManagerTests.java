package com.agentflow.backend.ai.qa;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import java.util.List;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import com.agentflow.backend.ai.service.AgentAiService;
import com.agentflow.backend.ai.service.AiConfigurationGuard;
import com.agentflow.backend.ai.trace.AgentToolTraceRecorder;
import com.agentflow.backend.knowledge.model.KnowledgeResult;
import com.agentflow.backend.knowledge.service.KnowledgeSearchService;

/** In-memory manager/security tests. No HTTP, ConfigData, database or business Context. */
class RagQaToolCallingManagerTests {

    @ParameterizedTest @ValueSource(strings = {"search", "multiply", "openWebpage", "readUrl", "prepareBrowserAction", "prepareWriteAction"})
    void unknownAndWriteToolsFailTheEntireBatchBeforeAnySafeCallExecutes(String forbidden) {
        var budget = new RagQaBudget(); var delegate = mock(ToolCallingManager.class);
        var manager = new RagQaToolCallingManager(delegate, budget);
        try (var scope = budget.beginRun(1, "QA forbidden")) {
            assertThrows(RuntimeException.class, () -> manager.executeToolCalls(new Prompt("QA"), response(List.of(
                    call("safe", "searchKnowledge"), call("unsafe", forbidden)))));
        }
        verifyNoInteractions(delegate); assertTrue(budget.snapshot().stopped());
    }

    @ParameterizedTest @ValueSource(strings = {"", "bad id", "bad\nline"})
    void invalidIdsFailBeforeDelegate(String id) {
        var budget = new RagQaBudget(); var delegate = mock(ToolCallingManager.class);
        try (var scope = budget.beginRun(1, "QA invalid ID")) {
            assertThrows(RuntimeException.class, () -> new RagQaToolCallingManager(delegate, budget)
                    .executeToolCalls(new Prompt("QA"), response(List.of(call(id, "searchKnowledge")))));
        }
        verifyNoInteractions(delegate);
    }

    @Test void duplicateIdsCannotCreateAmbiguousToolResponses() {
        var budget = new RagQaBudget(); var delegate = mock(ToolCallingManager.class);
        try (var scope = budget.beginRun(1, "QA duplicate IDs")) {
            assertThrows(RuntimeException.class, () -> new RagQaToolCallingManager(delegate, budget)
                    .executeToolCalls(new Prompt("QA"), response(List.of(call("same", "searchKnowledge"), call("same", "searchKnowledge")))));
        }
        verifyNoInteractions(delegate);
    }

    @Test void tooManyModelCallsFailBeforeAnyExecution() {
        var budget = new RagQaBudget(); var delegate = mock(ToolCallingManager.class);
        var calls = java.util.stream.IntStream.range(0, 17).mapToObj(i -> call("id-" + i, "searchKnowledge")).toList();
        try (var scope = budget.beginRun(1, "QA huge batch")) {
            assertThrows(RuntimeException.class, () -> new RagQaToolCallingManager(delegate, budget).executeToolCalls(new Prompt("QA"), response(calls)));
        }
        verifyNoInteractions(delegate);
    }

    @Test void originalAssistantMetadataAndAllCallIdsArePreserved() {
        var budget = new RagQaBudget(); var delegate = mock(ToolCallingManager.class);
        var calls = List.of(call("first", "searchKnowledge"), call("second", "searchKnowledge"));
        var original = AssistantMessage.builder().content("").properties(java.util.Map.of("reasoning_content", "offline retained metadata"))
                .toolCalls(calls).build();
        var prompt = new Prompt("QA");
        when(delegate.executeToolCalls(any(), any())).thenAnswer(invocation -> {
            var selected = invocation.<ChatResponse>getArgument(1).getResult().getOutput();
            assertEquals(List.of(calls.getFirst()), selected.getToolCalls());
            assertEquals(original.getMetadata(), selected.getMetadata());
            return ToolExecutionResult.builder().conversationHistory(List.of(prompt.getInstructions().getFirst(), selected,
                    ToolResponseMessage.builder().responses(List.of(new ToolResponseMessage.ToolResponse("first", "searchKnowledge", "actual result"))).build()))
                    .returnDirect(false).build();
        });
        try (var scope = budget.beginRun(1, "QA metadata")) {
            var result = new RagQaToolCallingManager(delegate, budget).executeToolCalls(prompt, new ChatResponse(List.of(new Generation(original))));
            assertSame(original, result.conversationHistory().get(1));
            var responses = ((ToolResponseMessage)result.conversationHistory().getLast()).getResponses();
            assertEquals(List.of("first", "second"), responses.stream().map(ToolResponseMessage.ToolResponse::id).toList());
            assertEquals("actual result", responses.getFirst().responseData());
            assertTrue(responses.getLast().responseData().contains("\"executed\":false"));
            assertFalse(responses.getLast().responseData().contains("actual result"));
            scope.succeeded();
        }
        verify(delegate, times(1)).executeToolCalls(any(), any());
    }

    @Test void aForeignThreadCannotBypassTheRunScopeToExecuteATool() throws Exception {
        var budget = new RagQaBudget(); var callback = mock(ToolCallback.class);
        when(callback.getToolDefinition()).thenReturn(ToolDefinition.builder().name("searchKnowledge").description("offline").inputSchema("{}").build());
        var guarded = budget.guardKnowledge(callback);
        try (var pool = Executors.newSingleThreadExecutor(); var scope = budget.beginRun(1, "QA owner")) {
            pool.submit(() -> assertThrows(RuntimeException.class, () -> guarded.call("{}"))).get();
        }
        verify(callback, never()).call(any(String.class)); assertTrue(budget.snapshot().stopped());
    }

    @Test void duplicateRunReservationsCannotObtainAnotherToolBudget() throws Exception {
        var budget = new RagQaBudget();
        try (var pool = Executors.newSingleThreadExecutor(); var scope = budget.beginRun(1, "QA first consumer")) {
            pool.submit(() -> assertThrows(RuntimeException.class, () -> budget.beginRun(1, "QA duplicate consumer"))).get();
            assertTrue(budget.snapshot().stopped()); assertEquals(1, budget.snapshot().runs());
            assertThrows(RuntimeException.class, budget::beginToolBatch);
        }
    }

    @Test void normalModeRetainsMultipleKnowledgeCallsAndHasNoQaSkipPolicy() {
        var model = mock(ChatModel.class); when(model.getOptions()).thenReturn(ToolCallingChatOptions.builder().build());
        var knowledge = mock(KnowledgeSearchService.class);
        when(knowledge.search(any(String.class))).thenReturn(List.of(new KnowledgeResult("offline fact", "normal.txt")));
        when(model.call(any(Prompt.class))).thenReturn(response(List.of(call("one", "searchKnowledge"), call("two", "searchKnowledge"))),
                new ChatResponse(List.of(new Generation(new AssistantMessage("Normal final answer")))));
        var advisor = ToolCallingAdvisor.builder().toolCallingManager(ToolCallingManager.builder().build()).build();
        var agent = new AgentAiService(ChatClient.builder(model).defaultAdvisors(advisor), null, null, knowledge, null, null, mock(AiConfigurationGuard.class));
        var result = agent.execute("Normal task", new AgentToolTraceRecorder(1L, null, null, 1, () -> { }));
        assertEquals("Normal final answer", result.resultText()); verify(knowledge, times(2)).search(any(String.class));
        assertTrue(result.toolUsageDetails().stream().noneMatch(d -> d.startsWith("RAG QA")));
    }

    private AssistantMessage.ToolCall call(String id, String name) {
        return new AssistantMessage.ToolCall(id, "function", name, "{\"query\":\"offline query\"}");
    }
    private ChatResponse response(List<AssistantMessage.ToolCall> calls) {
        return new ChatResponse(List.of(new Generation(AssistantMessage.builder().content("").toolCalls(calls).build())));
    }
}
