package com.agentflow.backend.run.service;

import java.time.LocalDateTime;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.agentflow.backend.ai.model.AgentAiExecutionResult;
import com.agentflow.backend.ai.browser.BrowserActionResult;
import com.agentflow.backend.ai.browser.BrowserWriteService;
import com.agentflow.backend.ai.service.AgentAiService;
import com.agentflow.backend.ai.service.AiConfigurationGuard;
import com.agentflow.backend.ai.service.AiFailureMessages;
import com.agentflow.backend.ai.trace.AgentToolTraceRecorder;
import com.agentflow.backend.approval.model.AgentApproval;
import com.agentflow.backend.approval.model.AgentApprovalStatus;
import com.agentflow.backend.approval.service.AgentApprovalService;
import com.agentflow.backend.approval.service.MockWriteService;
import com.agentflow.backend.run.mapper.AgentRunMapper;
import com.agentflow.backend.run.messaging.AgentRunExecutionProducer;
import com.agentflow.backend.run.model.AgentRun;
import com.agentflow.backend.run.model.AgentRunStatus;
import com.agentflow.backend.step.model.AgentStep;
import com.agentflow.backend.step.service.AgentStepService;
import com.agentflow.backend.task.mapper.AgentTaskMapper;
import com.agentflow.backend.task.model.AgentTask;

@Service
public class AgentRunService {

	private static final Logger logger = LoggerFactory.getLogger(AgentRunService.class);

	private final AgentTaskMapper agentTaskMapper;
	private final AgentRunMapper agentRunMapper;
	private final AgentRunExecutionProducer agentRunExecutionProducer;
	private final AgentStepService agentStepService;
	private final AgentAiService agentAiService;
	private final AgentApprovalService approvalService;
	private final MockWriteService mockWriteService;
	private final BrowserWriteService browserWriteService;
	private final RunHeartbeatService heartbeatService;
	private final RunEventPublisher events;
	private final AiConfigurationGuard configurationGuard;
	private final TransactionTemplate transactionTemplate;
	private com.agentflow.backend.ai.qa.RagQaBudget ragQaBudget;

	@org.springframework.beans.factory.annotation.Autowired(required = false)
	void configureRagQaBudget(com.agentflow.backend.ai.qa.RagQaBudget budget) { this.ragQaBudget = budget; }

	public AgentRunService(AgentTaskMapper agentTaskMapper, AgentRunMapper agentRunMapper,
			AgentRunExecutionProducer agentRunExecutionProducer, AgentStepService agentStepService,
			AgentAiService agentAiService, AgentApprovalService approvalService, MockWriteService mockWriteService,
			BrowserWriteService browserWriteService, RunHeartbeatService heartbeatService,
			PlatformTransactionManager transactionManager, RunEventPublisher events,
			AiConfigurationGuard configurationGuard) {
		this.agentTaskMapper = agentTaskMapper;
		this.agentRunMapper = agentRunMapper;
		this.agentRunExecutionProducer = agentRunExecutionProducer;
		this.agentStepService = agentStepService;
		this.agentAiService = agentAiService;
		this.approvalService = approvalService;
		this.mockWriteService = mockWriteService;
		this.browserWriteService = browserWriteService;
		this.heartbeatService = heartbeatService;
		this.events = events;
		this.configurationGuard = configurationGuard;
		this.transactionTemplate = new TransactionTemplate(transactionManager);
	}

	public AgentRun requestRun(Long taskId) {
		AgentTask task = agentTaskMapper.selectById(taskId);
		if (task == null) {
			throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Task not found");
		}
		configurationGuard.requireChat();
		if (ragQaBudget != null) ragQaBudget.reserveCreation(task.getTitle());

		AgentRun run = new AgentRun();
		run.setTaskId(taskId);
		run.setStatus(AgentRunStatus.QUEUED);
		run.setCreatedAt(LocalDateTime.now());
		agentRunMapper.insert(run);
		if (ragQaBudget != null) ragQaBudget.bindCreatedRun(run.getRunId());
		events.runStatus(run);

		dispatchInitialRun(run.getRunId());
		return run;
	}

