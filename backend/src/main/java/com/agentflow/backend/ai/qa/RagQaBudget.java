package com.agentflow.backend.ai.qa;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.ArrayList;
import com.agentflow.backend.ai.model.AgentAiResponseMetadata;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;

/** Explicit local session only. Counts survive new Runs/uploads, NOT a process restart. */
public final class RagQaBudget {

	public enum Kind { CHAT, EMBEDDING }
	private final ThreadLocal<Work> current = new ThreadLocal<>();
	private final Map<Long, Work> runs = new LinkedHashMap<>();
	private int uploads, probes, chatApplication, embeddingApplication, chatHttp, embeddingHttp;
	private boolean stopped;
	private final boolean applicationOneRun;
	private boolean creationReserved;
	private Long authorizedRunId;
	public RagQaBudget() { this(false); }
	public RagQaBudget(boolean applicationOneRun) { this.applicationOneRun = applicationOneRun; }

	/** Reserve before any INSERT. Never refund an uncertain/failed creation. Duplicate clicks do not stop an active Run. */
	public synchronized void reserveCreation(String title) {
		if (!applicationOneRun || stopped || creationReserved || title == null || !title.startsWith("QA ")) {
			throw new org.springframework.web.server.ResponseStatusException(
					org.springframework.http.HttpStatus.CONFLICT, "One new QA-prefixed Run per application session; retry is forbidden");
		}
		creationReserved = true;
	}
	public synchronized void bindCreatedRun(long id) {
		if (!applicationOneRun || !creationReserved || authorizedRunId != null || id <= 0) throw reject("invalid admitted Run");
		authorizedRunId = id;
	}
	public synchronized boolean allowsRun(long id) {
		return !applicationOneRun || (!stopped && authorizedRunId != null && authorizedRunId == id);
	}

	public synchronized Scope beginRun(long runId, String task) {
		checkSession();
		if (applicationOneRun && (!allowsRun(runId) || !runs.isEmpty())) throw reject("only the admitted application Run may execute once");
		if (current.get() != null || runId <= 0 || runs.containsKey(runId) || runs.size() >= 2
				|| task == null || !task.startsWith("QA ")) throw reject("at most two new QA-prefixed Runs allowed");
		var work = new Work("RUN");
		work.runId = runId;
		runs.put(runId, work);
		current.set(work);
		return new Scope(work);
	}

	public synchronized Scope beginUpload(long fileSize) {
		checkSession();
		if (applicationOneRun) throw reject("application QA forbids uploads");
		if (current.get() != null || uploads >= 1 || fileSize < 1 || fileSize > 2048) {
			throw reject("one upload of at most 2048 bytes allowed");
		}
		uploads++;
		var work = new Work("UPLOAD");
		current.set(work);
		return new Scope(work);
	}

	/** In-process entry for a separately authorized, one-request/no-store probe; no public HTTP endpoint. */
	public synchronized Scope beginProbe() {
		checkSession();
		if (applicationOneRun) throw reject("application QA forbids standalone probes");
		if (current.get() != null || probes >= 1) throw reject("one standalone probe allowed");
		probes++;
		var work = new Work("PROBE");
		current.set(work);
		return new Scope(work);
	}

	public synchronized void checkChunks(int count) {
		checkSession();
		if (count != 1 || current.get() == null || !"UPLOAD".equals(current.get().type)) {
			throw reject("QA upload must produce exactly one Chunk");
		}
	}

	public synchronized void applicationAttempt(Kind kind) {
		Work work = active(kind);
		if (kind == Kind.CHAT) {
			if (work.chatApplication >= 2 || chatApplication >= (applicationOneRun ? 2 : 4)) throw reject("Chat application attempt limit");
			work.chatApplication++; chatApplication++;
		} else {
			if (work.embeddingApplication >= 1 || embeddingApplication >= (applicationOneRun ? 1 : 4)) throw reject("Embedding application attempt limit");
			work.embeddingApplication++; embeddingApplication++;
		}
	}

