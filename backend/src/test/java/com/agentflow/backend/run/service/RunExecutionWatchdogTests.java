package com.agentflow.backend.run.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

class RunExecutionWatchdogTests {
	@Test
	void ownedLeaseRenewsAndTouchesHeartbeat() {
		Fixture f = new Fixture();
		doReturn(true).when(f.locks).renew(f.lease);
		f.tick.run();
		verify(f.heartbeat).touchRunning(7L);
		verify(f.worker, never()).interrupt();
		assertDoesNotThrow(f.watch::check);
	}

	@Test
	void lostLeaseStopsHeartbeatAndInterruptsOnlyOnce() {
		Fixture f = new Fixture();
		when(f.locks.renew(f.lease)).thenReturn(false);
		f.tick.run();
		f.tick.run();
		assertThrows(RunExecutionWatchdog.LeaseLostException.class, f.watch::check);
		verify(f.worker, times(1)).interrupt();
		verifyNoInteractions(f.heartbeat);
		verify(f.locks, times(1)).renew(f.lease);
		assertTrue(f.watch.interruptedWorker());
	}

	@Test
	void redisFailureFailsClosedAndNeverRestoresThisExecution() {
		Fixture f = new Fixture();
		when(f.locks.renew(f.lease)).thenThrow(new IllegalStateException("Redis unavailable"));
		f.tick.run();
		doReturn(true).when(f.locks).renew(f.lease);
		assertThrows(RunExecutionWatchdog.LeaseLostException.class, f.watch::check);
		verifyNoInteractions(f.heartbeat);
		verify(f.worker).interrupt();
	}

	@Test
	void closeCancelsHeartbeatAndLateTickCannotInterruptAReusedWorker() {
		Fixture f = new Fixture();
		f.watch.close();
		f.tick.run();
		verify(f.future).cancel(false);
		verify(f.locks, never()).renew(any());
		verifyNoInteractions(f.heartbeat, f.worker);
		assertThrows(RunExecutionWatchdog.LeaseLostException.class, f.watch::check);
	}

	@Test
	void checkpointUsesLeaseTokenAndBlocksAfterLoss() {
		Fixture f = new Fixture();
		when(f.locks.renew(f.lease)).thenReturn(false);
		assertThrows(RunExecutionWatchdog.LeaseLostException.class, f.watch::check);
		verify(f.locks).renew(f.lease);
		verify(f.locks, never()).isHeld(anyLong());
	}

	@Test
	void mysqlHeartbeatFailureDoesNotInventRedisOwnershipLoss() {
		Fixture f = new Fixture();
		when(f.locks.renew(f.lease)).thenReturn(true);
		doThrow(new IllegalStateException("MySQL unavailable")).when(f.heartbeat).touchRunning(7L);
		f.tick.run();
		assertDoesNotThrow(f.watch::check);
		verify(f.worker, never()).interrupt();
	}

	private static class Fixture {
		final RunExecutionLockService locks = mock(RunExecutionLockService.class);
		final RunHeartbeatService heartbeat = mock(RunHeartbeatService.class);
		final ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
		final ScheduledFuture<?> future = mock(ScheduledFuture.class);
		final Thread worker = mock(Thread.class);
		final RunExecutionLockService.Lease lease = new RunExecutionLockService.Lease("test-lock", "original-token");
		final RunExecutionWatchdog.ExecutionWatch watch;
		Runnable tick;

		Fixture() {
			when(locks.renewalIntervalSeconds()).thenReturn(10L);
			doAnswer(invocation -> { tick = invocation.getArgument(0); return future; })
					.when(scheduler).scheduleAtFixedRate(any(Runnable.class), eq(10L), eq(10L), eq(TimeUnit.SECONDS));
			watch = new RunExecutionWatchdog(locks, heartbeat, scheduler).start(7L, lease, worker);
		}
	}
}
