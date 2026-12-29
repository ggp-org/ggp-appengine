package org.ggp.cloud.sse;

import java.io.IOException;
import java.io.Writer;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Topic-keyed Server-Sent Events (SSE) broadcaster with bounded replay buffer,
 * {@code Last-Event-ID} catch-up, periodic keepalives, and automatic graceful
 * disconnect (default 50s) to stay cleanly under Firebase Hosting's 60s timeout.
 */
public final class SseBroadcaster {
    public static final Duration DEFAULT_MAX_CONNECTION_DURATION = Duration.ofSeconds(50);
    public static final Duration DEFAULT_HEARTBEAT_INTERVAL = Duration.ofSeconds(15);
    public static final int DEFAULT_HISTORY_SIZE = 200;

    private final int historySize;
    private final int retryMillis;
    private final ConcurrentHashMap<String, TopicState> topics = new ConcurrentHashMap<>();

    public record SseEvent(long id, String eventName, String data) {
        public String format() {
            StringBuilder sb = new StringBuilder();
            sb.append("id: ").append(id).append('\n');
            if (eventName != null && !eventName.isBlank()) {
                sb.append("event: ").append(eventName).append('\n');
            }
            String safeData = data == null ? "" : data;
            for (String line : safeData.split("\r?\n", -1)) {
                sb.append("data: ").append(line).append('\n');
            }
            sb.append('\n');
            return sb.toString();
        }
    }

    private static final class TopicState {
        final AtomicLong seq = new AtomicLong(0);
        final Deque<SseEvent> history = new ArrayDeque<>();
        final Set<BlockingQueue<SseEvent>> subscribers = new CopyOnWriteArraySet<>();
    }

    public SseBroadcaster() {
        this(DEFAULT_HISTORY_SIZE, 1000);
    }

    public SseBroadcaster(int historySize, int retryMillis) {
        if (historySize <= 0) {
            throw new IllegalArgumentException("historySize must be positive");
        }
        this.historySize = historySize;
        this.retryMillis = retryMillis;
    }

    public SseEvent publish(String topic, String eventName, String data) {
        TopicState state = topics.computeIfAbsent(topic, k -> new TopicState());
        SseEvent event;
        synchronized (state.history) {
            long id = state.seq.incrementAndGet();
            event = new SseEvent(id, eventName, data);
            state.history.addLast(event);
            while (state.history.size() > historySize) {
                state.history.pollFirst();
            }
        }
        for (BlockingQueue<SseEvent> queue : state.subscribers) {
            if (!queue.offer(event)) {
                // Slow consumer: drop oldest to keep bounded memory
                queue.poll();
                queue.offer(event);
            }
        }
        return event;
    }

    public List<SseEvent> replaySince(String topic, long lastEventId) {
        TopicState state = topics.get(topic);
        if (state == null) {
            return List.of();
        }
        List<SseEvent> missed = new ArrayList<>();
        synchronized (state.history) {
            for (SseEvent event : state.history) {
                if (event.id() > lastEventId) {
                    missed.add(event);
                }
            }
        }
        return missed;
    }

    /**
     * Streams SSE events for {@code topic} to {@code writer} until {@code maxDuration}
     * elapses or the client disconnects.
     */
    public void stream(
        String topic,
        Long lastEventId,
        Writer writer,
        Duration maxDuration,
        Duration heartbeatInterval
    ) throws IOException, InterruptedException {
        TopicState state = topics.computeIfAbsent(topic, k -> new TopicState());
        BlockingQueue<SseEvent> queue = new LinkedBlockingQueue<>(historySize);
        state.subscribers.add(queue);
        long lastSentId = lastEventId != null ? lastEventId : 0L;
        try {
            writer.write("retry: " + retryMillis + "\n\n");
            writer.flush();

            if (lastEventId != null) {
                for (SseEvent missed : replaySince(topic, lastEventId)) {
                    writer.write(missed.format());
                    lastSentId = missed.id();
                }
                writer.flush();
            }

            long deadlineNanos = System.nanoTime() + maxDuration.toNanos();
            long heartbeatMillis = Math.max(50, heartbeatInterval.toMillis());
            while (true) {
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0) {
                    writer.write(": reconnect\n\n");
                    writer.flush();
                    break;
                }
                long waitMillis = Math.min(heartbeatMillis, Math.max(1, TimeUnit.NANOSECONDS.toMillis(remainingNanos)));
                SseEvent event = queue.poll(waitMillis, TimeUnit.MILLISECONDS);
                if (event == null) {
                    writer.write(": keepalive\n\n");
                    writer.flush();
                    continue;
                }
                // Deduplicate events already sent during catch-up replay
                if (event.id() <= lastSentId) {
                    continue;
                }
                writer.write(event.format());
                writer.flush();
                lastSentId = event.id();
            }
        } finally {
            state.subscribers.remove(queue);
        }
    }

    public int subscriberCount(String topic) {
        TopicState state = topics.get(topic);
        return state == null ? 0 : state.subscribers.size();
    }
}
