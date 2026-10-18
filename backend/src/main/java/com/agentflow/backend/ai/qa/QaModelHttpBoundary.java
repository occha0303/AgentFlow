package com.agentflow.backend.ai.qa;

import java.io.IOException;
import java.net.Proxy;
import java.time.Duration;
import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.agentflow.backend.ai.model.AgentAiResponseMetadata;

import okhttp3.HttpUrl;
import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okio.Buffer;
import okio.BufferedSource;
import okio.GzipSource;
import okio.Okio;

/**
 * QA-only short-circuiting application interceptor. Deliberately does NOT call chain.proceed():
 * Spring AI's outer transport enables hidden connection retries. A dedicated bounded client
 * performs the exchange, with a network interceptor accounting for every attempted send.
 */
public final class QaModelHttpBoundary implements Interceptor, AutoCloseable {

	private static final ObjectMapper JSON = new ObjectMapper();
	private static final long BODY_LIMIT = 65_536;
	private final QaModelBudget budget;
	private final HttpUrl endpoint;
	private final OkHttpClient transport;

	public QaModelHttpBoundary(QaModelBudget budget, String baseUrl) {
		this.budget = budget;
		this.endpoint = parseEndpoint(baseUrl);
		if (!endpoint.username().isEmpty() || !endpoint.password().isEmpty()
				|| endpoint.query() != null || endpoint.fragment() != null) {
			throw new IllegalArgumentException("QA model endpoint must not contain credentials, query or fragment");
		}
		this.transport = new OkHttpClient.Builder()
				.proxy(Proxy.NO_PROXY)
				.protocols(List.of(Protocol.HTTP_1_1))
				.retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false)
				.callTimeout(Duration.ofSeconds(60)).connectTimeout(Duration.ofSeconds(10))
				.readTimeout(Duration.ofSeconds(60)).writeTimeout(Duration.ofSeconds(60))
				.addNetworkInterceptor(this::exchange).build();
	}

	@Override public Response intercept(Chain chain) throws IOException {
		try {
			budget.checkRequestScope();
			validate(chain.request());
			budget.applicationAttempt();
			return transport.newCall(chain.request()).execute();
		}
		catch (IOException failure) {
			// No upstream body, URL, exception message, header or credential is logged.
			try { budget.transportFailed(); } catch (IllegalStateException noScope) { /* fail closed */ }
			throw failure;
		}
		catch (RuntimeException rejected) {
			try { budget.transportFailed(); } catch (IllegalStateException noScope) { /* fail closed */ }
			// Async OkHttp dispatch must complete exceptionally, not crash its worker thread.
			throw new IOException("QA model request rejected", rejected);
		}
	}

	private void validate(Request request) throws IOException {
		if (!request.url().equals(endpoint) || !"POST".equals(request.method()) || request.body() == null) {
			throw QaModelBudget.rejected("only the configured Chat Completions endpoint is allowed");
		}
		if (request.body().contentLength() < 0 || request.body().contentLength() > BODY_LIMIT) {
			throw QaModelBudget.rejected("request body exceeds the local size limit");
		}
		var buffer = new Buffer();
		request.body().writeTo(buffer);
		JsonNode body;
		try { body = JSON.readTree(buffer.readUtf8()); }
		catch (JsonProcessingException invalid) { throw QaModelBudget.rejected("invalid JSON request"); }
		if (body == null || !body.isObject()) throw QaModelBudget.rejected("JSON object request required");
		if (!body.path("max_tokens").isIntegralNumber() || body.path("max_tokens").asLong() < 1
				|| body.path("max_tokens").asLong() > 256 || body.has("max_completion_tokens")
				|| body.path("stream").asBoolean(false) || body.path("n").asInt(1) != 1) {
			throw QaModelBudget.rejected("non-streaming max_tokens <= 256 and one completion required");
		}
		if (body.has("tool_choice") && !"auto".equals(body.path("tool_choice").asText())) {
			throw QaModelBudget.rejected("forced tool selection is forbidden");
		}
		for (JsonNode tool : body.path("tools")) {
			if (!"function".equals(tool.path("type").asText())
					|| !QaModelBudget.CALCULATOR_METHODS.contains(tool.path("function").path("name").asText())) {
				throw QaModelBudget.rejected("tool whitelist permits only CalculatorTool");
			}
		}
	}

	private Response exchange(Chain chain) throws IOException {
		int attempt = budget.reserveHttpAttempt();
		Integer status = null;
		Response response = null;
		try {
			response = chain.proceed(chain.request());
			status = response.code();
			if (!response.isSuccessful()) {
				response.close();
				// Reject before OkHttp's follow-up handler (including 503 + Retry-After: 0).
				throw new ProviderHttpException(status);
			}
			var metadata = readMetadata(response);
			budget.finishHttp(attempt, status, null, metadata.inputTokens(), metadata.outputTokens(),
					metadata.totalTokens(), metadata.finishReason());
			return response;
		}
		catch (IOException | RuntimeException failure) {
			if (response != null) response.close();
			budget.finishHttp(attempt, status, failure.getClass().getSimpleName(), null, null, null, "unavailable");
			throw failure;
		}
	}

	private AgentAiResponseMetadata readMetadata(Response response) {
		// Network interceptors run BEFORE BridgeInterceptor transparently decompresses gzip.
		// Decode only a peek copy; bound compressed AND decoded bytes, leaving the SDK body intact.
		try (var preview = response.peekBody(BODY_LIMIT);
				BufferedSource source = "gzip".equalsIgnoreCase(response.header("Content-Encoding"))
						? Okio.buffer(new GzipSource(preview.source())) : preview.source()) {
			if (source.request(BODY_LIMIT + 1)) return AgentAiResponseMetadata.unavailable();
			return AgentAiResponseMetadata.fromJson(JSON.readTree(source.readUtf8()));
		}
		catch (IOException malformedOrOversizedPreview) {
			// Missing/unreadable observations must not consume, replace or invent SDK results.
			return AgentAiResponseMetadata.unavailable();
		}
	}

	private static HttpUrl parseEndpoint(String baseUrl) {
		try { return HttpUrl.get(baseUrl.replaceAll("/+$", "") + "/chat/completions"); }
		catch (RuntimeException invalid) { throw QaModelBudget.rejected("invalid model endpoint"); }
	}

	public static final class ProviderHttpException extends IOException {
		private final int status;
		private ProviderHttpException(int status) { super("QA provider returned HTTP " + status); this.status = status; }
		public int status() { return status; }
	}

	@Override public void close() {
		transport.dispatcher().executorService().shutdown();
		transport.connectionPool().evictAll();
	}
}
