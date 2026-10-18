package com.agentflow.backend.ai.model;

import java.util.List;

public record AgentAiExecutionResult(String resultText, List<String> usedTools, List<String> toolUsageDetails,
		AgentAiResponseMetadata metadata) {
	public AgentAiExecutionResult(String resultText, List<String> usedTools, List<String> toolUsageDetails) {
		this(resultText, usedTools, toolUsageDetails, AgentAiResponseMetadata.unavailable());
	}
	public AgentAiExecutionResult {
		if (metadata == null) metadata = AgentAiResponseMetadata.unavailable();
	}
}
