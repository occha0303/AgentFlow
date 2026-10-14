package com.agentflow.backend.run.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.agentflow.backend.run.model.AgentRun;
import com.agentflow.backend.run.model.AgentRunStatus;

class RunEventPublisherTests {

	@Test
	void terminalSnapshotClosesAndRemovesTheConnection() {
		try (var construction = mockConstruction(SseEmitter.class)) {
			var publisher = new RunEventPublisher();
			var emitter = publisher.subscribe(1L, () -> snapshot(AgentRunStatus.COMPLETED));
			assertEquals(0, connectionCount(publisher));
			verify(emitter).complete();
		}
	}

	@Test
	void snapshotFailureDoesNotLeakAnEmitter() {
		try (var construction = mockConstruction(SseEmitter.class)) {
			var publisher = new RunEventPublisher();
			assertThrows(IllegalStateException.class, () -> publisher.subscribe(1L, () -> {
				throw new IllegalStateException("database unavailable");
			}));
			assertEquals(0, connectionCount(publisher));
			verify(construction.constructed().getFirst()).complete();
		}
	}

	@Test
	void failedKeepaliveClosesAndRemovesTheConnection() throws Exception {
		try (var construction = mockConstruction(SseEmitter.class)) {
			var publisher = new RunEventPublisher();
			var emitter = publisher.subscribe(1L, () -> snapshot(AgentRunStatus.RUNNING));
			assertEquals(1, connectionCount(publisher));
			doThrow(new IOException("closed tab")).when(emitter).send(any(SseEmitter.SseEventBuilder.class));
			publisher.keepConnectionsAlive();
			assertEquals(0, connectionCount(publisher));
			verify(emitter).complete();
		}
	}

	@Test
	void failedBusinessEventClosesAndRemovesTheConnection() throws Exception {
		try (var construction = mockConstruction(SseEmitter.class)) {
			var publisher = new RunEventPublisher();
			var emitter = publisher.subscribe(1L, () -> snapshot(AgentRunStatus.RUNNING));
			doThrow(new IOException("closed tab")).when(emitter).send(any(SseEmitter.SseEventBuilder.class));
			AgentRun run = new AgentRun();
			run.setRunId(1L);
			run.setStatus(AgentRunStatus.RUNNING);
			publisher.runStatus(run);
			assertEquals(0, connectionCount(publisher));
			verify(emitter).complete();
		}
	}

	@Test
	void disconnectedClientCleanupCannotStopNotificationToAnotherClient() throws Exception {
		try (var construction = mockConstruction(SseEmitter.class)) {
			var publisher = new RunEventPublisher();
			var broken = publisher.subscribe(1L, () -> snapshot(AgentRunStatus.RUNNING));
			var healthy = publisher.subscribe(1L, () -> snapshot(AgentRunStatus.RUNNING));
			doThrow(new IOException("closed socket")).when(broken).send(any(SseEmitter.SseEventBuilder.class));
			doThrow(new IllegalStateException("response already unavailable")).when(broken).complete();
			assertDoesNotThrow(() -> publisher.runStatus(run(AgentRunStatus.RUNNING)));
			assertEquals(1, connectionCount(publisher));
			verify(broken).complete();
			verify(healthy, times(2)).send(any(SseEmitter.SseEventBuilder.class));
		}
	}

	@Test
	void terminalNotificationAttemptsToCloseEveryClientEvenIfOneCleanupFails() {
		try (var construction = mockConstruction(SseEmitter.class)) {
			var publisher = new RunEventPublisher();
			var broken = publisher.subscribe(1L, () -> snapshot(AgentRunStatus.RUNNING));
			var healthy = publisher.subscribe(1L, () -> snapshot(AgentRunStatus.RUNNING));
			doThrow(new IllegalStateException("closed response")).when(broken).complete();
			assertDoesNotThrow(() -> publisher.resultReady(run(AgentRunStatus.COMPLETED)));
			assertEquals(0, connectionCount(publisher));
			verify(broken).complete();
			verify(healthy).complete();
		}
	}

