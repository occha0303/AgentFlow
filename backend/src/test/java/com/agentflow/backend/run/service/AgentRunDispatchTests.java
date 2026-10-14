package com.agentflow.backend.run.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.time.LocalDateTime;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.agentflow.backend.ai.service.AiConfigurationGuard;
import com.agentflow.backend.approval.service.AgentApprovalService;
import com.agentflow.backend.run.controller.AgentRunController;
import com.agentflow.backend.run.mapper.AgentRunMapper;
import com.agentflow.backend.run.messaging.AgentRunExecutionProducer;
import com.agentflow.backend.run.model.AgentRun;
import com.agentflow.backend.run.model.AgentRunStatus;
import com.agentflow.backend.task.controller.AgentTaskController;
import com.agentflow.backend.task.mapper.AgentTaskMapper;
import com.agentflow.backend.task.model.AgentTask;
import com.agentflow.backend.task.model.AgentTaskStatus;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;

class AgentRunDispatchTests {

	@BeforeAll
	static void initializeLambdaMetadata() {
		TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "ack-tests"), AgentRun.class);
	}

	@Test
	void unconfirmedInitialSendStillReturnsAcceptedWithThePersistedRunId() {
		Fixture f = new Fixture();
		doThrow(new IllegalStateException("Send acknowledgement timed out")).when(f.producer).send(123L);
		var response = new AgentTaskController(null, f.service).runTask(6L);
		assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
		AgentRun run = response.getBody();
		assertSame(f.inserted.get(), run);
		assertEquals(123L, run.getRunId());
		assertEquals(AgentRunStatus.QUEUED, run.getStatus());
		assertNull(run.getStartedAt());
		assertNull(run.getFinishedAt());
		assertNull(run.getErrorMessage());
		verify(f.runs).insert(run);
		verifyNoMoreInteractions(f.runs);
		verify(f.events).runStatus(run);
		verifyNoMoreInteractions(f.events);
		verify(f.producer, times(1)).send(123L);
	}

	@ParameterizedTest
	@EnumSource(value = AgentRunStatus.class, names = {"RUNNING", "WAITING_APPROVAL", "COMPLETED", "FAILED"})
	void lateSendExceptionNeverOverwritesAConsumersExecutionOutcome(AgentRunStatus executionStatus) {
		Fixture f = new Fixture();
		doAnswer(invocation -> {
			// Model the Broker accepting the message and the Consumer advancing before ACK loss.
			f.inserted.get().setStatus(executionStatus);
			throw new IllegalStateException("Broker response lost after delivery");
		}).when(f.producer).send(123L);
		AgentRun accepted = assertDoesNotThrow(() -> f.service.requestRun(6L));
		assertEquals(executionStatus, accepted.getStatus());
		verify(f.runs).insert(accepted);
		verifyNoMoreInteractions(f.runs); // No QUEUED->FAILED write, including in the late-ACK race.
		verify(f.events, never()).resultReady(any());
	}

	@Test
	void unconfirmedRetryReturnsTheNewRunIdWithoutCreatingAnotherRetryOrCopyingApprovals() {
		Fixture f = new Fixture();
		AgentRun original = f.failedOriginal();
		doThrow(new IllegalStateException("Send acknowledgement timed out")).when(f.producer).send(123L);
		var approvals = mock(AgentApprovalService.class);
		var response = new AgentRunController(f.service, approvals, f.events).retryRun(9L);
		assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
		AgentRun retry = response.getBody();
		assertSame(f.inserted.get(), retry);
		assertEquals(123L, retry.getRunId());
		assertEquals(9L, retry.getRetryOfRunId());
		assertEquals(AgentRunStatus.QUEUED, retry.getStatus());
		assertNull(retry.getStartedAt());
		assertNull(retry.getFinishedAt());
		assertNull(retry.getErrorMessage());
		assertEquals(AgentRunStatus.FAILED, original.getStatus());
		verify(f.transactions).commit(any());
		verify(f.runs).lockRunRow(9L);
		verify(f.runs).selectById(9L);
		verify(f.runs).selectCount(any());
		verify(f.runs).insert(retry);
		verifyNoMoreInteractions(f.runs);
		verifyNoInteractions(approvals);
		verify(f.producer, times(1)).send(123L);
	}

	@Test
	void persistenceFailureDoesNotReturnAcceptedOrSendAnyMessage() {
		Fixture f = new Fixture();
		doThrow(new IllegalStateException("Database unavailable")).when(f.runs).insert(any(AgentRun.class));
		assertThrows(IllegalStateException.class, () -> f.service.requestRun(6L));
		verifyNoInteractions(f.producer, f.events);
	}

	@Test
	void retryCommitFailureDoesNotSendBeforeDurabilityIsConfirmed() {
		Fixture f = new Fixture();
		f.failedOriginal();
		doThrow(new IllegalStateException("Commit unavailable")).when(f.transactions).commit(any());
		assertThrows(IllegalStateException.class, () -> f.service.retryRun(9L));
		verifyNoInteractions(f.producer, f.events);
	}

	@Test
	void missingChatConfigurationStillRejectsRetryBeforeInsertAndSend() {
		Fixture f = new Fixture();
		f.failedOriginal();
		doThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "AI_API_KEY is not configured"))
				.when(f.guard).requireChat();
		assertEquals(503, assertThrows(ResponseStatusException.class, () -> f.service.retryRun(9L))
				.getStatusCode().value());
		verify(f.runs, never()).insert(any(AgentRun.class));
		verifyNoInteractions(f.producer, f.events);
	}

	@Test
	void disconnectedSseCleanupCannotPreventAcceptedRunFromSendingItsMessage() throws Exception {
		try (var construction = mockConstruction(SseEmitter.class)) {
			RunEventPublisher publisher = new RunEventPublisher();
			var broken = publisher.subscribe(123L, () -> new RunEventPublisher.RunSnapshot(
					123L, AgentRunStatus.QUEUED, null, null, null, List.of(), List.of()));
			doThrow(new IOException("closed socket")).when(broken).send(any(SseEmitter.SseEventBuilder.class));
			doThrow(new IllegalStateException("closed response")).when(broken).complete();
			Fixture f = new Fixture(publisher);
			var response = new AgentTaskController(null, f.service).runTask(6L);
			assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
			assertEquals(123L, response.getBody().getRunId());
			verify(f.runs).insert(response.getBody());
			verifyNoMoreInteractions(f.runs);
			verify(f.producer).send(123L);
			verify(broken).complete();
		}
	}

	private static class Fixture {
		final AgentTaskMapper tasks = mock(AgentTaskMapper.class);
		final AgentRunMapper runs = mock(AgentRunMapper.class);
		final AgentRunExecutionProducer producer = mock(AgentRunExecutionProducer.class);
		final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
		final RunEventPublisher events;
		final AiConfigurationGuard guard = mock(AiConfigurationGuard.class);
		final AtomicReference<AgentRun> inserted = new AtomicReference<>();
		final AgentRunService service;

		Fixture() {
			this(mock(RunEventPublisher.class));
		}

		Fixture(RunEventPublisher events) {
			this.events = events;
			this.service = new AgentRunService(tasks, runs, producer, null, null, null, null, null, null,
					transactions, events, guard);
			when(tasks.selectById(6L)).thenReturn(new AgentTask(6L, "QA send acknowledgement", AgentTaskStatus.CREATED));
			when(transactions.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
			when(runs.insert(any(AgentRun.class))).thenAnswer(invocation -> {
				AgentRun run = invocation.getArgument(0);
				run.setRunId(123L);
				inserted.set(run);
				return 1;
			});
		}

		AgentRun failedOriginal() {
			AgentRun original = new AgentRun();
			original.setRunId(9L);
			original.setTaskId(6L);
			original.setStatus(AgentRunStatus.FAILED);
			original.setCreatedAt(LocalDateTime.now().minusMinutes(5));
			original.setFinishedAt(LocalDateTime.now().minusMinutes(4));
			when(runs.lockRunRow(9L)).thenReturn(9L);
			when(runs.selectById(9L)).thenReturn(original);
			when(runs.selectCount(any())).thenReturn(0L);
			return original;
		}
	}
}
