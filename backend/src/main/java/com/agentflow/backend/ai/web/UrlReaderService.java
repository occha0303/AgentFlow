package com.agentflow.backend.ai.web;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.springframework.stereotype.Service;

@Service
public class UrlReaderService {

	private static final int MAX_REDIRECTS = 5;
	private static final int MAX_DOWNLOAD_BYTES = 2_000_000;
	private static final int MAX_CONTENT_CHARACTERS = 12_000;
	private static final Pattern CHARSET_PATTERN = Pattern.compile("charset=([^; ]+)", Pattern.CASE_INSENSITIVE);

	private final HttpClient httpClient;
	private final Duration requestTimeout;
	private final Duration readTimeout;

	public UrlReaderService() {
		this(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
				.followRedirects(HttpClient.Redirect.NEVER).build(), Duration.ofSeconds(15), Duration.ofSeconds(45));
	}

	UrlReaderService(HttpClient httpClient, Duration requestTimeout, Duration readTimeout) {
		this.httpClient = Objects.requireNonNull(httpClient);
		this.requestTimeout = Objects.requireNonNull(requestTimeout);
		this.readTimeout = Objects.requireNonNull(readTimeout);
		if (httpClient.followRedirects() != HttpClient.Redirect.NEVER
				|| requestTimeout.isZero() || requestTimeout.isNegative()
				|| readTimeout.isZero() || readTimeout.isNegative()) {
			throw new IllegalArgumentException("URL reader requires manual redirects and positive timeouts");
		}
	}

	public WebPageContent read(String rawUrl) {
		URI currentUrl = toUri(rawUrl);
		long deadline = System.nanoTime() + readTimeout.toNanos();

		for (int redirectCount = 0; redirectCount <= MAX_REDIRECTS; redirectCount++) {
			UrlSafetyValidator.validatePublicHttpUrl(currentUrl);
			long remaining = deadline - System.nanoTime();
			if (remaining <= 0) throw timedOut();
			HttpResponse<byte[]> response = request(currentUrl,
					Duration.ofNanos(Math.min(remaining, requestTimeout.toNanos())));
			int status = response.statusCode();

			if (status >= 300 && status < 400) {
				if (redirectCount == MAX_REDIRECTS) {
					throw new IllegalStateException("UrlReaderTool failed: too many redirects");
				}
				String location = response.headers().firstValue("Location")
						.orElseThrow(() -> new IllegalStateException("UrlReaderTool failed: redirect has no location"));
				currentUrl = currentUrl.resolve(location);
				continue;
			}

			if (status < 200 || status >= 300) {
				throw new IllegalStateException("UrlReaderTool failed: page returned HTTP " + status);
			}

			return extractPage(currentUrl, response);
		}

		throw new IllegalStateException("UrlReaderTool failed: too many redirects");
	}

	private URI toUri(String rawUrl) {
		try {
			return new URI(rawUrl);
		} catch (URISyntaxException | NullPointerException exception) {
			throw new IllegalArgumentException("UrlReaderTool failed: invalid URL");
		}
	}

	// Package-private transport entry point permits loopback fixtures in tests only.
	// The public read() entry point always validates each URL before calling it.
	HttpResponse<byte[]> request(URI uri) {
		return request(uri, requestTimeout);
	}

	private HttpResponse<byte[]> request(URI uri, Duration timeout) {
		HttpRequest request = HttpRequest.newBuilder(uri)
				.timeout(timeout)
				.header("User-Agent", "AgentFlow/1.0")
				.GET()
				.build();
		CompletableFuture<HttpResponse<byte[]>> exchange = httpClient.sendAsync(request,
				info -> new LimitedBodySubscriber());
		try {
			// Completion waits for the bounded body, not just headers. This also bounds a stalled body.
			return exchange.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
		} catch (InterruptedException exception) {
			exchange.cancel(true);
			Thread.currentThread().interrupt();
			throw new IllegalStateException("UrlReaderTool failed: page request was interrupted");
		} catch (TimeoutException exception) {
			exchange.cancel(true);
			throw timedOut();
		} catch (ExecutionException exception) {
			for (Throwable cause = exception.getCause(); cause != null; cause = cause.getCause()) {
				if (cause instanceof PageTooLargeException) {
					throw new IllegalStateException("UrlReaderTool failed: page content is too large");
				}
				if (cause instanceof HttpTimeoutException) throw timedOut();
			}
			throw new IllegalStateException("UrlReaderTool failed: network request failed");
		}
	}

	private WebPageContent extractPage(URI url, HttpResponse<byte[]> response) {
		String contentType = response.headers().firstValue("Content-Type").orElse("text/html");
		if (!isReadableText(contentType)) {
			throw new IllegalStateException("UrlReaderTool failed: page is not HTML or text content");
		}

		String html = new String(response.body(), charsetFrom(contentType));

		Document document = Jsoup.parse(html, url.toString());
		document.select("script, style, nav, footer, header, aside, form, noscript, svg").remove();
		String title = document.title().trim();
		String text = document.body() == null ? "" : document.body().text().trim();
		boolean truncated = text.codePointCount(0, text.length()) > MAX_CONTENT_CHARACTERS;
		if (truncated) {
			text = text.substring(0, text.offsetByCodePoints(0, MAX_CONTENT_CHARACTERS)) + "\n[Content truncated]";
		}
		return new WebPageContent(title, url.toString(), text);
	}

	private static final class LimitedBodySubscriber implements HttpResponse.BodySubscriber<byte[]> {
		private final ByteArrayOutputStream output = new ByteArrayOutputStream();
		private final CompletableFuture<byte[]> body = new CompletableFuture<>();
		private Flow.Subscription subscription;

		@Override
		public CompletionStage<byte[]> getBody() { return body; }

		@Override
		public void onSubscribe(Flow.Subscription subscription) {
			this.subscription = subscription;
			subscription.request(1);
		}

		@Override
		public void onNext(List<ByteBuffer> buffers) {
			if (body.isDone()) return;
			for (ByteBuffer buffer : buffers) {
				if (buffer.remaining() > MAX_DOWNLOAD_BYTES - output.size()) {
					subscription.cancel();
					body.completeExceptionally(new PageTooLargeException());
					return;
				}
				byte[] bytes = new byte[buffer.remaining()];
				buffer.get(bytes);
				output.writeBytes(bytes);
			}
			subscription.request(1);
		}

		@Override
		public void onError(Throwable error) { body.completeExceptionally(error); }

		@Override
		public void onComplete() { body.complete(output.toByteArray()); }
	}

	private static final class PageTooLargeException extends IOException { }

	private IllegalStateException timedOut() {
		return new IllegalStateException("UrlReaderTool failed: page request timed out");
	}

	private Charset charsetFrom(String contentType) {
		Matcher matcher = CHARSET_PATTERN.matcher(contentType);
		if (!matcher.find()) {
			return StandardCharsets.UTF_8;
		}
		try {
			return Charset.forName(matcher.group(1).replace("\"", ""));
		} catch (RuntimeException exception) {
			return StandardCharsets.UTF_8;
		}
	}

	private boolean isReadableText(String contentType) {
		String normalizedContentType = contentType.toLowerCase(java.util.Locale.ROOT);
		return normalizedContentType.contains("text/html") || normalizedContentType.contains("application/xhtml+xml")
				|| normalizedContentType.contains("text/plain");
	}

}
