package org.ggp.cloud.sse;

import java.io.IOException;
import java.io.Writer;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Topic-keyed Server-Sent Events (SSE) broadcaster with bounded replay buffer,
 * {@code Last-Event-ID} catch-up, idle-topic eviction, topic/stream caps,
 * periodic keepalives, and automatic graceful disconnect (default 50s) to stay
 * cleanly under Firebase Hosting's 60s timeout.
 */
public final class SseBroadcaster {
    public static final Duration DEFAULT_MAX_CONNECTION_DURATION = Duration.ofSeconds(50);
    public static final Duration DEFAULT_HEARTBEAT_INTERVAL = Duration.ofSeconds(15);
    public static final int DEFAULT_HISTORY_SIZE = 200;
    public static final int DEFAULT_MAX_TOPICS = 1024;
    public static final int DEFAULT_MAX_CONCURRENT_STREAMS = 256;
    public static final Duration DEFAULT_IDLE_TOPIC_TTL = Duration.ofMinutes(10);

    private final int historySize;
    private final int retryMillis;
    private final int maxTopics;
    private final int maxConcurrentStreams;
    private final long idleTopicTtlNanos;
    private final AtomicInteger activeStreams = new AtomicInteger(0);
    private final ConcurrentHashMap<String, TopicState> topics = new ConcurrentHashMap<>();

    public record SseEvent(long id, String eventName, String data) {
        public String format() {
            StringBuilder sb = new StringBuilder();
            sb.append("id: ").append(id).append('\n');
            if (eventName != null && !eventName.isBlank()) {
                String sanitized = eventName.replace("\r", "").replace("\n", "");
                if (!sanitized.isBlank()) {
                    sb.append("event: ").append(sanitized).append('\n');
                }
            }
            String safeData = data == null ? "" : data;
            for (String line : safeData.split("\r\n|\r|\n", -1)) {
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
        volatile long lastActivityNanos = System.nanoTime();

        void touch() {
            lastActivityNanos = System.nanoTime();
        }
    }

    public SseBroadcaster() {
        this(DEFAULT_HISTORY_SIZE, 1000, DEFAULT_MAX_TOPICS, DEFAULT_MAX_CONCURRENT_STREAMS, DEFAULT_IDLE_TOPIC_TTL);
    }

    public SseBroadcaster(int historySize, int retryMillis) {
        this(historySize, retryMillis, DEFAULT_MAX_TOPICS, DEFAULT_MAX_CONCURRENT_STREAMS, DEFAULT_IDLE_TOPIC_TTL);
    }

    public SseBroadcaster(
        int historySize,
        int retryMillis,
        int maxTopics,
        int maxConcurrentStreams,
        Duration idleTopicTtl
    ) {
        if (historySize <= 0) {
            throw new IllegalArgumentException("historySize must be positive");
        }
        if (maxTopics <= 0) {
            throw new IllegalArgumentException("maxTopics must be positive");
        }
        if (maxConcurrentStreams <= 0) {
            throw new IllegalArgumentException("maxConcurrentStreams must be positive");
        }
        this.historySize = historySize;
        this.retryMillis = retryMillis;
        this.maxTopics = maxTopics;
        this.maxConcurrentStreams = maxConcurrentStreams;
        this.idleTopicTtlNanos = (idleTopicTtl == null || idleTopicTtl.isNegative())
            ? DEFAULT_IDLE_TOPIC_TTL.toNanos()
            : idleTopicTtl.toNanos();
    }

    public SseEvent publish(String topic, String eventName, String data) {
        evictIdleTopicsIfNeeded();
        TopicState state = getOrCreateTopic(topic);
        if (state == null) {
            // Topic cap reached with all topics actively subscribed; drop event safely without OOM.
            return new SseEvent(0L, eventName, data);
        }
        state.touch();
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
            long currentSeq = state.seq.get();
            // If client's Last-Event-ID is ahead of current sequence (restart or different instance),
            // replay all buffered history rather than silently dropping events.
            long effectiveLastId = lastEventId > currentSeq ? 0L : lastEventId;
            for (SseEvent event : state.history) {
                if (event.id() > effectiveLastId) {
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
        if (activeStreams.incrementAndGet() > maxConcurrentStreams) {
            activeStreams.decrementAndGet();
            throw new IllegalStateException("Too many concurrent SSE streams (max " + maxConcurrentStreams + ")");
        }
        TopicState state = null;
        BlockingQueue<SseEvent> queue = new LinkedBlockingQueue<>(historySize);
        try {
            evictIdleTopicsIfNeeded();
            state = getOrCreateTopic(topic);
            if (state == null) {
                throw new IllegalStateException("Too many active SSE topics (max " + maxTopics + ")");
            }
            state.touch();
            state.subscribers.add(queue);
            long currentSeq = state.seq.get();
            long lastSentId = (lastEventId != null && lastEventId <= currentSeq) ? lastEventId : 0L;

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
            if (state != null) {
                state.subscribers.remove(queue);
                state.touch();
            }
            activeStreams.decrementAndGet();
            evictIdleTopicsIfNeeded();
        }
    }

    private TopicState getOrCreateTopic(String topic) {
        TopicState existing = topics.get(topic);
        if (existing != null) {
            return existing;
        }
        if (topics.size() >= maxTopics) {
            evictIdleTopics(true);
            if (topics.size() >= maxTopics) {
                // Evict oldest unsubscribed topic to make room if possible.
                String oldestKey = null;
                long oldestNanos = Long.MAX_VALUE;
                for (Map.Entry<String, TopicState> entry : topics.entrySet()) {
                    TopicState ts = entry.getValue();
                    if (ts.subscribers.isEmpty() && ts.lastActivityNanos < oldestNanos) {
                        oldestNanos = ts.lastActivityNanos;
                        oldestKey = entry.getKey();
                    }
                }
                if (oldestKey != null) {
                    topics.remove(oldestKey);
                } else {
                    return null;
                }
            }
        }
        return topics.computeIfAbsent(topic, k -> new TopicState());
    }

    public int evictIdleTopics() {
        return evictIdleTopics(false);
    }

    private void evictIdleTopicsIfNeeded() {
        if (topics.size() > maxTopics / 2) {
            evictIdleTopics(false);
        }
    }

    private int evictIdleTopics(boolean forceEmptyHistoryCheck) {
        long now = System.nanoTime();
        int removed = 0;
        Iterator<Map.Entry<String, TopicState>> it = topics.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, TopicState> entry = it.next();
            TopicState ts = entry.getValue();
            if (!ts.subscribers.isEmpty()) {
                continue;
            }
            long idle = now - ts.lastActivityNanos;
            if (idle >= idleTopicTtlNanos || (forceEmptyHistoryCheck && idle >= 0 && ts.history.isEmpty())) {
                if (topics.remove(entry.getKey(), ts)) {
                    removed++;
                }
            }
        }
        return removed;
    }

    public int subscriberCount(String topic) {
        TopicState state = topics.get(topic);
        return state == null ? 0 : state.subscribers.size();
    }

    public int topicCount() {
        return topics.size();
    }

    public int activeStreamCount() {
        return activeStreams.get();
    }
}
