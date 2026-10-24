package com.agentflow.backend.knowledge.embedding;

import static org.junit.jupiter.api.Assertions.*;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.zip.GZIPOutputStream;
import com.sun.net.httpserver.HttpServer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.agentflow.backend.knowledge.config.EmbeddingCompatibilityConfiguration;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration;
import org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.PropertiesLoaderUtils;

/** Installed SDK and real loopback HTTP. No .env, DB, MQ or cloud access. */
class EmbeddingCompatibilityHttpTests {

	private final ObjectMapper json = new ObjectMapper();
	private HttpServer server;
	private String base;
	private final List<JsonNode> requests = new CopyOnWriteArrayList<>();
	private final List<String> paths = new CopyOnWriteArrayList<>();
	private final List<Boolean> credentialMatches = new CopyOnWriteArrayList<>();
	private String usage = "{\"total_tokens\":12}";
	private String responseOverride;
	private int vectorLength = 1536, status = 200;
	private boolean gzip;

	@BeforeEach void start() throws Exception {
		server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/", exchange -> {
			String path = exchange.getRequestURI().getPath();
			paths.add(path);
			requests.add(json.readTree(exchange.getRequestBody().readAllBytes()));
			boolean chat = path.equals("/chat/v1/chat/completions");
			credentialMatches.add((chat ? "Bearer local-chat-fake" : "Bearer local-embedding-fake")
					.equals(exchange.getRequestHeaders().getFirst("Authorization")));
			String body = chat ? "{\"id\":\"fake\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"chat-fake\","
					+ "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"chat preserved\"},\"finish_reason\":\"stop\"}]}"
					: responseOverride == null ? response() : responseOverride;
			byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
			if (gzip) {
				var out = new ByteArrayOutputStream();
				try (var compressed = new GZIPOutputStream(out)) { compressed.write(bytes); }
				bytes = out.toByteArray(); exchange.getResponseHeaders().set("Content-Encoding", "gzip");
			}
			exchange.getResponseHeaders().set("Content-Type", "application/json");
			exchange.sendResponseHeaders(status, bytes.length);
			try (var out = exchange.getResponseBody()) { out.write(bytes); }
			exchange.close();
		});
		server.start();
		base = "http://127.0.0.1:" + server.getAddress().getPort();
	}
	@AfterEach void stop() { server.stop(0); }

	@ParameterizedTest @ValueSource(booleans = {false, true})
	void totalOnlyUsageAndWireDimensionsWorkWithAndWithoutGzip(boolean compressed) throws Exception {
		gzip = compressed;
		context().run(ctx -> {
			assertNull(ctx.getStartupFailure());
			assertInstanceOf(CompatibleOpenAiEmbeddingModel.class, ctx.getBean(EmbeddingModel.class));
			var result = ctx.getBean(EmbeddingModel.class).embedForResponse(List.of("CIP-482 retention is 17 days"));
			assertEquals(1536, result.getResult().getOutput().length);
			assertNull(result.getMetadata().getUsage().getPromptTokens());
			assertNull(result.getMetadata().getUsage().getCompletionTokens());
			assertEquals(12, result.getMetadata().getUsage().getTotalTokens());
			assertEquals("unavailable", result.getMetadata().get("promptTokensAvailability"));
		});
		assertEquals(List.of("/compatible-mode/v1/embeddings"), paths);
		assertEquals(List.of(true), credentialMatches);
		assertEquals(1536, requests.getFirst().path("dimensions").asInt());
		assertEquals("float", requests.getFirst().path("encoding_format").asText());
		assertEquals("text-embedding-v4", requests.getFirst().path("model").asText());
		assertEquals(1, requests.getFirst().path("input").size());
	}

	@ParameterizedTest @ValueSource(strings = {"{\"prompt_tokens\":12,\"total_tokens\":12}",
			"{\"prompt_tokens\":0,\"total_tokens\":0}", "{}", "null", "ABSENT"})
	void normalZeroAndMissingUsageRemainDistinguishable(String fields) throws Exception {
		usage = fields;
		context().run(ctx -> {
			var result = ctx.getBean(EmbeddingModel.class).embedForResponse(List.of("fixture"));
			var actual = result.getMetadata().getUsage();
			if (fields.contains("prompt_tokens")) {
				int expected = fields.contains(":0") ? 0 : 12;
				assertEquals(expected, actual.getPromptTokens());
				assertEquals(expected, actual.getTotalTokens());
			} else { assertNull(actual.getPromptTokens()); assertNull(actual.getTotalTokens()); }
		});
		assertEquals(1, requests.size());
	}

	@ParameterizedTest @ValueSource(strings = {"\"invalid\"", "{\"total_tokens\":\"12\"}",
			"{\"total_tokens\":-1}", "{\"prompt_tokens\":-1}", "{\"total_tokens\":2147483648}", "{\"total_tokens\":4.5}"})
	void malformedUsageIsNotTurnedIntoFabricatedUsage(String fields) throws Exception {
		usage = fields;
		context().run(ctx -> assertThrows(RuntimeException.class, () -> ctx.getBean(EmbeddingModel.class).embed("fixture")));
		assertEquals(1, requests.size());
	}

	@ParameterizedTest @ValueSource(strings = {"not-json", "{}", "{\"data\":\"invalid\",\"model\":\"text-embedding-v4\"}"})
	void malformedResponseFailsWithoutASecondRequest(String body) throws Exception {
		responseOverride = body;
		context().run(ctx -> assertThrows(RuntimeException.class, () -> ctx.getBean(EmbeddingModel.class).embed("fixture")));
		assertEquals(1, requests.size());
	}

	@Test void wrongActualDimensionsFailBeforeReachingVectorStore() throws Exception {
		vectorLength = 1024;
		context().run(ctx -> assertTrue(assertThrows(IllegalStateException.class,
				() -> ctx.getBean(EmbeddingModel.class).embed("fixture")).getMessage().contains("1536")));
	}

	@Test void aNormalOpenAiResponseKeepsTheOriginalAutoConfiguredModel() throws Exception {
		usage = "{\"prompt_tokens\":12,\"total_tokens\":12}";
		context().withPropertyValues("spring.ai.openai.embedding.model=text-embedding-3-small").run(ctx -> {
			assertFalse(ctx.getBean(EmbeddingModel.class) instanceof CompatibleOpenAiEmbeddingModel);
			assertEquals(12, ctx.getBean(EmbeddingModel.class).embedForResponse(List.of("fixture")).getMetadata().getUsage().getPromptTokens());
		});
	}

	@Test void separateChatAndEmbeddingCredentialsModelsAndPathsArePreserved() throws Exception {
		context().withConfiguration(AutoConfigurations.of(OpenAiChatAutoConfiguration.class))
				.withBean(ToolCallingManager.class, () -> ToolCallingManager.builder().build()).run(ctx -> {
			assertNull(ctx.getStartupFailure());
			assertEquals(1536, ctx.getBean(EmbeddingModel.class).embed("fixture").length);
			assertEquals("chat preserved", ctx.getBean(ChatModel.class).call(new Prompt("Explain Java")).getResult().getOutput().getText());
		});
		assertEquals(List.of("/compatible-mode/v1/embeddings", "/chat/v1/chat/completions"), paths);
		assertEquals(List.of(true, true), credentialMatches);
		assertEquals("chat-fake", requests.getLast().path("model").asText());
	}

	private String response() throws java.io.IOException {
		var root = json.createObjectNode(); root.put("object", "list"); root.put("model", "text-embedding-v4");
		var row = root.putArray("data").addObject(); row.put("object", "embedding"); row.put("index", 0);
		var vector = row.putArray("embedding");
		for (int index = 0; index < vectorLength; index++) vector.add(0.01);
		if (!"ABSENT".equals(usage)) root.set("usage", json.readTree(usage));
		return json.writeValueAsString(root);
	}

	private ApplicationContextRunner context() throws Exception {
		var properties = PropertiesLoaderUtils.loadProperties(new ClassPathResource("application.properties"));
		return new ApplicationContextRunner()
				.withConfiguration(AutoConfigurations.of(OpenAiEmbeddingAutoConfiguration.class))
				.withUserConfiguration(EmbeddingCompatibilityConfiguration.class)
				.withPropertyValues("spring.ai.openai.base-url=" + base + "/chat/v1", "spring.ai.openai.api-key=local-chat-fake",
						"spring.ai.openai.chat.model=chat-fake", "spring.ai.openai.chat.max-retries=0",
						"EMBEDDING_DIMENSIONS=1536", "spring.ai.openai.embedding.dimensions=" + properties.getProperty("spring.ai.openai.embedding.dimensions"),
						"spring.ai.openai.embedding.encoding-format=" + properties.getProperty("spring.ai.openai.embedding.encoding-format"),
						"spring.ai.openai.embedding.base-url=" + base + "/compatible-mode/v1", "spring.ai.openai.embedding.api-key=local-embedding-fake",
						"spring.ai.openai.embedding.model=text-embedding-v4", "spring.ai.openai.embedding.timeout=5s", "spring.ai.openai.embedding.max-retries=0");
	}
}
