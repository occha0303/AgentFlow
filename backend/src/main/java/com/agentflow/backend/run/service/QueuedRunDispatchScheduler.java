package com.agentflow.backend.run.service;

import java.time.LocalDateTime;
import java.util.List;
import java.util.function.LongSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.agentflow.backend.run.mapper.AgentRunMapper;
import com.agentflow.backend.run.messaging.AgentRunExecutionProducer;
import com.agentflow.backend.run.model.AgentRun;
import com.agentflow.backend.run.model.AgentRunStatus;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;

/** Repairs the commit-before-send crash window; never retries an execution that has started. */
@Component
public class QueuedRunDispatchScheduler {

	private static final Logger logger = LoggerFactory.getLogger(QueuedRunDispatchScheduler.class);
	private static final int BATCH_SIZE = 10;
	private static final long MIN_AGE_SECONDS = 60;
	private static final long PASS_BUDGET_NANOS = 10_000_000_000L;

	private final AgentRunMapper runs;
	private final AgentRunExecutionProducer producer;
	private final LongSupplier nanoTime;
	private long lastScannedRunId;

	@Autowired
	public QueuedRunDispatchScheduler(AgentRunMapper runs, AgentRunExecutionProducer producer) {
		this(runs, producer, System::nanoTime);
	}

	QueuedRunDispatchScheduler(AgentRunMapper runs, AgentRunExecutionProducer producer, LongSupplier nanoTime) {
		this.runs = runs;
		this.producer = producer;
		this.nanoTime = nanoTime;
	}

	@Scheduled(fixedDelay = 60_000, initialDelay = 60_000)
	public synchronized void dispatchQueuedRuns() {
		LocalDateTime cutoff = LocalDateTime.now().minusSeconds(MIN_AGE_SECONDS);
		long started = nanoTime.getAsLong();
		try {
			List<AgentRun> candidates = candidatesAfterCursor(cutoff);
			if (candidates.isEmpty() && lastScannedRunId != 0) {
				lastScannedRunId = 0;
				candidates = candidatesAfterCursor(cutoff);
			}
			for (AgentRun candidate : candidates) {
				// Bound work on the shared scheduler, finishing at most the current synchronous send.
				if (nanoTime.getAsLong() - started >= PASS_BUDGET_NANOS) break;
				// Advance even on failure so one unavailable run cannot starve all later IDs.
				lastScannedRunId = candidate.getRunId();
				AgentRun current = runs.selectById(candidate.getRunId());
				if (!eligible(current, cutoff)) continue;
				producer.send(current.getRunId());
				logger.info("Republished initial execution message for queued run {}", current.getRunId());
			}
		} catch (RuntimeException exception) {
			// MQ downtime is not an execution failure. Keep MySQL unchanged and try a later pass.
			logger.warn("Queued run dispatch paused near run {}; a later pass will retry ({})",
					lastScannedRunId, exception.getClass().getSimpleName());
		}
	}

	private List<AgentRun> candidatesAfterCursor(LocalDateTime cutoff) {
		return runs.selectList(new LambdaQueryWrapper<AgentRun>()
				.eq(AgentRun::getStatus, AgentRunStatus.QUEUED)
				.isNull(AgentRun::getStartedAt).isNull(AgentRun::getFinishedAt)
				.lt(AgentRun::getCreatedAt, cutoff)
				.gt(AgentRun::getRunId, lastScannedRunId)
				.orderByAsc(AgentRun::getRunId).last("LIMIT " + BATCH_SIZE));
	}

	private static boolean eligible(AgentRun run, LocalDateTime cutoff) {
		return run != null && run.getStatus() == AgentRunStatus.QUEUED
				&& run.getStartedAt() == null && run.getFinishedAt() == null
				&& run.getCreatedAt() != null && run.getCreatedAt().isBefore(cutoff);
	}
}
