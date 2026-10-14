package com.agentflow.backend;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.time.LocalDateTime;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.ArrayList;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.agentflow.backend.approval.mapper.AgentApprovalMapper;
import com.agentflow.backend.approval.model.AgentApproval;
import com.agentflow.backend.approval.model.AgentApprovalStatus;
import com.agentflow.backend.approval.service.AgentApprovalService;
import com.agentflow.backend.run.service.AgentRunService;
import com.agentflow.backend.run.service.RunExecutionWatchdog;
import com.agentflow.backend.run.service.RunRecoveryScheduler;
import com.agentflow.backend.run.service.QueuedRunDispatchScheduler;
import com.agentflow.backend.run.service.RunEventPublisher;
import com.agentflow.backend.step.service.AgentStepService;
import com.agentflow.backend.qa.IsolatedIntegrationEnvironment;
import com.agentflow.backend.run.controller.AgentRunController;
import com.agentflow.backend.task.controller.AgentTaskController;
import com.agentflow.backend.ai.model.AgentAiExecutionResult;
import com.agentflow.backend.ai.service.AgentAiService;
import com.agentflow.backend.ai.service.AiConfigurationGuard;
import com.agentflow.backend.ai.service.AiFailureMessages;
import com.agentflow.backend.ai.browser.BrowserService;
import com.agentflow.backend.ai.web.UrlReaderService;
import com.agentflow.backend.ai.web.search.SearchService;
import com.agentflow.backend.knowledge.service.KnowledgeSearchService;
import com.agentflow.backend.knowledge.service.KnowledgeIngestionService;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.BatchingStrategy;
import org.springframework.ai.vectorstore.pgvector.PgVectorStore;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.web.server.ResponseStatusException;
import com.agentflow.backend.run.mapper.AgentRunMapper;
import com.agentflow.backend.run.messaging.AgentRunExecutionConsumer;
import com.agentflow.backend.run.messaging.AgentRunExecutionProducer;
import com.agentflow.backend.run.messaging.AgentRunExecutionMessage;
import com.agentflow.backend.run.model.AgentRun;
import com.agentflow.backend.run.model.AgentRunStatus;
import com.agentflow.backend.run.service.RunExecutionLockService;
import com.agentflow.backend.step.mapper.AgentStepMapper;
import com.agentflow.backend.step.model.AgentStep;
import com.agentflow.backend.step.model.AgentStepStatus;
import com.agentflow.backend.task.mapper.AgentTaskMapper;
import com.agentflow.backend.task.model.AgentTask;
import com.agentflow.backend.task.model.AgentTaskStatus;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;

@ExtendWith(IsolatedIntegrationEnvironment.class)
@ActiveProfiles("isolated-integration")
@ContextConfiguration(initializers = IsolatedIntegrationEnvironment.Initializer.class)
@SpringBootTest(properties = "spring.config.import=")
class AgentflowBackendApplicationTests {
	@Autowired AgentTaskMapper tasks;
	@Autowired AgentRunMapper runs;
	@Autowired AgentStepMapper steps;
	@Autowired AgentApprovalMapper approvals;
	@Autowired RunExecutionLockService locks;
	@MockitoSpyBean AgentRunExecutionProducer producer;
	@MockitoSpyBean AgentAiService aiService;
	@MockitoSpyBean AiConfigurationGuard configurationGuard;
	@Autowired AgentApprovalService approvalService;
	@Autowired AgentRunService runService;
	@Autowired RunExecutionWatchdog watchdog;
	// Only explicitly constructed recovery passes may scan this test database.
	@MockitoBean RunRecoveryScheduler scheduledRecovery;
	@Autowired AgentStepService stepService;
	@Autowired RunEventPublisher events;
	@MockitoBean ChatModel chatModel;
	@MockitoBean EmbeddingModel embeddingModel;
	// Test fixtures explicitly invoke a real dispatcher; background scans must not consume them.
	@MockitoBean QueuedRunDispatchScheduler scheduledQueuedDispatcher;
	@MockitoSpyBean AgentRunExecutionConsumer consumer;
	@Autowired @Qualifier("ragJdbcTemplate") JdbcTemplate ragJdbc;
	@Autowired @Qualifier("dataSource") DataSource mysqlDataSource;
	@Autowired PlatformTransactionManager transactionManager;
	@Autowired @Qualifier("ragTransactionTemplate") TransactionTemplate ragTransactions;
	@Autowired @Qualifier("knowledgeBatchingStrategy") BatchingStrategy knowledgeBatchingStrategy;

	@Test
	void contextLoads() {
		assertSame(mysqlDataSource, assertInstanceOf(DataSourceTransactionManager.class, transactionManager).getDataSource(),
				"RAG transaction configuration must not replace the default MySQL transaction manager");
		assertSame(ragJdbc.getDataSource(), assertInstanceOf(DataSourceTransactionManager.class,
				ragTransactions.getTransactionManager()).getDataSource());
	}

	@Test
	void failedKnowledgeUploadRollsBackEarlierBatchesAndPreservesExistingDocuments() {
		String table = "qa_ingestion_" + UUID.randomUUID().toString().replace("-", "");
		PgVectorStore store = isolatedKnowledgeStore(table);
		try {
			store.afterPropertiesSet();
			Document existing = new Document("Existing isolated knowledge must remain unchanged.");
			store.add(List.of(existing));
			ragJdbc.execute("ALTER TABLE public." + table
					+ " ADD CONSTRAINT qa_reject_chunk CHECK (content NOT LIKE '%QA_REJECT_CHUNK%')");
			var service = new KnowledgeIngestionService(store, mock(AiConfigurationGuard.class), ragTransactions);
			String text = "AgentFlow QA knowledge uses isolated documents. ".repeat(200)
					+ "\nQA_REJECT_CHUNK must fail only the last database batch.";
			var file = new MockMultipartFile("file", "atomic-failure.txt", "text/plain",
					text.getBytes(StandardCharsets.UTF_8));
			ResponseStatusException error = assertThrows(ResponseStatusException.class, () -> service.ingest(file));
			assertEquals(502, error.getStatusCode().value());
			assertEquals(1, ragJdbc.queryForObject("SELECT COUNT(*) FROM public." + table, Integer.class),
					"Failed uploads must leave no partially committed chunks");
			assertEquals(existing.getText(), ragJdbc.queryForObject("SELECT content FROM public." + table, String.class));
			System.out.println("QA RAG: later PGvector batch failure rolled back the upload; existing document preserved");
		} finally {
			// Only this test's random, isolated table is removed; never touch public.vector_store.
			ragJdbc.execute("DROP TABLE IF EXISTS public." + table);
		}
	}