	public synchronized void httpAttempt(Kind kind) {
		Work work = active(kind);
		if (kind == Kind.CHAT) {
			if (work.chatHttp >= 2 || chatHttp >= (applicationOneRun ? 2 : 4)) throw reject("Chat upstream HTTP limit");
			work.chatHttp++; chatHttp++;
			work.chatResponses.add(new ChatObservation(work.chatHttp, null, AgentAiResponseMetadata.unavailable()));
		} else {
			if (work.embeddingHttp >= 1 || embeddingHttp >= (applicationOneRun ? 1 : 4)) throw reject("Embedding upstream HTTP limit");
			work.embeddingHttp++; embeddingHttp++;
		}
	}

	private Work active(Kind kind) {
		checkSession();
		var work = current.get();
		if (work == null || (kind == Kind.CHAT && !"RUN".equals(work.type))
				|| (kind == Kind.EMBEDDING && "RUN".equals(work.type) && !work.inTool)) {
			throw reject("request outside its authorized QA scope");
		}
		return work;
	}

	public ToolCallback guardKnowledge(ToolCallback delegate) {
		if (!"searchKnowledge".equals(delegate.getToolDefinition().name())) throw reject("only KnowledgeSearchTool allowed");
		return new ToolCallback() {
			@Override public ToolDefinition getToolDefinition() { return delegate.getToolDefinition(); }
			@Override public ToolMetadata getToolMetadata() { return delegate.getToolMetadata(); }
			@Override public String call(String input) { return call(input, null); }
			@Override public String call(String input, ToolContext context) {
				Work work;
				synchronized (RagQaBudget.this) {
					work = active(Kind.CHAT);
					if (work.tools >= 1) throw reject("one KnowledgeSearchTool call per Run allowed");
					work.tools++; work.inTool = true;
				}
				try { return context == null ? delegate.call(input) : delegate.call(input, context); }
				catch (RuntimeException failure) { fail(); throw failure; }
				finally { synchronized (RagQaBudget.this) { work.inTool = false; } }
			}
		};
	}

	public synchronized void fail() { stopped = true; }

	/** One model tool batch per Run. A second batch cannot lead to a third Chat request. */
	public synchronized void beginToolBatch() {
		Work work = active(Kind.CHAT);
		if (!"RUN".equals(work.type) || work.toolBatchClaimed || work.chatApplication >= 2) {
			throw reject("no further tool batch allowed in the two-Chat QA budget");
		}
		work.toolBatchClaimed = true;
	}

	public synchronized void recordDecision(String callId, String status, String reason) {
		Work work = current.get();
		if (work == null || !"RUN".equals(work.type)) throw reject("tool decision outside QA Run");
		work.decisions.add(new ToolDecision(callId, status, reason));
		org.slf4j.LoggerFactory.getLogger(RagQaBudget.class).info(
				"RAG_QA_TOOL_DECISION runId={} callId={} status={} reason={}", work.runId, callId, status, reason);
	}

	/** Public QA observation only; contains no query/body/credentials and survives scope close. */
	public synchronized List<ToolDecision> toolDecisions(long runId) {
		Work work = runs.get(runId);
		return work == null ? List.of() : List.copyOf(work.decisions);
	}

	public synchronized List<String> toolUsageDetails() {
		Work work = current.get();
		if (work == null || work.decisions.isEmpty()) return List.of();
		var details = new ArrayList<String>();
		details.add("RAG QA tools: executed=" + work.decisions.stream().filter(d -> "EXECUTED".equals(d.status())).count()
				+ ", skipped=" + work.decisions.stream().filter(d -> "SKIPPED".equals(d.status())).count()
				+ ", failed=" + work.decisions.stream().filter(d -> "FAILED".equals(d.status())).count());
		for (var decision : work.decisions) details.add("RAG QA call " + decision.callId() + ": "
				+ decision.status() + "/" + decision.reason());
		return List.copyOf(details);
	}

