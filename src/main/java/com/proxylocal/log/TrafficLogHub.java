package com.proxylocal.log;

import com.proxylocal.config.ProxyConfig;
import com.proxylocal.json.JsonCodec;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * In-memory bounded traffic ring buffer + realtime Server-Sent Events (SSE) broadcaster.
 */
public final class TrafficLogHub {
    private final Deque<TrafficEntry> entries = new ArrayDeque<>();
    private final CopyOnWriteArrayList<SseClient> subscribers = new CopyOnWriteArrayList<>();
    private final AtomicLong idGenerator = new AtomicLong(0);
    private final ScheduledExecutorService heartbeatScheduler;
    private final long startedAtEpochMs = System.currentTimeMillis();

    private volatile int maxEntries;
    private long totalRequests;
    private long successCount;
    private long clientErrorCount;
    private long serverErrorCount;
    private long totalDurationMs;

    public TrafficLogHub(int maxEntries) {
        this.maxEntries = Math.max(50, maxEntries);
        this.heartbeatScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "proxy-sse-heartbeat");
            t.setDaemon(true);
            return t;
        });
        this.heartbeatScheduler.scheduleAtFixedRate(this::sendHeartbeats, 15, 15, TimeUnit.SECONDS);
    }

    public long nextId() {
        return idGenerator.incrementAndGet();
    }

    public void setMaxEntries(int maxEntries) {
        int clamped = Math.max(50, Math.min(maxEntries, 5000));
        synchronized (entries) {
            this.maxEntries = clamped;
            while (entries.size() > this.maxEntries) {
                entries.removeLast();
            }
        }
    }

    public void record(TrafficEntry entry) {
        synchronized (entries) {
            entries.addFirst(entry);
            while (entries.size() > maxEntries) {
                entries.removeLast();
            }
            totalRequests++;
            totalDurationMs += Math.max(0, entry.getDurationMs());
            int status = entry.getStatus();
            if (status >= 200 && status < 400) {
                successCount++;
            } else if (status >= 400 && status < 500) {
                clientErrorCount++;
            } else {
                serverErrorCount++;
            }
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("entry", entry.toMap());
        payload.put("stats", getStats());
        broadcast("traffic", JsonCodec.stringify(payload));
    }

    public List<Map<String, Object>> getRecentEntries(int limit) {
        List<Map<String, Object>> result = new ArrayList<>();
        synchronized (entries) {
            int count = 0;
            for (TrafficEntry entry : entries) {
                if (limit > 0 && count >= limit) {
                    break;
                }
                result.add(entry.toMap());
                count++;
            }
        }
        return result;
    }

    public Map<String, Object> getStats() {
        synchronized (entries) {
            Map<String, Object> stats = new LinkedHashMap<>();
            stats.put("totalRequests", totalRequests);
            stats.put("successCount", successCount);
            stats.put("clientErrorCount", clientErrorCount);
            stats.put("serverErrorCount", serverErrorCount);
            stats.put("avgDurationMs", totalRequests == 0 ? 0 : Math.round((double) totalDurationMs / totalRequests));
            stats.put("bufferedLogs", entries.size());
            stats.put("maxLogEntries", maxEntries);
            stats.put("activeSseClients", subscribers.size());
            stats.put("uptimeSeconds", (System.currentTimeMillis() - startedAtEpochMs) / 1000L);
            return stats;
        }
    }

    public void clear() {
        synchronized (entries) {
            entries.clear();
            totalRequests = 0;
            successCount = 0;
            clientErrorCount = 0;
            serverErrorCount = 0;
            totalDurationMs = 0;
        }
        broadcast("clear", JsonCodec.stringify(Map.of(
                "clearedAt", Instant.now().toString(),
                "stats", getStats()
        )));
    }

    public void broadcastConfigUpdated(ProxyConfig config) {
        broadcast("config", JsonCodec.stringify(config.toMap()));
    }

    public void broadcastCustomEvent(String eventName, String jsonData) {
        broadcast(eventName, jsonData);
    }

    public SseClient registerSseClient(OutputStream outputStream) throws IOException {
        SseClient client = new SseClient(outputStream);
        subscribers.add(client);
        client.sendEvent("connected", JsonCodec.stringify(Map.of(
                "connectedAt", Instant.now().toString(),
                "stats", getStats()
        )));
        return client;
    }

    public void unregisterSseClient(SseClient client) {
        subscribers.remove(client);
        client.closeQuietly();
    }

    public void shutdown() {
        heartbeatScheduler.shutdownNow();
        for (SseClient client : subscribers) {
            client.closeQuietly();
        }
        subscribers.clear();
    }

    private void broadcast(String eventName, String jsonData) {
        for (SseClient client : subscribers) {
            try {
                client.sendEvent(eventName, jsonData);
            } catch (IOException e) {
                unregisterSseClient(client);
            }
        }
    }

    private void sendHeartbeats() {
        for (SseClient client : subscribers) {
            try {
                client.sendComment("keepalive");
            } catch (IOException e) {
                unregisterSseClient(client);
            }
        }
    }

    public static final class SseClient {
        private final OutputStream out;
        private volatile boolean open = true;

        SseClient(OutputStream out) {
            this.out = out;
        }

        public boolean isOpen() {
            return open;
        }

        public synchronized void sendEvent(String event, String data) throws IOException {
            if (!open) {
                throw new IOException("SSE client closed");
            }
            String frame = "event: " + event + "\ndata: " + data.replace("\n", "\ndata: ") + "\n\n";
            out.write(frame.getBytes(StandardCharsets.UTF_8));
            out.flush();
        }

        public synchronized void sendComment(String comment) throws IOException {
            if (!open) {
                throw new IOException("SSE client closed");
            }
            String frame = ": " + comment + "\n\n";
            out.write(frame.getBytes(StandardCharsets.UTF_8));
            out.flush();
        }

        public synchronized void closeQuietly() {
            open = false;
            try {
                out.close();
            } catch (IOException ignored) {
            }
        }
    }
}
