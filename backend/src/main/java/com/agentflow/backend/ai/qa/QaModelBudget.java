package com.agentflow.backend.ai.qa;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;

import com.agentflow.backend.ai.tool.ToolUsageRecorder;
import com.agentflow.backend.ai.model.AgentAiResponseMetadata;
import com.fasterxml.jackson.databind.ObjectMapper;

/** Process-local, fail-closed QA session. Never enabled by the normal application profile. */
public final class QaModelBudget {

	public static final Set<String> CALCULATOR_METHODS = Set.of("add", "subtract", "multiply", "divide");
	private static final Logger log = LoggerFactory.getLogger(QaModelBudget.class);
	private static final ObjectMapper JSON = new ObjectMapper();
	private final Map<Long, RunCounters> runs = new LinkedHashMap<>();
	private final ThreadLocal<Long> currentRun = new ThreadLocal<>();
	private int totalHttpAttempts;

	public synchronized Scope begin(Long runId) {
		if (runId == null || runId <= 0 || currentRun.get() != null || runs.containsKey(runId)) {
			throw rejected("Run cannot enter this QA session again");
		}
		if (runs.size() >= 2) {
			throw rejected("session allows at most two distinct Runs");
		}
		runs.put(runId, new RunCounters());
		currentRun.set(runId);
		return new Scope(runId);
	}

	public synchronized void checkRequestScope() {
		RunCounters run = activeRun();
		if (run.failed || run.finished) {
			throw rejected("Run has already failed or finished");
		}
	}

	/** An application/SDK transport invocation is not necessarily an upstream HTTP exchange. */
	public synchronized void applicationAttempt() {
		checkRequestScope();
		RunCounters run = activeRun();
		if (run.applicationAttempts >= 2) {
			throw rejected("per-Run application request limit reached");
		}
		run.applicationAttempts++;
	}

	/** Reserve immediately before the network exchange. Failed attempts are never refunded. */
	public synchronized int reserveHttpAttempt() {
		checkRequestScope();
		RunCounters run = activeRun();
		if (run.http.size() >= 2 || totalHttpAttempts >= 4) {
			throw rejected("upstream HTTP request limit reached (2 per Run, 4 per process session)");
		}
		totalHttpAttempts++;
		run.http.add(new HttpAttempt(run.http.size() + 1, null, false, null, null, null, null, "unavailable"));
		log.info("QA_MODEL runId={} httpAttempt={} sessionAttempts={} outcome=STARTED",
				currentRun.get(), run.http.size(), totalHttpAttempts);
		return run.http.size();
	}

	public synchronized void finishHttp(int attempt, Integer status, String failure,
			Long inputTokens, Long outputTokens, Long totalTokens, String finishReason) {
		RunCounters run = activeRun();
		boolean success = failure == null && status != null && status >= 200 && status < 300;
		run.http.set(attempt - 1,
				new HttpAttempt(attempt, status, success, failure, inputTokens, outputTokens, totalTokens, finishReason));
		if (!success) run.failed = true;
		log.info("QA_MODEL runId={} httpAttempt={} status={} success={} failure={} inputTokens={} outputTokens={} totalTokens={} finish_reason={}",
				currentRun.get(), attempt, status, success, failure, java.util.Objects.toString(inputTokens, "unavailable"),
				java.util.Objects.toString(outputTokens, "unavailable"), java.util.Objects.toString(totalTokens, "unavailable"), finishReason);
	}

	/** Sum reported exchanges only; any missing field makes that entire Run field unavailable. */
	public synchronized AgentAiResponseMetadata responseMetadata(AgentAiResponseMetadata sdkMetadata) {
		var attempts = activeRun().http;
		if (attempts.isEmpty()) return AgentAiResponseMetadata.unavailable();
		String reason = attempts.getLast().finishReason();
		if ("unavailable".equals(reason)) reason = sdkMetadata.finishReason();
		Long input = sum(attempts, HttpAttempt::inputTokens);
		Long output = sum(attempts, HttpAttempt::outputTokens);
		Long total = sum(attempts, HttpAttempt::totalTokens);
		// A bounded preview may not contain metadata. A single exchange's native SDK
		// values are still direct provider observations, never estimates or run-wide sums.
		if (attempts.size() == 1) {
			if (input == null) input = sdkMetadata.inputTokens();
			if (output == null) output = sdkMetadata.outputTokens();
			if (total == null) total = sdkMetadata.totalTokens();
		}
		return new AgentAiResponseMetadata(reason, input, output, total, "run_http");
	}

