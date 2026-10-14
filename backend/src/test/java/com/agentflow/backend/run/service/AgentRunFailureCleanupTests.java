package com.agentflow.backend.run.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;

import com.agentflow.backend.ai.browser.BrowserWriteService;
import com.agentflow.backend.ai.service.AgentAiService;
import com.agentflow.backend.ai.service.AiConfigurationGuard;
import com.agentflow.backend.approval.model.AgentApproval;
import com.agentflow.backend.approval.model.AgentApprovalStatus;
import com.agentflow.backend.approval.service.AgentApprovalService;
import com.agentflow.backend.approval.service.MockWriteService;
import com.agentflow.backend.run.mapper.AgentRunMapper;
import com.agentflow.backend.run.messaging.AgentRunExecutionProducer;
import com.agentflow.backend.run.model.AgentRun;
import com.agentflow.backend.run.model.AgentRunStatus;
import com.agentflow.backend.step.model.AgentStep;
import com.agentflow.backend.step.model.AgentStepStatus;
import com.agentflow.backend.step.service.AgentStepService;
import com.agentflow.backend.task.mapper.AgentTaskMapper;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;

class AgentRunFailureCleanupTests {

	@BeforeAll
	static void initializeLambdaMetadata() {
		TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "failure-tests"), AgentRun.class);
	}

	@Test
	void failureBetweenWaitingStepCompletionsClosesUnfinishedStepsBeforeCommitAndNeverWritesExternally() {
		Fixture f = new Fixture();
		assertDoesNotThrow(() -> f.service.executeRun(7L, () -> {}));
		assertEquals(AgentRunStatus.FAILED, f.run.getStatus());
		var order = inOrder(f.steps, f.transactions, f.events);
		order.verify(f.steps).completeWaitingStep(3L, "Approved by user");
		order.verify(f.steps).completeWaitingStep(2L, "Approved action prepared");
		order.verify(f.steps).failUnfinishedStepsForRun(7L, "EXECUTE completion unavailable");
		order.verify(f.transactions).commit(any());
		order.verify(f.events).resultReady(f.run);
		verifyNoInteractions(f.browser, f.mockWrite, f.ai, f.producer);
		assertEquals(AgentApprovalStatus.APPROVED, f.approval.getStatus());
	}

	@Test
	void lostConditionalFailureUpdateDoesNotTouchStepsOrPublishTerminalState() {
		Fixture f = new Fixture();
		f.failureClaimRows = 0; // Another worker/state transition wins before finalization.
		f.service.executeRun(7L, () -> {});
		verify(f.steps, never()).failUnfinishedStepsForRun(anyLong(), anyString());
		verify(f.events, never()).resultReady(any());
		verifyNoInteractions(f.browser, f.mockWrite);
	}

	@Test
	void leaseLossAfterResumeClaimLeavesRunForRecoveryAndDoesNotChangeWaitingSteps() {
		Fixture f = new Fixture();
		AtomicInteger checks = new AtomicInteger();
		assertThrows(RunExecutionWatchdog.LeaseLostException.class, () -> f.service.executeRun(7L, () -> {
			if (checks.incrementAndGet() >= 4) throw new RunExecutionWatchdog.LeaseLostException();
		}));
		assertEquals(AgentRunStatus.RUNNING, f.run.getStatus());
		verifyNoInteractions(f.steps, f.browser, f.mockWrite, f.transactions);
		verify(f.events, never()).resultReady(any());
	}

	@Test
	void pendingApprovalRunRemainsWaitingWithoutCleanupOrExecution() {
		Fixture f = new Fixture();
		f.approval.setStatus(AgentApprovalStatus.PENDING);
		f.service.executeRun(7L, () -> {});
		assertEquals(AgentRunStatus.WAITING_APPROVAL, f.run.getStatus());
		verify(f.runs, never()).update(isNull(), any());
		verifyNoInteractions(f.steps, f.browser, f.mockWrite, f.transactions, f.events);
	}

	private static class Fixture {
		final AgentRunMapper runs = mock(AgentRunMapper.class);
		final AgentStepService steps = mock(AgentStepService.class);
		final AgentApprovalService approvals = mock(AgentApprovalService.class);
		final BrowserWriteService browser = mock(BrowserWriteService.class);
		final MockWriteService mockWrite = mock(MockWriteService.class);
		final AgentAiService ai = mock(AgentAiService.class);
		final AgentRunExecutionProducer producer = mock(AgentRunExecutionProducer.class);
		final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
		final RunEventPublisher events = mock(RunEventPublisher.class);
		final AgentRun run = new AgentRun();
		final AgentApproval approval = new AgentApproval();
		final AgentRunService service;
		int failureClaimRows = 1;

		Fixture() {
			run.setRunId(7L);
			run.setTaskId(6L);
			run.setStatus(AgentRunStatus.WAITING_APPROVAL);
			approval.setId(1L);
			approval.setRunId(7L);
			approval.setStepId(3L);
			approval.setActionType("BROWSER_CLICK");
			approval.setStatus(AgentApprovalStatus.APPROVED);
			when(runs.selectById(7L)).thenReturn(run);
			when(approvals.getApprovalsForRun(7L)).thenReturn(List.of(approval));
			when(steps.getStepsForRun(7L)).thenReturn(List.of(waitingStep(2L, "EXECUTE"), waitingStep(3L, "APPROVAL")));
			doThrow(new IllegalStateException("EXECUTE completion unavailable"))
					.when(steps).completeWaitingStep(2L, "Approved action prepared");
			when(transactions.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
			when(runs.update(isNull(), any())).thenAnswer(invocation -> {
				LambdaUpdateWrapper<AgentRun> update = invocation.getArgument(1);
				var statusBinding = java.util.regex.Pattern.compile("status=.+?(MPGENVAL\\d+)").matcher(update.getSqlSet());
				assertTrue(statusBinding.find());
				AgentRunStatus status = (AgentRunStatus) update.getParamNameValuePairs().get(statusBinding.group(1));
				if (status == AgentRunStatus.FAILED && failureClaimRows == 0) return 0;
				run.setStatus(status);
				return 1;
			});
			service = new AgentRunService(mock(AgentTaskMapper.class), runs, producer, steps, ai, approvals,
					mockWrite, browser, mock(RunHeartbeatService.class), transactions, events, mock(AiConfigurationGuard.class));
		}

		private static AgentStep waitingStep(Long id, String type) {
			AgentStep step = new AgentStep();
			step.setId(id);
			step.setRunId(7L);
			step.setStepOrder(id.intValue());
			step.setStepType(type);
			step.setStatus(AgentStepStatus.WAITING_APPROVAL);
			return step;
		}
	}
}