	public synchronized void requireHealthySession() { checkSession(); }

	/** Only sanitized metadata from the actual HTTP exchange, never SDK-inferred zeroes. */
	public synchronized void recordChatStatus(int status) {
		Work work = active(Kind.CHAT);
		if (work.chatResponses.isEmpty()) throw reject("Chat response without an HTTP attempt");
		var previous = work.chatResponses.getLast();
		work.chatResponses.set(work.chatResponses.size() - 1,
				new ChatObservation(previous.sequence(), status, previous.metadata()));
	}

	public synchronized void recordChatMetadata(AgentAiResponseMetadata metadata) {
		Work work = active(Kind.CHAT);
		if (work.chatResponses.isEmpty()) throw reject("Chat metadata without an HTTP attempt");
		var previous = work.chatResponses.getLast();
		work.chatResponses.set(work.chatResponses.size() - 1,
				new ChatObservation(previous.sequence(), previous.status(), metadata));
	}

	public synchronized List<ChatObservation> chatObservations(long runId) {
		Work work = runs.get(runId);
		return work == null ? List.of() : List.copyOf(work.chatResponses);
	}

	public synchronized AgentAiResponseMetadata responseMetadata(AgentAiResponseMetadata sdk) {
		Work work = active(Kind.CHAT);
		if (work.chatResponses.isEmpty()) return AgentAiResponseMetadata.unavailable();
		String reason = work.chatResponses.getLast().metadata().finishReason();
		if ("unavailable".equals(reason)) reason = sdk.finishReason();
		return new AgentAiResponseMetadata(reason,
				sum(work.chatResponses, AgentAiResponseMetadata::inputTokens),
				sum(work.chatResponses, AgentAiResponseMetadata::outputTokens),
				sum(work.chatResponses, AgentAiResponseMetadata::totalTokens), "run_http");
	}

	private static Long sum(List<ChatObservation> responses,
			java.util.function.Function<AgentAiResponseMetadata, Long> field) {
		long total = 0;
		for (var response : responses) {
			Long value = field.apply(response.metadata());
			if (value == null || Long.MAX_VALUE - total < value) return null;
			total += value;
		}
		return total;
	}

	public record ChatObservation(int sequence, Integer status, AgentAiResponseMetadata metadata) { }
	public record ToolDecision(String callId, String status, String reason) { }
	private void checkSession() { if (stopped) throw QaModelBudget.rejected("RAG QA session stopped; no new requests allowed"); }
	public synchronized IllegalStateException reject(String reason) {
		stopped = true;
		return QaModelBudget.rejected("RAG QA: " + reason);
	}
	public synchronized Snapshot snapshot() {
		return new Snapshot(runs.size(), uploads, probes, chatApplication, embeddingApplication, chatHttp, embeddingHttp, stopped);
	}
	public record Snapshot(int runs, int uploads, int probes, int chatApplicationAttempts,
			int embeddingApplicationAttempts, int chatHttpAttempts, int embeddingHttpAttempts, boolean stopped) { }
	private static final class Work {
		final String type;
		int chatApplication, embeddingApplication, chatHttp, embeddingHttp, tools;
		boolean inTool;
		boolean toolBatchClaimed;
		long runId;
		final List<ToolDecision> decisions = new ArrayList<>();
		final List<ChatObservation> chatResponses = new ArrayList<>();
		Work(String type) { this.type = type; }
	}
	public final class Scope implements AutoCloseable {
		private final Work work;
		private boolean successful, closed;
		private Scope(Work work) { this.work = work; }
		public void succeeded() { successful = true; }
		@Override public void close() {
			synchronized (RagQaBudget.this) {
				if (closed) return;
				closed = true;
				if (!successful || current.get() != work) fail();
				current.remove();
			}
		}
	}
}
