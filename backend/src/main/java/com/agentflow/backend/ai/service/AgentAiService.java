package com.agentflow.backend.ai.service;

import java.util.regex.Pattern;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.model.tool.ToolCallLimitExceededException;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;
import org.jspecify.annotations.Nullable;

import com.agentflow.backend.ai.model.AgentAiExecutionResult;
import com.agentflow.backend.ai.model.AgentAiResponseMetadata;
import com.agentflow.backend.ai.browser.BrowserService;
import com.agentflow.backend.ai.trace.AgentToolTraceRecorder;
import com.agentflow.backend.ai.tool.BrowserTool;
import com.agentflow.backend.ai.tool.GuardedToolCallback;
import com.agentflow.backend.ai.tool.BrowserWriteTool;
import com.agentflow.backend.ai.tool.CalculatorTool;
import com.agentflow.backend.ai.tool.CurrentTimeTool;
import com.agentflow.backend.ai.tool.KnowledgeSearchTool;
import com.agentflow.backend.ai.tool.MockWriteTool;
import com.agentflow.backend.ai.tool.ToolUsageRecorder;
import com.agentflow.backend.ai.tool.UrlReaderTool;
import com.agentflow.backend.ai.tool.WebSearchTool;
import com.agentflow.backend.ai.web.UrlReaderService;
import com.agentflow.backend.ai.web.search.SearchService;
import com.agentflow.backend.knowledge.service.KnowledgeSearchService;
import com.agentflow.backend.approval.service.AgentApprovalService;
import com.agentflow.backend.ai.qa.QaModelBudget;

