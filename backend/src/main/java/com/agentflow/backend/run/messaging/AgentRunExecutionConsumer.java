package com.agentflow.backend.run.messaging;

import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Optional;

import com.agentflow.backend.run.service.AgentRunService;
import com.agentflow.backend.run.service.RunExecutionLockService;
import com.agentflow.backend.run.service.RunExecutionLockService.Lease;
import com.agentflow.backend.run.service.RunExecutionWatchdog;
import com.agentflow.backend.run.service.RunExecutionWatchdog.ExecutionWatch;

@Component
@RocketMQMessageListener(topic = "${agent.run.mq.topic:agent-run-execution}",
		consumerGroup = "${agent.run.mq.consumer-group:agentflow-run-execution-consumer}")
public class AgentRunExecutionConsumer implements RocketMQListener<AgentRunExecutionMessage> {

	private static final Logger logger = LoggerFactory.getLogger(AgentRunExecutionConsumer.class);

	private final AgentRunService agentRunService;
	private final RunExecutionLockService lockService;
	private final RunExecutionWatchdog watchdog;

	public AgentRunExecutionConsumer(AgentRunService agentRunService, RunExecutionLockService lockService,
			RunExecutionWatchdog watchdog) {
		this.agentRunService = agentRunService;
		this.lockService = lockService;
		this.watchdog = watchdog;
	}

	@Override
	public void onMessage(AgentRunExecutionMessage message) {
		if (message == null || message.getRunId() == null) {
			logger.warn("Ignoring agent run execution message without a runId");
			return;
		}

		Long runId = message.getRunId();
		if (!agentRunService.canProcessMessage(runId)) {
			return;
		}
		Optional<Lease> acquired = lockService.tryAcquire(runId);
		if (acquired.isEmpty()) {
			logger.info("Run execution lock already held for run {}; message will be redelivered", runId);
			// An approval may arrive while the original Consumer is still unwinding.
			// Returning here acknowledges that resume message and strands the approved run.
			throw new IllegalStateException("Run execution lock is busy; redeliver run " + runId);
		}
		Lease lease = acquired.get();
		logger.info("Run execution lock acquired for run {}", runId);
		ExecutionWatch watch = null;
		try {
			watch = watchdog.start(runId, lease);
			// executeRun retains the MySQL status checks and conditional claims.
			agentRunService.executeRun(runId, watch::check);
		} finally {
			if (watch != null) {
				watch.close(); // Synchronize with a pending tick before this pool thread can be reused.
				if (watch.interruptedWorker()) Thread.interrupted();
			}
			try {
				lockService.release(lease);
				logger.info("Run execution lock released for run {}", runId);
			} catch (RuntimeException exception) {
				logger.warn("Could not release execution lock for run {}; TTL will expire it", runId, exception);
			}
		}
	}
}
