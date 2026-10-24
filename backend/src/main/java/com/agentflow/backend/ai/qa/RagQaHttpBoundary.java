package com.agentflow.backend.ai.qa;

import java.io.IOException;
import java.net.Proxy;
import java.time.Duration;
import java.util.List;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.*;
import okio.Buffer;
import okio.BufferedSource;
import okio.GzipSource;
import okio.Okio;
import com.agentflow.backend.ai.model.AgentAiResponseMetadata;

/** QA-only exact-endpoint boundary. Dedicated no-retry transport accounts for actual attempted sends. */
public final class RagQaHttpBoundary implements Interceptor, AutoCloseable {

	private static final ObjectMapper JSON = new ObjectMapper();
	private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(RagQaHttpBoundary.class);
	private final RagQaBudget budget;
	private final HttpUrl chat, embedding;
	private final String chatKey, embeddingKey, chatModel;
	private final OkHttpClient transport;

	public RagQaHttpBoundary(RagQaBudget budget, String chatBase, String chatKey, String chatModel,
			String embeddingBase, String embeddingKey) {
		this.budget = budget;
		this.chat = endpoint(chatBase, "/chat/completions");
		this.embedding = endpoint(embeddingBase, "/embeddings");
		this.chatKey = chatKey;
		this.embeddingKey = embeddingKey;
		this.chatModel = chatModel;
		if (chat.equals(embedding) || chatKey == null || chatKey.isBlank() || embeddingKey == null || embeddingKey.isBlank()) {
			throw budget.reject("separate, explicit provider credentials and endpoints required");
		}
		transport = new OkHttpClient.Builder().proxy(Proxy.NO_PROXY).protocols(List.of(Protocol.HTTP_1_1))
				.retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false)
				.callTimeout(Duration.ofSeconds(60)).connectTimeout(Duration.ofSeconds(10))
				.readTimeout(Duration.ofSeconds(60)).writeTimeout(Duration.ofSeconds(60))
				.addNetworkInterceptor(chain -> {
					var kind = kind(chain.request());
					budget.httpAttempt(kind);
					Response response = chain.proceed(chain.request());
					if (kind == RagQaBudget.Kind.CHAT) budget.recordChatStatus(response.code());
					log.info("RAG_QA_HTTP kind={} status={} counts={}", kind, response.code(), budget.snapshot());
					if (!response.isSuccessful()) {
						int status = response.code(); response.close();
						throw new IOException("RAG QA provider HTTP " + status);
					}
					return response;
				}).build();
	}

	@Override public Response intercept(Chain chain) throws IOException {
		try {
			Request request = chain.request();
			var kind = kind(request);
			validate(request, kind);
			budget.applicationAttempt(kind);
			var call = transport.newCall(request);
			call.timeout().timeout(kind == RagQaBudget.Kind.EMBEDDING ? 30 : 60, java.util.concurrent.TimeUnit.SECONDS);
			var response = call.execute();
			if (kind == RagQaBudget.Kind.CHAT) {
				var observed = observeChat(response);
				budget.recordChatMetadata(observed.metadata());
				response = observed.response();
			}
			return response;
		} catch (IOException | RuntimeException failure) {
			budget.fail();
			// Neither headers nor request/response bodies are included in this diagnostic.
			throw new IOException("RAG QA request failed or was rejected", failure);
		}
	}

	private record ObservedChat(Response response, AgentAiResponseMetadata metadata) { }
	private static ObservedChat observeChat(Response response) {
		// Application responses are normally gzip-decoded by OkHttp. Also handle an explicit
		// encoding header without consuming the SDK's body; bound both encoded and decoded data.
		final long limit = 65_536;
		try (var preview = response.peekBody(limit);
				BufferedSource source = "gzip".equalsIgnoreCase(response.header("Content-Encoding"))
						? Okio.buffer(new GzipSource(preview.source())) : preview.source()) {
			if (source.request(limit + 1)) return new ObservedChat(response, AgentAiResponseMetadata.unavailable());
			var root = JSON.readTree(source.readUtf8());
			var metadata = AgentAiResponseMetadata.fromJson(root);
			var usage = root.path("usage");
			if (root.isObject() && usage.isObject() && (!usage.hasNonNull("prompt_tokens")
					|| !usage.hasNonNull("completion_tokens") || !usage.hasNonNull("total_tokens"))) {
				// Spring AI's Chat mapper requires all three fields if usage exists. Keep the
				// actual fields in the observation, omit only this incomplete object from the
				// SDK copy. Do not synthesize zeroes or alter tool calls, content or finish_reason.
				((com.fasterxml.jackson.databind.node.ObjectNode) root).remove("usage");
				byte[] bytes = JSON.writeValueAsBytes(root);
				var adapted = response.newBuilder().removeHeader("Content-Encoding").removeHeader("Content-Length")
						.body(ResponseBody.create(bytes, MediaType.get("application/json"))).build();
				response.close();
				return new ObservedChat(adapted, metadata);
			}
			return new ObservedChat(response, metadata);
		} catch (IOException unreadablePreview) {
			return new ObservedChat(response, AgentAiResponseMetadata.unavailable());
		}
	}

	private RagQaBudget.Kind kind(Request request) {
		if (request.url().equals(chat)) return RagQaBudget.Kind.CHAT;
		if (request.url().equals(embedding)) return RagQaBudget.Kind.EMBEDDING;
		throw budget.reject("only the two configured provider endpoints allowed");
	}

	private void validate(Request request, RagQaBudget.Kind kind) throws IOException {
		String key = kind == RagQaBudget.Kind.CHAT ? chatKey : embeddingKey;
		if (!"POST".equals(request.method()) || !java.util.Objects.equals("Bearer " + key, request.header("Authorization"))
				|| request.body() == null || request.body().contentLength() < 0 || request.body().contentLength() > 65_536) {
			throw budget.reject("invalid method, credential routing or body size");
		}
		var buffer = new Buffer(); request.body().writeTo(buffer);
		var body = JSON.readTree(buffer.readUtf8());
		if (body == null || !body.isObject()) throw budget.reject("JSON object required");
		if (kind == RagQaBudget.Kind.EMBEDDING) {
			var input = body.path("input");
			if (!"text-embedding-v4".equals(body.path("model").asText())
					|| !body.path("dimensions").isIntegralNumber() || body.path("dimensions").asInt() != 1536
					|| !"float".equals(body.path("encoding_format").asText())
					|| !input.isArray() || input.size() != 1 || !input.get(0).isTextual()
					|| input.get(0).asText().isBlank() || input.get(0).asText().length() > 2048) {
				throw budget.reject("one bounded text input, v4, dimensions=1536 and float required");
			}
		} else {
			if (!chatModel.equals(body.path("model").asText()) || !body.path("max_tokens").isIntegralNumber()
					|| body.path("max_tokens").asInt() < 1 || body.path("max_tokens").asInt() > 256
					|| body.has("max_completion_tokens") || body.path("stream").asBoolean(false) || body.path("n").asInt(1) != 1
					|| (body.has("tool_choice") && !"auto".equals(body.path("tool_choice").asText()))) {
				throw budget.reject("bounded non-streaming Chat with automatic tool choice required");
			}
			if (body.has("tools") && !body.path("tools").isArray()) throw budget.reject("invalid tool list");
			for (var tool : body.path("tools")) {
				if (!"function".equals(tool.path("type").asText())
						|| !"searchKnowledge".equals(tool.path("function").path("name").asText())) {
					throw budget.reject("only KnowledgeSearchTool allowed");
				}
			}
		}
	}

	private static HttpUrl endpoint(String base, String suffix) {
		var url = HttpUrl.get(base.replaceAll("/+$", "") + suffix);
		if (!url.username().isEmpty() || !url.password().isEmpty() || url.query() != null || url.fragment() != null) {
			throw new IllegalArgumentException("RAG QA endpoint must not contain credentials, query or fragment");
		}
		return url;
	}
	@Override public void close() { transport.dispatcher().executorService().shutdown(); transport.connectionPool().evictAll(); }
}
