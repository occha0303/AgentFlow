package com.agentflow.backend.ai.qa;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.agentflow.backend.ai.service.AgentAiService;
import com.agentflow.backend.ai.service.AiConfigurationGuard;
import com.agentflow.backend.ai.trace.AgentToolTraceRecorder;
import com.agentflow.backend.knowledge.config.EmbeddingCompatibilityConfiguration;
import com.agentflow.backend.knowledge.model.KnowledgeResult;
import com.agentflow.backend.knowledge.service.KnowledgeSearchService;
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

/** Offline QA only. Loopback Fake Provider, explicit partial context, no ConfigData/.env/DB/MQ. */
class KnowledgeParallelCallingQaTests {
    private final ObjectMapper json = new ObjectMapper();
    private RagQaBudget budget = new RagQaBudget();
    private final AtomicInteger chats = new AtomicInteger(), embeddings = new AtomicInteger();
    private final List<JsonNode> bodies = new CopyOnWriteArrayList<>();
    private final List<String> paths = new CopyOnWriteArrayList<>();
    private HttpServer server;
    private String base;
    private int status = 200;
    private boolean toolsFirst, toolsAgain, twoAtOnce;
    private int firstToolCount = 1;
    private String invalidFirstArguments;
    private boolean blankAnswer;
    private String firstUsage, finalUsage;
    private boolean gzip;

