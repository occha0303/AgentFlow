package com.agentflow.backend.run.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.time.LocalDateTime;
import java.util.List;

import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;

import com.agentflow.backend.run.mapper.AgentRunMapper;
import com.agentflow.backend.run.model.AgentRun;
import com.agentflow.backend.run.model.AgentRunStatus;
import com.agentflow.backend.step.service.AgentStepService;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;

class RunRecoverySchedulerTests {
	@BeforeAll
	static void initializeLambdaMetadata() {
		TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "recovery-tests"), AgentRun.class);
	}

	@Test
	void staleResumeClosesAllUnfinishedStepsInSameTransactionAsRunFailure() {
		Fixture f = new Fixture();
		f.scheduler.recoverStaleRuns();
		assertEquals(AgentRunStatus.FAILED, f.run.getStatus());
		assertNotNull(f.run.getFinishedAt());
		var order = inOrder(f.runs, f.steps, f.transactions, f.events);
		order.verify(f.runs).update(isNull(), any());
		order.verify(f.steps).failUnfinishedStepsForRun(7L, "Execution interrupted or timed out.");
		order.verify(f.transactions).commit(any());
		order.verify(f.events).resultReady(f.run);
	}

	@Test
	void changedHeartbeatOrStatusPreventsRecoveryAndStepCleanup() {
		Fixture f = new Fixture();
		doReturn(0).when(f.runs).update(isNull(), any());
		f.scheduler.recoverStaleRuns();
		verifyNoInteractions(f.steps, f.events);
	}

	@Test
	void failedStepCleanupRollsBackInsteadOfPublishingPartiallyRecoveredRun() {
		Fixture f = new Fixture();
		doThrow(new IllegalStateException("Steps database unavailable"))
				.when(f.steps).failUnfinishedStepsForRun(anyLong(), anyString());
		assertDoesNotThrow(f.scheduler::recoverStaleRuns);
		verify(f.transactions).rollback(any());
		verify(f.transactions, never()).commit(any());
		verifyNoInteractions(f.events);
	}

	@Test
	void heldExecutionLeasePreventsRunAndStepRecovery() {
		Fixture f = new Fixture();
		when(f.locks.isHeld(7L)).thenReturn(true);
		f.scheduler.recoverStaleRuns();
		verify(f.runs, never()).update(isNull(), any());
		verifyNoInteractions(f.steps, f.transactions, f.events);
	}

	@Test
	void recoveryQueryNeverTargetsAStillWaitingRunAndUpdateRechecksHeartbeat() {
		Fixture f = new Fixture();
		f.scheduler.recoverStaleRuns();
		var queries = org.mockito.ArgumentCaptor.forClass(LambdaQueryWrapper.class);
		verify(f.runs).selectList(queries.capture());
		LambdaQueryWrapper<?> query = queries.getValue();
		assertTrue(query.getSqlSegment().contains("status ="));
		assertTrue(query.getParamNameValuePairs().containsValue(AgentRunStatus.RUNNING));
		assertFalse(query.getParamNameValuePairs().containsValue(AgentRunStatus.WAITING_APPROVAL));
		var updates = org.mockito.ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
		verify(f.runs).update(isNull(), updates.capture());
		LambdaUpdateWrapper<?> update = updates.getValue();
		assertTrue(update.getSqlSegment().contains("heartbeat_at ="));
		assertTrue(update.getParamNameValuePairs().containsValue(f.run.getHeartbeatAt()));
	}

	private static class Fixture {
		final AgentRunMapper runs = mock(AgentRunMapper.class);
		final AgentStepService steps = mock(AgentStepService.class);
		final RunExecutionLockService locks = mock(RunExecutionLockService.class);
		final RunEventPublisher events = mock(RunEventPublisher.class);
		final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
		final AgentRun run = new AgentRun();
		final RunRecoveryScheduler scheduler;

		Fixture() {
			run.setRunId(7L);
			run.setStatus(AgentRunStatus.RUNNING);
			run.setStartedAt(LocalDateTime.now().minusHours(1));
			run.setHeartbeatAt(LocalDateTime.now().minusHours(1));
			when(runs.selectList(any())).thenReturn(List.of(run));
			when(runs.selectById(7L)).thenReturn(run);
			when(runs.update(isNull(), any())).thenAnswer(invocation -> {
				run.setStatus(AgentRunStatus.FAILED);
				run.setFinishedAt(LocalDateTime.now());
				return 1;
			});
			when(transactions.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
			scheduler = new RunRecoveryScheduler(runs, steps, locks, events, transactions, 600);
		}
	}
}