@Service
public class AgentAiService {
	private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AgentAiService.class);

	private static final Pattern EXPLICIT_WEB_URL = Pattern.compile("(?i)\\bhttps?://\\S+");
	private static final Pattern MOCK_PUBLISH_TASK = Pattern.compile("(?i)\\bpublish\\b.*\\bdemo platform\\b");
	private static final Pattern BROWSER_ACTION_TASK = Pattern.compile("(?i)(点击|输入|填写|提交|\\bclick\\b|\\btype\\b|\\bfill\\b|\\bsubmit\\b)");

	private final ChatClient chatClient;
	private final SearchService searchService;
	private final UrlReaderService urlReaderService;
	private final KnowledgeSearchService knowledgeSearchService;
	private final BrowserService browserService;
	private final AgentApprovalService approvalService;
	private final AiConfigurationGuard configurationGuard;
	private final QaModelBudget qaBudget;

	public AgentAiService(ChatClient.Builder chatClientBuilder, SearchService searchService, UrlReaderService urlReaderService,
			KnowledgeSearchService knowledgeSearchService, BrowserService browserService,
			AgentApprovalService approvalService, AiConfigurationGuard configurationGuard) {
		this(chatClientBuilder, searchService, urlReaderService, knowledgeSearchService, browserService,
				approvalService, configurationGuard, null);
	}

	@Autowired
	public AgentAiService(ChatClient.Builder chatClientBuilder, SearchService searchService, UrlReaderService urlReaderService,
			KnowledgeSearchService knowledgeSearchService, BrowserService browserService,
			AgentApprovalService approvalService, AiConfigurationGuard configurationGuard, @Nullable QaModelBudget qaBudget) {
		this.searchService = searchService;
		this.urlReaderService = urlReaderService;
		this.knowledgeSearchService = knowledgeSearchService;
		this.browserService = browserService;
		this.approvalService = approvalService;
		this.configurationGuard = configurationGuard;
		this.qaBudget = qaBudget;
		this.chatClient = chatClientBuilder
				.defaultSystem(qaBudget != null
						? "You are AgentFlow's local QA agent. Answer directly when no tool is needed. Only CalculatorTool is available for exact arithmetic."
						: "You are AgentFlow's task execution agent. Use CalculatorTool for exact math and "
						+ "always use CurrentTimeTool for current time or date. Use WebSearchTool for latest, current, "
						+ "recent, or public external facts, and UrlReaderTool only when search snippets are insufficient. "
						+ "Use BrowserTool only when the user provides a specific public URL or requires rendered page state; "
						+ "BrowserTool only reads a public page and returns numbered element refs. For explicit browser "
						+ "click, type, or submit requests, first read that URL, then call BrowserWriteTool.prepareBrowserAction "
						+ "with a ref. This only asks for human approval; never claim an action happened before approval. "
						+ "Never use browser actions for login, passwords, payment, checkout, deletion, or secrets. "
						+ "For a request to publish to the demo platform, call MockWriteTool.prepareWriteAction with the exact content. "
						+ "It only creates a pending approval; never claim that you or the user approved or published it. "
						+ "Use KnowledgeSearchTool for user-uploaded internal documents; do not use it for public updates. "
						+ "Do not call web and knowledge tools together unless the question genuinely needs both. Do not invent "
						+ "tool results. After using web or knowledge tools, include a Sources section with only actual sources "
						+ "returned by those tools. If knowledge search finds nothing, state that clearly. Answer directly when no tool is needed.")
				.build();
	}

	public AgentAiExecutionResult execute(String task, AgentToolTraceRecorder traceRecorder) {
		if (qaBudget == null) return executeModel(task, traceRecorder);
		try (var scope = qaBudget.begin(traceRecorder.runId())) {
			var result = executeModel(task, traceRecorder);
			scope.succeeded();
			return result;
		}
	}

	private AgentAiExecutionResult executeModel(String task, AgentToolTraceRecorder traceRecorder) {
		traceRecorder.checkExecution();
		configurationGuard.requireChat();
		ToolUsageRecorder toolUsageRecorder = new ToolUsageRecorder();
		Object[] tools = createTools(task, toolUsageRecorder, traceRecorder);
		ToolCallback[] guardedTools = java.util.Arrays.stream(ToolCallbacks.from(tools))
				.map(tool -> qaBudget == null ? tool : qaBudget.guardCalculator(tool, toolUsageRecorder))
				.map(tool -> new GuardedToolCallback(tool, traceRecorder::checkExecution))
				.toArray(ToolCallback[]::new);
		ChatResponse response = chatClient.prompt()
				.user(task)
				.tools((Object[]) guardedTools)
				.call()
				.chatResponse();
		traceRecorder.checkExecution();
		Generation result = response == null ? null : response.getResult();
		if (result == null || result.getOutput() == null) {
			throw new IllegalStateException("LLM returned an empty response");
		}
		// Spring AI's advisor converts tool-budget exceptions to a final generation.
		// Reading content alone would turn that failed execution into COMPLETED.
		if (result.getMetadata() != null && ToolCallLimitExceededException.FINISH_REASON
				.equals(result.getMetadata().getFinishReason())) {
			throw new IllegalStateException(AiFailureMessages.TOOL_CALL_LIMIT);
		}
		String resultText = result.getOutput().getText();
		var metadata = AgentAiResponseMetadata.from(response);
		if (qaBudget != null) metadata = qaBudget.responseMetadata(metadata);
		log.info("AI_RESPONSE runId={} {}", traceRecorder.runId(), metadata.diagnosticSummary());
		return new AgentAiExecutionResult(resultText, toolUsageRecorder.getUsedTools(),
				toolUsageRecorder.getUsageDetails(), metadata);
	}

	private Object[] createTools(String task, ToolUsageRecorder toolUsageRecorder, AgentToolTraceRecorder traceRecorder) {
		if (qaBudget != null) return new Object[] { new CalculatorTool(toolUsageRecorder) };
		java.util.List<Object> tools = new java.util.ArrayList<>(java.util.List.of(
				new CalculatorTool(toolUsageRecorder),
				new CurrentTimeTool(toolUsageRecorder),
				new WebSearchTool(searchService, toolUsageRecorder),
				new UrlReaderTool(urlReaderService, toolUsageRecorder),
				new KnowledgeSearchTool(knowledgeSearchService, toolUsageRecorder)
		));
		if (hasExplicitWebUrl(task)) {
			tools.add(new BrowserTool(browserService, toolUsageRecorder, traceRecorder));
			if (requiresBrowserApproval(task)) {
				tools.add(new BrowserWriteTool(browserService, approvalService, traceRecorder));
			}
		}
		if (requiresMockApproval(task)) {
			tools.add(new MockWriteTool(approvalService, traceRecorder));
		}
		return tools.toArray();
	}

	private boolean hasExplicitWebUrl(String task) {
		return task != null && EXPLICIT_WEB_URL.matcher(task).find();
	}

	public boolean requiresMockApproval(String task) {
		return task != null && MOCK_PUBLISH_TASK.matcher(task).find();
	}

	public boolean requiresBrowserApproval(String task) {
		return hasExplicitWebUrl(task) && BROWSER_ACTION_TASK.matcher(task).find();
	}
}