	@Test
	void successfulKnowledgeUploadCommitsAllChunksWithSourceMetadata() {
		String table = "qa_ingestion_" + UUID.randomUUID().toString().replace("-", "");
		PgVectorStore store = isolatedKnowledgeStore(table);
		try {
			store.afterPropertiesSet();
			var service = new KnowledgeIngestionService(store, mock(AiConfigurationGuard.class), ragTransactions);
			String text = "AgentFlow QA knowledge uses isolated documents. ".repeat(200)
					+ "\nQA_FINAL_MARKER must be present in the final indexed chunk.";
			var response = service.ingest(new MockMultipartFile("file", "atomic-success.txt", "text/plain",
					text.getBytes(StandardCharsets.UTF_8)));
			assertEquals("INDEXED", response.status());
			assertTrue(response.chunkCount() > 1, "Exercise multiple real PgVectorStore database batches");
			assertEquals(response.chunkCount(), ragJdbc.queryForObject("SELECT COUNT(*) FROM public." + table, Integer.class));
			assertEquals(1, ragJdbc.queryForObject("SELECT COUNT(*) FROM public." + table
					+ " WHERE content LIKE '%QA_FINAL_MARKER%'", Integer.class));
			assertEquals(response.chunkCount(), ragJdbc.queryForObject("SELECT COUNT(*) FROM public." + table
					+ " WHERE metadata->>'sourceFileName' = 'atomic-success.txt'", Integer.class));
			assertEquals(1, ragJdbc.queryForObject("SELECT COUNT(DISTINCT metadata->>'documentId') FROM public." + table, Integer.class));
			System.out.println("QA RAG: all " + response.chunkCount() + " chunks and source metadata committed");
		} finally {
			ragJdbc.execute("DROP TABLE IF EXISTS public." + table);
		}
	}

	private PgVectorStore isolatedKnowledgeStore(String table) {
		return isolatedKnowledgeStore(table, new ArrayList<>());
	}

	@Test
	void unicodeShortTailsAndLiteralMarkersReachEmbeddingAndPostgresWithoutDataLoss() {
		String table = "qa_ingestion_" + UUID.randomUUID().toString().replace("-", "");
		List<String> embeddingInputs = new ArrayList<>();
		PgVectorStore store = isolatedKnowledgeStore(table, embeddingInputs);
		try {
			store.afterPropertiesSet();
			var service = new KnowledgeIngestionService(store, mock(AiConfigurationGuard.class), ragTransactions);
			List<String> texts = List.of("你好🚀", "a ".repeat(800) + "尾",
					"🚀".repeat(801) + "中文知识库结束标记",
					"Literal <|endoftext|> and <|fim_prefix|> must reach embeddings as normal text.");
			int totalChunks = 0;
			for (int index = 0; index < texts.size(); index++) {
				String fileName = "unicode-" + index + ".txt";
				embeddingInputs.clear();
				var response = service.ingest(new MockMultipartFile("file", fileName, "text/plain",
						texts.get(index).getBytes(StandardCharsets.UTF_8)));
				totalChunks += response.chunkCount();
				assertEquals(texts.get(index).strip(), String.join("", embeddingInputs).strip());
				List<String> persisted = ragJdbc.queryForList("SELECT content FROM public." + table
						+ " WHERE metadata->>'sourceFileName' = ?", String.class, fileName);
				assertEquals(response.chunkCount(), persisted.size());
				assertEquals(embeddingInputs.stream().sorted().toList(), persisted.stream().sorted().toList());
			}
			assertEquals(totalChunks, ragJdbc.queryForObject("SELECT COUNT(*) FROM public." + table, Integer.class));
			System.out.println("QA RAG: Unicode, short tails and literal markers preserved through real batching and PGvector");
		} finally {
			ragJdbc.execute("DROP TABLE IF EXISTS public." + table);
		}
	}

	private PgVectorStore isolatedKnowledgeStore(String table, List<String> embeddingInputs) {
		assertTrue(table.matches("qa_ingestion_[0-9a-f]{32}"));
		// Exercise Spring AI's real batching/content extraction; replace only the external provider response.
		EmbeddingModel embedding = mock(EmbeddingModel.class, CALLS_REAL_METHODS);
		when(embedding.call(any(EmbeddingRequest.class)))
				.thenAnswer(invocation -> {
					EmbeddingRequest request = invocation.getArgument(0);
					embeddingInputs.addAll(request.getInstructions());
					return new EmbeddingResponse(java.util.stream.IntStream.range(0, request.getInstructions().size()).mapToObj(index -> {
						float[] vector = new float[1536];
						vector[0] = 1;
						return new Embedding(vector, index);
					}).toList());
				});
		return PgVectorStore.builder(ragJdbc, embedding).vectorTableName(table).dimensions(1536)
				.batchingStrategy(knowledgeBatchingStrategy)
				.initializeSchema(true).maxDocumentBatchSize(1).build();
	}

	@Test
	void frameworkToolLimitPersistsFailedRunAndExecuteStepInsteadOfPartialSuccess() {
		String title = "QA Spring AI tool limit fixture";
		AgentTask task = new AgentTask(null, title, AgentTaskStatus.CREATED);
		tasks.insert(task);
		AgentRun run = new AgentRun();
		run.setTaskId(task.getId());
		run.setStatus(AgentRunStatus.QUEUED);
		run.setCreatedAt(LocalDateTime.now());
		var model = mock(ChatModel.class);
		when(model.getOptions()).thenReturn(ToolCallingChatOptions.builder().build());
		var calls = new java.util.concurrent.atomic.AtomicInteger();
		when(model.call(any(Prompt.class))).thenAnswer(invocation -> {
			int call = calls.incrementAndGet();
			assertTrue(call <= 3);
			return new ChatResponse(java.util.List.of(new Generation(AssistantMessage.builder().content("")
					.toolCalls(java.util.List.of(new AssistantMessage.ToolCall("qa-" + call, "function", "multiply",
							"{\"left\":12345,\"right\":67}"))).build())));
		});
		var advisor = ToolCallingAdvisor.builder().toolCallingManager(ToolCallingManager.builder()
				.maxCallsPerTool(2).maxTotalToolCalls(3).build()).build();
		var controlledAi = new AgentAiService(ChatClient.builder(model).defaultAdvisors(advisor),
				mock(SearchService.class), mock(UrlReaderService.class), mock(KnowledgeSearchService.class),
				mock(BrowserService.class), mock(AgentApprovalService.class), mock(AiConfigurationGuard.class));
		try {
			runs.insert(run);
			doAnswer(invocation -> controlledAi.execute(title, invocation.getArgument(1)))
					.when(aiService).execute(eq(title), any());
			var lease = locks.tryAcquire(run.getRunId()).orElseThrow();
			try (var watch = watchdog.start(run.getRunId(), lease)) {
				runService.executeRun(run.getRunId(), watch::check);
			} finally { locks.release(lease); }
			AgentRun failed = runs.selectById(run.getRunId());
			assertEquals(AgentRunStatus.FAILED, failed.getStatus());
			assertEquals(AiFailureMessages.TOOL_CALL_LIMIT, failed.getErrorMessage());
			assertNotNull(failed.getFinishedAt());
			assertNull(failed.getResultText());
			var trace = runService.getSteps(run.getRunId());
			assertEquals(2, trace.size());
			assertEquals("PLAN", trace.getFirst().getStepType());
			assertEquals(AgentStepStatus.COMPLETED, trace.getFirst().getStatus());
			assertEquals("EXECUTE", trace.getLast().getStepType());
			assertEquals(AgentStepStatus.FAILED, trace.getLast().getStatus());
			assertNotNull(trace.getLast().getFinishedAt());
			assertEquals(AiFailureMessages.TOOL_CALL_LIMIT, trace.getLast().getErrorMessage());
			assertEquals(3, calls.get());
			runService.executeRun(run.getRunId(), () -> { }); // A terminal duplicate must not invoke the model.
			assertEquals(3, calls.get());
			assertEquals(2, runService.getSteps(run.getRunId()).size());
			System.out.println("QA real framework tool limit: Run/EXECUTE FAILED persisted; no partial answer, runId=" + run.getRunId());
		} finally {
			doCallRealMethod().when(aiService).execute(eq(title), any());
			cleanupFixture(task, run);
		}
	}

