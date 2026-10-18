package com.agentflow.backend.ai.qa;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.io.IOException;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;
import java.util.zip.GZIPOutputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration;
import org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.http.okhttp.OpenAiHttpClientBuilderCustomizer;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.PropertiesLoaderUtils;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.test.util.ReflectionTestUtils;

import com.agentflow.backend.ai.browser.BrowserService;
import com.agentflow.backend.ai.service.AgentAiService;
import com.agentflow.backend.ai.service.AiConfigurationGuard;
import com.agentflow.backend.ai.service.AiFailureMessages;
import com.agentflow.backend.ai.trace.AgentToolTraceRecorder;
import com.agentflow.backend.ai.tool.CurrentTimeTool;
import com.agentflow.backend.ai.tool.ToolUsageRecorder;
import com.agentflow.backend.ai.web.UrlReaderService;
import com.agentflow.backend.ai.web.search.SearchService;
import com.agentflow.backend.approval.service.AgentApprovalService;
import com.agentflow.backend.knowledge.service.KnowledgeSearchService;
import com.agentflow.backend.run.service.RunHeartbeatService;
import com.agentflow.backend.step.service.AgentStepService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

/** Real Spring AI + installed SDK + loopback Fake Provider. No ConfigData/.env/DB/MQ. */
class BoundedQaTests {

	private static final ObjectMapper JSON = new ObjectMapper();
	private HttpServer server;
	private final AtomicInteger requests = new AtomicInteger();
	private final List<JsonNode> bodies = new CopyOnWriteArrayList<>();
	private IntFunction<Reply> reply = ignored -> answer("A local fake answer", true);
	private String baseUrl;