    @BeforeEach void startFakeProvider() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            paths.add(path);
            JsonNode request = json.readTree(exchange.getRequestBody().readAllBytes());
            String response;
            if (path.equals("/embedding/compatible-mode/v1/embeddings")) {
                embeddings.incrementAndGet();
                var root = json.createObjectNode(); root.put("object", "list"); root.put("model", "text-embedding-v4");
                root.putObject("usage").put("total_tokens", 10);
                var row = root.putArray("data").addObject(); row.put("object", "embedding"); row.put("index", 0);
                var vector = row.putArray("embedding"); for (int i = 0; i < 1536; i++) vector.add(0.01);
                response = root.toString();
            } else {
                int number = chats.incrementAndGet(); bodies.add(request);
                response = (toolsFirst && number == 1) || (toolsAgain && number == 2)
                        ? toolReply(number, number == 1 ? (twoAtOnce ? 2 : firstToolCount) : 1) : answer();
            }
            if (status != 200) response = "{\"error\":{\"message\":\"offline fake failure\",\"type\":\"server_error\"}}";
            if (status == 503) exchange.getResponseHeaders().set("Retry-After", "0");
            if (!path.endsWith("/embeddings") && status == 200) {
                var root = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(response);
                String usage = chats.get() == 1 ? firstUsage : finalUsage;
                if (usage != null) root.set("usage", json.readTree(usage));
                response = root.toString();
            }
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            if (gzip) {
                var compressed = new java.io.ByteArrayOutputStream();
                try (var output = new java.util.zip.GZIPOutputStream(compressed)) { output.write(bytes); }
                bytes = compressed.toByteArray();
                exchange.getResponseHeaders().set("Content-Encoding", "gzip");
            }
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            try (var output = exchange.getResponseBody()) { output.write(bytes); }
            exchange.close();
        });
        server.start(); base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach void stopFakeProvider() { if (server != null) server.stop(0); }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void boundOptionReachesActualSdkHttpJsonAsBoolean(boolean parallel) {
        context(parallel).run(ctx -> {
            assertNull(ctx.getStartupFailure());
            assertEquals(parallel, ctx.getBean(OpenAiChatProperties.class).getParallelToolCalls());
            try (var scope = budget.beginRun(1, "QA serialization")) {
                ctx.getBean(ChatModel.class).call(new Prompt("QA offline hello")); scope.succeeded();
            }
            assertEquals(1, chats.get());
            var field = bodies.getFirst().path("parallel_tool_calls");
            assertTrue(field.isBoolean()); assertEquals(parallel, field.booleanValue());
            assertFalse(bodies.getFirst().has("tool_choice"));
            assertEquals(List.of("/chat/v1/chat/completions"), paths);
            assertEquals(0, embeddings.get());
        });
    }

    @Test void normalDefaultsRemainUnchangedWhenNoParallelOptionIsSet() {
        context(null).run(ctx -> {
            assertNull(ctx.getStartupFailure());
            assertNull(ctx.getBean(OpenAiChatProperties.class).getParallelToolCalls());
            try (var scope = budget.beginRun(1, "QA baseline")) {
                ctx.getBean(ChatModel.class).call(new Prompt("QA offline hello")); scope.succeeded();
            }
            assertFalse(bodies.getFirst().has("parallel_tool_calls"));
            assertFalse(bodies.getFirst().has("tool_choice"));
            assertEquals(1, budget.snapshot().chatHttpAttempts());
        });
    }

    @Test void falseSurvivesActualAgentTwoRoundToolLoopWithoutForcingToolChoice() {
        toolsFirst = true;
        context(false).run(ctx -> {
            var knowledge = fakeKnowledge(ctx.getBean(EmbeddingModel.class));
            var result = agent(ctx.getBean(ChatModel.class), knowledge).execute("QA 系统运行日志需要保存多长时间？", trace());
            assertEquals("日志保存 17 天。Sources: AgentFlow-QA-CIP-482.txt", result.resultText());
            assertEquals(List.of("KnowledgeSearchTool"), result.usedTools());
            assertTrue(result.toolUsageDetails().containsAll(List.of("RAG query: 系统运行日志保存期限", "RAG sources: AgentFlow-QA-CIP-482.txt")));
            assertEquals("RAG QA tools: executed=1, skipped=0, failed=0", result.toolUsageDetails().getFirst());
            assertEquals(2, chats.get()); assertEquals(1, embeddings.get());
            assertEquals(2, budget.snapshot().chatHttpAttempts()); assertEquals(1, budget.snapshot().embeddingHttpAttempts());
            verify(knowledge, times(1)).search("系统运行日志保存期限");
            for (var body : bodies) assertSerialAutomaticKnowledge(body);
            var history = bodies.getLast().path("messages");
            var tool = java.util.stream.StreamSupport.stream(history.spliterator(), false)
                    .filter(m -> "tool".equals(m.path("role").asText())).findFirst().orElseThrow();
            assertEquals("call-1-0", tool.path("tool_call_id").asText());
            assertTrue(tool.path("content").asText().contains("运行日志保留期限：17 天"));
            assertTrue(tool.path("content").asText().contains("AgentFlow-QA-CIP-482.txt"));
            assertEquals(List.of("/chat/v1/chat/completions", "/embedding/compatible-mode/v1/embeddings", "/chat/v1/chat/completions"), paths);
            assertFalse(budget.snapshot().stopped());
        });
    }

    @Test void falseDoesNotPreventASecondRoundToolRequestButBudgetBlocksItsExecution() {
        toolsFirst = true; toolsAgain = true;
        context(false).run(ctx -> {
            var knowledge = fakeKnowledge(ctx.getBean(EmbeddingModel.class));
            assertThrows(RuntimeException.class, () -> agent(ctx.getBean(ChatModel.class), knowledge)
                    .execute("QA sequential requests", trace()));
            assertEquals(2, chats.get()); assertEquals(1, embeddings.get());
            verify(knowledge, times(1)).search(anyString());
            for (var body : bodies) assertSerialAutomaticKnowledge(body);
            assertTrue(budget.snapshot().stopped());
            assertThrows(RuntimeException.class, () -> ctx.getBean(ChatModel.class).call(new Prompt("do not send")));
            assertEquals(2, chats.get()); assertEquals(1, embeddings.get());
        });
    }

    @Test void providerIgnoringFalsePreservesBothIdsAndExecutesOnlyOneEmbedding() {
        toolsFirst = true; twoAtOnce = true;
        context(false).run(ctx -> {
            var knowledge = fakeKnowledge(ctx.getBean(EmbeddingModel.class));
            var result = agent(ctx.getBean(ChatModel.class), knowledge).execute("QA provider ignores parallel flag", trace());
            assertTrue(result.resultText().contains("17 天"));
            assertEquals("RAG QA tools: executed=1, skipped=1, failed=0", result.toolUsageDetails().getFirst());
            assertEquals(2, chats.get()); assertEquals(1, embeddings.get());
            verify(knowledge, times(1)).search(anyString());
            assertSerialAutomaticKnowledge(bodies.getFirst());
            assertEquals(2, budget.snapshot().chatHttpAttempts()); assertEquals(1, budget.snapshot().embeddingHttpAttempts());
            var responses = java.util.stream.StreamSupport.stream(bodies.getLast().path("messages").spliterator(), false)
                    .filter(m -> "tool".equals(m.path("role").asText())).toList();
            assertEquals(List.of("call-1-0", "call-1-1"), responses.stream().map(m -> m.path("tool_call_id").asText()).toList());
            assertTrue(responses.get(1).path("content").asText().contains("BUDGET_EXCEEDED"));
            assertFalse(budget.snapshot().stopped());
        });
    }

    @Test void thirdChatAttemptIsBlockedEvenWithParallelDisabled() {
        context(false).run(ctx -> {
            try (var scope = budget.beginRun(1, "QA HTTP cap")) {
                var model = ctx.getBean(ChatModel.class);
                model.call(new Prompt("one")); model.call(new Prompt("two"));
                assertThrows(RuntimeException.class, () -> model.call(new Prompt("three")));
            }
            assertEquals(2, chats.get()); assertEquals(0, embeddings.get());
            assertTrue(budget.snapshot().stopped());
        });
    }

    @ParameterizedTest @ValueSource(ints = {3, 5})
    void largerBatchesKeepEveryIdButExecuteOnlyTheFirstValidCall(int count) {
        toolsFirst = true; firstToolCount = count;
        context(false).run(ctx -> {
            var knowledge = fakeKnowledge(ctx.getBean(EmbeddingModel.class));
            var result = agent(ctx.getBean(ChatModel.class), knowledge).execute("QA larger batch", trace());
            assertEquals(2, chats.get()); assertEquals(1, embeddings.get());
            verify(knowledge, times(1)).search("系统运行日志保存期限");
            assertEquals("RAG QA tools: executed=1, skipped=" + (count - 1) + ", failed=0", result.toolUsageDetails().getFirst());
            var messages = java.util.stream.StreamSupport.stream(bodies.getLast().path("messages").spliterator(), false).toList();
            var assistant = messages.stream().filter(m -> m.path("tool_calls").isArray()).findFirst().orElseThrow();
            var responses = messages.stream().filter(m -> "tool".equals(m.path("role").asText())).toList();
            assertEquals(count, assistant.path("tool_calls").size()); assertEquals(count, responses.size());
            for (int i = 0; i < count; i++) {
                assertEquals("call-1-" + i, responses.get(i).path("tool_call_id").asText());
                if (i > 0) {
                    var skip = json.readTree(responses.get(i).path("content").asText());
                    assertEquals("SKIPPED", skip.path("status").asText());
                    assertEquals("BUDGET_EXCEEDED", skip.path("reason").asText());
                    assertFalse(skip.path("executed").asBoolean(true));
                    assertFalse(skip.has("content")); assertFalse(skip.has("source"));
                }
            }
        });
    }

    @ParameterizedTest @ValueSource(strings = {"{}", "{\"query\":12}", "{\"query\":\" \"}",
            "{\"query\":\"first\",\"query\":\"duplicate\"}", "{\"query\":\"first\"} {}", "bad-json",
            "{\"query\":\"first\",\"extra\":true}"})
    void invalidFirstArgumentsAreSkippedAndSecondValidCallIsSelected(String invalid) {
        toolsFirst = true; twoAtOnce = true; invalidFirstArguments = invalid;
        context(false).run(ctx -> {
            var knowledge = fakeKnowledge(ctx.getBean(EmbeddingModel.class));
            var result = agent(ctx.getBean(ChatModel.class), knowledge).execute("QA invalid first call", trace());
            assertEquals(2, chats.get()); assertEquals(1, embeddings.get());
            verify(knowledge, times(1)).search("日志保留时长 归档 策略");
            assertTrue(result.toolUsageDetails().contains("RAG QA call call-1-0: SKIPPED/INVALID_ARGUMENTS"));
            assertTrue(result.toolUsageDetails().contains("RAG QA call call-1-1: EXECUTED/SUCCESS"));
        });
    }

    @Test void allInvalidArgumentsFailBeforeEmbeddingAndCannotProduceASuccessfulAnswer() {
        toolsFirst = true; invalidFirstArguments = "{}";
        context(false).run(ctx -> {
            var knowledge = fakeKnowledge(ctx.getBean(EmbeddingModel.class));
            assertThrows(RuntimeException.class, () -> agent(ctx.getBean(ChatModel.class), knowledge).execute("QA invalid arguments", trace()));
            assertEquals(1, chats.get()); assertEquals(0, embeddings.get()); verifyNoInteractions(knowledge);
            assertTrue(budget.snapshot().stopped());
            assertEquals("INVALID_ARGUMENTS", budget.toolDecisions(1).getFirst().reason());
        });
    }

    @Test void actualToolFailureStopsWithoutSecondChatOrFallbackAnswer() {
        toolsFirst = true; twoAtOnce = true;
        context(false).run(ctx -> {
            var knowledge = mock(KnowledgeSearchService.class);
            when(knowledge.search(anyString())).thenThrow(new IllegalStateException("offline retrieval failure"));
            assertThrows(RuntimeException.class, () -> agent(ctx.getBean(ChatModel.class), knowledge).execute("QA failing tool", trace()));
            assertEquals(1, chats.get()); assertEquals(0, embeddings.get()); verify(knowledge, times(1)).search(anyString());
            assertTrue(budget.toolDecisions(1).stream().anyMatch(d -> d.callId().equals("call-1-0") && d.status().equals("FAILED")));
            assertTrue(budget.toolDecisions(1).stream().anyMatch(d -> d.callId().equals("call-1-1") && d.status().equals("SKIPPED")));
        });
    }

    @Test void noToolCallsAreNotInventedAndUseNoEmbedding() {
        context(false).run(ctx -> {
            var knowledge = mock(KnowledgeSearchService.class);
            var result = agent(ctx.getBean(ChatModel.class), knowledge).execute("QA direct answer", trace());
            assertTrue(result.usedTools().isEmpty()); assertTrue(budget.toolDecisions(1).isEmpty());
            assertEquals(1, chats.get()); assertEquals(0, embeddings.get()); verifyNoInteractions(knowledge);
        });
    }

    @Test void emptyFinalAnswerIsAFailureWithoutAutomaticRetry() {
        toolsFirst = true; blankAnswer = true;
        context(false).run(ctx -> {
            var knowledge = fakeKnowledge(ctx.getBean(EmbeddingModel.class));
            assertThrows(RuntimeException.class, () -> agent(ctx.getBean(ChatModel.class), knowledge).execute("QA empty final", trace()));
            assertEquals(2, chats.get()); assertEquals(1, embeddings.get()); verify(knowledge, times(1)).search(anyString());
            assertTrue(budget.snapshot().stopped());
        });
    }

    @Test void provider503IsNotRetriedWhenParallelIsDisabled() {
        status = 503;
        context(false).run(ctx -> {
            try (var scope = budget.beginRun(1, "QA offline failure")) {
                assertThrows(RuntimeException.class, () -> ctx.getBean(ChatModel.class).call(new Prompt("one")));
            }
            assertEquals(1, chats.get()); assertEquals(0, embeddings.get());
            assertEquals(1, budget.snapshot().chatHttpAttempts()); assertTrue(budget.snapshot().stopped());
            assertEquals(503, budget.chatObservations(1).getFirst().status());
            assertNull(budget.chatObservations(1).getFirst().metadata().totalTokens());
        });
    }

    @ParameterizedTest @ValueSource(ints = {1, 2, 5})
    void actualHttpUsageSurvivesSingleAndMultipleToolCalls(int count) {
        toolsFirst = true; firstToolCount = count;
        firstUsage = "{\"prompt_tokens\":443,\"completion_tokens\":101,\"total_tokens\":544}";
        finalUsage = "{\"prompt_tokens\":668,\"completion_tokens\":57,\"total_tokens\":725}";
        context(false).run(ctx -> {
            var result = agent(ctx.getBean(ChatModel.class), fakeKnowledge(ctx.getBean(EmbeddingModel.class)))
                    .execute("QA metadata and source", trace());
            assertEquals(1111L, result.metadata().inputTokens());
            assertEquals(158L, result.metadata().outputTokens());
            assertEquals(1269L, result.metadata().totalTokens());
            assertEquals("run_http", result.metadata().usageScope()); assertEquals("stop", result.metadata().finishReason());
            var rounds = budget.chatObservations(1);
            assertEquals(2, rounds.size()); assertEquals(544L, rounds.getFirst().metadata().totalTokens());
            assertEquals("tool_calls", rounds.getFirst().metadata().finishReason());
            assertEquals(725L, rounds.getLast().metadata().totalTokens());
            assertTrue(rounds.stream().allMatch(r -> r.status() == 200));
            assertEquals(2, chats.get()); assertEquals(1, embeddings.get());
            assertEquals(count - 1, budget.toolDecisions(1).stream().filter(d -> d.status().equals("SKIPPED")).count());
            assertTrue(result.toolUsageDetails().contains("RAG sources: AgentFlow-QA-CIP-482.txt"));
        });
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void gzipAndPlainResponsesKeepSingleChatUsageWithoutUsingTools(boolean compressed) {
        gzip = compressed; firstUsage = "{\"prompt_tokens\":12,\"completion_tokens\":3,\"total_tokens\":15}";
        context(false).run(ctx -> {
            var result = agent(ctx.getBean(ChatModel.class), mock(KnowledgeSearchService.class)).execute("QA direct metadata", trace());
            assertEquals(15L, result.metadata().totalTokens()); assertEquals(12L, result.metadata().inputTokens());
            assertEquals(3L, result.metadata().outputTokens()); assertEquals(1, chats.get()); assertEquals(0, embeddings.get());
            assertEquals("run_http", result.metadata().usageScope());
        });
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void absentUsageInEitherRoundDoesNotBecomeAZeroOrAPartialTotal(boolean absentFirst) {
        toolsFirst = true;
        firstUsage = absentFirst ? null : "{\"prompt_tokens\":12,\"completion_tokens\":3,\"total_tokens\":15}";
        finalUsage = absentFirst ? "{\"prompt_tokens\":12,\"completion_tokens\":3,\"total_tokens\":15}" : null;
        context(false).run(ctx -> {
            var result = agent(ctx.getBean(ChatModel.class), fakeKnowledge(ctx.getBean(EmbeddingModel.class)))
                    .execute("QA missing metadata", trace());
            assertNull(result.metadata().inputTokens()); assertNull(result.metadata().outputTokens());
            assertNull(result.metadata().totalTokens()); assertEquals("stop", result.metadata().finishReason());
            assertEquals(2, budget.chatObservations(1).size());
            assertEquals(15L, budget.chatObservations(1).get(absentFirst ? 1 : 0).metadata().totalTokens());
            assertEquals(2, chats.get()); assertEquals(1, embeddings.get());
        });
    }

    @Test void gzipToolLoopAlsoKeepsBothRoundObservations() {
        toolsFirst = true; twoAtOnce = true; gzip = true;
        firstUsage = finalUsage = "{\"prompt_tokens\":20,\"completion_tokens\":5,\"total_tokens\":25}";
        context(false).run(ctx -> {
            var result = agent(ctx.getBean(ChatModel.class), fakeKnowledge(ctx.getBean(EmbeddingModel.class)))
                    .execute("QA gzip metadata", trace());
            assertEquals(50L, result.metadata().totalTokens()); assertEquals(2, chats.get()); assertEquals(1, embeddings.get());
        });
    }

    @Test void applicationAutoConfiguredBuilderUsesPrimaryQaManagerWithoutManualAdvisor() {
        toolsFirst = true; twoAtOnce = true;
        firstUsage = finalUsage = "{\"prompt_tokens\":20,\"completion_tokens\":5,\"total_tokens\":25}";
        context(false).withConfiguration(AutoConfigurations.of(
                org.springframework.ai.model.chat.client.autoconfigure.ChatClientAutoConfiguration.class))
                .withBean("ragQaToolCallingManager", ToolCallingManager.class,
                        () -> new com.agentflow.backend.ai.qa.BoundedRagQaConfiguration().ragQaToolCallingManager(budget),
                        definition -> definition.setPrimary(true))
                .run(ctx -> {
                    assertNull(ctx.getStartupFailure());
                    var service = new AgentAiService(ctx.getBean(ChatClient.Builder.class), null, null,
                            fakeKnowledge(ctx.getBean(EmbeddingModel.class)), null, null, mock(AiConfigurationGuard.class), null, budget);
                    var result = service.execute("QA real application builder wiring", trace());
                    assertTrue(ctx.getBean(ToolCallingManager.class) instanceof RagQaToolCallingManager);
                    assertEquals(50L, result.metadata().totalTokens());
                    assertEquals(2, chats.get()); assertEquals(1, embeddings.get());
                    assertTrue(result.toolUsageDetails().contains("RAG sources: AgentFlow-QA-CIP-482.txt"));
                    assertEquals(1, budget.toolDecisions(1).stream().filter(d -> d.status().equals("SKIPPED")).count());
                });
    }

    private void assertSerialAutomaticKnowledge(JsonNode body) {
        assertTrue(body.path("parallel_tool_calls").isBoolean()); assertFalse(body.path("parallel_tool_calls").booleanValue());
        assertFalse(body.has("tool_choice"));
        assertEquals(1, body.path("tools").size());
        assertEquals("searchKnowledge", body.path("tools").get(0).path("function").path("name").asText());
        var schema = body.path("tools").get(0).path("function").path("parameters");
        assertEquals("string", schema.path("properties").path("query").path("type").asText());
        assertEquals("query", schema.path("required").get(0).asText());
        assertFalse(schema.path("additionalProperties").asBoolean(true));
    }

    @Test void strictApplicationGateUsesTwoChatOneEmbeddingAndPreservesTotalOnlyUsageAndSource() {
        budget = new RagQaBudget(true); budget.reserveCreation("QA CIP-482"); budget.bindCreatedRun(1);
        toolsFirst = true; twoAtOnce = true;
        firstUsage = "{\"total_tokens\":544}"; finalUsage = "{\"total_tokens\":725}";
        context(false).run(ctx -> {
            var result = agent(ctx.getBean(ChatModel.class), fakeKnowledge(ctx.getBean(EmbeddingModel.class)))
                    .execute("QA CIP-482 retention", trace());
            assertNull(result.metadata().inputTokens()); assertNull(result.metadata().outputTokens());
            assertEquals(1269L, result.metadata().totalTokens());
            assertEquals(2, chats.get()); assertEquals(1, embeddings.get());
            assertEquals("RAG sources: AgentFlow-QA-CIP-482.txt", result.toolUsageDetails().get(1));
            String summary = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                    mock(com.agentflow.backend.run.service.AgentRunService.class, CALLS_REAL_METHODS),
                    "createOutputSummary", result.resultText(), result.usedTools(), result.toolUsageDetails(),
                    result.metadata().diagnosticSummary());
            assertTrue(summary.contains("total_tokens=1269"));
            assertTrue(summary.contains("AgentFlow-QA-CIP-482.txt"));
            assertThrows(RuntimeException.class, () -> budget.reserveCreation("QA second task"));
            assertEquals(2, budget.snapshot().chatHttpAttempts()); assertEquals(1, budget.snapshot().embeddingHttpAttempts());
        });
    }

    @ParameterizedTest @ValueSource(strings = {"{\"prompt_tokens\":0,\"completion_tokens\":0,\"total_tokens\":0}", "{\"total_tokens\":0}"})
    void providerReportedZeroIsPreservedWithoutFillingAbsentFields(String usage) {
        firstUsage = usage;
        context(false).run(ctx -> {
            var result = agent(ctx.getBean(ChatModel.class), mock(KnowledgeSearchService.class)).execute("QA zero usage", trace());
            assertEquals(0L, result.metadata().totalTokens());
            if (usage.contains("prompt_tokens")) assertEquals(0L, result.metadata().inputTokens());
            else assertNull(result.metadata().inputTokens());
            assertEquals(1, chats.get()); assertEquals(0, embeddings.get());
        });
    }

    private KnowledgeSearchService fakeKnowledge(EmbeddingModel embedding) {
        var knowledge = mock(KnowledgeSearchService.class);
        when(knowledge.search(anyString())).thenAnswer(invocation -> {
            assertEquals(1536, embedding.embed(invocation.<String>getArgument(0)).length);
            return List.of(new KnowledgeResult("运行日志保留期限：17 天。", "AgentFlow-QA-CIP-482.txt"));
        });
        return knowledge;
    }

    private ApplicationContextRunner context(Boolean parallel) {
        var boundary = new RagQaHttpBoundary(budget, base + "/chat/v1", "local-chat-fake", "chat-fake",
                base + "/embedding/compatible-mode/v1", "local-embedding-fake");
        var runner = new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(OpenAiChatAutoConfiguration.class, OpenAiEmbeddingAutoConfiguration.class))
                .withUserConfiguration(EmbeddingCompatibilityConfiguration.class)
                .withBean(RagQaBudget.class, () -> budget)
                .withBean(RagQaHttpBoundary.class, () -> boundary)
                .withBean(OpenAiHttpClientBuilderCustomizer.class, () -> builder -> builder.interceptor(boundary))
                .withBean(ToolCallingManager.class, () -> ToolCallingManager.builder().build())
                .withPropertyValues("spring.ai.openai.api-key=local-chat-fake", "spring.ai.openai.base-url=" + base + "/chat/v1",
                        "spring.ai.openai.chat.model=chat-fake", "spring.ai.openai.chat.max-tokens=256",
                        "spring.ai.openai.chat.max-retries=0", "spring.ai.openai.chat.timeout=5s",
                        "spring.ai.openai.embedding.base-url=" + base + "/embedding/compatible-mode/v1",
                        "spring.ai.openai.embedding.api-key=local-embedding-fake", "spring.ai.openai.embedding.model=text-embedding-v4",
                        "spring.ai.openai.embedding.dimensions=1536", "spring.ai.openai.embedding.encoding-format=float",
                        "spring.ai.openai.embedding.max-retries=0", "spring.ai.openai.embedding.timeout=5s");
        return parallel == null ? runner : runner.withPropertyValues("spring.ai.openai.chat.parallel-tool-calls=" + parallel);
    }

    private AgentAiService agent(ChatModel model, KnowledgeSearchService knowledge) {
        var advisor = ToolCallingAdvisor.builder().toolCallingManager(new RagQaToolCallingManager(
                ToolCallingManager.builder().maxCallsPerTool(1).maxTotalToolCalls(1).build(), budget)).build();
        return new AgentAiService(ChatClient.builder(model).defaultAdvisors(advisor), null, null, knowledge, null, null,
                mock(AiConfigurationGuard.class), null, budget);
    }

    private AgentToolTraceRecorder trace() { return new AgentToolTraceRecorder(1L, null, null, 1, () -> { }); }

    private String answer() {
        return "{\"id\":\"fake-answer\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"chat-fake\","
                + "\"choices\":[{\"index\":0,\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\","
                + "\"content\":\"" + (blankAnswer ? "" : "日志保存 17 天。Sources: AgentFlow-QA-CIP-482.txt") + "\"}}]}";
    }

    private String toolReply(int round, int count) {
        var root = json.createObjectNode(); root.put("id", "fake-tools"); root.put("object", "chat.completion");
        root.put("created", 1); root.put("model", "chat-fake");
        var choice = root.putArray("choices").addObject(); choice.put("index", 0); choice.put("finish_reason", "tool_calls");
        var message = choice.putObject("message"); message.put("role", "assistant"); message.putNull("content");
        var calls = message.putArray("tool_calls");
        for (int i = 0; i < count; i++) {
            var call = calls.addObject(); call.put("id", "call-" + round + "-" + i); call.put("type", "function");
            String arguments = i == 0 && invalidFirstArguments != null ? invalidFirstArguments
                    : "{\"query\":\"" + (i == 0 ? "系统运行日志保存期限" : "日志保留时长 归档 策略") + "\"}";
            call.putObject("function").put("name", "searchKnowledge").put("arguments", arguments);
        }
        return root.toString();
    }
}