	@Test
	void unicodeLlmSummariesPersistWithoutSplittingEmoji() {
		String title = "QA Unicode result summary fixture";
		String result = "x".repeat(478) + "😀" + "y".repeat(100);
		AgentTask task = new AgentTask(null, title, AgentTaskStatus.CREATED);
		tasks.insert(task);
		AgentRun run = new AgentRun();
		run.setTaskId(task.getId());
		run.setStatus(AgentRunStatus.QUEUED);
		run.setCreatedAt(LocalDateTime.now());
		try {
			runs.insert(run);
			doReturn(new AgentAiExecutionResult(result, java.util.List.of(), java.util.List.of()))
					.when(aiService).execute(eq(title), any());
			var lease = locks.tryAcquire(run.getRunId()).orElseThrow();
			try (var watch = watchdog.start(run.getRunId(), lease)) {
				runService.executeRun(run.getRunId(), watch::check);
			} finally { locks.release(lease); }
			assertEquals(AgentRunStatus.COMPLETED, runs.selectById(run.getRunId()).getStatus());
			assertEquals(result, runs.selectById(run.getRunId()).getResultText());
			AgentStep execute = steps.selectList(new LambdaQueryWrapper<AgentStep>()
					.eq(AgentStep::getRunId, run.getRunId()).eq(AgentStep::getStepType, "EXECUTE")).getFirst();
			String summary = execute.getOutputSummary();
			assertEquals(500, summary.codePointCount(0, summary.length()));
			assertTrue(summary.contains("😀"));
			assertEquals(summary, new String(summary.getBytes(java.nio.charset.StandardCharsets.UTF_8),
					java.nio.charset.StandardCharsets.UTF_8));
			System.out.println("QA Unicode: COMPLETED result and 500-code-point trace summary persisted, runId=" + run.getRunId());
		} finally {
			doCallRealMethod().when(aiService).execute(eq(title), any());
			cleanupFixture(task, run);
		}
	}

	@Test
	void unicodeRejectionReasonCommitsWithoutExecutingTheAction() {
		AgentTask task = new AgentTask(null, "QA Unicode rejection fixture", AgentTaskStatus.CREATED);
		tasks.insert(task);
		AgentRun run = new AgentRun();
		run.setTaskId(task.getId());
		run.setStatus(AgentRunStatus.WAITING_APPROVAL);
		run.setCreatedAt(LocalDateTime.now());
		try {
			runs.insert(run);
			Long runId = run.getRunId();
			insertStep(runId, 2, "EXECUTE", AgentStepStatus.WAITING_APPROVAL);
			AgentStep approvalStep = insertStep(runId, 3, "APPROVAL", AgentStepStatus.WAITING_APPROVAL);
			AgentApproval approval = new AgentApproval();
			approval.setRunId(runId);
			approval.setStepId(approvalStep.getId());
			approval.setActionType("PUBLISH");
			approval.setActionSummary("QA Unicode rejection only");
			approval.setActionPayload("{\"target\":\"demo platform\",\"content\":\"never execute\"}");
			approval.setStatus(AgentApprovalStatus.PENDING);
			approval.setCreatedAt(LocalDateTime.now());
			approvals.insert(approval);
			String reason = "x".repeat(471) + "😀" + "y".repeat(100);
			approvalService.reject(approval.getId(), reason);
			AgentApproval rejected = approvals.selectById(approval.getId());
			assertEquals(AgentApprovalStatus.REJECTED, rejected.getStatus());
			AgentRun failed = runs.selectById(runId);
			assertEquals(AgentRunStatus.FAILED, failed.getStatus());
			assertTrue(failed.getErrorMessage().contains("😀"));
			assertTrue(failed.getErrorMessage().codePointCount(0, failed.getErrorMessage().length()) <= 500);
			assertTrue(rejected.getDecisionReason().codePointCount(0, rejected.getDecisionReason().length()) <= 500);
			assertEquals(failed.getErrorMessage(), new String(failed.getErrorMessage()
					.getBytes(java.nio.charset.StandardCharsets.UTF_8), java.nio.charset.StandardCharsets.UTF_8));
			assertEquals(2L, steps.selectCount(new LambdaQueryWrapper<AgentStep>()
					.eq(AgentStep::getRunId, runId).eq(AgentStep::getStatus, AgentStepStatus.FAILED)));
			verify(producer, never()).send(runId);
			System.out.println("QA Unicode: approval rejection and terminal error persisted without action, runId=" + runId);
		} finally { cleanupFixture(task, run); }
	}

	@Test
	void failedApprovalSendRetainsDecisionAndSameApprovalCanResume() throws Exception {
		AgentTask task = new AgentTask(null, "QA approval resend fixture", AgentTaskStatus.CREATED);
		tasks.insert(task);
		AgentRun run = new AgentRun();
		run.setTaskId(task.getId());
		run.setStatus(AgentRunStatus.WAITING_APPROVAL);
		run.setCreatedAt(LocalDateTime.now());
		run.setStartedAt(LocalDateTime.now());
		try {
			runs.insert(run);
			Long runId = run.getRunId();
			insertStep(runId, 1, "PLAN", AgentStepStatus.COMPLETED);
			insertStep(runId, 2, "EXECUTE", AgentStepStatus.WAITING_APPROVAL);
			AgentStep approvalStep = insertStep(runId, 3, "APPROVAL", AgentStepStatus.WAITING_APPROVAL);
			AgentApproval approval = new AgentApproval();
			approval.setRunId(runId);
			approval.setStepId(approvalStep.getId());
			approval.setActionType("PUBLISH");
			approval.setActionSummary("QA resend demo only");
			approval.setActionPayload("{\"target\":\"demo platform\",\"content\":\"QA approval resend fixture\"}");
			approval.setStatus(AgentApprovalStatus.PENDING);
			approval.setCreatedAt(LocalDateTime.now());
			approvals.insert(approval);
			doThrow(new IllegalStateException("QA injected send failure")).when(producer).send(runId);
			assertEquals(503, assertThrows(ResponseStatusException.class,
					() -> approvalService.approve(approval.getId())).getStatusCode().value());
			AgentApproval saved = approvals.selectById(approval.getId());
			assertEquals(AgentApprovalStatus.APPROVED, saved.getStatus());
			assertNotNull(saved.getDecidedAt());
			assertEquals(AgentRunStatus.WAITING_APPROVAL, runs.selectById(runId).getStatus());
			doCallRealMethod().when(producer).send(runId);
			approvalService.approve(approval.getId());
			await(() -> runs.selectById(runId).getStatus() == AgentRunStatus.COMPLETED, 15_000);
			approvalService.approve(approval.getId());
			verify(producer, times(2)).send(runId); // One failed send, one real send; no terminal resend.
			assertEquals(saved.getDecidedAt(), approvals.selectById(approval.getId()).getDecidedAt());
			assertEquals(5L, steps.selectCount(new LambdaQueryWrapper<AgentStep>().eq(AgentStep::getRunId, runId)));
			System.out.println("QA approval: failed send retained APPROVED; same decision resumed via real MQ, runId=" + runId);
		} finally {
			if (run.getRunId() != null) doCallRealMethod().when(producer).send(run.getRunId());
			cleanupFixture(task, run);
		}
	}

