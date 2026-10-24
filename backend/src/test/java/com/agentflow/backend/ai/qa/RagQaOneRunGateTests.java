package com.agentflow.backend.ai.qa;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import com.agentflow.backend.run.service.*;
import com.agentflow.backend.run.mapper.AgentRunMapper;
import com.agentflow.backend.run.messaging.AgentRunExecutionProducer;
import com.agentflow.backend.run.model.AgentRun;
import com.agentflow.backend.task.mapper.AgentTaskMapper;
import com.agentflow.backend.task.model.AgentTask;
import com.agentflow.backend.ai.service.*;
import com.agentflow.backend.ai.browser.BrowserWriteService;
import com.agentflow.backend.approval.service.*;
import com.agentflow.backend.step.service.AgentStepService;

/** No Spring Context, DB or MQ. Admission is tested before INSERT, not after a Run is already persisted. */
class RagQaOneRunGateTests {
    @Test void concurrentRequestsHaveExactlyOneReservationAndNoRefund() throws Exception {
        var budget = new RagQaBudget(true); var accepted = new AtomicInteger();
        try (var pool = Executors.newFixedThreadPool(4)) {
            var futures = java.util.stream.IntStream.range(0, 8).mapToObj(i -> pool.submit(() -> {
                try { budget.reserveCreation("QA CIP-482"); accepted.incrementAndGet(); } catch (RuntimeException expected) { }
            })).toList();
            for (var future : futures) future.get();
        }
        assertEquals(1, accepted.get()); budget.bindCreatedRun(42);
        assertTrue(budget.allowsRun(42)); assertFalse(budget.allowsRun(41));
        assertFalse(budget.snapshot().stopped());
    }

    @Test void unknownAndUnadmittedRunsCannotEnterModelScope() {
        assertThrows(RuntimeException.class, () -> new RagQaBudget(true).beginRun(1, "QA old task"));
        var budget = new RagQaBudget(true); budget.reserveCreation("QA one"); budget.bindCreatedRun(42);
        assertThrows(RuntimeException.class, () -> budget.beginRun(41, "QA old task"));
        assertEquals(0, budget.snapshot().chatHttpAttempts());
    }

    @Test void uploadAndProbeAreForbiddenEvenBeforeARunExists() {
        assertThrows(RuntimeException.class, () -> new RagQaBudget(true).beginUpload(20));
        assertThrows(RuntimeException.class, () -> new RagQaBudget(true).beginProbe());
    }

    @Test void closedOrFailedExecutionCannotBeRepeated() {
        var budget = new RagQaBudget(true); budget.reserveCreation("QA one"); budget.bindCreatedRun(42);
        try (var scope = budget.beginRun(42, "QA one")) { scope.succeeded(); }
        assertThrows(RuntimeException.class, () -> budget.beginRun(42, "QA duplicate"));
        assertThrows(RuntimeException.class, () -> budget.reserveCreation("QA second"));
    }

    @Test void duplicatePostAndRetryAreRejectedBeforeAnotherInsertOrSend() {
        var fixture = new Fixture(); var first = fixture.service.requestRun(1L);
        assertEquals(42L, first.getRunId()); assertTrue(fixture.budget.allowsRun(42));
        assertThrows(RuntimeException.class, () -> fixture.service.requestRun(1L));
        assertThrows(RuntimeException.class, () -> fixture.service.retryRun(42L));
        verify(fixture.runs, times(1)).insert(any(AgentRun.class));
        verify(fixture.producer, times(1)).send(42L);
        assertFalse(fixture.service.canProcessMessage(99L));
        fixture.service.executeRun(99L, () -> fail("Old message must not execute"));
        verify(fixture.runs, never()).selectById(99L);
    }

    @Test void failedInsertConsumesAdmissionWithoutExternalExecution() {
        var fixture = new Fixture(); doThrow(new IllegalStateException("fake insert failure")).when(fixture.runs).insert(any(AgentRun.class));
        assertThrows(RuntimeException.class, () -> fixture.service.requestRun(1L));
        assertThrows(RuntimeException.class, () -> fixture.service.requestRun(1L));
        verify(fixture.runs, times(1)).insert(any(AgentRun.class)); verifyNoInteractions(fixture.producer);
    }

    @Test void sourceAndUsageFitPersistedSummaryBeforeLongDecisionIds() {
        var fixture = new Fixture();
        var details = List.of("RAG QA tools: executed=1, skipped=1, failed=0",
                "RAG sources: AgentFlow-QA-CIP-482.txt", "RAG query: CIP-482",
                "RAG QA call " + "x".repeat(128) + ": SKIPPED/BUDGET_EXCEEDED");
        String summary = ReflectionTestUtils.invokeMethod(fixture.service, "createOutputSummary", "17 days",
                List.of("KnowledgeSearchTool"), details,
                "Model: finish_reason=stop; usage_scope=run_http; total_tokens=1269. ");
        assertTrue(summary.contains("AgentFlow-QA-CIP-482.txt"));
        assertTrue(summary.contains("total_tokens=1269")); assertTrue(summary.length() <= 500);
    }

    private static class Fixture {
        final RagQaBudget budget = new RagQaBudget(true);
        final AgentTaskMapper tasks = mock(AgentTaskMapper.class);
        final AgentRunMapper runs = mock(AgentRunMapper.class);
        final AgentRunExecutionProducer producer = mock(AgentRunExecutionProducer.class);
        final AgentRunService service = new AgentRunService(tasks, runs, producer, mock(AgentStepService.class),
                mock(AgentAiService.class), mock(AgentApprovalService.class), mock(MockWriteService.class),
                mock(BrowserWriteService.class), mock(RunHeartbeatService.class), mock(PlatformTransactionManager.class),
                mock(RunEventPublisher.class), mock(AiConfigurationGuard.class));
        Fixture() {
            ReflectionTestUtils.invokeMethod(service, "configureRagQaBudget", budget);
            var task = new AgentTask(); task.setTitle("QA CIP-482");
            when(tasks.selectById(1L)).thenReturn(task);
            doAnswer(call -> { call.<AgentRun>getArgument(0).setRunId(42L); return 1; }).when(runs).insert(any(AgentRun.class));
        }
    }
}