	private Long sum(List<HttpAttempt> attempts, java.util.function.Function<HttpAttempt, Long> field) {
		long total = 0;
		for (var attempt : attempts) {
			Long value = field.apply(attempt);
			if (value == null || value < 0 || Long.MAX_VALUE - total < value) return null;
			total += value;
		}
		return total;
	}

	public synchronized void transportFailed() {
		activeRun().failed = true;
	}

	public ToolCallback guardCalculator(ToolCallback delegate, ToolUsageRecorder recorder) {
		if (!CALCULATOR_METHODS.contains(delegate.getToolDefinition().name())) {
			throw rejected("only CalculatorTool is allowed");
		}
		return new ToolCallback() {
			@Override public ToolDefinition getToolDefinition() { return delegate.getToolDefinition(); }
			@Override public ToolMetadata getToolMetadata() { return delegate.getToolMetadata(); }
			@Override public String call(String input) { return invoke(input, null); }
			@Override public String call(String input, ToolContext context) { return invoke(input, context); }
			private String invoke(String input, ToolContext context) {
				double left;
				double right;
				try {
					var arguments = JSON.readTree(input);
					if (arguments.size() != 2 || !arguments.path("left").isNumber()
							|| !arguments.path("right").isNumber()) throw new IllegalArgumentException();
					left = arguments.get("left").doubleValue();
					right = arguments.get("right").doubleValue();
					if (!Double.isFinite(left) || !Double.isFinite(right)) throw new IllegalArgumentException();
				}
				catch (Exception invalid) { throw rejected("Calculator arguments must be two finite numbers"); }
				synchronized (QaModelBudget.this) {
					checkRequestScope();
					if (activeRun().toolAttempts >= 1) throw rejected("one Calculator invocation allowed per Run");
					activeRun().toolAttempts++;
				}
				String method = getToolDefinition().name();
				try {
					String result = context == null ? delegate.call(input) : delegate.call(input, context);
					double value = Double.parseDouble(result);
					synchronized (QaModelBudget.this) { activeRun().completedTools++; }
					String detail = "CalculatorTool." + method + " left=" + left + " right=" + right + " result=" + value;
					recorder.recordDetail(detail);
					log.info("QA_TOOL runId={} method={} left={} right={} result={} success=true",
							currentRun.get(), method, left, right, value);
					return result;
				}
				catch (RuntimeException failure) {
					transportFailed();
					log.info("QA_TOOL runId={} method={} success=false", currentRun.get(), method);
					throw failure;
				}
			}
		};
	}

	public synchronized Snapshot snapshot(long runId) {
		RunCounters run = runs.get(runId);
		if (run == null) throw rejected("unknown QA Run");
		return new Snapshot(run.applicationAttempts, List.copyOf(run.http), totalHttpAttempts,
				run.toolAttempts, run.completedTools, run.finished, run.success, run.aiElapsedMillis);
	}

	private RunCounters activeRun() {
		RunCounters run = runs.get(currentRun.get());
		if (run == null) throw rejected("model calls outside a QA Run scope are forbidden");
		return run;
	}

	public static QaLimitException rejected(String reason) {
		return new QaLimitException(reason);
	}

	public static final class QaLimitException extends IllegalStateException {
		private QaLimitException(String reason) { super("QA model safety limit: " + reason); }
	}

	private static final class RunCounters {
		int applicationAttempts;
		final List<HttpAttempt> http = new ArrayList<>();
		int toolAttempts;
		int completedTools;
		boolean failed;
		boolean finished;
		boolean success;
		long aiElapsedMillis;
	}

	public record HttpAttempt(int sequence, Integer status, boolean success, String failure,
			Long inputTokens, Long outputTokens, Long totalTokens, String finishReason) { }
	public record Snapshot(int applicationAttempts, List<HttpAttempt> httpAttempts, int sessionHttpAttempts,
			int toolAttempts, int completedTools, boolean finished, boolean success, long aiElapsedMillis) { }

	public final class Scope implements AutoCloseable {
		private final long runId;
		private final long started = System.nanoTime();
		private boolean succeeded;
		private boolean closed;
		private Scope(long runId) { this.runId = runId; }
		public void succeeded() { succeeded = true; }
		@Override public void close() {
			synchronized (QaModelBudget.this) {
				if (closed) return;
				closed = true;
				RunCounters run = runs.get(runId);
				run.finished = true;
				run.success = succeeded && !run.failed;
				run.aiElapsedMillis = (System.nanoTime() - started) / 1_000_000;
				log.info("QA_RUN runId={} aiElapsedMs={} applicationAttempts={} httpAttempts={} toolAttempts={} completedTools={} success={}",
						runId, run.aiElapsedMillis, run.applicationAttempts, run.http.size(), run.toolAttempts, run.completedTools, run.success);
				currentRun.remove();
			}
		}
	}
}