	@Test
	void longToolFailurePersistsAndLeavesNoRunningSteps() {
		String title = "QA long tool failure fixture";
		AgentTask task = new AgentTask(null, title, AgentTaskStatus.CREATED);
		tasks.insert(task);
		AgentRun run = new AgentRun();
		run.setTaskId(task.getId());
		run.setStatus(AgentRunStatus.QUEUED);
		run.setCreatedAt(LocalDateTime.now());
		try {
			runs.insert(run);
			doAnswer(invocation -> {
				insertStep(run.getRunId(), 3, "BROWSER", AgentStepStatus.RUNNING);
				throw new IllegalStateException("BrowserTool failed: " + "x".repeat(2_000));
			}).when(aiService).execute(eq(title), any());
			var lease = locks.tryAcquire(run.getRunId()).orElseThrow();
			try (var watch = watchdog.start(run.getRunId(), lease)) {
				runService.executeRun(run.getRunId(), watch::check);
			} finally {
				locks.release(lease);
			}
			AgentRun failed = runs.selectById(run.getRunId());
			assertEquals(AgentRunStatus.FAILED, failed.getStatus());
			assertNotNull(failed.getFinishedAt());
			assertEquals(500, failed.getErrorMessage().length());
			var allSteps = steps.selectList(new LambdaQueryWrapper<AgentStep>().eq(AgentStep::getRunId, run.getRunId()));
			assertEquals(3, allSteps.size());
			assertTrue(allSteps.stream().noneMatch(step -> step.getStatus() == AgentStepStatus.RUNNING));
			assertEquals(2, allSteps.stream().filter(step -> step.getStatus() == AgentStepStatus.FAILED).count());
			System.out.println("QA failure: long error persisted; Run and nested steps failed, runId=" + run.getRunId());
		} finally {
			doCallRealMethod().when(aiService).execute(eq(title), any());
			cleanupFixture(task, run);
		}
	}

	@Test
	void failedApprovedResumeClosesUnfinishedStepsAndPreservesApprovalAndCompletedHistory() {
		// Direct execution with a real Redis lease, no MQ send and no external browser action.
		AgentTask task = new AgentTask(null, "QA failed resume cleanup fixture", AgentTaskStatus.CREATED);
		tasks.insert(task);
		AgentRun run = new AgentRun();
		run.setTaskId(task.getId());
		run.setStatus(AgentRunStatus.WAITING_APPROVAL);
		run.setCreatedAt(LocalDateTime.now());
		run.setStartedAt(LocalDateTime.now());
		try {
			runs.insert(run);
			Long runId = run.getRunId();
			AgentStep plan = insertStep(runId, 1, "PLAN", AgentStepStatus.COMPLETED);
			// Missing EXECUTE simulates an invalid/interrupted resume before any external action.
			LocalDateTime planFinishedAt = steps.selectById(plan.getId()).getFinishedAt();
			AgentStep waiting = insertStep(runId, 3, "APPROVAL", AgentStepStatus.WAITING_APPROVAL);
			AgentStep pending = insertStep(runId, 4, "FINALIZE", AgentStepStatus.PENDING);
			AgentApproval approval = new AgentApproval();
			approval.setRunId(runId);
			approval.setStepId(waiting.getId());
			approval.setActionType("BROWSER_CLICK");
			approval.setActionSummary("QA approved resume fixture: no external action");
			approval.setActionPayload("{}");
			approval.setStatus(AgentApprovalStatus.APPROVED);
			approval.setCreatedAt(LocalDateTime.now());
			approval.setDecidedAt(LocalDateTime.now());
			approvals.insert(approval);
			var lease = locks.tryAcquire(runId).orElseThrow();
			try (var watch = watchdog.start(runId, lease)) {
				runService.executeRun(runId, watch::check);
			} finally {
				locks.release(lease);
			}
			AgentRun failed = runs.selectById(runId);
			assertEquals(AgentRunStatus.FAILED, failed.getStatus());
			assertNotNull(failed.getFinishedAt());
			for (AgentStep unfinished : List.of(waiting, pending)) {
				AgentStep closed = steps.selectById(unfinished.getId());
				assertEquals(AgentStepStatus.FAILED, closed.getStatus());
				assertEquals("EXECUTE step does not exist", closed.getErrorMessage());
				assertNotNull(closed.getFinishedAt());
			}
			assertEquals(AgentStepStatus.COMPLETED, steps.selectById(plan.getId()).getStatus());
			assertEquals(planFinishedAt, steps.selectById(plan.getId()).getFinishedAt());
			assertEquals(AgentApprovalStatus.APPROVED, approvals.selectById(approval.getId()).getStatus());
			verify(producer, never()).send(runId);
		} finally {
			cleanupFixture(task, run);
		}
	}

