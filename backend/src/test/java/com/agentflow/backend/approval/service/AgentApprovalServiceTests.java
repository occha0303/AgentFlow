package com.agentflow.backend.approval.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.io.IOException;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeAll;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.agentflow.backend.approval.mapper.AgentApprovalMapper;
import com.agentflow.backend.approval.model.AgentApproval;
import com.agentflow.backend.approval.model.AgentApprovalStatus;
import com.agentflow.backend.run.mapper.AgentRunMapper;
import com.agentflow.backend.run.messaging.AgentRunExecutionProducer;
import com.agentflow.backend.run.model.AgentRun;
import com.agentflow.backend.run.model.AgentRunStatus;
import com.agentflow.backend.run.service.RunEventPublisher;
import com.agentflow.backend.step.service.AgentStepService;

class AgentApprovalServiceTests {
	@BeforeAll
	static void initializeLambdaMetadata() {
		TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "approval-tests"), AgentApproval.class);
	}
	@Test
	void commitsDecisionBeforeSendingResume() {
		Fixture f = new Fixture(AgentApprovalStatus.PENDING, AgentRunStatus.WAITING_APPROVAL);
		assertEquals(AgentApprovalStatus.APPROVED, f.service.approve(1L).getStatus());
		var order = inOrder(f.approvals, f.transactions, f.events, f.producer);
		order.verify(f.approvals).update(isNull(), any());
		order.verify(f.transactions).commit(any());
		order.verify(f.events).approvalUpdate(f.approval);
		order.verify(f.producer).send(7L);
	}

	@Test
	void ambiguousSendFailureNeverUndoesPersistedApproval() {
		Fixture f = new Fixture(AgentApprovalStatus.PENDING, AgentRunStatus.WAITING_APPROVAL);
		doThrow(new IllegalStateException("send acknowledgement timed out")).when(f.producer).send(7L);
		var error = assertThrows(ResponseStatusException.class, () -> f.service.approve(1L));
		assertEquals(503, error.getStatusCode().value());
		assertTrue(error.getReason().contains("Approval is saved"));
		assertEquals(AgentApprovalStatus.APPROVED, f.approval.getStatus());
		verify(f.approvals, times(1)).update(isNull(), any());
		verify(f.transactions).commit(any());
		verify(f.transactions, never()).rollback(any());
	}

	@Test
	void approvedWaitingRunCanResendWithoutChangingDecision() {
		Fixture f = new Fixture(AgentApprovalStatus.APPROVED, AgentRunStatus.WAITING_APPROVAL);
		f.service.approve(1L);
		verify(f.approvals, never()).update(isNull(), any());
		verify(f.producer).send(7L);
	}

	@Test
	void repeatedApprovalForRunningOrTerminalRunDoesNotSendAgain() {
		for (var status : new AgentRunStatus[] { AgentRunStatus.RUNNING, AgentRunStatus.COMPLETED, AgentRunStatus.FAILED }) {
			Fixture f = new Fixture(AgentApprovalStatus.APPROVED, status);
			assertSame(f.approval, f.service.approve(1L));
			verifyNoInteractions(f.producer);
			verify(f.approvals, never()).update(isNull(), any());
		}
	}

	@Test
	void rejectedDecisionCannotBeApprovedOrSent() {
		Fixture f = new Fixture(AgentApprovalStatus.REJECTED, AgentRunStatus.WAITING_APPROVAL);
		assertEquals(409, assertThrows(ResponseStatusException.class, () -> f.service.approve(1L)).getStatusCode().value());
		verifyNoInteractions(f.producer);
	}

	@Test
	void pendingDecisionForNonWaitingRunIsRejected() {
		Fixture f = new Fixture(AgentApprovalStatus.PENDING, AgentRunStatus.RUNNING);
		assertEquals(409, assertThrows(ResponseStatusException.class, () -> f.service.approve(1L)).getStatusCode().value());
		verifyNoInteractions(f.producer);
	}

	@Test
	void disconnectedSseCleanupCannotPreventResumeAfterApprovalCommits() throws Exception {
		try (var construction = mockConstruction(SseEmitter.class)) {
			RunEventPublisher publisher = new RunEventPublisher();
			var broken = publisher.subscribe(7L, () -> new RunEventPublisher.RunSnapshot(
					7L, AgentRunStatus.WAITING_APPROVAL, null, null, null, List.of(), List.of()));
			var healthy = publisher.subscribe(7L, () -> new RunEventPublisher.RunSnapshot(
					7L, AgentRunStatus.WAITING_APPROVAL, null, null, null, List.of(), List.of()));
			doThrow(new IOException("closed socket")).when(broken).send(any(SseEmitter.SseEventBuilder.class));
			doThrow(new IllegalStateException("closed response")).when(broken).complete();
			Fixture f = new Fixture(AgentApprovalStatus.PENDING, AgentRunStatus.WAITING_APPROVAL, publisher);
			assertEquals(AgentApprovalStatus.APPROVED, f.service.approve(1L).getStatus());
			var order = inOrder(f.approvals, f.transactions, f.producer);
			order.verify(f.approvals).update(isNull(), any());
			order.verify(f.transactions).commit(any());
			order.verify(f.producer).send(7L);
			verify(f.transactions, never()).rollback(any());
			verify(broken).complete();
			verify(healthy, times(2)).send(any(SseEmitter.SseEventBuilder.class));
		}
	}

	private static class Fixture {
		final AgentApprovalMapper approvals = mock(AgentApprovalMapper.class);
		final AgentRunMapper runs = mock(AgentRunMapper.class);
		final AgentRunExecutionProducer producer = mock(AgentRunExecutionProducer.class);
		final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
		final RunEventPublisher events;
		final AgentApproval approval = new AgentApproval();
		final AgentApprovalService service;

		Fixture(AgentApprovalStatus decision, AgentRunStatus status) {
			this(decision, status, mock(RunEventPublisher.class));
		}

		Fixture(AgentApprovalStatus decision, AgentRunStatus status, RunEventPublisher events) {
			this.events = events;
			approval.setId(1L);
			approval.setRunId(7L);
			approval.setStatus(decision);
			AgentRun run = new AgentRun();
			run.setRunId(7L);
			run.setStatus(status);
			when(approvals.selectById(1L)).thenReturn(approval);
			when(runs.selectById(7L)).thenReturn(run);
			when(runs.lockRunRow(7L)).thenReturn(7L);
			when(approvals.update(isNull(), any())).thenAnswer(invocation -> {
				approval.setStatus(AgentApprovalStatus.APPROVED);
				return 1;
			});
			service = new AgentApprovalService(approvals, runs, mock(AgentStepService.class), producer, events, transactions);
		}
	}
}
