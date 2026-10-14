package com.agentflow.backend.run.messaging;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

import java.util.Optional;

import org.junit.jupiter.api.Test;

import com.agentflow.backend.run.service.AgentRunService;
import com.agentflow.backend.run.service.RunExecutionLockService;
import com.agentflow.backend.run.service.RunExecutionWatchdog;

class AgentRunExecutionConsumerTests {

	@Test
	void listenerPlaceholdersPreserveBusinessDefaultsAndSupportDedicatedQaTopicAndGroup() {
		var listener = AgentRunExecutionConsumer.class.getAnnotation(org.apache.rocketmq.spring.annotation.RocketMQMessageListener.class);
		var environment = new org.springframework.mock.env.MockEnvironment();
		assertEquals("agent-run-execution", environment.resolveRequiredPlaceholders(listener.topic()));
		assertEquals("agentflow-run-execution-consumer", environment.resolveRequiredPlaceholders(listener.consumerGroup()));
		environment.setProperty("agent.run.mq.topic", "agentflow-qa-run-qa_oct14");
		environment.setProperty("agent.run.mq.consumer-group", "agentflow-qa-consumer-qa_oct14");
		assertEquals("agentflow-qa-run-qa_oct14", environment.resolveRequiredPlaceholders(listener.topic()));
		assertEquals("agentflow-qa-consumer-qa_oct14", environment.resolveRequiredPlaceholders(listener.consumerGroup()));
	}

	@Test
	void busyLockDoesNotAcknowledgeAnEligibleResumeMessage() {
		var runs = mock(AgentRunService.class);
		var locks = mock(RunExecutionLockService.class);
		var watchdog = mock(RunExecutionWatchdog.class);
		when(runs.canProcessMessage(7L)).thenReturn(true);
		when(locks.tryAcquire(7L)).thenReturn(Optional.empty());
		assertThrows(IllegalStateException.class,
				() -> new AgentRunExecutionConsumer(runs, locks, watchdog).onMessage(new AgentRunExecutionMessage(7L)));
		verify(runs, never()).executeRun(eq(7L), any(Runnable.class));
		verifyNoInteractions(watchdog);
	}

	@Test
	void terminalOrRunningDuplicateIsIgnoredBeforeLocking() {
		var runs = mock(AgentRunService.class);
		var locks = mock(RunExecutionLockService.class);
		var watchdog = mock(RunExecutionWatchdog.class);
		when(runs.canProcessMessage(7L)).thenReturn(false);
		new AgentRunExecutionConsumer(runs, locks, watchdog).onMessage(new AgentRunExecutionMessage(7L));
		verifyNoInteractions(locks, watchdog);
		verify(runs, never()).executeRun(eq(7L), any(Runnable.class));
	}

	@Test
	void acquiredLeaseIsReleasedEvenIfExecutionThrows() {
		var runs = mock(AgentRunService.class);
		var locks = mock(RunExecutionLockService.class);
		var watchdog = mock(RunExecutionWatchdog.class);
		var lease = new RunExecutionLockService.Lease("test-lock", "test-token");
		var watch = mock(RunExecutionWatchdog.ExecutionWatch.class);
		when(runs.canProcessMessage(7L)).thenReturn(true);
		when(locks.tryAcquire(7L)).thenReturn(Optional.of(lease));
		when(watchdog.start(7L, lease)).thenReturn(watch);
		doThrow(new IllegalStateException("execution unavailable")).when(runs).executeRun(eq(7L), any(Runnable.class));
		assertThrows(IllegalStateException.class,
				() -> new AgentRunExecutionConsumer(runs, locks, watchdog).onMessage(new AgentRunExecutionMessage(7L)));
		verify(watch).close();
		verify(locks).release(lease);
	}

	@Test
	void watchdogInterruptDoesNotLeakIntoTheNextMqDelivery() {
		var runs = mock(AgentRunService.class);
		var locks = mock(RunExecutionLockService.class);
		var watchdog = mock(RunExecutionWatchdog.class);
		var watch = mock(RunExecutionWatchdog.ExecutionWatch.class);
		var lease = new RunExecutionLockService.Lease("test-lock", "test-token");
		when(runs.canProcessMessage(7L)).thenReturn(true);
		when(locks.tryAcquire(7L)).thenReturn(Optional.of(lease));
		when(watchdog.start(7L, lease)).thenReturn(watch);
		when(watch.interruptedWorker()).thenReturn(true);
		doAnswer(invocation -> {
			Thread.currentThread().interrupt();
			throw new RunExecutionWatchdog.LeaseLostException();
		}).when(runs).executeRun(eq(7L), any(Runnable.class));
		try {
			assertThrows(RunExecutionWatchdog.LeaseLostException.class,
					() -> new AgentRunExecutionConsumer(runs, locks, watchdog).onMessage(new AgentRunExecutionMessage(7L)));
			assertFalse(Thread.currentThread().isInterrupted());
			verify(watch).close();
			verify(locks).release(lease);
		} finally {
			Thread.interrupted();
		}
	}
}