	@Test
	void replacedRedisLeaseBlocksOldWorkerResultAndRecoveryPreservesWaitingApproval() {
		// Recovery scans only the dedicated QA database; never share it between test invocations.
		assertEquals(0L, runs.selectCount(new LambdaQueryWrapper<AgentRun>().eq(AgentRun::getStatus, AgentRunStatus.RUNNING)),
				"Recovery QA requires no unrelated RUNNING runs");
		String title = "QA lost execution lease fixture";
		AgentTask task = new AgentTask(null, title, AgentTaskStatus.CREATED);
		tasks.insert(task);
		AgentRun run = new AgentRun();
		run.setTaskId(task.getId());
		run.setStatus(AgentRunStatus.QUEUED);
		run.setCreatedAt(LocalDateTime.now());
		AgentRun waiting = new AgentRun();
		waiting.setTaskId(task.getId());
		waiting.setStatus(AgentRunStatus.WAITING_APPROVAL);
		waiting.setCreatedAt(LocalDateTime.now());
		waiting.setStartedAt(LocalDateTime.now().minusDays(1));
		waiting.setHeartbeatAt(LocalDateTime.now().minusDays(1));
		RunExecutionLockService.Lease original = null;
		var replacement = new java.util.concurrent.atomic.AtomicReference<RunExecutionLockService.Lease>();
		try {
			runs.insert(run);
			runs.insert(waiting);
			Long runId = run.getRunId();
			original = locks.tryAcquire(runId).orElseThrow();
			var originalLease = original;
			doAnswer(invocation -> {
				locks.release(originalLease);
				replacement.set(locks.tryAcquire(runId).orElseThrow());
				return new AgentAiExecutionResult("Old worker must not persist this result", java.util.List.of(), java.util.List.of());
			}).when(aiService).execute(eq(title), any());
			try (var watch = watchdog.start(runId, original)) {
				assertThrows(RunExecutionWatchdog.LeaseLostException.class,
						() -> runService.executeRun(runId, watch::check));
			}
			assertEquals(AgentRunStatus.RUNNING, runs.selectById(runId).getStatus());
			assertNull(runs.selectById(runId).getResultText());
			assertNull(runs.selectById(runId).getFinishedAt());
			locks.release(original);
			assertTrue(locks.isHeld(runId), "Old token cannot release the replacement lease");
			locks.release(replacement.get());
			// Model a crash just after an approved resume claim but before its waiting Steps close.
			AgentStep leftoverWaiting = insertStep(runId, 3, "APPROVAL", AgentStepStatus.WAITING_APPROVAL);
			AgentStep waitingRunStep = insertStep(waiting.getRunId(), 2, "EXECUTE", AgentStepStatus.WAITING_APPROVAL);
			runs.update(null, new LambdaUpdateWrapper<AgentRun>().eq(AgentRun::getRunId, runId)
					.set(AgentRun::getHeartbeatAt, LocalDateTime.now().minusDays(1)));
			new RunRecoveryScheduler(runs, stepService, locks, events, transactionManager, 600).recoverStaleRuns();
			assertEquals(AgentRunStatus.FAILED, runs.selectById(runId).getStatus());
			assertNotNull(runs.selectById(runId).getFinishedAt());
			assertNull(runs.selectById(runId).getResultText());
			assertEquals(0L, steps.selectCount(new LambdaQueryWrapper<AgentStep>()
					.eq(AgentStep::getRunId, runId).in(AgentStep::getStatus,
							AgentStepStatus.PENDING, AgentStepStatus.RUNNING, AgentStepStatus.WAITING_APPROVAL)));
			assertEquals(AgentStepStatus.FAILED, steps.selectById(leftoverWaiting.getId()).getStatus());
			assertNotNull(steps.selectById(leftoverWaiting.getId()).getFinishedAt());
			assertEquals(AgentRunStatus.WAITING_APPROVAL, runs.selectById(waiting.getRunId()).getStatus());
			assertNull(runs.selectById(waiting.getRunId()).getFinishedAt());
			assertEquals(AgentStepStatus.WAITING_APPROVAL, steps.selectById(waitingRunStep.getId()).getStatus());
			verify(aiService, times(1)).execute(eq(title), any());
			System.out.println("QA execution lease: old token rejected; result discarded; Recovery failed stale run and preserved WAITING_APPROVAL, runId=" + runId);
		} finally {
			doCallRealMethod().when(aiService).execute(eq(title), any());
			if (original != null) locks.release(original);
			if (replacement.get() != null) locks.release(replacement.get());
			if (waiting.getRunId() != null) {
				steps.delete(new LambdaQueryWrapper<AgentStep>().eq(AgentStep::getRunId, waiting.getRunId()));
				runs.deleteById(waiting.getRunId());
			}
			cleanupFixture(task, run);
		}
	}

	@Test
	void rejectingPendingApprovalPersistsFailureAndNeverSendsResume() {
		AgentTask task = new AgentTask(null, "QA rejection fixture", AgentTaskStatus.CREATED);
		tasks.insert(task);
		AgentRun run = new AgentRun();
		run.setTaskId(task.getId());
		run.setStatus(AgentRunStatus.WAITING_APPROVAL);
		run.setCreatedAt(LocalDateTime.now());
		run.setStartedAt(LocalDateTime.now());
		try {
			runs.insert(run);
			Long runId = run.getRunId();
			insertStep(runId, 1, "PLAN", AgentStepStatus.COMPLETED);
			insertStep(runId, 2, "EXECUTE", AgentStepStatus.WAITING_APPROVAL);
			AgentStep approvalStep = insertStep(runId, 3, "APPROVAL", AgentStepStatus.WAITING_APPROVAL);
			AgentApproval approval = new AgentApproval();
			approval.setRunId(runId);
			approval.setStepId(approvalStep.getId());
			approval.setActionType("PUBLISH");
			approval.setActionSummary("QA reject demo only");
			approval.setActionPayload("{\"target\":\"demo platform\",\"content\":\"never execute\"}");
			approval.setStatus(AgentApprovalStatus.PENDING);
			approval.setCreatedAt(LocalDateTime.now());
			approvals.insert(approval);
			approvalService.reject(approval.getId(), "QA rejected");
			assertEquals(AgentApprovalStatus.REJECTED, approvals.selectById(approval.getId()).getStatus());
			assertEquals(AgentRunStatus.FAILED, runs.selectById(runId).getStatus());
			assertNotNull(runs.selectById(runId).getFinishedAt());
			assertEquals(2L, steps.selectCount(new LambdaQueryWrapper<AgentStep>()
					.eq(AgentStep::getRunId, runId).eq(AgentStep::getStatus, AgentStepStatus.FAILED)));
			assertEquals(409, assertThrows(ResponseStatusException.class,
					() -> approvalService.approve(approval.getId())).getStatusCode().value());
			verify(producer, never()).send(runId);
			System.out.println("QA rejection: decision, Run and waiting steps persisted as rejected/failed; no MQ send, runId=" + runId);
		} finally {
			cleanupFixture(task, run);
		}
	}

	@Test
	void acceptedMessageWithLostAcknowledgementCompletesWithoutFalseFailureOrAnotherRun() throws Exception {
		assertEquals(0L, runs.selectCount(new LambdaQueryWrapper<AgentRun>()
				.in(AgentRun::getStatus, AgentRunStatus.QUEUED, AgentRunStatus.RUNNING)),
				"Dispatch QA requires no unrelated queued or running executions");
		String title = "QA initial send accepted but acknowledgement lost";
		AgentTask task = new AgentTask(null, title, AgentTaskStatus.CREATED);
		tasks.insert(task);
		var captured = new java.util.concurrent.atomic.AtomicReference<AgentRun>();
		try {
			doNothing().when(configurationGuard).requireChat();
			doReturn(new AgentAiExecutionResult("QA ACK loss did not fail the run", List.of(), List.of()))
					.when(aiService).execute(eq(title), any());
			doAnswer(invocation -> {
				Long runId = invocation.getArgument(0);
				assertFalse(TransactionSynchronizationManager.isActualTransactionActive(), "Send only after MySQL persistence");
				AgentRun saved = runs.selectById(runId);
				assertEquals(task.getId(), saved.getTaskId());
				captured.set(saved);
				invocation.callRealMethod(); // Broker really receives the message.
				throw new IllegalStateException("QA acknowledgement lost after real MQ send");
			}).when(producer).send(anyLong());
			var mvc = MockMvcBuilders.standaloneSetup(new AgentTaskController(null, runService)).build();
			mvc.perform(post("/api/tasks/" + task.getId() + "/run"))
					.andExpect(status().isAccepted()).andExpect(jsonPath("$.status").value("QUEUED"))
					.andExpect(jsonPath("$.runId").isNumber());
			Long runId = captured.get().getRunId();
			doCallRealMethod().when(producer).send(anyLong());
			await(() -> runs.selectById(runId).getStatus() == AgentRunStatus.COMPLETED, 15_000);
			AgentRun completed = runs.selectById(runId);
			assertEquals("QA ACK loss did not fail the run", completed.getResultText());
			assertNull(completed.getErrorMessage());
			assertNotNull(completed.getStartedAt());
			assertNotNull(completed.getFinishedAt());
			int expectedDeliveries = consumerDeliveries(runId) + 1;
			producer.send(runId);
			verify(consumer, timeout(15_000).atLeast(expectedDeliveries)).onMessage(argThat(
					message -> message != null && runId.equals(message.getRunId())));
			Thread.sleep(300);
			verify(aiService, times(1)).execute(eq(title), any());
			assertEquals(3L, steps.selectCount(new LambdaQueryWrapper<AgentStep>().eq(AgentStep::getRunId, runId)));
			assertEquals(1L, runs.selectCount(new LambdaQueryWrapper<AgentRun>().eq(AgentRun::getTaskId, task.getId())));
			System.out.println("QA ACK loss: actual Broker delivery followed by send exception returned HTTP 202; same run completed once, runId=" + runId);
		} finally {
			doCallRealMethod().when(producer).send(anyLong());
			doCallRealMethod().when(configurationGuard).requireChat();
			doCallRealMethod().when(aiService).execute(eq(title), any());
			cleanupFixture(task, captured.get() == null ? new AgentRun() : captured.get());
		}
	}

