package com.proxylocal.bridge;

import com.proxylocal.json.JsonCodec;
import com.proxylocal.log.TrafficLogHub;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

/**
 * High-concurrency Bulk Proxy Scanner (default 8 parallel workers) supporting:
 * 1. Pre-import scanning of raw proxy lists (50–100+ lines) with live SSE progress & cancellation.
 * 2. In-place re-scanning of all saved profiles with persistent lastScan snapshots.
 * Every proxy is probed strictly through itself (GeoIP + ip-api hosting/proxy + ARIN/RIR RDAP + Cloudflare Edge)
 * and scored against the active ProxyGatekeeper policy.
 */
public final class BulkProxyScanner {

    public static final int DEFAULT_CONCURRENCY = 8;
    private static final int BULK_CONNECT_TIMEOUT_MS = 7_000;
    private static final int BULK_READ_TIMEOUT_MS = 9_000;
    private static final int MAX_RETAINED_JOBS = 12;

    public static final class ScanItem {
        public final int index;
        public final String raw;
        public final String profileId;
        public final String name;
        public final ProxyProfile parsedProfile;
        public volatile String status = "pending"; // pending, running, done, error, cancelled
        public volatile ProxyScanSnapshot snapshot;
        public volatile ProxyGatekeeper.GatekeeperResult verdict;
        public volatile String parseError = "";

        ScanItem(int index, String raw, String profileId, String name, ProxyProfile parsedProfile, String parseError) {
            this.index = index;
            this.raw = raw;
            this.profileId = profileId == null ? "" : profileId;
            this.name = name == null ? "" : name;
            this.parsedProfile = parsedProfile;
            this.parseError = parseError == null ? "" : parseError;
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("index", index);
            m.put("raw", raw);
            m.put("profileId", profileId);
            m.put("name", name);
            m.put("status", status);
            if (!parseError.isBlank()) {
                m.put("parseError", parseError);
            }
            if (parsedProfile != null) {
                m.put("host", parsedProfile.getHost());
                m.put("port", parsedProfile.getPort());
                m.put("protocol", parsedProfile.getProtocol());
            }
            if (snapshot != null) {
                m.put("scan", snapshot.toMap());
            }
            if (verdict != null) {
                m.put("gatekeeper", verdict.toMap());
            }
            return m;
        }
    }

    public static final class ScanJob {
        public final String jobId;
        public final String type; // "raw_lines" or "saved_profiles"
        public final String gatekeeperMode;
        public final String allowedCountries;
        public final int maxLatencyMs;
        public final int concurrency;
        public final String startedAt;
        public final List<ScanItem> items;

        public volatile String status = "running"; // running, completed, cancelled
        public volatile String finishedAt = "";
        public final AtomicBoolean cancelled = new AtomicBoolean(false);
        public final AtomicInteger completedCount = new AtomicInteger(0);
        public final AtomicInteger passedCount = new AtomicInteger(0);
        public final AtomicInteger failedPolicyCount = new AtomicInteger(0);
        public final AtomicInteger deadCount = new AtomicInteger(0);
        final List<Future<?>> futures = Collections.synchronizedList(new ArrayList<>());

        ScanJob(
                String jobId,
                String type,
                String gatekeeperMode,
                String allowedCountries,
                int maxLatencyMs,
                int concurrency,
                List<ScanItem> items
        ) {
            this.jobId = jobId;
            this.type = type;
            this.gatekeeperMode = gatekeeperMode;
            this.allowedCountries = allowedCountries;
            this.maxLatencyMs = maxLatencyMs;
            this.concurrency = concurrency;
            this.startedAt = Instant.now().toString();
            this.items = Collections.unmodifiableList(items);
        }

        public Map<String, Object> toSummaryMap(ScanItem latestItem) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("jobId", jobId);
            m.put("type", type);
            m.put("status", status);
            m.put("gatekeeperMode", gatekeeperMode);
            m.put("allowedCountries", allowedCountries);
            m.put("maxLatencyMs", maxLatencyMs);
            m.put("concurrency", concurrency);
            m.put("startedAt", startedAt);
            m.put("finishedAt", finishedAt);
            m.put("total", items.size());
            m.put("completed", completedCount.get());
            m.put("passedCount", passedCount.get());
            m.put("failedPolicyCount", failedPolicyCount.get());
            m.put("deadCount", deadCount.get());
            if (latestItem != null) {
                m.put("latestItem", latestItem.toMap());
            }
            return m;
        }

