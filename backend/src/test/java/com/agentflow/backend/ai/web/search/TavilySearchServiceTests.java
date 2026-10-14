package com.agentflow.backend.ai.web.search;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.client.RestClient;

class TavilySearchServiceTests {
    private static final String TEST_KEY = "qa-placeholder-not-a-real-key";

    @Test
    void sendsExistingSearchContractAndReturnsAtMostFiveResults() throws Exception {
        AtomicReference<String> authorization = new AtomicReference<>();
        AtomicReference<String> requestBody = new AtomicReference<>();
        try (Fixture f = new Fixture(exchange -> {
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            reply(exchange, 200, "{\"results\":[{\"url\":\" \"},"
                    + "{\"title\":\" Spring AI \",\"url\":\" https://spring.io \",\"content\":\" Summary \"},"
                    + "{\"url\":\"https://example.com/2\"},{\"url\":\"https://example.com/3\"},"
                    + "{\"url\":\"https://example.com/4\"},{\"url\":\"https://example.com/5\"},"
                    + "{\"url\":\"https://example.com/6\"}]}");
        }, Duration.ofSeconds(3))) {
            var results = f.service.search("  latest Spring AI  ");
            assertEquals(5, results.size());
            assertEquals("Spring AI", results.get(0).title());
            assertEquals("https://spring.io", results.get(0).url());
            assertEquals("Summary", results.get(0).content());
            assertEquals("Bearer " + TEST_KEY, authorization.get());
            var body = new ObjectMapper().readTree(requestBody.get());
            assertEquals("latest Spring AI", body.path("query").asText());
            assertEquals(5, body.path("max_results").asInt());
            assertFalse(body.path("include_raw_content").asBoolean());
            assertFalse(body.path("include_answer").asBoolean());
            assertFalse(body.path("include_images").asBoolean());
        }
    }

    @Test
    void noHeadersAreBoundedByTheRequestDeadline() throws Exception {
        try (Fixture f = new Fixture(exchange -> {}, Duration.ofMillis(750))) {
            long started = System.nanoTime();
            var error = assertThrows(IllegalStateException.class, () -> f.service.search("QA"));
            assertEquals("WebSearchTool failed: network request failed", error.getMessage());
            assertTrue(f.arrived.await(1, TimeUnit.SECONDS));
            assertTrue(Duration.ofNanos(System.nanoTime() - started).toMillis() < 3_000);
        }
    }