	@Test
	void failedRetrySendRemainsAcceptedAndCanBeDispatchedWithoutCopyingOldApproval() throws Exception {
		assertEquals(0L, runs.selectCount(new LambdaQueryWrapper<AgentRun>()
				.in(AgentRun::getStatus, AgentRunStatus.QUEUED, AgentRunStatus.RUNNING)),
				"Dispatch QA requires no unrelated queued or running executions");
		String title = "QA Retry send deferred until MQ dispatch repair";
		AgentTask task = new AgentTask(null, title, AgentTaskStatus.CREATED);
		tasks.insert(task);
		AgentRun original = new AgentRun();
		original.setTaskId(task.getId());
		original.setStatus(AgentRunStatus.FAILED);
		original.setCreatedAt(LocalDateTime.now().minusMinutes(10));
		original.setStartedAt(LocalDateTime.now().minusMinutes(9));
		original.setFinishedAt(LocalDateTime.now().minusMinutes(8));
		original.setErrorMessage("QA original run rejected");
		var captured = new java.util.concurrent.atomic.AtomicReference<AgentRun>();
		try {
			runs.insert(original);
			AgentRun originalSnapshot = runs.selectById(original.getRunId());
			AgentStep oldStep = insertStep(original.getRunId(), 3, "APPROVAL", AgentStepStatus.FAILED);
			AgentApproval oldApproval = new AgentApproval();
			oldApproval.setRunId(original.getRunId());
			oldApproval.setStepId(oldStep.getId());
			oldApproval.setActionType("PUBLISH");
			oldApproval.setActionSummary("QA rejected old decision must remain history");
			oldApproval.setActionPayload("{}");
			oldApproval.setStatus(AgentApprovalStatus.REJECTED);
			oldApproval.setCreatedAt(LocalDateTime.now().minusMinutes(9));
			oldApproval.setDecidedAt(LocalDateTime.now().minusMinutes(8));
			approvals.insert(oldApproval);
			doNothing().when(configurationGuard).requireChat();
			doReturn(new AgentAiExecutionResult("QA deferred retry completed", List.of(), List.of()))
					.when(aiService).execute(eq(title), any());
			doAnswer(invocation -> {
				assertFalse(TransactionSynchronizationManager.isActualTransactionActive(), "Send only after Retry commit");
				AgentRun saved = runs.selectById(invocation.<Long>getArgument(0));
				assertEquals(task.getId(), saved.getTaskId());
				captured.set(saved); // Reading from another operation proves the Retry commit preceded send.
				throw new IllegalStateException("QA message never reached Broker");
			}).when(producer).send(anyLong());
			var mvc = MockMvcBuilders.standaloneSetup(new AgentRunController(runService, approvalService,
					new com.agentflow.backend.run.service.RunEventPublisher())).build();
			mvc.perform(post("/api/runs/" + original.getRunId() + "/retry"))
					.andExpect(status().isAccepted()).andExpect(jsonPath("$.status").value("QUEUED"))
					.andExpect(jsonPath("$.retryOfRunId").value(original.getRunId()));
			Long retryId = captured.get().getRunId();
			doCallRealMethod().when(producer).send(anyLong());
			AgentRun queued = runs.selectById(retryId);
			assertEquals(AgentRunStatus.QUEUED, queued.getStatus());
			assertNull(queued.getStartedAt());
			assertNull(queued.getFinishedAt());
			assertNull(queued.getErrorMessage());
			assertEquals(0L, approvals.selectCount(new LambdaQueryWrapper<AgentApproval>().eq(AgentApproval::getRunId, retryId)));
			mvc.perform(post("/api/runs/" + original.getRunId() + "/retry")).andExpect(status().isConflict());
			assertEquals(2L, runs.selectCount(new LambdaQueryWrapper<AgentRun>().eq(AgentRun::getTaskId, task.getId())));
			// Age only this isolated fixture to trigger compensation without a real one-minute wait.
			runs.update(null, new LambdaUpdateWrapper<AgentRun>().eq(AgentRun::getRunId, retryId)
					.set(AgentRun::getCreatedAt, LocalDateTime.now().minusMinutes(5)));
			new QueuedRunDispatchScheduler(runs, producer).dispatchQueuedRuns();
			await(() -> runs.selectById(retryId).getStatus() == AgentRunStatus.COMPLETED, 15_000);
			verify(aiService, times(1)).execute(eq(title), any());
			assertEquals(3L, steps.selectCount(new LambdaQueryWrapper<AgentStep>().eq(AgentStep::getRunId, retryId)));
			assertEquals(original.getRunId(), runs.selectById(retryId).getRetryOfRunId());
			assertEquals(AgentApprovalStatus.REJECTED, approvals.selectById(oldApproval.getId()).getStatus());
			AgentRun preserved = runs.selectById(original.getRunId());
			assertEquals(originalSnapshot.getStatus(), preserved.getStatus());
			assertEquals(originalSnapshot.getErrorMessage(), preserved.getErrorMessage());
			assertEquals(originalSnapshot.getFinishedAt(), preserved.getFinishedAt());
			assertEquals(0L, approvals.selectCount(new LambdaQueryWrapper<AgentApproval>().eq(AgentApproval::getRunId, retryId)));
			System.out.println("QA deferred Retry: failed send returned HTTP 202 + new runId; queue repair completed it; parent/old approval preserved, retryId=" + retryId);
		} finally {
			doCallRealMethod().when(producer).send(anyLong());
			doCallRealMethod().when(configurationGuard).requireChat();
			doCallRealMethod().when(aiService).execute(eq(title), any());
			if (captured.get() != null) cleanupFixture(task, captured.get());
			cleanupFixture(task, original);
		}
	}

