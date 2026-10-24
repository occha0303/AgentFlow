package com.agentflow.backend.ai.qa;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPOutputStream;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.agentflow.backend.ai.browser.BrowserService;
import com.agentflow.backend.ai.service.*;
import com.agentflow.backend.ai.trace.AgentToolTraceRecorder;
import com.agentflow.backend.ai.web.UrlReaderService;
import com.agentflow.backend.ai.web.search.SearchService;
import com.agentflow.backend.approval.service.AgentApprovalService;
import com.agentflow.backend.knowledge.config.EmbeddingCompatibilityConfiguration;
import com.agentflow.backend.knowledge.model.KnowledgeResult;
import com.agentflow.backend.knowledge.service.KnowledgeSearchService;
import com.agentflow.backend.run.service.RunHeartbeatService;
import com.agentflow.backend.step.service.AgentStepService;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.model.openai.autoconfigure.*;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.openai.http.okhttp.OpenAiHttpClientBuilderCustomizer;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.PropertiesLoaderUtils;

/** SDK/Tool Calling/Fake Provider, explicit partial contexts only. No ConfigData or business infrastructure. */
class BoundedRagQaTests {

	private final ObjectMapper json = new ObjectMapper();
	private HttpServer server;
	private String base;
	private final AtomicInteger chatCalls = new AtomicInteger(), embeddingCalls = new AtomicInteger();
	private final List<JsonNode> chatBodies = new CopyOnWriteArrayList<>();
	private final RagQaBudget budget = new RagQaBudget();
	private int status = 200;
	private boolean toolResponse, gzip;

