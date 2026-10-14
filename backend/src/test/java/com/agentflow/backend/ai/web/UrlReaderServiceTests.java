package com.agentflow.backend.ai.web;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

class UrlReaderServiceTests {
    private static final URI PUBLIC_URL = URI.create("https://8.8.8.8/page");

    @Test
    void realStalledBodyTimesOutAfterHeadersAndPartialContentArrive() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var executor = Executors.newVirtualThreadPerTaskExecutor();
        var releaseBody = new CountDownLatch(1);
        var headersSent = new CountDownLatch(1);
        server.setExecutor(executor);
        server.createContext("/", exchange -> {
            try {
                exchange.sendResponseHeaders(200, 0); // Chunked: no completed body or Content-Length.
                exchange.getResponseBody().write("partial".getBytes(StandardCharsets.UTF_8));
                exchange.getResponseBody().flush();
                headersSent.countDown();
                releaseBody.await(5, TimeUnit.SECONDS);
            } catch (IOException ignored) {
                // Cancellation closes the real connection.
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        server.start();
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        try {
            var service = new UrlReaderService(client, Duration.ofMillis(750), Duration.ofSeconds(2));
            long started = System.nanoTime();
            var error = assertThrows(IllegalStateException.class, () -> service.request(localUrl(server)));
            assertEquals("UrlReaderTool failed: page request timed out", error.getMessage());
            assertEquals(0, headersSent.getCount(), "Headers and a partial body arrived before the deadline");
            assertTrue(Duration.ofNanos(System.nanoTime() - started).toMillis() < 3_000);
        } finally {
            releaseBody.countDown();
            server.stop(0);
            client.shutdownNow();
            executor.shutdownNow();
        }
    }

    @Test
    void realChunkedOversizeResponseFailsWithoutWaitingForEndOfBody() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var executor = Executors.newVirtualThreadPerTaskExecutor();
        var releaseBody = new CountDownLatch(1);
        server.setExecutor(executor);
        server.createContext("/", exchange -> {
            try {
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write(new byte[2_000_001]);
                exchange.getResponseBody().flush();
                releaseBody.await(5, TimeUnit.SECONDS);
            } catch (IOException ignored) {
                // The size cap cancels the subscription before EOF.
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        server.start();
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        try {
            var service = new UrlReaderService(client, Duration.ofSeconds(3), Duration.ofSeconds(3));
            var error = assertThrows(IllegalStateException.class, () -> service.request(localUrl(server)));
            assertEquals("UrlReaderTool failed: page content is too large", error.getMessage());
        } finally {
            releaseBody.countDown();
            server.stop(0);
            client.shutdownNow();
            executor.shutdownNow();
        }
    }

    @Test
    void realResponseAtSizeBoundaryIsAccepted() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        byte[] body = new byte[2_000_000];
        server.createContext("/", exchange -> {
            try {
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } finally {
                exchange.close();
            }
        });
        server.start();
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        try {
            var service = new UrlReaderService(client, Duration.ofSeconds(3), Duration.ofSeconds(3));
            assertArrayEquals(body, service.request(localUrl(server)).body());
        } finally {
            server.stop(0);
            client.shutdownNow();
        }
    }

    @Test
    void timeoutCancelsPendingExchange() {
        HttpClient client = client();
        var pending = new CompletableFuture<HttpResponse<byte[]>>();
        when(client.<byte[]>sendAsync(any(), any())).thenReturn(pending);
        var service = new UrlReaderService(client, Duration.ofMillis(20), Duration.ofMillis(20));
        assertThrows(IllegalStateException.class, () -> service.read(PUBLIC_URL.toString()));
        assertTrue(pending.isCancelled());
    }

    @Test
    void interruptionCancelsExchangeAndPreservesInterruptFlag() {
        HttpClient client = client();
        var pending = new CompletableFuture<HttpResponse<byte[]>>();
        when(client.<byte[]>sendAsync(any(), any())).thenReturn(pending);
        var service = new UrlReaderService(client, Duration.ofSeconds(1), Duration.ofSeconds(1));
        Thread.currentThread().interrupt();
        try {
            var error = assertThrows(IllegalStateException.class, () -> service.request(PUBLIC_URL));
            assertTrue(error.getMessage().contains("interrupted"));
            assertTrue(pending.isCancelled());
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void publicEntryStillRejectsLoopbackBeforeSendingAnything() {
        HttpClient client = client();
        var service = new UrlReaderService(client, Duration.ofSeconds(1), Duration.ofSeconds(1));
        assertThrows(IllegalArgumentException.class, () -> service.read("http://127.0.0.1:8080/"));
        verify(client, never()).sendAsync(any(), any());
    }

    @Test
    void redirectToPrivateAddressIsRejectedBeforeSecondRequest() {
        HttpClient client = client();
        var redirect = response(302, Map.of("Location", List.of("http://127.0.0.1:8080/")), "");
        when(client.<byte[]>sendAsync(any(), any())).thenReturn(CompletableFuture.completedFuture(redirect));
        var service = new UrlReaderService(client, Duration.ofSeconds(1), Duration.ofSeconds(1));
        assertThrows(IllegalArgumentException.class, () -> service.read(PUBLIC_URL.toString()));
        verify(client, times(1)).sendAsync(any(), any());
    }

    @Test
    void redirectsShareTotalBudgetInsteadOfRestartingTimeout() {
        HttpClient client = client();
        var first = new CompletableFuture<HttpResponse<byte[]>>();
        var second = new CompletableFuture<HttpResponse<byte[]>>();
        when(client.<byte[]>sendAsync(any(), any())).thenAnswer(invocation -> {
            if (!first.isDone()) {
                CompletableFuture.delayedExecutor(100, TimeUnit.MILLISECONDS).execute(() -> first.complete(
                        response(302, Map.of("Location", List.of("/second")), "")));
                return first;
            }
            return second;
        });
        var service = new UrlReaderService(client, Duration.ofSeconds(2), Duration.ofMillis(500));
        long started = System.nanoTime();
        var error = assertThrows(IllegalStateException.class, () -> service.read(PUBLIC_URL.toString()));
        assertTrue(error.getMessage().contains("timed out"));
        assertTrue(Duration.ofNanos(System.nanoTime() - started).toMillis() < 1_500);
        assertTrue(second.isCancelled());
        var requests = org.mockito.ArgumentCaptor.forClass(HttpRequest.class);
        verify(client, times(2)).sendAsync(requests.capture(), any());
        assertTrue(requests.getAllValues().get(1).timeout().orElseThrow().toMillis() < 500);
    }

    @Test
    void htmlExtractionStillRemovesScriptsAndReturnsRealTitle() {
        HttpClient client = client();
        var html = response(
                200, Map.of("Content-Type", List.of("text/html; charset=UTF-8")),
                "<html><head><title>QA page</title></head><body><script>not-visible</script><p>Visible text</p></body></html>");
        when(client.<byte[]>sendAsync(any(), any())).thenReturn(CompletableFuture.completedFuture(html));
        var service = new UrlReaderService(client, Duration.ofSeconds(1), Duration.ofSeconds(1));
        WebPageContent page = service.read(PUBLIC_URL.toString());
        assertEquals("QA page", page.title());
        assertEquals("Visible text", page.content());
        assertEquals(PUBLIC_URL.toString(), page.url());
    }

    @Test
    void extractedPageContentTruncatesOnAUnicodeCodePointBoundary() {
        HttpClient client = client();
        var html = response(200, Map.of("Content-Type", List.of("text/html; charset=UTF-8")),
                "<html><body>" + "x".repeat(11_999) + "😀" + "y".repeat(100) + "</body></html>");
        when(client.<byte[]>sendAsync(any(), any())).thenReturn(CompletableFuture.completedFuture(html));
        var service = new UrlReaderService(client, Duration.ofSeconds(1), Duration.ofSeconds(1));
        String content = service.read(PUBLIC_URL.toString()).content();
        assertEquals("x".repeat(11_999) + "😀\n[Content truncated]", content);
        assertEquals(content, new String(content.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8));
    }

    @Test
    void failedRequestDoesNotExposeNetworkErrorDetails() {
        HttpClient client = client();
        when(client.<byte[]>sendAsync(any(), any())).thenReturn(CompletableFuture.failedFuture(
                new IOException("sensitive connection details")));
        var service = new UrlReaderService(client, Duration.ofSeconds(1), Duration.ofSeconds(1));
        var error = assertThrows(IllegalStateException.class, () -> service.read(PUBLIC_URL.toString()));
        assertEquals("UrlReaderTool failed: network request failed", error.getMessage());
    }

    private HttpClient client() {
        HttpClient client = mock(HttpClient.class);
        when(client.followRedirects()).thenReturn(HttpClient.Redirect.NEVER);
        return client;
    }

    private HttpResponse<byte[]> response(int status, Map<String, List<String>> headers, String body) {
        @SuppressWarnings("unchecked")
        HttpResponse<byte[]> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(status);
        when(response.headers()).thenReturn(HttpHeaders.of(headers, (name, value) -> true));
        when(response.body()).thenReturn(body.getBytes(StandardCharsets.UTF_8));
        return response;
    }

    private URI localUrl(HttpServer server) {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/");
    }
}