	@Test
	void lostInitialMessageIsRepublishedThroughRealMqWithoutDuplicateExecution() throws Exception {
		assertEquals(0L, runs.selectCount(new LambdaQueryWrapper<AgentRun>()
				.in(AgentRun::getStatus, AgentRunStatus.QUEUED, AgentRunStatus.RUNNING)),
				"Dispatch QA requires no unrelated queued or running executions");
		String title = "QA lost initial MQ message fixture";
		AgentTask task = new AgentTask(null, title, AgentTaskStatus.CREATED);
		tasks.insert(task);
		AgentRun run = new AgentRun();
		run.setTaskId(task.getId());
		run.setStatus(AgentRunStatus.QUEUED);
		run.setCreatedAt(LocalDateTime.now().minusMinutes(5));
		RunExecutionLockService.Lease lease = null;
		try {
			// Simulate an exit after the database commit: no initial Producer call occurs.
			runs.insert(run);
			Long runId = run.getRunId();
			doReturn(new AgentAiExecutionResult("QA recovered initial delivery", List.of(), List.of()))
					.when(aiService).execute(eq(title), any());
			var dispatcher = new QueuedRunDispatchScheduler(runs, producer);
			lease = locks.tryAcquire(runId).orElseThrow();
			dispatcher.dispatchQueuedRuns();
			verify(consumer, timeout(15_000).atLeastOnce()).onMessage(argThat(
					message -> message != null && runId.equals(message.getRunId())));
			// A queued backlog is not failed. Another pass only republishes the SAME runId.
			dispatcher.dispatchQueuedRuns();
			verify(consumer, timeout(15_000).atLeast(2)).onMessage(argThat(
					message -> message != null && runId.equals(message.getRunId())));
			assertEquals(AgentRunStatus.QUEUED, runs.selectById(runId).getStatus());
			assertNull(runs.selectById(runId).getStartedAt());
			assertNull(runs.selectById(runId).getFinishedAt());
			assertEquals(0L, steps.selectCount(new LambdaQueryWrapper<AgentStep>().eq(AgentStep::getRunId, runId)));
			Thread.sleep(300);
			locks.release(lease);
			await(() -> runs.selectById(runId).getStatus() == AgentRunStatus.COMPLETED, 45_000);
			AgentRun completed = runs.selectById(runId);
			assertNotNull(completed.getStartedAt());
			assertNotNull(completed.getFinishedAt());
			assertEquals("QA recovered initial delivery", completed.getResultText());
			assertEquals(1L, runs.selectCount(new LambdaQueryWrapper<AgentRun>().eq(AgentRun::getTaskId, task.getId())));
			dispatcher.dispatchQueuedRuns();
			verify(producer, times(2)).send(runId); // Terminal Run is not dispatched by the repair pass.
			int expectedDeliveries = consumerDeliveries(runId) + 1;
			producer.send(runId); // Explicit late duplicate must not add another execution or steps.
			verify(consumer, timeout(15_000).atLeast(expectedDeliveries)).onMessage(argThat(
					message -> message != null && runId.equals(message.getRunId())));
			Thread.sleep(300);
			verify(aiService, times(1)).execute(eq(title), any());
			assertEquals(3L, steps.selectCount(new LambdaQueryWrapper<AgentStep>().eq(AgentStep::getRunId, runId)));
			assertEquals(completed.getResultText(), runs.selectById(runId).getResultText());
			assertEquals(0L, approvals.selectCount(new LambdaQueryWrapper<AgentApproval>().eq(AgentApproval::getRunId, runId)));
			System.out.println("QA dispatch: lost initial message recovered via real MQ/Redis; backlog remained QUEUED; execution occurred once, runId=" + runId);
		} finally {
			if (lease != null) locks.release(lease);
			doCallRealMethod().when(aiService).execute(eq(title), any());
			cleanupFixture(task, run);
		}
	}

	@Test
	void dispatchSqlIncludesInitialAndRetryRunsButExcludesStartedTerminalAndApprovedRuns() {
		assertEquals(0L, runs.selectCount(new LambdaQueryWrapper<AgentRun>()
				.in(AgentRun::getStatus, AgentRunStatus.QUEUED, AgentRunStatus.RUNNING)),
				"Dispatch SQL QA requires no unrelated queued or running executions");
		AgentTask task = new AgentTask(null, "QA dispatch SQL eligibility fixture", AgentTaskStatus.CREATED);
		tasks.insert(task);
		List<AgentRun> fixtures = new ArrayList<>();
		try {
			AgentRun initial = dispatchFixture(task, fixtures, AgentRunStatus.QUEUED);
			AgentRun original = dispatchFixture(task, fixtures, AgentRunStatus.FAILED);
			AgentRun retry = dispatchFixture(task, fixtures, AgentRunStatus.QUEUED);
			retry.setRetryOfRunId(original.getRunId());
			runs.updateById(retry);
			AgentRun recent = dispatchFixture(task, fixtures, AgentRunStatus.QUEUED);
			recent.setCreatedAt(LocalDateTime.now());
			runs.updateById(recent);
			dispatchFixture(task, fixtures, AgentRunStatus.RUNNING);
			AgentRun waiting = dispatchFixture(task, fixtures, AgentRunStatus.WAITING_APPROVAL);
			dispatchFixture(task, fixtures, AgentRunStatus.COMPLETED);
			AgentRun alreadyStarted = dispatchFixture(task, fixtures, AgentRunStatus.QUEUED);
			alreadyStarted.setStartedAt(LocalDateTime.now());
			runs.updateById(alreadyStarted);
			AgentRun alreadyFinished = dispatchFixture(task, fixtures, AgentRunStatus.QUEUED);
			alreadyFinished.setFinishedAt(LocalDateTime.now());
			runs.updateById(alreadyFinished);
			AgentStep approvalStep = insertStep(waiting.getRunId(), 3, "APPROVAL", AgentStepStatus.WAITING_APPROVAL);
			AgentApproval approval = new AgentApproval();
			approval.setRunId(waiting.getRunId());
			approval.setStepId(approvalStep.getId());
			approval.setActionType("BROWSER_CLICK");
			approval.setActionSummary("QA approved browser action must not be dispatched by queue repair");
			approval.setActionPayload("{}"); // Never executed by this read-only SQL eligibility test.
			approval.setStatus(AgentApprovalStatus.APPROVED);
			approval.setCreatedAt(LocalDateTime.now());
			approval.setDecidedAt(LocalDateTime.now());
			approvals.insert(approval);
			AgentRunExecutionProducer isolatedProducer = mock(AgentRunExecutionProducer.class);
			new QueuedRunDispatchScheduler(runs, isolatedProducer).dispatchQueuedRuns();
			verify(isolatedProducer).send(initial.getRunId());
			verify(isolatedProducer).send(retry.getRunId());
			verifyNoMoreInteractions(isolatedProducer);
			for (AgentRun expected : fixtures) {
				AgentRun stored = runs.selectById(expected.getRunId());
				assertEquals(expected.getStatus(), stored.getStatus());
				assertEquals(expected.getStartedAt() == null, stored.getStartedAt() == null);
				assertEquals(expected.getFinishedAt() == null, stored.getFinishedAt() == null);
				assertNull(stored.getErrorMessage());
			}
			assertEquals(AgentApprovalStatus.APPROVED, approvals.selectById(approval.getId()).getStatus());
			assertEquals(fixtures.size(), runs.selectCount(new LambdaQueryWrapper<AgentRun>().eq(AgentRun::getTaskId, task.getId())));
			System.out.println("QA dispatch SQL: only initial/retry QUEUED IDs selected; running, terminal, recent and approved browser records unchanged");
		} finally {
			for (AgentRun run : fixtures) {
				approvals.delete(new LambdaQueryWrapper<AgentApproval>().eq(AgentApproval::getRunId, run.getRunId()));
				steps.delete(new LambdaQueryWrapper<AgentStep>().eq(AgentStep::getRunId, run.getRunId()));
				runs.deleteById(run.getRunId());
			}
			tasks.deleteById(task.getId());
		}
	}