	public AgentRun retryRun(Long failedRunId) {
		if (ragQaBudget != null) throw new ResponseStatusException(HttpStatus.CONFLICT, "Retry disabled in RAG QA");
		AgentRun retry = transactionTemplate.execute(status -> {
			if (agentRunMapper.lockRunRow(failedRunId) == null) {
				throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Agent run not found");
			}
			AgentRun original = agentRunMapper.selectById(failedRunId);
			if (original.getStatus() != AgentRunStatus.FAILED) {
				throw new ResponseStatusException(HttpStatus.CONFLICT, "Only FAILED runs can be retried");
			}
			Long existingRetries = agentRunMapper.selectCount(new LambdaQueryWrapper<AgentRun>()
					.eq(AgentRun::getRetryOfRunId, failedRunId));
			if (existingRetries > 0) {
				throw new ResponseStatusException(HttpStatus.CONFLICT, "This run has already been retried");
			}
			if (agentTaskMapper.selectById(original.getTaskId()) == null) {
				throw new ResponseStatusException(HttpStatus.CONFLICT, "The related task no longer exists");
			}
			configurationGuard.requireChat();
			AgentRun newRun = new AgentRun();
			newRun.setTaskId(original.getTaskId());
			newRun.setRetryOfRunId(failedRunId);
			newRun.setStatus(AgentRunStatus.QUEUED);
			newRun.setCreatedAt(LocalDateTime.now());
			agentRunMapper.insert(newRun);
			return newRun;
		});
		if (retry == null) throw new IllegalStateException("Could not create retry run");
		events.runStatus(retry);
		dispatchInitialRun(retry.getRunId());
		return retry;
	}

	public List<AgentStep> getSteps(Long runId) {
		getRun(runId);
		return agentStepService.getStepsForRun(runId);
	}

	public AgentRun getRun(Long runId) {
		AgentRun run = agentRunMapper.selectById(runId);

		if (run == null) {
			throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Agent run not found");
		}

		return run;
	}

	/** Cheap database gate before attempting Redis; executeRun rechecks after locking. */
	public boolean canProcessMessage(Long runId) {
		if (ragQaBudget != null && !ragQaBudget.allowsRun(runId)) return false;
		AgentRun run = agentRunMapper.selectById(runId);
		if (run == null || (run.getStatus() != AgentRunStatus.QUEUED
				&& run.getStatus() != AgentRunStatus.WAITING_APPROVAL)) {
			logger.info("Ignoring duplicate or ineligible run message for run {}", runId);
			return false;
		}
		return true;
	}

