package org.ggp.cloud.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SsrfSafeHttpClientTest {
    @ParameterizedTest
    @ValueSource(strings = {
        "http://169.254.169.254/latest/meta-data/",
        "http://metadata.google.internal/computeMetadata/v1/",
        "http://metadata/computeMetadata/v1/",
        "http://127.0.0.1:8080/",
        "http://localhost:9147/",
        "http://10.0.0.1/",
        "http://172.16.0.1/",
        "http://192.168.1.1/",
        "http://[::1]/",
        "http://[64:ff9b::169.254.169.254]/",
        "http://[2002:7f00:0001::]/",
        "http://[2002:a9fe:a9fe::]/",
        "http://[2001:0000:4136:e378:8000:63bf:3fff:fdd2]/",
        "http://[::127.0.0.1]/",
        "http://0.0.0.0/",
        "http://100.64.0.1/",
        "file:///etc/passwd",
        "ftp://example.com/file",
        "http://user:pass@example.com/"
    })
    void blocksUnsafeTargets(String rawUri) {
        SsrfSafeHttpClient client = new SsrfSafeHttpClient();
        assertThrows(SsrfSafeHttpClient.SsrfBlockedException.class, () -> client.validateTargetUri(URI.create(rawUri)));
    }

    @Test
    void fetchesBoundedResponseAndRejectsOversizedBody() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/ok", ex -> {
                byte[] body = "hello ggp".getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "text/plain");
                ex.sendResponseHeaders(200, body.length);
                ex.getResponseBody().write(body);
                ex.close();
            });
            server.createContext("/big", ex -> {
                byte[] body = "x".repeat(2048).getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, body.length);
                ex.getResponseBody().write(body);
                ex.close();
            });
            server.start();
            int port = server.getAddress().getPort();

            SsrfSafeHttpClient client = SsrfSafeHttpClient.forLoopbackTests(512);
            SsrfSafeHttpClient.HttpResult ok = client.get(URI.create("http://127.0.0.1:" + port + "/ok"));
            assertEquals(200, ok.statusCode());
            assertEquals("hello ggp", ok.bodyUtf8());

            assertThrows(IOException.class, () -> client.get(URI.create("http://127.0.0.1:" + port + "/big")));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void enforcesPerRequestTimeoutOverride() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/slow", ex -> {
                try {
                    Thread.sleep(1500L);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                byte[] body = "late".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, body.length);
                ex.getResponseBody().write(body);
                ex.close();
            });
            server.start();
            int port = server.getAddress().getPort();

            SsrfSafeHttpClient client = SsrfSafeHttpClient.forLoopbackTests(512);
            long t0 = System.nanoTime();
            assertThrows(
                java.net.http.HttpTimeoutException.class,
                () -> client.post(
                    URI.create("http://127.0.0.1:" + port + "/slow"),
                    "text/plain",
                    "ping".getBytes(StandardCharsets.UTF_8),
                    java.util.Map.of(),
                    java.time.Duration.ofMillis(250)
                )
            );
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
            org.junit.jupiter.api.Assertions.assertTrue(
                elapsedMs < 1200L,
                "Expected timeoutOverride ~250ms, took " + elapsedMs + "ms"
            );
        } finally {
            server.stop(0);
        }
    }

    @Test
    void enforcesTotalDeadlineOnSlowDripResponseBody() throws Exception {
        var exec = java.util.concurrent.Executors.newCachedThreadPool();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(exec);
        try {
            server.createContext("/drip", ex -> {
                try {
                    ex.getResponseHeaders().add("Content-Type", "text/plain");
                    ex.sendResponseHeaders(200, 0);
                    var os = ex.getResponseBody();
                    os.write('a');
                    os.flush();
                    Thread.sleep(5_000L);
                    os.write('b');
                    os.flush();
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                } catch (IOException ignored) {
                    // Client closed stream on deadline
                } finally {
                    ex.close();
                }
            });
            server.start();
            int port = server.getAddress().getPort();

            SsrfSafeHttpClient client = SsrfSafeHttpClient.forLoopbackTests(512);
            long t0 = System.nanoTime();
            assertThrows(
                java.net.http.HttpTimeoutException.class,
                () -> client.post(
                    URI.create("http://127.0.0.1:" + port + "/drip"),
                    "text/plain",
                    "play".getBytes(StandardCharsets.UTF_8),
                    java.util.Map.of(),
                    java.time.Duration.ofMillis(300)
                )
            );
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
            org.junit.jupiter.api.Assertions.assertTrue(
                elapsedMs < 1500L,
                "Expected slow-drip timeout ~300ms, took " + elapsedMs + "ms"
            );
        } finally {
            server.stop(0);
            exec.shutdownNow();
        }
    }

    @Test
    void enforcesTotalDeadlineAcrossRedirects() throws Exception {
        var exec = java.util.concurrent.Executors.newCachedThreadPool();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(exec);
        try {
            for (int i = 0; i < 3; i++) {
                final int hop = i;
                server.createContext("/r" + hop, ex -> {
                    try {
                        Thread.sleep(200L);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                    ex.getResponseHeaders().add("Location", hop < 2 ? "/r" + (hop + 1) : "/final");
                    ex.sendResponseHeaders(302, -1);
                    ex.close();
                });
            }
            server.createContext("/final", ex -> {
                byte[] body = "ok".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, body.length);
                ex.getResponseBody().write(body);
                ex.close();
            });
            server.start();
            int port = server.getAddress().getPort();

            SsrfSafeHttpClient client = SsrfSafeHttpClient.forLoopbackTests(512);
            long t0 = System.nanoTime();
            assertThrows(
                java.net.http.HttpTimeoutException.class,
                () -> client.post(
                    URI.create("http://127.0.0.1:" + port + "/r0"),
                    "text/plain",
                    "play".getBytes(StandardCharsets.UTF_8),
                    java.util.Map.of(),
                    java.time.Duration.ofMillis(350)
                )
            );
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
            org.junit.jupiter.api.Assertions.assertTrue(
                elapsedMs < 1500L,
                "Expected redirect chain timeout ~350ms, took " + elapsedMs + "ms"
            );
        } finally {
            server.stop(0);
            exec.shutdownNow();
        }
    }

    @Test
    void enforcesPerRequestMaxResponseBytesOverride() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/medium", ex -> {
                byte[] body = "m".repeat(128).getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, body.length);
                ex.getResponseBody().write(body);
                ex.close();
            });
            server.start();
            int port = server.getAddress().getPort();

            SsrfSafeHttpClient client = SsrfSafeHttpClient.forLoopbackTests(512);
            assertThrows(
                IOException.class,
                () -> client.post(
                    URI.create("http://127.0.0.1:" + port + "/medium"),
                    "text/plain",
                    "play".getBytes(StandardCharsets.UTF_8),
                    java.util.Map.of(),
                    java.time.Duration.ofSeconds(2),
                    32
                )
            );
        } finally {
            server.stop(0);
        }
    }

    @Test
    void plainHttpPostUsesHttp11WithoutH2cUpgradeHeaders() throws Exception {
        java.util.concurrent.atomic.AtomicReference<String> seenUpgrade = new java.util.concurrent.atomic.AtomicReference<>("");
        java.util.concurrent.atomic.AtomicReference<String> seenHttp2Settings = new java.util.concurrent.atomic.AtomicReference<>("");
        java.util.concurrent.atomic.AtomicReference<String> seenContentType = new java.util.concurrent.atomic.AtomicReference<>("");
        java.util.concurrent.atomic.AtomicReference<String> seenProtocol = new java.util.concurrent.atomic.AtomicReference<>("");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/bot", ex -> {
                seenUpgrade.set(String.valueOf(ex.getRequestHeaders().getFirst("Upgrade")));
                seenHttp2Settings.set(String.valueOf(ex.getRequestHeaders().getFirst("HTTP2-Settings")));
                seenContentType.set(String.valueOf(ex.getRequestHeaders().getFirst("Content-Type")));
                seenProtocol.set(ex.getProtocol());
                ex.getRequestBody().readAllBytes();
                byte[] body = "((name Bot)(status available))".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, body.length);
                ex.getResponseBody().write(body);
                ex.close();
            });
            server.start();
            int port = server.getAddress().getPort();

            SsrfSafeHttpClient client = SsrfSafeHttpClient.forLoopbackTests(4096);
            SsrfSafeHttpClient.HttpResult result = client.post(
                URI.create("http://127.0.0.1:" + port + "/bot"),
                "text/acl",
                "( INFO )".getBytes(StandardCharsets.UTF_8),
                java.util.Map.of("Accept", "text/delim")
            );
            org.junit.jupiter.api.Assertions.assertEquals(200, result.statusCode());
            org.junit.jupiter.api.Assertions.assertEquals("HTTP/1.1", seenProtocol.get());
            org.junit.jupiter.api.Assertions.assertEquals("null", seenUpgrade.get(), "Must not send h2c Upgrade header on plain HTTP");
            org.junit.jupiter.api.Assertions.assertEquals("null", seenHttp2Settings.get(), "Must not send HTTP2-Settings header on plain HTTP");
            org.junit.jupiter.api.Assertions.assertEquals("text/acl", seenContentType.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void stripsSensitiveHeadersOnCrossOriginRedirect() throws Exception {
        java.util.concurrent.atomic.AtomicReference<String> seenAuth = new java.util.concurrent.atomic.AtomicReference<>("");
        java.util.concurrent.atomic.AtomicReference<String> seenCookie = new java.util.concurrent.atomic.AtomicReference<>("");
        java.util.concurrent.atomic.AtomicReference<String> seenCustom = new java.util.concurrent.atomic.AtomicReference<>("");
        HttpServer target = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        HttpServer source = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            target.createContext("/dest", ex -> {
                seenAuth.set(String.valueOf(ex.getRequestHeaders().getFirst("Authorization")));
                seenCookie.set(String.valueOf(ex.getRequestHeaders().getFirst("Cookie")));
                seenCustom.set(String.valueOf(ex.getRequestHeaders().getFirst("X-Trace")));
                byte[] body = "ok".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, body.length);
                ex.getResponseBody().write(body);
                ex.close();
            });
            target.start();
            int targetPort = target.getAddress().getPort();

            source.createContext("/start", ex -> {
                ex.getResponseHeaders().add("Location", "http://127.0.0.1:" + targetPort + "/dest");
                ex.sendResponseHeaders(302, -1);
                ex.close();
            });
            source.start();
            int sourcePort = source.getAddress().getPort();

            SsrfSafeHttpClient client = SsrfSafeHttpClient.forLoopbackTests(4096);
            SsrfSafeHttpClient.HttpResult result = client.get(
                URI.create("http://127.0.0.1:" + sourcePort + "/start"),
                java.util.Map.of(
                    "Authorization", "Bearer secret",
                    "Cookie", "session=xyz",
                    "X-Trace", "keep-me"
                )
            );
            assertEquals(200, result.statusCode());
            assertEquals("null", seenAuth.get(), "Authorization must be stripped on cross-origin redirect");
            assertEquals("null", seenCookie.get(), "Cookie must be stripped on cross-origin redirect");
            assertEquals("keep-me", seenCustom.get(), "Non-sensitive headers may remain");
        } finally {
            source.stop(0);
            target.stop(0);
        }
    }

    @Test
    void wrapsMalformedRedirectLocationInIoException() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/bad", ex -> {
                ex.getResponseHeaders().add("Location", "http://[::bad");
                ex.sendResponseHeaders(302, -1);
                ex.close();
            });
            server.start();
            int port = server.getAddress().getPort();

            SsrfSafeHttpClient client = SsrfSafeHttpClient.forLoopbackTests(4096);
            IOException ex = assertThrows(
                IOException.class,
                () -> client.get(URI.create("http://127.0.0.1:" + port + "/bad"))
            );
            org.junit.jupiter.api.Assertions.assertTrue(ex.getMessage().contains("Malformed redirect Location"), ex.getMessage());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void dnsValidationDoesNotDeadlockWhenCalledFromPinnedVirtualThreads() throws Exception {
        var serverExec = java.util.concurrent.Executors.newCachedThreadPool();
        var vtExec = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(serverExec);
        try {
            server.createContext("/ok", ex -> {
                byte[] body = "ok".getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "text/plain");
                ex.sendResponseHeaders(200, body.length);
                ex.getResponseBody().write(body);
                ex.close();
            });
            server.start();
            int port = server.getAddress().getPort();
            URI uri = URI.create("http://127.0.0.1:" + port + "/ok");

            SsrfSafeHttpClient client = new SsrfSafeHttpClient(
                java.time.Duration.ofSeconds(2),
                java.time.Duration.ofSeconds(3),
                512,
                3,
                true
            );
            int workers = Math.max(8, Runtime.getRuntime().availableProcessors() * 2);
            java.util.concurrent.CountDownLatch startGate = new java.util.concurrent.CountDownLatch(1);
            java.util.List<java.util.concurrent.Future<SsrfSafeHttpClient.HttpResult>> futures = new java.util.ArrayList<>(workers);
            for (int i = 0; i < workers; i++) {
                futures.add(vtExec.submit(() -> {
                    startGate.await();
                    synchronized (new Object()) {
                        return client.get(uri);
                    }
                }));
            }
            startGate.countDown();
            for (var future : futures) {
                SsrfSafeHttpClient.HttpResult res = future.get(5, java.util.concurrent.TimeUnit.SECONDS);
                assertEquals(200, res.statusCode());
                assertEquals("ok", res.bodyUtf8());
            }
        } finally {
            vtExec.shutdownNow();
            server.stop(0);
            serverExec.shutdownNow();
        }
    }
}