	private AgentRun dispatchFixture(AgentTask task, List<AgentRun> fixtures, AgentRunStatus status) {
		AgentRun run = new AgentRun();
		run.setTaskId(task.getId());
		run.setStatus(status);
		run.setCreatedAt(LocalDateTime.now().minusMinutes(5));
		if (status != AgentRunStatus.QUEUED) run.setStartedAt(LocalDateTime.now());
		if (status == AgentRunStatus.RUNNING) run.setHeartbeatAt(LocalDateTime.now());
		if (status == AgentRunStatus.FAILED || status == AgentRunStatus.COMPLETED) run.setFinishedAt(LocalDateTime.now());
		runs.insert(run);
		fixtures.add(run);
		return run;
	}

	private void cleanupFixture(AgentTask task, AgentRun run) {
		if (run.getRunId() != null) {
			approvals.delete(new LambdaQueryWrapper<AgentApproval>().eq(AgentApproval::getRunId, run.getRunId()));
			steps.delete(new LambdaQueryWrapper<AgentStep>().eq(AgentStep::getRunId, run.getRunId()));
			runs.deleteById(run.getRunId());
		}
		tasks.deleteById(task.getId());
	}

	@Test
	void realMqRedeliversApprovalResumeAfterBusyLeaseAndIgnoresTerminalDuplicate() throws Exception {
		// Isolated, approved demo fixture. MockWriteService itself has no external side effects.
		AgentTask task = new AgentTask(null, "QA approval lock contention fixture", AgentTaskStatus.CREATED);
		tasks.insert(task);
		AgentRun run = new AgentRun();
		run.setTaskId(task.getId());
		run.setStatus(AgentRunStatus.WAITING_APPROVAL);
		run.setCreatedAt(LocalDateTime.now());
		run.setStartedAt(LocalDateTime.now());
		RunExecutionLockService.Lease lease = null;
		try {
			runs.insert(run);
			Long runId = run.getRunId();
			insertStep(runId, 1, "PLAN", AgentStepStatus.COMPLETED);
			insertStep(runId, 2, "EXECUTE", AgentStepStatus.WAITING_APPROVAL);
			AgentStep approvalStep = insertStep(runId, 3, "APPROVAL", AgentStepStatus.WAITING_APPROVAL);
			AgentApproval approval = new AgentApproval();
			approval.setRunId(runId);
			approval.setStepId(approvalStep.getId());
			approval.setActionType("PUBLISH");
			approval.setActionSummary("QA demo publication only");
			approval.setActionPayload("{\"target\":\"demo platform\",\"content\":\"QA lock redelivery fixture\"}");
			approval.setStatus(AgentApprovalStatus.APPROVED);
			approval.setCreatedAt(LocalDateTime.now());
			approval.setDecidedAt(LocalDateTime.now());
			approvals.insert(approval);
			lease = locks.tryAcquire(runId).orElseThrow();
			assertTrue(locks.isHeld(runId));
			producer.send(runId);
			verify(consumer, timeout(15_000).atLeastOnce()).onMessage(argThat(
					message -> message != null && runId.equals(message.getRunId())));
			assertEquals(AgentRunStatus.WAITING_APPROVAL, runs.selectById(runId).getStatus());
			// Give the first delivery time to finish rejecting the busy lock, then release it.
			Thread.sleep(500);
			locks.release(lease);
			await(() -> runs.selectById(runId).getStatus() == AgentRunStatus.COMPLETED, 45_000);
			AgentRun completed = runs.selectById(runId);
			assertNotNull(completed.getFinishedAt());
			assertTrue(completed.getResultText().contains("QA lock redelivery fixture"));
			var runSteps = steps.selectList(new LambdaQueryWrapper<AgentStep>().eq(AgentStep::getRunId, runId));
			assertEquals(5, runSteps.size());
			assertTrue(runSteps.stream().allMatch(step -> step.getStatus() == AgentStepStatus.COMPLETED));
			int expectedDeliveries = consumerDeliveries(runId) + 1;
			producer.send(runId);
			verify(consumer, timeout(15_000).atLeast(expectedDeliveries)).onMessage(argThat(
					message -> message != null && runId.equals(message.getRunId())));
			Thread.sleep(300);
			assertEquals(5L, steps.selectCount(new LambdaQueryWrapper<AgentStep>().eq(AgentStep::getRunId, runId)));
			assertEquals(completed.getResultText(), runs.selectById(runId).getResultText());
			System.out.println("QA real MQ: busy-lock resume redelivered and completed; terminal duplicate ignored, runId=" + runId);
		} finally {
			if (lease != null) locks.release(lease);
			if (run.getRunId() != null) {
				approvals.delete(new LambdaQueryWrapper<AgentApproval>().eq(AgentApproval::getRunId, run.getRunId()));
				steps.delete(new LambdaQueryWrapper<AgentStep>().eq(AgentStep::getRunId, run.getRunId()));
				runs.deleteById(run.getRunId());
			}
			tasks.deleteById(task.getId());
		}
	}

	private int consumerDeliveries(Long runId) {
		return (int) mockingDetails(consumer).getInvocations().stream()
				.filter(invocation -> invocation.getMethod().getName().equals("onMessage")
						&& invocation.getMethod().getParameterTypes()[0] == AgentRunExecutionMessage.class)
				.filter(invocation -> invocation.getArguments()[0] instanceof AgentRunExecutionMessage message
						&& runId.equals(message.getRunId()))
				.count();
	}

	private AgentStep insertStep(Long runId, int order, String type, AgentStepStatus status) {
		AgentStep step = new AgentStep();
		step.setRunId(runId);
		step.setStepOrder(order);
		step.setStepType(type);
		step.setStatus(status);
		step.setCreatedAt(LocalDateTime.now());
		step.setStartedAt(LocalDateTime.now());
		if (status == AgentStepStatus.COMPLETED) step.setFinishedAt(LocalDateTime.now());
		steps.insert(step);
		return step;
	}

	private void await(BooleanSupplier condition, long timeoutMs) throws InterruptedException {
		long deadline = System.nanoTime() + timeoutMs * 1_000_000;
		while (!condition.getAsBoolean()) {
			if (System.nanoTime() >= deadline) fail("Timed out waiting for real MQ redelivery");
			Thread.sleep(100);
		}
	}

}
