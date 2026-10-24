package com.agentflow.backend.ai.qa;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.tool.definition.ToolDefinition;

/** QA-only manager decorator: one real callback, protocol responses for every original call ID. */
public final class RagQaToolCallingManager implements ToolCallingManager {

	private static final ObjectMapper JSON = new ObjectMapper()
			.enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
			.enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
	private static final int MAX_CALLS = 16;
	private final ToolCallingManager delegate;
	private final RagQaBudget budget;

	public RagQaToolCallingManager(ToolCallingManager delegate, RagQaBudget budget) {
		this.delegate = delegate;
		this.budget = budget;
	}

	@Override public List<ToolDefinition> resolveToolDefinitions(ToolCallingChatOptions options) {
		var definitions = delegate.resolveToolDefinitions(options);
		if (definitions.stream().anyMatch(d -> !"searchKnowledge".equals(d.name()))) {
			throw budget.reject("only KnowledgeSearchTool may be registered");
		}
		return definitions;
	}

	@Override public ToolExecutionResult executeToolCalls(Prompt prompt, ChatResponse response) {
		budget.beginToolBatch();
		if (response == null || response.getResults().size() != 1 || response.getResult().getOutput() == null) {
			throw budget.reject("one tool-call generation required");
		}
		var generation = response.getResult();
		var original = generation.getOutput();
		var calls = original.getToolCalls();
		if (calls.isEmpty() || calls.size() > MAX_CALLS) throw budget.reject("QA tool batch requires 1 to 16 calls");
		var ids = new HashSet<String>();
		for (var call : calls) {
			// Reject unknown/write tools and ambiguous IDs before ANY callback is allowed to run.
			if (!"function".equals(call.type()) || !"searchKnowledge".equals(call.name())
					|| call.id() == null || !call.id().matches("[A-Za-z0-9_-]{1,128}") || !ids.add(call.id())) {
				throw budget.reject("unknown tool or invalid/duplicate tool_call_id");
			}
		}
		AssistantMessage.ToolCall selected = null;
		var replies = new ArrayList<ToolResponseMessage.ToolResponse>();
		for (var call : calls) {
			if (!validArguments(call.arguments())) {
				budget.recordDecision(call.id(), "SKIPPED", "INVALID_ARGUMENTS");
				replies.add(skipped(call, "INVALID_ARGUMENTS"));
			} else if (selected == null) {
				selected = call; // Deterministic: first valid call in the original model response order.
				replies.add(null);
			} else {
				budget.recordDecision(call.id(), "SKIPPED", "BUDGET_EXCEEDED");
				replies.add(skipped(call, "BUDGET_EXCEEDED"));
			}
		}
		if (selected == null) throw budget.reject("no valid KnowledgeSearchTool arguments");
		var selectedMessage = original.mutate().toolCalls(List.of(selected)).build();
		var selectedResponse = new ChatResponse(List.of(new Generation(selectedMessage, generation.getMetadata())), response.getMetadata());
		ToolExecutionResult executed;
		try {
			executed = delegate.executeToolCalls(prompt, selectedResponse);
			budget.requireHealthySession(); // A delegate must not turn callback failure into a successful tool answer.
		} catch (RuntimeException failure) {
			budget.recordDecision(selected.id(), "FAILED", "TOOL_EXECUTION_FAILED");
			budget.fail();
			throw failure;
		}
		var history = new ArrayList<>(executed.conversationHistory());
		if (executed.returnDirect() || history.size() < 2
				|| !(history.getLast() instanceof ToolResponseMessage toolMessage)
				|| !(history.get(history.size() - 2) instanceof AssistantMessage)
				|| toolMessage.getResponses().size() != 1 || !selected.id().equals(toolMessage.getResponses().getFirst().id())) {
			throw budget.reject("unexpected delegated tool conversation");
		}
		budget.recordDecision(selected.id(), "EXECUTED", "SUCCESS");
		replies.set(replies.indexOf(null), toolMessage.getResponses().getFirst());
		// Keep all original assistant calls and one corresponding tool response per ID; never delete a model call.
		history.set(history.size() - 2, original);
		history.set(history.size() - 1, ToolResponseMessage.builder().responses(replies).metadata(toolMessage.getMetadata()).build());
		return ToolExecutionResult.builder().conversationHistory(history).returnDirect(false).build();
	}

	private static boolean validArguments(String arguments) {
		if (arguments == null || arguments.length() > 4096) return false;
		try {
			var body = JSON.readTree(arguments);
			return body != null && body.isObject() && body.size() == 1 && body.path("query").isTextual()
					&& !body.path("query").asText().isBlank() && body.path("query").asText().length() <= 2048;
		} catch (java.io.IOException invalid) { return false; }
	}

	private static ToolResponseMessage.ToolResponse skipped(AssistantMessage.ToolCall call, String reason) {
		// These controlled fields are deliberately NOT retrieval data or a successful tool result.
		String content = "{\"status\":\"SKIPPED\",\"reason\":\"" + reason
				+ "\",\"executed\":false,\"message\":\"Not executed: QA tool budget or argument restriction\"}";
		return new ToolResponseMessage.ToolResponse(call.id(), call.name(), content);
	}
}