	public void executeRun(Long runId, Runnable executionCheck) {
		if (ragQaBudget != null && !ragQaBudget.allowsRun(runId)) return;
		java.util.Objects.requireNonNull(executionCheck).run();
		AgentRun run = agentRunMapper.selectById(runId);

		if (run == null) {
			logger.error("Ignoring agent run execution message because run {} does not exist", runId);
			return;
		}

		if (run.getStatus() == AgentRunStatus.COMPLETED || run.getStatus() == AgentRunStatus.FAILED) {
			logger.info("Ignoring duplicate agent run execution message for terminal run {} with status {}", runId,
					run.getStatus());
			return;
		}

		if (run.getStatus() == AgentRunStatus.RUNNING) {
			logger.info("Ignoring duplicate agent run execution message for already running run {}", runId);
			return;
		}

		if (run.getStatus() == AgentRunStatus.WAITING_APPROVAL) {
			resumeApprovedRun(runId, executionCheck);
			return;
		}

		if (run.getStatus() != AgentRunStatus.QUEUED) {
			logger.warn("Ignoring agent run execution message for run {} with unexpected status {}", runId,
					run.getStatus());
			return;
		}

		LocalDateTime startedAt = LocalDateTime.now();
		executionCheck.run();
		int startedRows = agentRunMapper.update(null, new LambdaUpdateWrapper<AgentRun>()
				.eq(AgentRun::getRunId, runId)
				.eq(AgentRun::getStatus, AgentRunStatus.QUEUED)
				.set(AgentRun::getStatus, AgentRunStatus.RUNNING)
				.set(AgentRun::getStartedAt, startedAt)
				.set(AgentRun::getHeartbeatAt, startedAt));

		if (startedRows == 0) {
			logger.info("Agent run {} was already claimed by another consumer", runId);
			return;
		}
		events.runStatus(agentRunMapper.selectById(runId));

		AgentStep currentStep = null;
		AgentToolTraceRecorder traceRecorder = new AgentToolTraceRecorder(runId, agentStepService,
				heartbeatService, 3, executionCheck);
		try {
			executionCheck.run();
			AgentTask task = agentTaskMapper.selectById(run.getTaskId());

			if (task == null) {
				currentStep = agentStepService.startStep(runId, 1, "PLAN", "Load the related task");
				String errorMessage = "The related task no longer exists";
				agentStepService.failStep(currentStep.getId(), errorMessage);
				finishRun(runId, AgentRunStatus.FAILED, errorMessage, executionCheck);
				return;
			}

			currentStep = agentStepService.startStep(runId, 1, "PLAN", task.getTitle());
			Thread.sleep(300);
			executionCheck.run();
			agentStepService.completeStep(currentStep.getId(), "Prepare LLM execution");
			heartbeatService.touchRunning(runId);

			currentStep = agentStepService.startStep(runId, 2, "EXECUTE", task.getTitle());
			heartbeatService.touchRunning(runId);
			AgentAiExecutionResult executionResult = agentAiService.execute(task.getTitle(), traceRecorder);
			executionCheck.run();
			heartbeatService.touchRunning(runId);
			if (traceRecorder.approvalPrepared()) {
				logger.info("Run {} paused for user approval; Consumer is returning", runId);
				return;
			}
			if (agentAiService.requiresMockApproval(task.getTitle())) {
				throw new IllegalStateException("Mock publication requires approval preparation");
			}
			if (agentAiService.requiresBrowserApproval(task.getTitle())) {
				throw new IllegalStateException("Browser action requires approval preparation");
			}
			String resultText = executionResult.resultText();
			if (resultText == null || resultText.isBlank()) {
				throw new IllegalStateException("LLM returned an empty response");
			}
			agentStepService.completeStep(currentStep.getId(),
					createOutputSummary(resultText, executionResult.usedTools(), executionResult.toolUsageDetails(),
							executionResult.metadata().diagnosticSummary()));

			currentStep = agentStepService.startStep(runId, traceRecorder.nextStepOrder(), "FINALIZE", "Persist the LLM result");
			heartbeatService.touchRunning(runId);
			Thread.sleep(300);
			executionCheck.run();
			agentStepService.completeStep(currentStep.getId(), "LLM result saved");
			heartbeatService.touchRunning(runId);
			finishRun(runId, AgentRunStatus.COMPLETED, null, resultText, executionCheck);
		} catch (InterruptedException exception) {
			executionCheck.run(); // Lease loss leaves RUNNING for Recovery; never write as an old owner.
			Thread.currentThread().interrupt();
			logger.warn("Agent run {} was interrupted", runId, exception);
			String errorMessage = "Agent run was interrupted";
			if (currentStep != null) {
				agentStepService.failStep(currentStep.getId(), errorMessage);
			}
			finishRun(runId, AgentRunStatus.FAILED, errorMessage, executionCheck);
		} catch (RuntimeException exception) {
			executionCheck.run();
			if (traceRecorder.approvalPrepared()) {
				logger.info("Run {} paused for user approval after tool preparation", runId);
				return;
			}
			String errorMessage = describeAiFailure(exception);
			logger.warn("LLM execution failed for agent run {}: {}", runId,
					exception.getClass().getSimpleName());
			if (currentStep != null) {
				agentStepService.failStep(currentStep.getId(), errorMessage);
			}
			finishRun(runId, AgentRunStatus.FAILED, errorMessage, executionCheck);
		}
	}