        public Map<String, Object> toFullMap() {
            Map<String, Object> m = toSummaryMap(null);
            List<Map<String, Object>> list = new ArrayList<>(items.size());
            for (ScanItem item : items) {
                list.add(item.toMap());
            }
            m.put("items", list);
            return m;
        }
    }

    private final TrafficLogHub logHub;
    private final ExecutorService workerPool;
    private final ExecutorService coordinatorPool;
    private final ConcurrentHashMap<String, ScanJob> jobs = new ConcurrentHashMap<>();
    private final List<String> jobOrder = Collections.synchronizedList(new ArrayList<>());
    private volatile String latestJobId = "";

    public BulkProxyScanner(TrafficLogHub logHub) {
        this.logHub = logHub;
        AtomicInteger workerSeq = new AtomicInteger(0);
        this.workerPool = Executors.newFixedThreadPool(16, r -> {
            Thread t = new Thread(r, "bulk-scan-worker-" + workerSeq.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        AtomicInteger coordSeq = new AtomicInteger(0);
        this.coordinatorPool = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "bulk-scan-coord-" + coordSeq.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
    }

    public void shutdown() {
        for (ScanJob job : jobs.values()) {
            job.cancelled.set(true);
        }
        coordinatorPool.shutdownNow();
        workerPool.shutdownNow();
    }

    public ScanJob startRawLinesScan(
            List<String> rawLines,
            String defaultProtocol,
            String gatekeeperMode,
            String allowedCountries,
            int maxLatencyMs,
            int concurrency
    ) {
        List<ScanItem> items = new ArrayList<>();
        Set<String> dedup = new LinkedHashSet<>();
        int idx = 0;
        if (rawLines != null) {
            for (String line : rawLines) {
                if (line == null) continue;
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("//")) continue;
                if (!dedup.add(trimmed)) continue;
                try {
                    ProxyProfile parsed = ProxyProfile.parseQuickString(trimmed, null, defaultProtocol);
                    items.add(new ScanItem(idx++, trimmed, "", parsed.getName(), parsed, ""));
                } catch (IllegalArgumentException e) {
                    ScanItem bad = new ScanItem(idx++, trimmed, "", trimmed, null, e.getMessage());
                    bad.status = "error";
                    bad.snapshot = ProxyScanSnapshot.fromError("Sai định dạng: " + e.getMessage(), 0L);
                    bad.verdict = ProxyGatekeeper.evaluate(bad.snapshot, gatekeeperMode, allowedCountries, maxLatencyMs);
                    items.add(bad);
                }
            }
        }
        if (items.isEmpty()) {
            throw new IllegalArgumentException("Danh sách proxy trống — hãy dán ít nhất 1 dòng proxy.");
        }
        return launchJob("raw_lines", items, gatekeeperMode, allowedCountries, maxLatencyMs, concurrency, null, null);
    }

    public ScanJob startSavedProfilesScan(
            List<ProxyProfile> profiles,
            String gatekeeperMode,
            String allowedCountries,
            int maxLatencyMs,
            int concurrency,
            BiConsumer<String, ProxyScanSnapshot> onProfileScanned,
            Runnable onProgressSync
    ) {
        if (profiles == null || profiles.isEmpty()) {
            throw new IllegalArgumentException("Chưa có Proxy Profile nào để quét.");
        }
        List<ScanItem> items = new ArrayList<>(profiles.size());
        int idx = 0;
        for (ProxyProfile p : profiles) {
            if (p == null) continue;
            items.add(new ScanItem(idx++, p.toCompactString(), p.getId(), p.getName(), p, ""));
        }
        return launchJob("saved_profiles", items, gatekeeperMode, allowedCountries, maxLatencyMs, concurrency,
                onProfileScanned, onProgressSync);
    }

    public Map<String, Object> getJobSnapshot(String jobId) {
        ScanJob job = jobs.get(jobId);
        if (job == null) {
            throw new IllegalArgumentException("Không tìm thấy phiên quét: " + jobId);
        }
        return job.toFullMap();
    }

    public Map<String, Object> getLatestJobSnapshot() {
        if (latestJobId == null || latestJobId.isBlank()) {
            return null;
        }
        ScanJob job = jobs.get(latestJobId);
        return job != null ? job.toFullMap() : null;
    }

    public Map<String, Object> cancelJob(String jobId) {
        ScanJob job = jobs.get(jobId);
        if (job == null) {
            throw new IllegalArgumentException("Không tìm thấy phiên quét: " + jobId);
        }
        job.cancelled.set(true);
        synchronized (job.futures) {
            for (Future<?> f : job.futures) {
                f.cancel(true);
            }
        }
        for (ScanItem item : job.items) {
            if ("pending".equals(item.status)) {
                item.status = "cancelled";
            }
        }
        if ("running".equals(job.status)) {
            job.status = "cancelled";
            job.finishedAt = Instant.now().toString();
            broadcastEvent("scan_done", job.toFullMap());
        }
        return job.toFullMap();
    }

    public List<ProxyProfile> buildProfilesFromJob(
            String jobId,
            boolean onlyPassed,
            List<Integer> selectedIndices,
            String customMode,
            String customAllowedCountries,
            Integer customMaxLatencyMs
    ) {
        ScanJob job = jobs.get(jobId);
        if (job == null) {
            throw new IllegalArgumentException("Không tìm thấy phiên quét: " + jobId);
        }
        Set<Integer> idxFilter = (selectedIndices != null && !selectedIndices.isEmpty())
                ? new LinkedHashSet<>(selectedIndices) : null;
        String effMode = (customMode != null && !customMode.isBlank()) ? ProxyGatekeeper.normalizeMode(customMode) : job.gatekeeperMode;
        String effAllowed = customAllowedCountries != null ? ProxyGatekeeper.normalizeAllowedCountries(customAllowedCountries) : job.allowedCountries;
        int effMaxLat = customMaxLatencyMs != null ? customMaxLatencyMs : job.maxLatencyMs;

        List<ProxyProfile> out = new ArrayList<>();
        for (ScanItem item : job.items) {
            if (item.parsedProfile == null) continue;
            if (idxFilter != null && !idxFilter.contains(item.index)) continue;
            if (onlyPassed) {
                if (item.snapshot == null || !item.snapshot.ok) continue;
                ProxyGatekeeper.GatekeeperResult v = ProxyGatekeeper.evaluate(item.snapshot, effMode, effAllowed, effMaxLat);
                if (!v.passed()) continue;
            }
            ProxyProfile p = item.parsedProfile;
            if (item.snapshot != null) {
                String label = buildFriendlyName(p, item.snapshot);
                String proto = !item.snapshot.detectedProtocol.isBlank() ? item.snapshot.detectedProtocol : p.getProtocol();
                p = new ProxyProfile(
                        null, label, proto,
                        p.getHost(), p.getPort(), p.getUsername(), p.getPassword(),
                        0, p.getBrowserEngine(), p.getCustomBrowserPath(), p.getCdpMode(),
                        p.isFingerprintNoise(), ProxyProfile.generateRandomSeed(), p.getWindowSize(),
                        item.snapshot
                );
            }
            out.add(p);
        }
        return out;
    }

    private ScanJob launchJob(
            String type,
            List<ScanItem> items,
            String rawMode,
            String rawAllowedCountries,
            int maxLatencyMs,
            int requestedConcurrency,
            BiConsumer<String, ProxyScanSnapshot> onProfileScanned,
            Runnable onProgressSync
    ) {
        String jobId = "scan-" + UUID.randomUUID().toString().substring(0, 8);
        String mode = ProxyGatekeeper.normalizeMode(rawMode);
        String allowed = ProxyGatekeeper.normalizeAllowedCountries(rawAllowedCountries);
        int conc = Math.min(16, Math.max(1, requestedConcurrency > 0 ? requestedConcurrency : DEFAULT_CONCURRENCY));

        ScanJob job = new ScanJob(jobId, type, mode, allowed, maxLatencyMs, conc, items);
        registerJob(job);

        // Pre-count parse-error items
        for (ScanItem item : items) {
            if ("error".equals(item.status)) {
                job.completedCount.incrementAndGet();
                job.deadCount.incrementAndGet();
            }
        }

        broadcastEvent("scan_progress", job.toSummaryMap(null));

        coordinatorPool.submit(() -> runJob(job, onProfileScanned, onProgressSync));
        return job;
    }

    private void runJob(
            ScanJob job,
            BiConsumer<String, ProxyScanSnapshot> onProfileScanned,
            Runnable onProgressSync
    ) {
        Semaphore permits = new Semaphore(job.concurrency);
        List<Future<?>> launched = new ArrayList<>();

        for (ScanItem item : job.items) {
            if (!"pending".equals(item.status)) {
                continue;
            }
            if (job.cancelled.get()) {
                item.status = "cancelled";
                continue;
            }
            try {
                permits.acquire();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                job.cancelled.set(true);
                item.status = "cancelled";
                break;
            }
            if (job.cancelled.get()) {
                permits.release();
                item.status = "cancelled";
                continue;
            }

            Future<?> fut = workerPool.submit(() -> {
                try {
                    if (job.cancelled.get()) {
                        item.status = "cancelled";
                        return;
                    }
                    item.status = "running";
                    long t0 = System.nanoTime();
                    ProxyScanSnapshot snap;
                    try {
                        GeoIpResolver.ResolveOutcome outcome = GeoIpResolver.resolveThroughProxy(
                                item.parsedProfile, BULK_CONNECT_TIMEOUT_MS, BULK_READ_TIMEOUT_MS);
                        snap = ProxyScanSnapshot.fromOutcome(outcome);
                        item.status = "done";
                    } catch (Exception ex) {
                        long elapsed = (System.nanoTime() - t0) / 1_000_000L;
                        String err = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
                        snap = ProxyScanSnapshot.fromError(err, elapsed);
                        item.status = "error";
                    }

                    ProxyGatekeeper.GatekeeperResult verdict = ProxyGatekeeper.evaluate(
                            snap, job.gatekeeperMode, job.allowedCountries, job.maxLatencyMs);
                    item.snapshot = snap;
                    item.verdict = verdict;

                    if (!snap.ok) {
                        job.deadCount.incrementAndGet();
                    } else if (verdict.passed()) {
                        job.passedCount.incrementAndGet();
                    } else {
                        job.failedPolicyCount.incrementAndGet();
                    }

                    int doneNow = job.completedCount.incrementAndGet();
                    if (onProfileScanned != null && !item.profileId.isBlank()) {
                        try {
                            onProfileScanned.accept(item.profileId, snap);
                        } catch (Exception ignored) {
                        }
                    }

                    broadcastEvent("scan_progress", job.toSummaryMap(item));
                    if (onProgressSync != null && (doneNow % 4 == 0 || doneNow == job.items.size())) {
                        try {
                            onProgressSync.run();
                        } catch (Exception ignored) {
                        }
                    }
                } finally {
                    permits.release();
                }
            });
            launched.add(fut);
            job.futures.add(fut);
        }

        for (Future<?> f : launched) {
            try {
                f.get();
            } catch (Exception ignored) {
            }
        }

        if (job.cancelled.get()) {
            for (ScanItem item : job.items) {
                if ("pending".equals(item.status) || "running".equals(item.status)) {
                    item.status = "cancelled";
                }
            }
            job.status = "cancelled";
        } else {
            job.status = "completed";
        }
        job.finishedAt = Instant.now().toString();
        if (onProgressSync != null) {
            try {
                onProgressSync.run();
            } catch (Exception ignored) {
            }
        }
        broadcastEvent("scan_done", job.toFullMap());
    }

    private void registerJob(ScanJob job) {
        jobs.put(job.jobId, job);
        latestJobId = job.jobId;
        synchronized (jobOrder) {
            jobOrder.add(job.jobId);
            while (jobOrder.size() > MAX_RETAINED_JOBS) {
                String oldest = jobOrder.remove(0);
                if (!oldest.equals(job.jobId)) {
                    jobs.remove(oldest);
                }
            }
        }
    }

    private void broadcastEvent(String eventName, Map<String, Object> payload) {
        if (logHub != null) {
            logHub.broadcastCustomEvent(eventName, JsonCodec.stringify(payload));
        }
    }

    private static String buildFriendlyName(ProxyProfile p, ProxyScanSnapshot snap) {
        if (snap == null || !snap.ok) {
            return p.getName();
        }
        StringBuilder sb = new StringBuilder();
        if (!snap.countryCode.isBlank()) {
            sb.append(snap.countryCode);
        }
        if (!snap.city.isBlank()) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append(snap.city);
        }
        if (!snap.ip.isBlank()) {
            if (sb.length() > 0) sb.append(" (").append(snap.ip).append(")");
            else sb.append(snap.ip);
        }
        return sb.length() > 0 ? sb.toString() : p.getName();
    }
}
