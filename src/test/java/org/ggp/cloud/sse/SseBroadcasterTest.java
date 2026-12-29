package org.ggp.cloud.sse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.StringWriter;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

class SseBroadcasterTest {
    @Test
    void replaysMissedEventsAndReconnectsGracefully() throws Exception {
        SseBroadcaster broadcaster = new SseBroadcaster(10, 1000);
        SseBroadcaster.SseEvent e1 = broadcaster.publish("match-1", "update", "{\"step\":1}");
        broadcaster.publish("match-1", "update", "{\"step\":2}");

        List<SseBroadcaster.SseEvent> missed = broadcaster.replaySince("match-1", e1.id());
        assertEquals(1, missed.size());
        assertEquals("{\"step\":2}", missed.get(0).data());

        StringWriter writer = new StringWriter();
        ExecutorService exec = Executors.newSingleThreadExecutor();
        try {
            Future<?> streamTask = exec.submit(() -> {
                try {
                    broadcaster.stream("match-1", e1.id(), writer, Duration.ofMillis(250), Duration.ofMillis(100));
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            Thread.sleep(60);
            broadcaster.publish("match-1", "update", "{\"step\":3}");
            streamTask.get();
        } finally {
            exec.shutdownNow();
        }

        String output = writer.toString();
        assertTrue(output.contains("retry: 1000"));
        assertFalse(output.contains("{\"step\":1}"));
        assertTrue(output.contains("{\"step\":2}"));
        assertTrue(output.contains("{\"step\":3}"));
        assertTrue(output.contains(": reconnect"));
    }
}
