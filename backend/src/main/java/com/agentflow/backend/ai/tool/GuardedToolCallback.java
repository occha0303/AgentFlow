package com.agentflow.backend.ai.tool;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;

/** Keep the existing tools; prevent another tool call after the execution lease is lost. */
public final class GuardedToolCallback implements ToolCallback {
	private final ToolCallback delegate;
	private final Runnable executionCheck;

	public GuardedToolCallback(ToolCallback delegate, Runnable executionCheck) {
		this.delegate = delegate;
		this.executionCheck = executionCheck;
	}

	@Override
	public ToolDefinition getToolDefinition() { return delegate.getToolDefinition(); }

	@Override
	public ToolMetadata getToolMetadata() { return delegate.getToolMetadata(); }

	@Override
	public String call(String input) {
		executionCheck.run();
		String result = delegate.call(input);
		executionCheck.run();
		return result;
	}

	@Override
	public String call(String input, ToolContext context) {
		executionCheck.run();
		String result = delegate.call(input, context);
		executionCheck.run();
		return result;
	}
}