	private void resumeApprovedRun(Long runId, Runnable executionCheck) {
		executionCheck.run();
		List<AgentApproval> approvals = approvalService.getApprovalsForRun(runId);
		if (approvals.isEmpty() || approvals.get(0).getStatus() != AgentApprovalStatus.APPROVED) {
			logger.info("Ignoring resume message for run {} without an approved action", runId);
			return;
		}
		AgentApproval approval = approvals.get(0);
		executionCheck.run();
		int claimed = agentRunMapper.update(null, new LambdaUpdateWrapper<AgentRun>()
				.eq(AgentRun::getRunId, runId)
				.eq(AgentRun::getStatus, AgentRunStatus.WAITING_APPROVAL)
				.set(AgentRun::getStatus, AgentRunStatus.RUNNING)
				.set(AgentRun::getHeartbeatAt, LocalDateTime.now()));
		if (claimed != 1) {
			logger.info("Duplicate resume message for run {} was ignored", runId);
			return;
		}
		events.runStatus(agentRunMapper.selectById(runId));

		AgentStep currentStep = null;
		try {
			executionCheck.run();
			AgentStep approvalStep = agentStepService.getStepsForRun(runId).stream()
					.filter(step -> step.getId().equals(approval.getStepId()))
					.findFirst()
					.orElseThrow(() -> new IllegalStateException("Approval step does not exist"));
			AgentStep executeStep = agentStepService.getStepsForRun(runId).stream()
					.filter(step -> "EXECUTE".equals(step.getStepType()))
					.findFirst()
					.orElseThrow(() -> new IllegalStateException("EXECUTE step does not exist"));
			agentStepService.completeWaitingStep(approvalStep.getId(), "Approved by user");
			agentStepService.completeWaitingStep(executeStep.getId(), "Approved action prepared");
			boolean browserAction = approval.getActionType().startsWith("BROWSER_");
			currentStep = agentStepService.startStep(runId, approvalStep.getStepOrder() + 1,
					browserAction ? "BROWSER_ACTION" : "WRITE ACTION", approval.getActionSummary());
			heartbeatService.touchRunning(runId);
			String result;
			executionCheck.run();
			if (browserAction) {
				BrowserActionResult browserResult = browserWriteService.executeApprovedBrowserAction(approval.getId(), runId,
						executionCheck);
				executionCheck.run();
				result = "Browser action completed at " + browserResult.url() + " (" + browserResult.title() + ")";
				String summary = "URL: " + browserResult.url() + " | Title: " + browserResult.title()
						+ " | Result: " + browserResult.contentSummary();
				agentStepService.completeStep(currentStep.getId(), summary);
			} else {
				result = mockWriteService.executeApprovedAction(approval.getId(), runId);
				executionCheck.run();
				agentStepService.completeStep(currentStep.getId(), "Mock publication completed on demo platform");
			}
			heartbeatService.touchRunning(runId);
			executionCheck.run();
			currentStep = agentStepService.startStep(runId, approvalStep.getStepOrder() + 2,
					"FINALIZE", "Persist approved action result");
			heartbeatService.touchRunning(runId);
			agentStepService.completeStep(currentStep.getId(), "Approved action result saved");
			heartbeatService.touchRunning(runId);
			finishRun(runId, AgentRunStatus.COMPLETED, null, result, executionCheck);
		} catch (RuntimeException exception) {
			executionCheck.run();
			logger.warn("Approved action failed for run {}: {}", runId, exception.getClass().getSimpleName());
			String reason = exception.getMessage() == null ? "Approved action failed"
					: exception.getMessage();
			if (currentStep != null) {
				agentStepService.failStep(currentStep.getId(), reason);
			}
			finishRun(runId, AgentRunStatus.FAILED, reason, executionCheck);
		}
	}

	private void dispatchInitialRun(Long runId) {
		try {
			agentRunExecutionProducer.send(runId);
		} catch (RuntimeException exception) {
			// The Run is already durable. Preserve it and return 202 + runId even if ACK is lost.
			// QUEUED rows will be republished; never overwrite a Consumer's status or replay work here.
			logger.warn("Initial MQ delivery for accepted run {} was not confirmed; queued dispatch repair will retry ({})",
					runId, exception.getClass().getSimpleName());
		}
	}

	private void finishRun(Long runId, AgentRunStatus status, String errorMessage, Runnable executionCheck) {
		finishRun(runId, status, errorMessage, null, executionCheck);
	}

