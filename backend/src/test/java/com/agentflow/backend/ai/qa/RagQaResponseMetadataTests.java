package com.agentflow.backend.ai.qa;

import static org.junit.jupiter.api.Assertions.*;
import java.util.List;
import com.agentflow.backend.ai.model.AgentAiResponseMetadata;
import com.openai.models.completions.CompletionUsage;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.advisor.UsageAccumulator;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

class RagQaResponseMetadataTests {
    @Test void springAiAccumulatorRetainsSumsButDeliberatelyDropsNativeSdkUsage() {
        var accumulator = new UsageAccumulator();
        var first = response(443, 101, 544); var second = response(668, 57, 725);
        assertInstanceOf(CompletionUsage.class, first.getMetadata().getUsage().getNativeUsage());
        assertEquals(544L, AgentAiResponseMetadata.from(first).totalTokens());
        accumulator.addRoundResponse(first);
        var combined = accumulator.addRoundResponse(second);
        assertInstanceOf(DefaultUsage.class, combined.getMetadata().getUsage());
        assertEquals(1269, combined.getMetadata().getUsage().getTotalTokens());
        assertNull(combined.getMetadata().getUsage().getNativeUsage());
        assertNull(AgentAiResponseMetadata.from(combined).totalTokens());
    }

    @Test void missingFieldsAreIndependentAndRealZeroIsNotUnavailable() {
        var budget = new RagQaBudget();
        try (var scope = budget.beginRun(1, "QA provenance")) {
            record(budget, new AgentAiResponseMetadata("tool_calls", 0L, null, 7L, "last_response"));
            record(budget, new AgentAiResponseMetadata("stop", 0L, 3L, 5L, "last_response"));
            var result = budget.responseMetadata(AgentAiResponseMetadata.unavailable());
            assertEquals(0L, result.inputTokens()); assertNull(result.outputTokens()); assertEquals(12L, result.totalTokens());
            assertEquals("stop", result.finishReason()); assertEquals(2, budget.chatObservations(1).size());
            scope.succeeded();
        }
        assertEquals(2, budget.chatObservations(1).size());
    }

    @Test void overflowDoesNotWrapAndNewRunDoesNotReusePreviousUsage() {
        var budget = new RagQaBudget();
        try (var scope = budget.beginRun(1, "QA overflow")) {
            record(budget, new AgentAiResponseMetadata("tool_calls", Long.MAX_VALUE, 0L, Long.MAX_VALUE, "last_response"));
            record(budget, new AgentAiResponseMetadata("stop", 1L, 0L, 1L, "last_response"));
            var result = budget.responseMetadata(AgentAiResponseMetadata.unavailable());
            assertNull(result.totalTokens()); assertNull(result.inputTokens()); assertEquals(0L, result.outputTokens());
            scope.succeeded();
        }
        try (var scope = budget.beginRun(2, "QA isolated run")) {
            record(budget, new AgentAiResponseMetadata("stop", 2L, 1L, 3L, "last_response"));
            assertEquals(3L, budget.responseMetadata(AgentAiResponseMetadata.unavailable()).totalTokens());
            assertEquals(1, budget.chatObservations(2).size()); scope.succeeded();
        }
    }

    @Test void missingObservationCannotBorrowAggregatedOrEstimatedSdkNumbers() {
        var budget = new RagQaBudget();
        try (var scope = budget.beginRun(1, "QA no observation")) {
            budget.applicationAttempt(RagQaBudget.Kind.CHAT); budget.httpAttempt(RagQaBudget.Kind.CHAT);
            budget.recordChatStatus(200);
            var result = budget.responseMetadata(new AgentAiResponseMetadata("length", 50L, 20L, 70L, "last_response"));
            assertNull(result.totalTokens()); assertEquals("length", result.finishReason()); scope.succeeded();
        }
    }

    private static void record(RagQaBudget budget, AgentAiResponseMetadata metadata) {
        budget.applicationAttempt(RagQaBudget.Kind.CHAT); budget.httpAttempt(RagQaBudget.Kind.CHAT);
        budget.recordChatStatus(200); budget.recordChatMetadata(metadata);
    }

    private static ChatResponse response(int input, int output, int total) {
        var nativeUsage = CompletionUsage.builder().promptTokens(input).completionTokens(output).totalTokens(total).build();
        return new ChatResponse(List.of(new Generation(new AssistantMessage("fake"))),
                ChatResponseMetadata.builder().usage(new DefaultUsage(input, output, total, nativeUsage)).build());
    }
}