	@BeforeEach void startFakeProvider() throws IOException {
		server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/", exchange -> {
			int sequence = requests.incrementAndGet();
			bodies.add(JSON.readTree(exchange.getRequestBody().readAllBytes()));
			Reply response = reply.apply(sequence);
			if (response.status() == 0) { exchange.close(); return; }
			exchange.getResponseHeaders().add("Content-Type", "application/json");
			if (response.status() == 503) exchange.getResponseHeaders().add("Retry-After", "0");
			if (response.status() == 302) exchange.getResponseHeaders().add("Location", baseUrl + "/redirect-target");
			byte[] bytes = response.body().getBytes(StandardCharsets.UTF_8);
			if (response.gzip()) {
				var compressed = new ByteArrayOutputStream();
				try (var gzip = new GZIPOutputStream(compressed)) { gzip.write(bytes); }
				bytes = compressed.toByteArray();
				exchange.getResponseHeaders().add("Content-Encoding", "gzip");
			}
			exchange.sendResponseHeaders(response.status(), bytes.length);
			try (var output = exchange.getResponseBody()) { output.write(bytes); }
			exchange.close();
		});
		server.start();
		baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
	}

	@AfterEach void stopFakeProvider() { server.stop(0); }

	@Test void thirdHttpRequestInOneRunIsRejectedBeforeItReachesTheProvider() {
		context(true).run(ctx -> {
			assertNull(ctx.getStartupFailure());
			var budget = ctx.getBean(QaModelBudget.class);
			var model = ctx.getBean(ChatModel.class);
			try (var scope = budget.begin(1L)) {
				model.call(new Prompt("first"));
				model.call(new Prompt("second"));
				var failure = assertThrows(RuntimeException.class, () -> model.call(new Prompt("third")));
				assertTrue(AiFailureMessages.describeProviderFailure(failure).contains("limit"));
			}
			assertEquals(2, requests.get());
			assertEquals(2, budget.snapshot(1).httpAttempts().size());
			assertEquals(256, bodies.getFirst().path("max_tokens").asInt());
			assertFalse(bodies.getFirst().has("max_completion_tokens"));
		});
	}

	@Test void twoRunsShareFourHttpAttemptsAndAThirdRunCannotResetTheSession() {
		context(true).run(ctx -> {
			var budget = ctx.getBean(QaModelBudget.class);
			for (long runId : List.of(1L, 2L)) {
				try (var scope = budget.begin(runId)) {
					ctx.getBean(ChatModel.class).call(new Prompt("first"));
					ctx.getBean(ChatModel.class).call(new Prompt("second"));
					scope.succeeded();
				}
			}
			assertThrows(IllegalStateException.class, () -> budget.begin(3L));
			assertThrows(IllegalStateException.class, () -> budget.begin(1L));
			assertEquals(4, requests.get());
			assertEquals(4, budget.snapshot(2).sessionHttpAttempts());
		});
	}

	@Test void onlyCalculatorIsAdvertisedEvenForSearchRagBrowserAndWritePrompts() {
		context(true).run(ctx -> {
			var result = service(ctx, true).execute(
					"Search latest news and internal knowledge; click https://example.test and publish to demo platform", trace(1));
			assertEquals("A local fake answer", result.resultText());
			Set<String> names = new java.util.HashSet<>();
			bodies.getFirst().path("tools").forEach(tool -> names.add(tool.path("function").path("name").asText()));
			assertEquals(QaModelBudget.CALCULATOR_METHODS, names);
			assertFalse(bodies.getFirst().has("tool_choice"));
		});
	}

	@Test void calculatorActuallyExecutesOnceAndProviderUsageIsCapturedPerExchange() {
		reply = sequence -> sequence == 1 ? calculator() : answer("827115", true);
		context(true).run(ctx -> {
			var result = service(ctx, true).execute("12345 times 67", trace(1));
			assertEquals("827115", result.resultText());
			assertEquals(List.of("CalculatorTool"), result.usedTools());
			assertTrue(result.toolUsageDetails().getFirst().contains("result=827115.0"));
			var stats = ctx.getBean(QaModelBudget.class).snapshot(1);
			assertEquals(2, stats.applicationAttempts());
			assertEquals(2, stats.httpAttempts().size());
			assertEquals(1, stats.toolAttempts());
			assertEquals(1, stats.completedTools());
			assertEquals(10L, stats.httpAttempts().get(1).inputTokens());
			assertEquals(3L, stats.httpAttempts().get(1).outputTokens());
			assertTrue(stats.success());
			assertTrue(stats.finished());
			assertTrue(stats.aiElapsedMillis() >= 0);
			assertEquals("tool", bodies.get(1).path("messages").get(bodies.get(1).path("messages").size() - 1).path("role").asText());
		});
	}

	@Test void repeatedToolCallsDoNotExecuteCalculatorTwiceOrSendAThirdRequest() {
		reply = ignored -> calculator();
		context(true).run(ctx -> {
			assertThrows(RuntimeException.class, () -> service(ctx, true).execute("calculate repeatedly", trace(1)));
			assertEquals(2, requests.get());
			assertEquals(1, ctx.getBean(QaModelBudget.class).snapshot(1).completedTools());
		});
	}

	@Test void providerErrorsIncluding503RetryAfterZeroAreNotRetried() {
		for (int status : List.of(400, 401, 402, 429, 503)) {
			int before = requests.get();
			reply = ignored -> new Reply(status, "{\"error\":{\"message\":\"fake private provider body\"}}");
			context(true).run(ctx -> {
				var budget = ctx.getBean(QaModelBudget.class);
				try (var scope = budget.begin(1L)) {
					var failure = assertThrows(RuntimeException.class, () -> ctx.getBean(ChatModel.class).call(new Prompt("fail")));
					assertEquals("QA LLM provider returned HTTP " + status + ".", AiFailureMessages.describeProviderFailure(failure));
					assertThrows(RuntimeException.class, () -> ctx.getBean(ChatModel.class).call(new Prompt("do not retry")));
				}
				assertEquals(before + 1, requests.get());
				assertEquals(status, budget.snapshot(1).httpAttempts().getFirst().status());
				assertFalse(budget.snapshot(1).httpAttempts().getFirst().success());
			});
		}
	}

	@Test void connectionClosedWithoutAResponseIsNotRetried() {
		reply = ignored -> new Reply(0, "");
		context(true).run(ctx -> {
			try (var scope = ctx.getBean(QaModelBudget.class).begin(1L)) {
				assertThrows(RuntimeException.class, () -> ctx.getBean(ChatModel.class).call(new Prompt("disconnect")));
			}
			assertEquals(1, requests.get());
		});
	}

	@Test void redirectsAreRejectedWithoutFollowingTheTarget() {
		reply = ignored -> new Reply(302, "{}");
		context(true).run(ctx -> {
			try (var scope = ctx.getBean(QaModelBudget.class).begin(1L)) {
				assertThrows(RuntimeException.class, () -> ctx.getBean(ChatModel.class).call(new Prompt("redirect")));
			}
			assertEquals(1, requests.get());
		});
	}

	@Test void embeddingAndUnscopedModelCallsAreBlockedBeforeAnyHttpRequest() {
		context(true).run(ctx -> {
			assertThrows(RuntimeException.class, () -> ctx.getBean(ChatModel.class).call(new Prompt("no Run scope")));
			try (var scope = ctx.getBean(QaModelBudget.class).begin(1L)) {
				assertThrows(RuntimeException.class, () -> ctx.getBean(EmbeddingModel.class).embed("no embedding"));
			}
			assertEquals(0, requests.get());
		});
	}

	@Test void callOptionsCannotRaiseTokenLimitOrForceToolSelection() {
		context(true).run(ctx -> {
			try (var scope = ctx.getBean(QaModelBudget.class).begin(1L)) {
				assertThrows(RuntimeException.class, () -> ctx.getBean(ChatModel.class).call(new Prompt("too many tokens",
						OpenAiChatOptions.builder().maxTokens(257).build())));
			}
			assertEquals(0, requests.get());
		});
	}

	@Test void absentProviderUsageIsNotReplacedByAnEstimate() {
		reply = ignored -> answer("no usage", false);
		context(true).run(ctx -> {
			service(ctx, true).execute("answer directly", trace(1));
			var stats = ctx.getBean(QaModelBudget.class).snapshot(1);
			assertNull(stats.httpAttempts().getFirst().inputTokens());
			assertNull(stats.httpAttempts().getFirst().outputTokens());
		});
	}

	@Test void gzipResponseStillExposesReportedUsageWithoutConsumingTheSdkBody() {
		reply = ignored -> new Reply(200, answer("Full fake response", true).body(), true);
		context(true).run(ctx -> {
			var result = service(ctx, true).execute("Explain DI", trace(1));
			assertEquals("Full fake response", result.resultText());
			var attempt = ctx.getBean(QaModelBudget.class).snapshot(1).httpAttempts().getFirst();
			assertEquals(10L, attempt.inputTokens());
			assertEquals(3L, attempt.outputTokens());
			assertEquals(13L, attempt.totalTokens());
			assertEquals("stop", attempt.finishReason());
			assertEquals(13L, result.metadata().totalTokens());
			assertEquals(1, requests.get());
		});
	}

	@Test void twoGzipCalculatorExchangesStayWithinBudgetAndExposeActualUsage() throws Exception {
		var first = JSON.readTree(calculator().body());
		((com.fasterxml.jackson.databind.node.ObjectNode) first).set("usage",
				JSON.readTree("{\"prompt_tokens\":10,\"completion_tokens\":3,\"total_tokens\":13}"));
		reply = sequence -> new Reply(200, sequence == 1 ? first.toString() : answer("827115", true).body(), true);
		context(true).run(ctx -> {
			var result = service(ctx, true).execute("12345 times 67", trace(1));
			assertEquals("827115", result.resultText());
			assertEquals(List.of("CalculatorTool"), result.usedTools());
			assertTrue(result.toolUsageDetails().getFirst().contains("result=827115.0"));
			assertEquals("stop", result.metadata().finishReason());
			assertEquals("run_http", result.metadata().usageScope());
			assertEquals(20L, result.metadata().inputTokens());
			assertEquals(6L, result.metadata().outputTokens());
			assertEquals(26L, result.metadata().totalTokens());
			var stats = ctx.getBean(QaModelBudget.class).snapshot(1);
			assertEquals("tool_calls", stats.httpAttempts().getFirst().finishReason());
			assertEquals(2, requests.get());
			assertEquals(2, stats.applicationAttempts());
			assertEquals(2, stats.httpAttempts().size());
			assertEquals(1, stats.completedTools());
		});
	}

	@Test void lengthResponseKeepsPartialTextAndAWarningWithoutAutomaticallyContinuing() {
		reply = ignored -> new Reply(200, answer("public Greeting", true).body().replace("\"stop\"", "\"length\""), true);
		context(true).run(ctx -> {
			var result = service(ctx, true).execute("Explain DI", trace(1));
			assertEquals("public Greeting", result.resultText());
			assertEquals("length", result.metadata().finishReason());
			assertTrue(result.metadata().diagnosticSummary().contains("answer may be incomplete"));
			assertEquals(1, requests.get());
			assertEquals("length", ctx.getBean(QaModelBudget.class).snapshot(1).httpAttempts().getFirst().finishReason());
		});
	}

	@Test void missingUsageOnOneToolRoundMakesRunWideUsageUnavailable() {
		reply = sequence -> sequence == 1 ? calculator() : answer("827115", true);
		context(true).run(ctx -> {
			var result = service(ctx, true).execute("12345 times 67", trace(1));
			assertEquals("827115", result.resultText());
			assertNull(result.metadata().inputTokens());
			assertNull(result.metadata().totalTokens(), "Do not pass off the final round's 13 tokens as the Run total");
			assertEquals(2, requests.get());
		});
	}

	@Test void oversizedDecodedPreviewIsBoundedAndLeavesTheSdkResponseIntact() {
		reply = ignored -> new Reply(200, "{\"padding\":\"" + "x".repeat(70_000) + "\","
				+ answer("Intact answer", true).body().substring(1), true);
		context(true).run(ctx -> {
			var result = service(ctx, true).execute("QA response", trace(1));
			assertEquals("Intact answer", result.resultText());
			assertNull(ctx.getBean(QaModelBudget.class).snapshot(1).httpAttempts().getFirst().totalTokens());
			assertEquals(13L, result.metadata().totalTokens(), "Single-exchange native SDK usage is still reported");
			assertEquals(1, requests.get());
		});
	}

	@Test void missingFinishReasonRejectedBySdkDoesNotInventStopOrRetry() {
		reply = ignored -> new Reply(200, answer("QA", true).body().replace(",\"finish_reason\":\"stop\"", ""));
		context(true).run(ctx -> {
			assertThrows(RuntimeException.class, () -> service(ctx, true).execute("QA", trace(1)));
			assertEquals(1, requests.get());
			assertEquals("unavailable", ctx.getBean(QaModelBudget.class).snapshot(1).httpAttempts().getFirst().finishReason());
		});
	}

	@Test void concurrentRunsCannotOverspendTheProcessSession() {
		context(true).run(ctx -> {
			var budget = ctx.getBean(QaModelBudget.class);
			var barrier = new java.util.concurrent.CyclicBarrier(2);
			try (var executor = java.util.concurrent.Executors.newFixedThreadPool(2)) {
				var futures = List.of(1L, 2L).stream().map(id -> executor.submit(() -> {
					try (var scope = budget.begin(id)) {
						barrier.await(10, java.util.concurrent.TimeUnit.SECONDS);
						ctx.getBean(ChatModel.class).call(new Prompt("first"));
						ctx.getBean(ChatModel.class).call(new Prompt("second"));
						scope.succeeded();
					}
					return true;
				})).toList();
				for (var future : futures) assertTrue(future.get(15, java.util.concurrent.TimeUnit.SECONDS));
			}
			assertEquals(4, requests.get());
			assertEquals(4, budget.snapshot(2).sessionHttpAttempts());
			assertThrows(IllegalStateException.class, () -> budget.begin(3L));
		});
	}

	@Test void aDifferentChatClientCannotAdvertiseToolsOutsideTheQaWhitelist() {
		context(true).run(ctx -> {
			try (var scope = ctx.getBean(QaModelBudget.class).begin(1L)) {
				assertThrows(RuntimeException.class, () -> ChatClient.builder(ctx.getBean(ChatModel.class)).build()
						.prompt().user("time").tools(new CurrentTimeTool(new ToolUsageRecorder())).call().content());
			}
			assertEquals(0, requests.get());
		});
	}

	@Test void forcedToolSelectionIsRejectedRatherThanClaimedAsAutonomousCalling() {
		context(true).run(ctx -> {
			try (var scope = ctx.getBean(QaModelBudget.class).begin(1L)) {
				assertThrows(RuntimeException.class, () -> ctx.getBean(ChatModel.class).call(new Prompt("force",
						OpenAiChatOptions.builder().toolChoice("required").build())));
			}
			assertEquals(0, requests.get());
		});
	}

	@Test void streamingIsNotAnUncountedAlternativeModelPath() {
		context(true).run(ctx -> {
			try (var scope = ctx.getBean(QaModelBudget.class).begin(1L)) {
				assertThrows(RuntimeException.class, () -> ctx.getBean(ChatModel.class).stream(new Prompt("stream"))
						.collectList().block(java.time.Duration.ofSeconds(5)));
			}
			assertEquals(0, requests.get());
		});
	}

	@Test void normalModeHasNoQaBeansAndRetainsOriginalToolsAndRequestOptions() {
		context(false).run(ctx -> {
			assertFalse(ctx.containsBean("qaModelBudget"));
			assertTrue(ctx.getBeansOfType(OpenAiHttpClientBuilderCustomizer.class).isEmpty());
			service(ctx, false).execute("Explain Java", trace(1));
			assertTrue(bodies.getFirst().path("tools").size() > 4);
			assertFalse(bodies.getFirst().has("max_tokens"));
		});
	}

	@Test void unsafeQaStartupOverridesAreRejectedBeforeModelUse() {
		for (String override : List.of("spring.ai.openai.chat.max-retries=1", "spring.ai.openai.chat.timeout=61s",
				"spring.ai.openai.chat.max-tokens=257", "spring.ai.openai.chat.tool-choice=required")) {
			context(true).withPropertyValues(override).run(ctx -> assertNotNull(ctx.getStartupFailure()));
		}
		assertEquals(0, requests.get());
	}

	@Test void theActualQaTransportDisablesHiddenRetriesAndBoundsAllTimeouts() {
		context(true).run(ctx -> {
			var transport = (okhttp3.OkHttpClient) ReflectionTestUtils.getField(ctx.getBean(QaModelHttpBoundary.class), "transport");
			assertNotNull(transport);
			assertFalse(transport.retryOnConnectionFailure());
			assertFalse(transport.followRedirects());
			assertFalse(transport.followSslRedirects());
			assertEquals(60_000, transport.callTimeoutMillis());
			assertEquals(60_000, transport.readTimeoutMillis());
			assertEquals(60_000, transport.writeTimeoutMillis());
			assertEquals(10_000, transport.connectTimeoutMillis());
			assertEquals(List.of(okhttp3.Protocol.HTTP_1_1), transport.protocols());
		});
	}

	@Test void springCanWireTheServiceWithAndWithoutTheOptionalQaBudget() {
		for (boolean qa : List.of(false, true)) {
			context(qa).withUserConfiguration(AgentAiService.class, ChatClientTestConfiguration.class)
					.withBean(SearchService.class, () -> mock(SearchService.class))
					.withBean(UrlReaderService.class, () -> mock(UrlReaderService.class))
					.withBean(KnowledgeSearchService.class, () -> mock(KnowledgeSearchService.class))
					.withBean(BrowserService.class, () -> mock(BrowserService.class))
					.withBean(AgentApprovalService.class, () -> mock(AgentApprovalService.class))
					.withBean(AiConfigurationGuard.class, () -> mock(AiConfigurationGuard.class))
					.run(ctx -> {
						assertNull(ctx.getStartupFailure());
						assertEquals("A local fake answer", ctx.getBean(AgentAiService.class).execute("Explain Java", trace(1)).resultText());
					});
		}
		assertEquals(2, requests.get());
	}

	@Configuration(proxyBeanMethods = false)
	static class ChatClientTestConfiguration {
		@Bean ChatClient.Builder chatClientBuilder(ChatModel model) { return ChatClient.builder(model); }
	}

	private ApplicationContextRunner context(boolean qa) {
		var runner = new ApplicationContextRunner()
				.withConfiguration(AutoConfigurations.of(OpenAiChatAutoConfiguration.class, OpenAiEmbeddingAutoConfiguration.class))
				.withUserConfiguration(BoundedQaConfiguration.class)
				.withBean(ToolCallingManager.class, () -> ToolCallingManager.builder().build())
				.withPropertyValues("spring.ai.openai.api-key=local-fake-placeholder", "spring.ai.openai.base-url=" + baseUrl,
						"spring.ai.openai.chat.model=qa-fake", "spring.ai.openai.chat.max-retries=0");
		if (qa) {
			try {
				var defaults = PropertiesLoaderUtils.loadProperties(new ClassPathResource("application-bounded-qa.properties"));
				runner = runner.withPropertyValues(defaults.stringPropertyNames().stream()
						.map(key -> key + "=" + defaults.getProperty(key)).toArray(String[]::new));
			}
			catch (IOException missingProfile) { throw new IllegalStateException(missingProfile); }
			runner = runner.withPropertyValues("spring.profiles.active=bounded-qa");
		}
		return runner;
	}

	private AgentAiService service(org.springframework.context.ApplicationContext ctx, boolean qa) {
		var advisor = ToolCallingAdvisor.builder().toolCallingManager(ToolCallingManager.builder().build()).build();
		return new AgentAiService(ChatClient.builder(ctx.getBean(ChatModel.class)).defaultAdvisors(advisor),
				mock(SearchService.class), mock(UrlReaderService.class), mock(KnowledgeSearchService.class), mock(BrowserService.class),
				mock(AgentApprovalService.class), mock(AiConfigurationGuard.class), qa ? ctx.getBean(QaModelBudget.class) : null);
	}

	private AgentToolTraceRecorder trace(long id) {
		return new AgentToolTraceRecorder(id, mock(AgentStepService.class), mock(RunHeartbeatService.class), 3, () -> { });
	}

	private static Reply answer(String text, boolean usage) {
		return new Reply(200, "{\"id\":\"fake\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"qa-fake\","
				+ "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"" + text
				+ "\"},\"finish_reason\":\"stop\"}]"
				+ (usage ? ",\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":3,\"total_tokens\":13}" : "") + "}");
	}

	private static Reply calculator() {
		return new Reply(200, "{\"id\":\"fake\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"qa-fake\","
				+ "\"choices\":[{\"index\":0,\"finish_reason\":\"tool_calls\",\"message\":{\"role\":\"assistant\",\"content\":null,"
				+ "\"tool_calls\":[{\"id\":\"calculate\",\"type\":\"function\",\"function\":{\"name\":\"multiply\","
				+ "\"arguments\":\"{\\\"left\\\":12345,\\\"right\\\":67}\"}}]}}]}");
	}

	private record Reply(int status, String body, boolean gzip) {
		Reply(int status, String body) { this(status, body, false); }
	}
}