	@BeforeEach void start() throws Exception {
		server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/", exchange -> {
			var request = json.readTree(exchange.getRequestBody().readAllBytes());
			boolean embedding = exchange.getRequestURI().getPath().equals("/embedding/compatible-mode/v1/embeddings");
			String result;
			if (embedding) {
				embeddingCalls.incrementAndGet();
				var root = json.createObjectNode(); root.put("model", "text-embedding-v4"); root.put("object", "list");
				root.putObject("usage").put("total_tokens", 9);
				var row = root.putArray("data").addObject(); row.put("index", 0); row.put("object", "embedding");
				var vector = row.putArray("embedding"); for (int i = 0; i < 1536; i++) vector.add(0.01);
				result = root.toString();
			} else {
				int call = chatCalls.incrementAndGet(); chatBodies.add(request);
				result = toolResponse && call == 1 ? toolReply() : answer();
			}
			if (status != 200) result = "{\"error\":{\"message\":\"fake failure\",\"type\":\"server_error\"}}";
			byte[] bytes = result.getBytes(StandardCharsets.UTF_8);
			if (gzip) {
				var out = new ByteArrayOutputStream(); try (var zipped = new GZIPOutputStream(out)) { zipped.write(bytes); }
				bytes = out.toByteArray(); exchange.getResponseHeaders().set("Content-Encoding", "gzip");
			}
			if (status == 503) exchange.getResponseHeaders().set("Retry-After", "0");
			exchange.getResponseHeaders().set("Content-Type", "application/json");
			exchange.sendResponseHeaders(status, bytes.length);
			try (var out = exchange.getResponseBody()) { out.write(bytes); }
			exchange.close();
		});
		server.start(); base = "http://127.0.0.1:" + server.getAddress().getPort();
	}
	@AfterEach void stop() { server.stop(0); }

	@Test void realSdkToolLoopAdvertisesOnlyKnowledgeAndUsesTwoChatOneEmbedding() {
		toolResponse = true; gzip = true;
		context().run(ctx -> {
			var knowledge = mock(KnowledgeSearchService.class);
			when(knowledge.search(anyString())).thenAnswer(invocation -> {
				assertEquals(1536, ctx.getBean(EmbeddingModel.class).embed(invocation.<String>getArgument(0)).length);
				return List.of(new KnowledgeResult("CIP-482 retention is 17 days", "QA-CIP-482.txt"));
			});
			var result = service(ctx, knowledge).execute("QA CIP-482: uploaded document retention?", trace(1));
			assertEquals("17 days. Sources: QA-CIP-482.txt", result.resultText());
			assertEquals(List.of("KnowledgeSearchTool"), result.usedTools());
			assertEquals(2, chatCalls.get()); assertEquals(1, embeddingCalls.get());
			assertEquals(2, budget.snapshot().chatHttpAttempts()); assertEquals(1, budget.snapshot().embeddingHttpAttempts());
			var tools = chatBodies.getFirst().path("tools");
			assertEquals(1, tools.size()); assertEquals("searchKnowledge", tools.get(0).path("function").path("name").asText());
			assertFalse(chatBodies.getFirst().has("tool_choice"));
			assertEquals("tool", chatBodies.getLast().path("messages").get(3).path("role").asText());
		});
	}

	@Test void oneAuthorizedProbeUsesOnlyOneEmbeddingAndNoChatOrStore() {
		context().run(ctx -> {
			try (var scope = budget.beginProbe()) {
				var response = ctx.getBean(EmbeddingModel.class).embedForResponse(List.of("CIP-482 retention is 17 days"));
				assertEquals(1536, response.getResult().getOutput().length);
				assertEquals(9, response.getMetadata().getUsage().getTotalTokens());
				assertNull(response.getMetadata().getUsage().getPromptTokens());
				scope.succeeded();
			}
			assertEquals(0, chatCalls.get()); assertEquals(1, embeddingCalls.get());
		});
	}

	@Test void probeUploadAndTwoRunsShareFourEmbeddingAttemptsAndFourChatAttempts() {
		context().run(ctx -> {
			var embedding = ctx.getBean(EmbeddingModel.class);
			try (var scope = budget.beginProbe()) { embedding.embed("probe"); scope.succeeded(); }
			try (var scope = budget.beginUpload(100)) { budget.checkChunks(1); embedding.embed("file"); scope.succeeded(); }
			for (long id : List.of(1L, 2L)) {
				try (var scope = budget.beginRun(id, "QA document")) {
					ctx.getBean(ChatModel.class).call(new Prompt("question"));
					var tool = org.springframework.ai.support.ToolCallbacks.from(new com.agentflow.backend.ai.tool.KnowledgeSearchTool(
							mock(KnowledgeSearchService.class), new com.agentflow.backend.ai.tool.ToolUsageRecorder()))[0];
					var callback = mock(org.springframework.ai.tool.ToolCallback.class);
					when(callback.getToolDefinition()).thenReturn(tool.getToolDefinition());
					when(callback.call(anyString())).thenAnswer(invocation -> { embedding.embed("query"); return "17 days"; });
					budget.guardKnowledge(callback).call("{\"query\":\"retention\"}");
					ctx.getBean(ChatModel.class).call(new Prompt("final answer")); scope.succeeded();
				}
			}
			assertEquals(4, embeddingCalls.get()); assertEquals(4, chatCalls.get());
			assertEquals(4, budget.snapshot().embeddingHttpAttempts()); assertEquals(4, budget.snapshot().chatHttpAttempts());
			assertThrows(IllegalStateException.class, budget::beginProbe);
			assertThrows(IllegalStateException.class, () -> budget.beginRun(3, "QA new"));
			assertEquals(4, embeddingCalls.get()); assertEquals(4, chatCalls.get());
		});
	}

	@Test void thirdChatRequestIsRejectedAndStopsTheEntireSession() {
		context().run(ctx -> {
			try (var scope = budget.beginRun(1, "QA question")) {
				var model = ctx.getBean(ChatModel.class); model.call(new Prompt("one")); model.call(new Prompt("two"));
				assertThrows(RuntimeException.class, () -> model.call(new Prompt("three")));
			}
			assertEquals(2, chatCalls.get()); assertTrue(budget.snapshot().stopped());
			assertThrows(IllegalStateException.class, budget::beginProbe);
		});
	}

	@ParameterizedTest @ValueSource(ints = {400, 401, 402, 429, 503})
	void providerFailureIsNotRetriedAndStopsLaterRequests(int httpStatus) {
		status = httpStatus;
		context().run(ctx -> {
			try (var scope = budget.beginProbe()) {
				assertThrows(RuntimeException.class, () -> ctx.getBean(EmbeddingModel.class).embed("probe"));
			}
			assertEquals(1, embeddingCalls.get()); assertEquals(1, budget.snapshot().embeddingHttpAttempts());
			assertThrows(IllegalStateException.class, budget::beginProbe);
		});
	}

	@Test void unscopedEmbeddingIsRejectedBeforeAnyHttp() {
		context().run(ctx -> assertThrows(RuntimeException.class, () -> ctx.getBean(EmbeddingModel.class).embed("unapproved")));
		assertEquals(0, embeddingCalls.get());
	}

	@Test void springWiresTheOptionalRagBudgetAndAdvertisesNoOtherTools() {
		context().withUserConfiguration(AgentAiService.class, ChatBuilder.class)
				.withBean(SearchService.class, () -> mock(SearchService.class))
				.withBean(UrlReaderService.class, () -> mock(UrlReaderService.class))
				.withBean(KnowledgeSearchService.class, () -> mock(KnowledgeSearchService.class))
				.withBean(BrowserService.class, () -> mock(BrowserService.class))
				.withBean(AgentApprovalService.class, () -> mock(AgentApprovalService.class))
				.withBean(AiConfigurationGuard.class, () -> mock(AiConfigurationGuard.class)).run(ctx -> {
			assertNull(ctx.getStartupFailure());
			ctx.getBean(AgentAiService.class).execute("QA Search RAG Browser click https://example.test and publish to demo platform", trace(1));
			assertEquals(1, chatBodies.getFirst().path("tools").size());
			assertEquals("searchKnowledge", chatBodies.getFirst().path("tools").get(0).path("function").path("name").asText());
			assertEquals(0, embeddingCalls.get());
		});
	}

	@org.springframework.context.annotation.Configuration(proxyBeanMethods = false)
	static class ChatBuilder {
		@org.springframework.context.annotation.Bean ChatClient.Builder builder(ChatModel model) { return ChatClient.builder(model); }
	}

	@Test void oversizedFileAndMultipleChunksAreRejectedBeforeAnyHttp() {
		assertThrows(IllegalStateException.class, () -> budget.beginUpload(2049));
		var other = new RagQaBudget();
		try (var scope = other.beginUpload(1024)) { assertThrows(IllegalStateException.class, () -> other.checkChunks(2)); }
		assertEquals(0, embeddingCalls.get());
	}

	@Test void secondKnowledgeToolCallCannotReachTheDelegate() {
		var delegate = mock(org.springframework.ai.tool.ToolCallback.class);
		when(delegate.getToolDefinition()).thenReturn(org.springframework.ai.tool.definition.ToolDefinition.builder()
				.name("searchKnowledge").description("fake").inputSchema("{}").build());
		when(delegate.call(anyString())).thenReturn("17 days");
		try (var scope = budget.beginRun(1, "QA query")) {
			var guarded = budget.guardKnowledge(delegate); guarded.call("{}");
			assertThrows(IllegalStateException.class, () -> guarded.call("{}"));
		}
		verify(delegate, times(1)).call(anyString());
	}

	@ParameterizedTest @ValueSource(strings = {"multiply", "search", "readUrl", "openWebpage", "prepareBrowserAction", "prepareWriteAction"})
	void evenDirectCallbacksCannotExposeOtherTools(String name) {
		var delegate = mock(org.springframework.ai.tool.ToolCallback.class);
		when(delegate.getToolDefinition()).thenReturn(org.springframework.ai.tool.definition.ToolDefinition.builder()
				.name(name).description("fake").inputSchema("{}").build());
		assertThrows(IllegalStateException.class, () -> budget.guardKnowledge(delegate));
		verify(delegate, never()).call(anyString());
	}

	@ParameterizedTest @ValueSource(strings = {"path", "key", "model", "dimensions", "format", "inputs", "force-tool", "other-tool"})
	void badWireRequestNeverReachesEitherProvider(String invalid) throws Exception {
		try (var boundary = new RagQaHttpBoundary(budget, base + "/chat/v1", "local-chat-fake", "chat-fake",
				base + "/embedding/compatible-mode/v1", "local-embedding-fake")) {
			var client = new okhttp3.OkHttpClient.Builder().addInterceptor(boundary).build();
			try (var scope = budget.beginProbe()) {
				var body = json.createObjectNode(); body.put("model", invalid.equals("model") ? "wrong" : "text-embedding-v4");
				body.put("dimensions", invalid.equals("dimensions") ? 1024 : 1536);
				body.put("encoding_format", invalid.equals("format") ? "base64" : "float");
				var input = body.putArray("input"); input.add("fixture"); if (invalid.equals("inputs")) input.add("second");
				boolean chat = invalid.equals("force-tool") || invalid.equals("other-tool");
				String path = chat ? "/chat/v1/chat/completions" : "/embedding/compatible-mode/v1/embeddings";
				if (chat) {
					body.put("model", "chat-fake"); body.put("max_tokens", 256);
					if (invalid.equals("force-tool")) body.put("tool_choice", "required");
					else { var tool = body.putArray("tools").addObject(); tool.put("type", "function"); tool.putObject("function").put("name", "multiply"); }
				}
				var request = new okhttp3.Request.Builder().url(base + (invalid.equals("path") ? "/redirect" : path))
						.header("Authorization", "Bearer " + (invalid.equals("key") ? "wrong-fake" : chat ? "local-chat-fake" : "local-embedding-fake"))
						.post(okhttp3.RequestBody.create(body.toString(), okhttp3.MediaType.get("application/json"))).build();
				assertThrows(java.io.IOException.class, () -> client.newCall(request).execute());
			}
			finally { client.dispatcher().executorService().shutdown(); client.connectionPool().evictAll(); }
		}
		assertEquals(0, embeddingCalls.get()); assertEquals(0, chatCalls.get());
	}

	@Test void concurrentReservationsNeverExceedTheProcessLimits() throws Exception {
		var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
		var ready = new java.util.concurrent.CountDownLatch(2);
		var start = new java.util.concurrent.CountDownLatch(1);
		try {
			var jobs = List.of(1L, 2L).stream().map(id -> pool.submit(() -> {
				try (var scope = budget.beginRun(id, "QA concurrent")) {
					ready.countDown(); assertTrue(start.await(5, java.util.concurrent.TimeUnit.SECONDS));
					for (int i = 0; i < 2; i++) { budget.applicationAttempt(RagQaBudget.Kind.CHAT); budget.httpAttempt(RagQaBudget.Kind.CHAT); }
					scope.succeeded();
				}
				return true;
			})).toList();
			assertTrue(ready.await(5, java.util.concurrent.TimeUnit.SECONDS)); start.countDown();
			for (var job : jobs) assertTrue(job.get(10, java.util.concurrent.TimeUnit.SECONDS));
			assertEquals(4, budget.snapshot().chatHttpAttempts()); assertEquals(2, budget.snapshot().runs());
			assertThrows(IllegalStateException.class, () -> budget.beginRun(3, "QA third"));
		} finally { start.countDown(); pool.shutdownNow(); }
	}

	@Test void transportDoesNotFollowRedirectsOrHideRetries() {
		context().run(ctx -> {
			var transport = (okhttp3.OkHttpClient) org.springframework.test.util.ReflectionTestUtils.getField(ctx.getBean(RagQaHttpBoundary.class), "transport");
			assertNotNull(transport); assertFalse(transport.retryOnConnectionFailure());
			assertFalse(transport.followRedirects()); assertFalse(transport.followSslRedirects());
			assertEquals(60_000, transport.callTimeoutMillis()); assertEquals(10_000, transport.connectTimeoutMillis());
		});
	}

	@Test void nonQaRunAndReenteringExistingRunAreRejected() {
		assertThrows(IllegalStateException.class, () -> budget.beginRun(1, "ordinary business task"));
		var other = new RagQaBudget();
		try (var scope = other.beginRun(1, "QA task")) { scope.succeeded(); }
		assertThrows(IllegalStateException.class, () -> other.beginRun(1, "QA task"));
	}

	private ApplicationContextRunner context() {
		var boundary = new RagQaHttpBoundary(budget, base + "/chat/v1", "local-chat-fake", "chat-fake",
				base + "/embedding/compatible-mode/v1", "local-embedding-fake");
		return new ApplicationContextRunner()
				.withConfiguration(AutoConfigurations.of(OpenAiEmbeddingAutoConfiguration.class, OpenAiChatAutoConfiguration.class))
				.withUserConfiguration(EmbeddingCompatibilityConfiguration.class)
				.withBean(RagQaBudget.class, () -> budget)
				.withBean(RagQaHttpBoundary.class, () -> boundary)
				.withBean(OpenAiHttpClientBuilderCustomizer.class,
						() -> builder -> builder.interceptor(boundary))
				.withBean(ToolCallingManager.class, () -> ToolCallingManager.builder().build())
				.withPropertyValues("spring.ai.openai.api-key=local-chat-fake", "spring.ai.openai.base-url=" + base + "/chat/v1",
						"spring.ai.openai.chat.model=chat-fake", "spring.ai.openai.chat.max-tokens=256", "spring.ai.openai.chat.max-retries=0",
						"spring.ai.openai.embedding.base-url=" + base + "/embedding/compatible-mode/v1",
						"spring.ai.openai.embedding.api-key=local-embedding-fake", "spring.ai.openai.embedding.model=text-embedding-v4",
						"spring.ai.openai.embedding.dimensions=1536", "spring.ai.openai.embedding.encoding-format=float",
						"spring.ai.openai.embedding.max-retries=0", "spring.ai.openai.embedding.timeout=5s");
	}

	private AgentAiService service(org.springframework.context.ApplicationContext ctx, KnowledgeSearchService knowledge) {
		var advisor = ToolCallingAdvisor.builder().toolCallingManager(new RagQaToolCallingManager(
				ToolCallingManager.builder().maxCallsPerTool(1).maxTotalToolCalls(1).build(), budget)).build();
		return new AgentAiService(ChatClient.builder(ctx.getBean(ChatModel.class)).defaultAdvisors(advisor),
				mock(SearchService.class), mock(UrlReaderService.class), knowledge, mock(BrowserService.class),
				mock(AgentApprovalService.class), mock(AiConfigurationGuard.class), null, budget);
	}
	private AgentToolTraceRecorder trace(long id) {
		return new AgentToolTraceRecorder(id, mock(AgentStepService.class), mock(RunHeartbeatService.class), 3, () -> { });
	}
	private String answer() {
		return "{\"id\":\"fake\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"chat-fake\","
				+ "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"17 days. Sources: QA-CIP-482.txt\"},\"finish_reason\":\"stop\"}]}";
	}
	private String toolReply() {
		return "{\"id\":\"fake\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"chat-fake\","
				+ "\"choices\":[{\"index\":0,\"finish_reason\":\"tool_calls\",\"message\":{\"role\":\"assistant\",\"content\":null,"
				+ "\"tool_calls\":[{\"id\":\"knowledge\",\"type\":\"function\",\"function\":{\"name\":\"searchKnowledge\","
				+ "\"arguments\":\"{\\\"query\\\":\\\"CIP-482 retention\\\"}\"}}]}}]}";
	}
}
