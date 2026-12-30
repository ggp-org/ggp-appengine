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
}
