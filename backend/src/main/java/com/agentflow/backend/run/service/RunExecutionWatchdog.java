package com.agentflow.backend.run.service;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.agentflow.backend.run.service.RunExecutionLockService.Lease;

/** Keeps the lease and a coarse MySQL heartbeat alive during long tool calls. */
@Component
public class RunExecutionWatchdog {

	private static final Logger logger = LoggerFactory.getLogger(RunExecutionWatchdog.class);
	private final ScheduledExecutorService scheduler;
	private final RunExecutionLockService lockService;
	private final RunHeartbeatService heartbeatService;

	@Autowired
	public RunExecutionWatchdog(RunExecutionLockService lockService, RunHeartbeatService heartbeatService) {
		this(lockService, heartbeatService, Executors.newScheduledThreadPool(2, task -> {
			Thread thread = new Thread(task, "agentflow-run-heartbeat");
			thread.setDaemon(true);
			return thread;
		}));
	}

	RunExecutionWatchdog(RunExecutionLockService lockService, RunHeartbeatService heartbeatService,
			ScheduledExecutorService scheduler) {
		this.lockService = lockService;
		this.heartbeatService = heartbeatService;
		this.scheduler = scheduler;
	}

	public ExecutionWatch start(Long runId, Lease lease) {
		return start(runId, lease, Thread.currentThread());
	}

	ExecutionWatch start(Long runId, Lease lease, Thread worker) {
		long interval = lockService.renewalIntervalSeconds();
		ExecutionWatch watch = new ExecutionWatch(runId, lease, worker);
		watch.heartbeat = scheduler.scheduleAtFixedRate(watch::tick, interval, interval, TimeUnit.SECONDS);
		return watch;
	}

	/** Per-delivery cancellation. Closed watches can never interrupt a reused MQ worker. */
	public final class ExecutionWatch implements AutoCloseable {
		private final Long runId;
		private final Lease lease;
		private final Thread worker;
		private ScheduledFuture<?> heartbeat;
		private boolean closed;
		private boolean lost;
		private boolean interruptedWorker;

		private ExecutionWatch(Long runId, Lease lease, Thread worker) {
			this.runId = runId;
			this.lease = lease;
			this.worker = worker;
		}

		/** Renew uses token comparison, not mere key existence. Redis errors fail closed. */
		public synchronized void check() {
			if (closed || lost) throw new LeaseLostException();
			try {
				if (lockService.renew(lease)) return;
			} catch (RuntimeException exception) {
				logger.warn("Cannot verify execution lease for run {}: {}", runId,
						exception.getClass().getSimpleName());
			}
			lost = true;
			logger.error("Stopping run {} because execution lock ownership is lost or unknown", runId);
			if (Thread.currentThread() != worker && !worker.isInterrupted()) {
				interruptedWorker = true;
				worker.interrupt();
			}
			throw new LeaseLostException();
		}

		private synchronized void tick() {
			if (closed || lost) return;
			try {
				check();
			} catch (LeaseLostException exception) {
				return; // Never refresh the MySQL heartbeat after ownership is uncertain.
			}
			try {
				heartbeatService.touchRunning(runId);
			} catch (RuntimeException exception) {
				logger.warn("Could not refresh MySQL heartbeat for run {}: {}", runId,
						exception.getClass().getSimpleName());
			}
		}

		public synchronized boolean interruptedWorker() { return interruptedWorker; }

		@Override
		public synchronized void close() {
			closed = true;
			if (heartbeat != null) heartbeat.cancel(false);
		}
	}

	public static final class LeaseLostException extends IllegalStateException {
		public LeaseLostException() { super("Execution lease is lost or cannot be verified; stop execution"); }
	}

	@PreDestroy
	public void shutdown() {
		scheduler.shutdownNow();
	}
}