    @Test
    void headersAndPartialJsonCannotLeaveTheBodyBlockedForever() throws Exception {
        try (Fixture f = new Fixture(exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write("{\"results\":[".getBytes(StandardCharsets.UTF_8));
            exchange.getResponseBody().flush();
        }, Duration.ofMillis(750))) {
            long started = System.nanoTime();
            var error = assertThrows(IllegalStateException.class, () -> f.service.search("QA"));
            assertEquals("WebSearchTool failed: network request failed", error.getMessage());
            assertTrue(Duration.ofNanos(System.nanoTime() - started).toMillis() < 3_000);
        }
    }

    @Test
    void oversizedChunkedJsonIsRejectedBeforeEndOfBody() throws Exception {
        try (Fixture f = new Fixture(exchange -> {
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write(new byte[1_000_001]);
            exchange.getResponseBody().flush();
        }, Duration.ofSeconds(3))) {
            long started = System.nanoTime();
            var error = assertThrows(IllegalStateException.class, () -> f.service.search("QA"));
            assertEquals("WebSearchTool failed: search response is too large", error.getMessage());
            assertTrue(Duration.ofNanos(System.nanoTime() - started).toMillis() < 2_500);
        }
    }

    @Test
    void redirectsAreRejectedWithoutForwardingAuthorization() throws Exception {
        AtomicInteger leakedRequests = new AtomicInteger();
        try (Fixture f = new Fixture(exchange -> {
            exchange.getResponseHeaders().set("Location", "/leak");
            reply(exchange, 302, "");
        }, Duration.ofSeconds(3))) {
            f.server.createContext("/leak", exchange -> {
                leakedRequests.incrementAndGet();
                reply(exchange, 200, "{\"results\":[]}");
                exchange.close();
            });
            var error = assertThrows(IllegalStateException.class, () -> f.service.search("QA"));
            assertEquals("WebSearchTool failed: Tavily API returned 302", error.getMessage());
            assertEquals(0, leakedRequests.get());
        }
    }

    @Test
    void providerErrorsDoNotExposeBodyOrCredential() throws Exception {
        try (Fixture f = new Fixture(exchange -> reply(exchange, 401, TEST_KEY), Duration.ofSeconds(3))) {
            var error = assertThrows(IllegalStateException.class, () -> f.service.search("QA"));
            assertEquals("WebSearchTool failed: Tavily API returned 401", error.getMessage());
            assertNull(error.getCause());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"results\":[qa-placeholder-not-a-real-key", "{}", "{\"results\":null}", ""})
    void invalidResponsesDoNotLookLikeAValidEmptySearch(String response) throws Exception {
        try (Fixture f = new Fixture(exchange -> reply(exchange, 200, response), Duration.ofSeconds(3))) {
            var error = assertThrows(IllegalStateException.class, () -> f.service.search("QA"));
            assertEquals("WebSearchTool failed: invalid search response", error.getMessage());
            assertFalse(error.getMessage().contains(TEST_KEY));
            assertNull(error.getCause());
        }
    }

    @Test
    void interruptedRequestReturnsAndPreservesTheWorkerInterrupt() throws Exception {
        try (Fixture f = new Fixture(exchange -> {}, Duration.ofSeconds(3))) {
            AtomicReference<Throwable> failure = new AtomicReference<>();
            AtomicBoolean interrupted = new AtomicBoolean();
            Thread worker = Thread.ofPlatform().start(() -> {
                try { f.service.search("QA"); }
                catch (Throwable error) { failure.set(error); }
                finally { interrupted.set(Thread.currentThread().isInterrupted()); }
            });
            try {
                assertTrue(f.arrived.await(2, TimeUnit.SECONDS));
                worker.interrupt();
                worker.join(2_000);
                assertFalse(worker.isAlive());
                assertInstanceOf(IllegalStateException.class, failure.get());
                assertTrue(interrupted.get());
            } finally {
                f.service.shutdown();
                worker.interrupt();
                worker.join(2_000);
            }
        }
    }

    @Test
    void emptyResultsRemainAValidSearch() throws Exception {
        try (Fixture f = new Fixture(exchange -> reply(exchange, 200, "{\"results\":[]}"), Duration.ofSeconds(3))) {
            assertTrue(f.service.search("QA").isEmpty());
        }
    }

    private static void reply(HttpExchange exchange, int status, String content) throws IOException {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            exchange.getResponseBody().write(bytes);
            exchange.getResponseBody().flush();
        }
    }

    private static class Fixture implements AutoCloseable {
        final HttpServer server;
        final TavilySearchService service;
        final CountDownLatch arrived = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final java.util.concurrent.ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

        Fixture(HttpHandler handler, Duration timeout) throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(executor);
            server.createContext("/search", exchange -> {
                arrived.countDown();
                try {
                    handler.handle(exchange);
                    // Tests can keep a header or chunked response deliberately unfinished.
                    release.await(5, TimeUnit.SECONDS);
                } catch (IOException ignored) {
                    // Timeout/cancellation closes the client's socket.
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                } finally { exchange.close(); }
            });
            server.start();
            service = new TavilySearchService(RestClient.builder(),
                    "http://127.0.0.1:" + server.getAddress().getPort(), TEST_KEY,
                    Duration.ofSeconds(1), timeout);
        }

        @Override
        public void close() {
            release.countDown();
            service.shutdown();
            server.stop(0);
            executor.shutdownNow();
        }
    }
}