	private void finishRun(Long runId, AgentRunStatus status, String errorMessage, String resultText,
			Runnable executionCheck) {
		executionCheck.run();
		String safeError = errorMessage;
		if (safeError != null && safeError.codePointCount(0, safeError.length()) > 500) {
			safeError = safeError.substring(0, safeError.offsetByCodePoints(0, 497)) + "...";
		}
		LambdaUpdateWrapper<AgentRun> updateWrapper = new LambdaUpdateWrapper<AgentRun>()
				.eq(AgentRun::getRunId, runId)
				.eq(AgentRun::getStatus, AgentRunStatus.RUNNING)
				.set(AgentRun::getStatus, status)
				.set(AgentRun::getFinishedAt, LocalDateTime.now());

		if (status == AgentRunStatus.FAILED) {
			updateWrapper.set(AgentRun::getErrorMessage, safeError);
		}
		if (status == AgentRunStatus.COMPLETED) {
			updateWrapper.set(AgentRun::getResultText, resultText);
		}

		String finalError = safeError;
		Integer updatedRows = transactionTemplate.execute(transaction -> {
			int updated = agentRunMapper.update(null, updateWrapper);
			if (updated == 1 && status == AgentRunStatus.FAILED) {
				// A failed approval resume may leave Steps waiting after the Run became RUNNING.
				agentStepService.failUnfinishedStepsForRun(runId, finalError);
			}
			return updated;
		});

		if (!Integer.valueOf(1).equals(updatedRows)) {
			logger.info("Agent run {} was already finished; final update was ignored", runId);
		} else {
			publishTerminal(runId);
		}
	}

	private void publishTerminal(Long runId) {
		AgentRun completed = agentRunMapper.selectById(runId);
		events.runStatus(completed);
		events.resultReady(completed);
	}

	private String createOutputSummary(String resultText, List<String> usedTools, List<String> toolUsageDetails,
			String modelDiagnostics) {
		String toolSummary = usedTools.isEmpty() ? "Tools Used: none. "
				: "Tools Used: " + String.join(", ", usedTools) + ". ";
		String detailSummary = createDetailSummary(toolUsageDetails, 240);
		String prefix = toolSummary + modelDiagnostics + detailSummary;
		int prefixLength = prefix.codePointCount(0, prefix.length());
		if (prefixLength >= 497) {
			return prefix.substring(0, prefix.offsetByCodePoints(0, 497)) + "...";
		}
		String normalizedResult = resultText.trim();
		int resultLimit = 500 - prefixLength;
		if (normalizedResult.codePointCount(0, normalizedResult.length()) <= resultLimit) {
			return prefix + normalizedResult;
		}
		return prefix + normalizedResult.substring(0, normalizedResult.offsetByCodePoints(0, resultLimit - 3)) + "...";
	}

	private String createDetailSummary(List<String> toolUsageDetails, int limit) {
		if (toolUsageDetails.isEmpty()) {
			return "";
		}

		String details = String.join(" | ", toolUsageDetails) + ". ";
		return details.codePointCount(0, details.length()) <= limit ? details
				: details.substring(0, details.offsetByCodePoints(0, limit - 3)) + "...";
	}

	private String describeAiFailure(RuntimeException exception) {
		String providerFailure = AiFailureMessages.describeProviderFailure(exception);
		if (providerFailure != null) return providerFailure;
		String message = exception.getMessage() == null ? "" : exception.getMessage().toLowerCase();
		if (message.contains("calculatortool") || message.contains("divide by zero")) {
			return "CalculatorTool failed: cannot divide by zero";
		}
		if (message.startsWith("websearchtool failed:") || message.startsWith("urlreadertool failed:")
				|| message.startsWith("browsertool failed:") || message.startsWith("knowledgesearchtool failed:")
				|| message.contains("urlreadertool blocked unsafe url") || message.contains("browsertool blocked unsafe url")) {
			return exception.getMessage();
		}
		if (message.contains("401") || message.contains("unauthorized")) {
			return "LLM authentication failed (401 Unauthorized)";
		}
		if (message.contains("429") || message.contains("rate limit")) {
			return "LLM rate limit reached (429 Too Many Requests)";
		}
		if (message.contains("timeout") || message.contains("timed out")) {
			return "LLM request timed out";
		}
		if (message.contains("500") || message.contains("502") || message.contains("503")
				|| message.contains("504")) {
			return "LLM service is temporarily unavailable";
		}
		if (message.contains("connect") || message.contains("network") || message.contains("unknown host")) {
			return "LLM network request failed";
		}
		if (message.contains("empty response")) {
			return "LLM returned an empty response";
		}
		if (message.contains("approval preparation")) {
			return "Mock publication requires user approval";
		}
		return "LLM request failed";
	}
}