	@Test
	void heartbeatCleanupFailureCannotStopTheNextClientHeartbeat() throws Exception {
		try (var construction = mockConstruction(SseEmitter.class)) {
			var publisher = new RunEventPublisher();
			var broken = publisher.subscribe(1L, () -> snapshot(AgentRunStatus.RUNNING));
			var healthy = publisher.subscribe(1L, () -> snapshot(AgentRunStatus.RUNNING));
			doThrow(new IOException("closed socket")).when(broken).send(any(SseEmitter.SseEventBuilder.class));
			doThrow(new IllegalStateException("closed response")).when(broken).complete();
			assertDoesNotThrow(publisher::keepConnectionsAlive);
			assertEquals(1, connectionCount(publisher));
			verify(healthy, times(2)).send(any(SseEmitter.SseEventBuilder.class));
		}
	}

	@Test
	void failingSnapshotCleanupPreservesTheOriginalDatabaseError() {
		try (var construction = mockConstruction(SseEmitter.class, (emitter, context) -> {
			doThrow(new IllegalStateException("transport cleanup failed")).when(emitter).complete();
		})) {
			var publisher = new RunEventPublisher();
			RuntimeException databaseFailure = new IllegalStateException("snapshot database lookup failed");
			assertSame(databaseFailure, assertThrows(IllegalStateException.class,
					() -> publisher.subscribe(1L, () -> { throw databaseFailure; })));
			assertEquals(0, connectionCount(publisher));
			verify(construction.constructed().getFirst()).complete();
		}
	}

	@Test
	void terminalSnapshotCleanupFailureDoesNotTurnAValidSnapshotIntoAnApiError() {
		try (var construction = mockConstruction(SseEmitter.class, (emitter, context) -> {
			doThrow(new IllegalStateException("closed response")).when(emitter).complete();
		})) {
			var publisher = new RunEventPublisher();
			assertDoesNotThrow(() -> publisher.subscribe(1L, () -> snapshot(AgentRunStatus.COMPLETED)));
			assertEquals(0, connectionCount(publisher));
			verify(construction.constructed().getFirst()).complete();
		}
	}

	@Test
	void afterCommitTransportFailureNeverEscapesOrPublishesBeforeCommit() throws Exception {
		try (var construction = mockConstruction(SseEmitter.class)) {
			var publisher = new RunEventPublisher();
			var emitter = publisher.subscribe(1L, () -> snapshot(AgentRunStatus.RUNNING));
			doThrow(new IOException("closed socket")).when(emitter).send(any(SseEmitter.SseEventBuilder.class));
			doThrow(new IllegalStateException("closed response")).when(emitter).complete();
			TransactionSynchronizationManager.initSynchronization();
			TransactionSynchronizationManager.setActualTransactionActive(true);
			try {
				publisher.runStatus(run(AgentRunStatus.RUNNING));
				verify(emitter, times(1)).send(any(SseEmitter.SseEventBuilder.class)); // Only initial snapshot.
				var notifications = TransactionSynchronizationManager.getSynchronizations();
				assertEquals(1, notifications.size());
				assertDoesNotThrow(notifications.getFirst()::afterCommit);
				assertEquals(0, connectionCount(publisher));
			} finally {
				TransactionSynchronizationManager.clear();
			}
		}
	}

	@Test
	void rolledBackTransactionDoesNotPublishAnUncommittedEvent() throws Exception {
		try (var construction = mockConstruction(SseEmitter.class)) {
			var publisher = new RunEventPublisher();
			var emitter = publisher.subscribe(1L, () -> snapshot(AgentRunStatus.RUNNING));
			TransactionSynchronizationManager.initSynchronization();
			TransactionSynchronizationManager.setActualTransactionActive(true);
			try {
				publisher.runStatus(run(AgentRunStatus.COMPLETED));
				for (var notification : TransactionSynchronizationManager.getSynchronizations()) {
					notification.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
				}
				verify(emitter, times(1)).send(any(SseEmitter.SseEventBuilder.class));
				verify(emitter, never()).complete();
			} finally {
				TransactionSynchronizationManager.clear();
			}
		}
	}

	private AgentRun run(AgentRunStatus status) {
		AgentRun run = new AgentRun();
		run.setRunId(1L);
		run.setStatus(status);
		return run;
	}

	private RunEventPublisher.RunSnapshot snapshot(AgentRunStatus status) {
		return new RunEventPublisher.RunSnapshot(1L, status, null, null, null, List.of(), List.of());
	}

	private int connectionCount(RunEventPublisher publisher) {
		Map<?, ?> connections = (Map<?, ?>) ReflectionTestUtils.getField(publisher, "connections");
		return connections.values().stream().mapToInt(value -> ((List<?>) value).size()).sum();
	}
}
