package com.proxylocal.bridge;

import com.proxylocal.json.JsonCodec;
import com.proxylocal.log.TrafficLogHub;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Multi-instance One-Click Proxy session manager.
 * Allows running MULTIPLE upstream proxies simultaneously — each on its own
 * LocalForwardProxyBridge port (127.0.0.1:<localPort>), its own unique CDP port,
 * and its own isolated browser data directory (out/browser-profiles/port-<localPort>)
 * so cookies, logins, WebRTC, Timezone, Language, and GPS never mix between ports.
 */
public final class ProxyBridgeController {

    public static final class GatekeeperBlockedException extends RuntimeException {
        private final ProxyProfile profile;
        private final GeoProfile geo;
        private final String detectedProtocol;
        private final long latencyMs;
        private final ProxyGatekeeper.GatekeeperResult verdict;
        private final List<Map<String, Object>> standbyCandidates;

        public GatekeeperBlockedException(
                ProxyProfile profile,
                GeoProfile geo,
                String detectedProtocol,
                long latencyMs,
                ProxyGatekeeper.GatekeeperResult verdict,
                List<Map<String, Object>> standbyCandidates
        ) {
            super("Gatekeeper chặn bật Proxy (" + profile.getName() + "): " + String.join("; ", verdict.reasons()));
            this.profile = profile;
            this.geo = geo;
            this.detectedProtocol = detectedProtocol == null ? "" : detectedProtocol;
            this.latencyMs = latencyMs;
            this.verdict = verdict;
            this.standbyCandidates = standbyCandidates == null ? List.of() : List.copyOf(standbyCandidates);
        }

        public Map<String, Object> toErrorPayload() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("error", getMessage());
            m.put("gatekeeperBlocked", true);
            m.put("profileId", profile != null ? profile.getId() : "");
            m.put("profileName", profile != null ? profile.getName() : "");
            m.put("raw", profile != null ? profile.toCompactString() : "");
            m.put("localPort", profile != null ? profile.getLocalPort() : 0);
            m.put("detectedProtocol", detectedProtocol);
            m.put("latencyMs", latencyMs);
            m.put("geo", geo != null ? geo.toMap() : null);
            m.put("gatekeeper", verdict.toMap());
            m.put("standbyCandidates", standbyCandidates);
            return m;
        }
    }

    private static final class ProxySession {
        final String profileId;
        volatile ProxyProfile activeProfile;
        volatile int localPort;
        volatile int cdpPort;
        volatile LocalForwardProxyBridge bridge;
        volatile BrowserController browser;
        volatile boolean enabled = false;
        volatile boolean connecting = false;
        volatile String detectedProtocol = "";
        volatile GeoProfile geoProfile;
        volatile long latencyMs = 0;
        volatile String activatedAt = "";
        volatile String lastError = "";
        volatile String failoverFrom = "";

        ProxySession(String profileId, int localPort, int cdpPort) {
            this.profileId = profileId;
            this.localPort = localPort;
            this.cdpPort = cdpPort;
        }

        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("profileId", profileId);
            m.put("enabled", enabled);
            m.put("connecting", connecting);
            m.put("bridgeHost", "127.0.0.1");
            m.put("bridgePort", bridge != null ? bridge.getPort() : localPort);
            m.put("cdpPort", cdpPort);
            m.put("detectedProtocol", detectedProtocol);
            m.put("latencyMs", latencyMs);
            m.put("activatedAt", activatedAt);
            m.put("lastError", lastError);
            m.put("failoverFrom", failoverFrom);
            m.put("activeProfile", activeProfile != null ? activeProfile.toMap() : null);
            m.put("geo", geoProfile != null ? geoProfile.toMap() : null);
            m.put("metrics", bridge != null ? bridge.getMetrics() : Map.of(
                    "bridgeHost", "127.0.0.1", "bridgePort", localPort,
                    "activeConnections", 0, "totalTunnels", 0, "blockedByKillSwitch", 0, "bytesIn", 0, "bytesOut", 0));
            m.put("managedBrowser", browser != null ? browser.getStatus() : Map.of(
                    "cdpPort", cdpPort, "launchedBridgePort", 0, "cdpConnected", false, "attachedTabs", 0, "lastError", ""));
            return m;
        }
    }

    private final ProxyProfileStore profileStore;
    private final LocalForwardProxyBridge primaryBridge;
    private final TrafficLogHub logHub;
    private final Path extensionRuntimeConfigPath;
    private final SystemProxyManager systemProxyManager;
    private final Path browserExtensionDir;
    private final Path browserProfilesBaseDir;
    private final boolean browserLaunchEnabled;

    private final ConcurrentHashMap<Integer, LocalForwardProxyBridge> bridgesByPort = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ProxySession> sessions = new ConcurrentHashMap<>();
    private final AtomicLong stateRevision = new AtomicLong(1);
    private final BulkProxyScanner bulkScanner;
    private final ExecutorService failoverExecutor;
    private final Set<String> failoverInFlight = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<Integer, Long> lastRuntimeFailoverMs = new ConcurrentHashMap<>();

    private volatile int controlPort = 8090;
    private volatile long extensionLastSeenEpochMs = 0;
    private volatile String extensionVersion = "";

    public ProxyBridgeController(
            ProxyProfileStore profileStore,
            LocalForwardProxyBridge primaryBridge,
            TrafficLogHub logHub,
            Path extensionRuntimeConfigPath,
            SystemProxyManager systemProxyManager,
            Path browserExtensionDir,
            Path browserProfilesBaseDir
    ) {
        this.profileStore = profileStore;
        this.primaryBridge = primaryBridge;
        this.logHub = logHub;
        this.extensionRuntimeConfigPath = extensionRuntimeConfigPath;
        this.systemProxyManager = systemProxyManager;
        this.browserExtensionDir = browserExtensionDir;
        this.browserProfilesBaseDir = browserProfilesBaseDir;
        this.browserLaunchEnabled = browserProfilesBaseDir != null;
        this.bulkScanner = new BulkProxyScanner(logHub);
        AtomicInteger foSeq = new AtomicInteger(0);
        this.failoverExecutor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "proxy-failover-" + foSeq.incrementAndGet());
            t.setDaemon(true);
            return t;
        });

        this.primaryBridge.updateSettings(profileStore.getSettings());
        this.bridgesByPort.put(primaryBridge.getPort(), primaryBridge);
        if (this.systemProxyManager != null) {
            this.systemProxyManager.restoreIfStaleBackupExists();
        }
        writeExtensionRuntimeConfigQuietly();
    }

    public void setControlPort(int controlPort) {
        if (controlPort > 0) {
            this.controlPort = controlPort;
            writeExtensionRuntimeConfigQuietly();
        }
    }

    public void shutdown() {
        try {
            bulkScanner.shutdown();
        } catch (Exception ignored) {
        }
        try {
            failoverExecutor.shutdownNow();
        } catch (Exception ignored) {
        }
        try {
            if (systemProxyManager != null) {
                systemProxyManager.restoreOriginal();
            }
        } catch (Exception ignored) {
        }
        for (ProxySession s : sessions.values()) {
            try {
                if (s.browser != null) {
                    s.browser.clearOverridesAndRestore(false);
                    s.browser.shutdown();
                }
            } catch (Exception ignored) {
            }
        }
        for (LocalForwardProxyBridge b : bridgesByPort.values()) {
            if (b != primaryBridge) {
                try {
                    b.stop();
                } catch (Exception ignored) {
                }
            }
        }
        bridgesByPort.clear();
    }

    public ProxyProfileStore getProfileStore() {
        return profileStore;
    }

    public LocalForwardProxyBridge getBridge() {
        return primaryBridge;
    }

    public Map<String, Object> activateByProfileId(String profileId, Integer requestedLocalPort, Integer requestedCdpPort) throws IOException {
        return activateByProfileId(profileId, requestedLocalPort, requestedCdpPort, false, false);
    }

    public Map<String, Object> activateByProfileId(
            String profileId,
            Integer requestedLocalPort,
            Integer requestedCdpPort,
            boolean force,
            boolean autoFailoverOnBlock
    ) throws IOException {
        ProxyProfile profile = profileStore.findById(profileId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy proxy profile: " + profileId));
        return activate(profile, true, requestedLocalPort, requestedCdpPort, force, autoFailoverOnBlock);
    }

    public Map<String, Object> activateQuick(
            String rawProxyString,
            String optionalName,
            String optionalProtocol,
            boolean saveToList,
            Integer requestedLocalPort,
            Integer requestedCdpPort
    ) throws IOException {
        return activateQuick(rawProxyString, optionalName, optionalProtocol, saveToList,
                requestedLocalPort, requestedCdpPort, null, null, null, null, null, null, false, false);
    }

    public Map<String, Object> activateQuick(
            String rawProxyString,
            String optionalName,
            String optionalProtocol,
            boolean saveToList,
            Integer requestedLocalPort,
            Integer requestedCdpPort,
            String browserEngine,
            String customBrowserPath,
            String cdpMode,
            Boolean fingerprintNoise,
            String fingerprintSeed,
            String windowSize
    ) throws IOException {
        return activateQuick(rawProxyString, optionalName, optionalProtocol, saveToList,
                requestedLocalPort, requestedCdpPort, browserEngine, customBrowserPath,
                cdpMode, fingerprintNoise, fingerprintSeed, windowSize, false, false);
    }

    public Map<String, Object> activateQuick(
            String rawProxyString,
            String optionalName,
            String optionalProtocol,
            boolean saveToList,
            Integer requestedLocalPort,
            Integer requestedCdpPort,
            String browserEngine,
            String customBrowserPath,
            String cdpMode,
            Boolean fingerprintNoise,
            String fingerprintSeed,
            String windowSize,
            boolean force,
            boolean autoFailoverOnBlock
    ) throws IOException {
        int portToAssign = (requestedLocalPort != null && requestedLocalPort >= 1024 && requestedLocalPort <= 65535)
                ? requestedLocalPort
                : suggestNextFreePort();
        ProxyProfile base = ProxyProfile.parseQuickString(rawProxyString, optionalName, optionalProtocol)
                .withLocalPort(portToAssign);
        ProxyProfile parsed = new ProxyProfile(
                base.getId(), base.getName(), base.getProtocol(),
                base.getHost(), base.getPort(), base.getUsername(), base.getPassword(),
                base.getLocalPort(),
                browserEngine != null ? browserEngine : base.getBrowserEngine(),
                customBrowserPath != null ? customBrowserPath : base.getCustomBrowserPath(),
                cdpMode != null ? cdpMode : base.getCdpMode(),
                fingerprintNoise != null ? fingerprintNoise : base.isFingerprintNoise(),
                fingerprintSeed != null && !fingerprintSeed.isBlank() ? fingerprintSeed : ProxyProfile.generateRandomSeed(),
                windowSize != null ? windowSize : base.getWindowSize()
        );
        if (saveToList) {
            parsed = profileStore.addOrUpdateProfile(parsed);
        }
        return activate(parsed, saveToList, parsed.getLocalPort(), requestedCdpPort, force, autoFailoverOnBlock);
    }

    public Map<String, Object> activate(
            ProxyProfile profile,
            boolean rememberSelected,
            Integer requestedLocalPort,
            Integer requestedCdpPort
    ) throws IOException {
        return activate(profile, rememberSelected, requestedLocalPort, requestedCdpPort, false, false);
    }

    public Map<String, Object> activate(
            ProxyProfile profile,
            boolean rememberSelected,
            Integer requestedLocalPort,
            Integer requestedCdpPort,
            boolean force,
            boolean autoFailoverOnBlock
    ) throws IOException {
        int targetLocalPort = (requestedLocalPort != null && requestedLocalPort >= 1024 && requestedLocalPort <= 65535)
                ? requestedLocalPort
                : (profile.getLocalPort() >= 1024 ? profile.getLocalPort() : suggestNextFreePort());

        // Enforce distinct port per simultaneously running browser so user data never collides!
        synchronized (this) {
            for (ProxySession other : sessions.values()) {
                if (!other.profileId.equals(profile.getId()) && (other.enabled || other.connecting) && other.localPort == targetLocalPort) {
                    throw new IllegalArgumentException(
                            "Port " + targetLocalPort + " đang được dùng bởi \""
                                    + (other.activeProfile != null ? other.activeProfile.getName() : other.profileId)
                                    + "\". Hãy nhập port khác (gợi ý: " + suggestNextFreePort()
                                    + ") để mở trình duyệt riêng không chung dữ liệu!");
                }
            }
        }

        // Persist updated localPort onto saved profile
        ProxyProfile effectiveProfile = profile.withLocalPort(targetLocalPort);
        boolean isSaved = profileStore.findById(profile.getId()).isPresent();
        if (isSaved && profile.getLocalPort() != targetLocalPort) {
            effectiveProfile = profileStore.addOrUpdateProfile(effectiveProfile);
        }

        ProxySession session;
        synchronized (this) {
            session = sessions.computeIfAbsent(effectiveProfile.getId(), id ->
                    new ProxySession(id, targetLocalPort, allocateUniqueCdpPort(targetLocalPort, requestedCdpPort, id)));
            // If user changed port on an existing session, allocate a fresh unique CDP port too if needed
            if (session.localPort != targetLocalPort) {
                if (session.bridge != null && session.enabled) {
                    session.bridge.configure(false, null, null, profileStore.getSettings());
                }
                session.localPort = targetLocalPort;
                session.cdpPort = allocateUniqueCdpPort(targetLocalPort, requestedCdpPort, effectiveProfile.getId());
            } else if (requestedCdpPort != null && requestedCdpPort >= 1024 && requestedCdpPort <= 65535) {
                session.cdpPort = allocateUniqueCdpPort(targetLocalPort, requestedCdpPort, effectiveProfile.getId());
            }
            session.connecting = true;
            session.lastError = "";
            session.activeProfile = effectiveProfile;
        }
        broadcastState();

        long resolveStart = System.nanoTime();
        try {
            // 1. Bind / obtain dedicated LocalForwardProxyBridge on 127.0.0.1:<targetLocalPort>
            LocalForwardProxyBridge portBridge = getOrCreateBridgeForPort(targetLocalPort);

            // 2. Resolve GeoIP strictly through the upstream proxy
            GeoIpResolver.ResolveOutcome outcome = GeoIpResolver.resolveThroughProxy(effectiveProfile);
            ProxyScanSnapshot freshSnap = ProxyScanSnapshot.fromOutcome(outcome);
            if (isSaved) {
                ProxyProfile savedWithSnap = profileStore.updateProfileScanSnapshot(effectiveProfile.getId(), freshSnap);
                if (savedWithSnap != null) {
                    effectiveProfile = savedWithSnap;
                }
            }

            ProxyProfileStore.Settings settings = profileStore.getSettings();

            // 2b. Activation Gatekeeper check (unless force == true)
            ProxyGatekeeper.GatekeeperResult verdict = ProxyGatekeeper.evaluate(
                    outcome.geoProfile(), outcome.latencyMs(), settings);
            if (!force && !verdict.passed()) {
                session.connecting = false;
                if (!session.enabled && session.bridge != null) {
                    session.bridge.configure(false, null, null, settings);
                }
                if (autoFailoverOnBlock) {
                    broadcastState();
                    return activateCleanStandbyForInactive(
                            effectiveProfile, targetLocalPort, requestedCdpPort,
                            "Gatekeeper chặn " + effectiveProfile.getName() + ": " + String.join("; ", verdict.reasons()));
                }
                session.lastError = "Gatekeeper chặn: " + String.join("; ", verdict.reasons());
                bumpRevisionAndSync();
                throw new GatekeeperBlockedException(
                        effectiveProfile,
                        outcome.geoProfile(),
                        outcome.detectedProtocol(),
                        outcome.latencyMs(),
                        verdict,
                        listStandbyCandidates(effectiveProfile.getId(), false, null)
                );
            }

            ProxyProfile resolvedProfile = effectiveProfile.withProtocol(outcome.detectedProtocol());
            portBridge.configure(true, resolvedProfile, outcome.geoProfile(), settings);
            attachFailureListener(portBridge, effectiveProfile.getId());

            session.bridge = portBridge;
            session.activeProfile = resolvedProfile;
            session.detectedProtocol = outcome.detectedProtocol();
            session.geoProfile = outcome.geoProfile();
            session.latencyMs = outcome.latencyMs();
            session.activatedAt = Instant.now().toString();
            session.lastError = "";
            session.failoverFrom = "";
            session.enabled = true;
            session.connecting = false;

            if (rememberSelected) {
                profileStore.setLastSelectedProfileId(effectiveProfile.getId());
            }

            stateRevision.incrementAndGet();
            writeExtensionRuntimeConfigQuietly();

            // 3. Optional Windows System Proxy (OFF by default — only runs if explicitly checked)
            if (systemProxyManager != null && settings.syncSystemProxy) {
                try {
                    systemProxyManager.applyProxy("127.0.0.1", portBridge.getPort(), settings.systemProxyBypass);
                } catch (IOException sysErr) {
                    session.lastError = "Cảnh báo System Proxy: " + sysErr.getMessage();
                }
            }

            // 4. Auto-launch or focus dedicated isolated Browser bound strictly to 127.0.0.1:<targetLocalPort>
            if (browserLaunchEnabled && settings.autoLaunchBrowser) {
                BrowserController bc = getOrCreateBrowserController(session);
                bc.ensureRunningAndApply(
                        resolvedProfile,
                        outcome.geoProfile(),
                        settings,
                        portBridge.getPort(),
                        session.cdpPort,
                        controlPort,
                        effectiveProfile.getId(),
                        settings.autoReloadTab
                );
            }

            broadcastState();
            return getStateSnapshot(effectiveProfile.getId());
        } catch (GatekeeperBlockedException blocked) {
            throw blocked;
        } catch (Exception e) {
            long elapsed = (System.nanoTime() - resolveStart) / 1_000_000L;
            String errMsg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            if (isSaved) {
                try {
                    profileStore.updateProfileScanSnapshot(effectiveProfile.getId(), ProxyScanSnapshot.fromError(errMsg, elapsed));
                } catch (IOException ignored) {
                }
            }
            session.connecting = false;
            session.lastError = errMsg;
            if (!session.enabled && session.bridge != null) {
                session.bridge.configure(false, null, null, profileStore.getSettings());
            }
            if (autoFailoverOnBlock) {
                broadcastState();
                return activateCleanStandbyForInactive(
                        effectiveProfile, targetLocalPort, requestedCdpPort,
                        "Proxy gốc lỗi (" + effectiveProfile.getName() + "): " + errMsg);
            }
            bumpRevisionAndSync();
            throw new IOException(session.lastError, e);
        }
    }

    public synchronized Map<String, Object> deactivate(String profileId) {
        ProxyProfileStore.Settings settings = profileStore.getSettings();
        if (profileId == null || profileId.isBlank()) {
            // Deactivate ALL active sessions and ensure every local bridge (including primaryBridge) is OFF
            for (ProxySession s : sessions.values()) {
                deactivateSessionUnlocked(s, settings);
            }
            for (LocalForwardProxyBridge b : bridgesByPort.values()) {
                b.configure(false, null, null, settings);
            }
        } else {
            ProxySession s = sessions.get(profileId);
            if (s != null) {
                deactivateSessionUnlocked(s, settings);
            }
        }

        // Restore Windows System Proxy if no active sessions remain
        if (systemProxyManager != null && countActiveSessions() == 0) {
            try {
                systemProxyManager.restoreOriginal();
            } catch (IOException ignored) {
            }
        }

        bumpRevisionAndSync();
        return getStateSnapshot(profileId);
    }

    public synchronized Map<String, Object> deactivate() {
        return deactivate(null);
    }

    private void deactivateSessionUnlocked(ProxySession session, ProxyProfileStore.Settings settings) {
        session.enabled = false;
        session.connecting = false;
        session.lastError = "";
        session.activatedAt = "";
        if (session.bridge != null) {
            session.bridge.configure(false, null, null, settings);
        }
        if (session.browser != null) {
            boolean reloadAfterRestore = settings.autoReloadTab && !settings.strictKillSwitch;
            session.browser.clearOverridesAndRestore(reloadAfterRestore);
        }
    }

    public Map<String, Object> refreshGeoIp(String profileId) throws IOException {
        ProxySession session = resolveActiveSession(profileId);
        GeoIpResolver.ResolveOutcome outcome = GeoIpResolver.resolveThroughProxy(session.activeProfile);
        session.detectedProtocol = outcome.detectedProtocol();
        session.geoProfile = outcome.geoProfile();
        session.latencyMs = outcome.latencyMs();
        session.lastError = "";
        if (profileStore.findById(session.profileId).isPresent()) {
            try {
                profileStore.updateProfileScanSnapshot(session.profileId, ProxyScanSnapshot.fromOutcome(outcome));
            } catch (IOException ignored) {
            }
        }
        if (session.bridge != null) {
            session.bridge.updateGeoProfile(session.geoProfile);
        }

        ProxyProfileStore.Settings settings = profileStore.getSettings();
        bumpRevisionAndSync();
        if (session.browser != null && settings.autoLaunchBrowser) {
            session.browser.ensureRunningAndApply(
                    session.activeProfile, session.geoProfile, settings, session.bridge.getPort(),
                    session.cdpPort, controlPort, session.profileId, settings.autoReloadTab);
            broadcastState();
        }
        return getStateSnapshot(session.profileId);
    }

    public Map<String, Object> applyManualGeoOverride(
            String profileId,
            String timezone,
            String locale,
            String acceptLanguage,
            Double latitude,
            Double longitude,
            Double accuracyMeters
    ) {
        ProxySession session = resolveActiveSession(profileId);
        if (session.geoProfile == null) {
            throw new IllegalStateException("Chưa có hồ sơ GeoIP đang hoạt động để chỉnh tay");
        }
        session.geoProfile = session.geoProfile.withOverrides(timezone, locale, acceptLanguage, latitude, longitude, accuracyMeters);
        if (session.bridge != null) {
            session.bridge.updateGeoProfile(session.geoProfile);
        }
        ProxyProfileStore.Settings settings = profileStore.getSettings();
        bumpRevisionAndSync();
        if (session.browser != null && session.enabled) {
            session.browser.ensureRunningAndApply(
                    session.activeProfile, session.geoProfile, settings, session.bridge.getPort(),
                    session.cdpPort, controlPort, session.profileId, settings.autoReloadTab);
            broadcastState();
        }
        return getStateSnapshot(session.profileId);
    }

    public Map<String, Object> testProfile(ProxyProfile profile) throws IOException {
        long t0 = System.nanoTime();
        boolean isSaved = profile != null && profileStore.findById(profile.getId()).isPresent();
        try {
            GeoIpResolver.ResolveOutcome outcome = GeoIpResolver.resolveThroughProxy(profile);
            ProxyScanSnapshot snap = ProxyScanSnapshot.fromOutcome(outcome);
            if (isSaved) {
                try {
                    profileStore.updateProfileScanSnapshot(profile.getId(), snap);
                    broadcastState();
                } catch (IOException ignored) {
                }
            }
            ProxyGatekeeper.GatekeeperResult verdict = ProxyGatekeeper.evaluate(
                    outcome.geoProfile(), outcome.latencyMs(), profileStore.getSettings());
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("ok", true);
            res.put("detectedProtocol", outcome.detectedProtocol());
            res.put("latencyMs", outcome.latencyMs());
            res.put("geo", outcome.geoProfile().toMap());
            res.put("gatekeeper", verdict.toMap());
            res.put("scan", snap.toMap());
            return res;
        } catch (IOException e) {
            if (isSaved) {
                long elapsed = (System.nanoTime() - t0) / 1_000_000L;
                try {
                    profileStore.updateProfileScanSnapshot(profile.getId(),
                            ProxyScanSnapshot.fromError(e.getMessage(), elapsed));
                    broadcastState();
                } catch (IOException ignored) {
                }
            }
            throw e;
        }
    }

    // =========================================================================
    // BULK SCANNER, PRUNE & STANDBY AUTO-FAILOVER
    // =========================================================================

    public Map<String, Object> startRawLinesScan(
            List<String> lines,
            String defaultProtocol,
            String gatekeeperMode,
            String allowedCountries,
            Integer maxLatencyMs,
            Integer concurrency
    ) {
        ProxyProfileStore.Settings s = profileStore.getSettings();
        String effMode = (gatekeeperMode != null && !gatekeeperMode.isBlank()) ? gatekeeperMode : s.gatekeeperMode;
        String effAllowed = allowedCountries != null ? allowedCountries : s.allowedCountries;
        int effMaxLat = maxLatencyMs != null ? maxLatencyMs : s.maxScanLatencyMs;
        int effConc = concurrency != null ? concurrency : BulkProxyScanner.DEFAULT_CONCURRENCY;
        return bulkScanner.startRawLinesScan(lines, defaultProtocol, effMode, effAllowed, effMaxLat, effConc).toFullMap();
    }

    public Map<String, Object> startRescanSavedProfiles(
            List<String> profileIds,
            String gatekeeperMode,
            String allowedCountries,
            Integer maxLatencyMs,
            Integer concurrency
    ) {
        ProxyProfileStore.Settings s = profileStore.getSettings();
        String effMode = (gatekeeperMode != null && !gatekeeperMode.isBlank()) ? gatekeeperMode : s.gatekeeperMode;
        String effAllowed = allowedCountries != null ? allowedCountries : s.allowedCountries;
        int effMaxLat = maxLatencyMs != null ? maxLatencyMs : s.maxScanLatencyMs;
        int effConc = concurrency != null ? concurrency : BulkProxyScanner.DEFAULT_CONCURRENCY;

        List<ProxyProfile> targets;
        if (profileIds != null && !profileIds.isEmpty()) {
            Set<String> idSet = new HashSet<>(profileIds);
            targets = new ArrayList<>();
            for (ProxyProfile p : profileStore.getProfiles()) {
                if (idSet.contains(p.getId())) {
                    targets.add(p);
                }
            }
        } else {
            targets = new ArrayList<>(profileStore.getProfiles());
        }

        BulkProxyScanner.ScanJob job = bulkScanner.startSavedProfilesScan(
                targets,
                effMode,
                effAllowed,
                effMaxLat,
                effConc,
                (pid, snap) -> {
                    try {
                        profileStore.updateProfileScanSnapshot(pid, snap);
                    } catch (IOException ignored) {
                    }
                },
                this::broadcastState
        );
        return job.toFullMap();
    }

    public Map<String, Object> getScanJob(String jobId) {
        return bulkScanner.getJobSnapshot(jobId);
    }

    public Map<String, Object> getLatestScanJob() {
        Map<String, Object> latest = bulkScanner.getLatestJobSnapshot();
        return latest != null ? latest : Map.of("hasJob", false);
    }

    public Map<String, Object> cancelScanJob(String jobId) {
        return bulkScanner.cancelJob(jobId);
    }

    public Map<String, Object> importFromScanJob(
            String jobId,
            boolean onlyPassed,
            List<Integer> selectedIndices,
            int startPort,
            String customMode,
            String customAllowedCountries,
            Integer customMaxLatencyMs
    ) throws IOException {
        List<ProxyProfile> toAdd = bulkScanner.buildProfilesFromJob(
                jobId, onlyPassed, selectedIndices, customMode, customAllowedCountries, customMaxLatencyMs);
        Map<String, Object> res = profileStore.bulkAddScannedProfiles(toAdd, startPort);
        if (((Number) res.getOrDefault("addedCount", 0)).intValue() > 0) {
            bumpRevisionAndSync();
        }
        res.put("state", getStateSnapshot());
        return res;
    }

    public synchronized Map<String, Object> pruneProfiles(String mode, List<String> explicitIds) throws IOException {
        ProxyProfileStore.Settings settings = profileStore.getSettings();
        String m = (mode == null || mode.isBlank()) ? "dead_and_bad" : mode.trim().toLowerCase();
        Set<String> activeIds = new HashSet<>();
        for (ProxySession s : sessions.values()) {
            if (s.enabled || s.connecting) {
                activeIds.add(s.profileId);
            }
        }

        List<String> toDelete = new ArrayList<>();
        int skippedActive = 0;

        if ("ids".equals(m) && explicitIds != null) {
            for (String id : explicitIds) {
                if (id == null || id.isBlank()) continue;
                if (activeIds.contains(id)) {
                    skippedActive++;
                } else {
                    toDelete.add(id);
                }
            }
        } else {
            for (ProxyProfile p : profileStore.getProfiles()) {
                ProxyScanSnapshot snap = p.getLastScan();
                if (snap == null) continue;
                boolean matches = switch (m) {
                    case "dead" -> !snap.ok;
                    case "rdap_vn" -> ProxyGatekeeper.isRdapOrGeoVn(snap);
                    case "failed_gatekeeper" -> snap.ok && !ProxyGatekeeper.evaluate(snap, settings).passed();
                    default -> !snap.ok || ProxyGatekeeper.isRdapOrGeoVn(snap) || !ProxyGatekeeper.evaluate(snap, settings).passed();
                };
                if (!matches) continue;
                if (activeIds.contains(p.getId())) {
                    skippedActive++;
                } else {
                    toDelete.add(p.getId());
                }
            }
        }

        List<String> removed = profileStore.deleteProfilesByIds(toDelete);
        for (String rid : removed) {
            ProxySession old = sessions.remove(rid);
            if (old != null && old.browser != null) {
                try {
                    old.browser.shutdown();
                } catch (Exception ignored) {
                }
            }
        }
        if (!removed.isEmpty()) {
            bumpRevisionAndSync();
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("mode", m);
        res.put("deletedCount", removed.size());
        res.put("skippedActiveCount", skippedActive);
        res.put("deletedIds", removed);
        res.put("state", getStateSnapshot());
        return res;
    }

    public List<Map<String, Object>> listStandbyCandidates(
            String excludeProfileId,
            boolean sameCountryOnly,
            String requiredCountry
    ) {
        ProxyProfileStore.Settings settings = profileStore.getSettings();
        String reqCc = requiredCountry == null ? "" : requiredCountry.trim().toUpperCase();
        List<StandbyCandidate> ranked = rankStandbyProfiles(excludeProfileId, sameCountryOnly, reqCc, settings);
        List<Map<String, Object>> out = new ArrayList<>(ranked.size());
        for (StandbyCandidate c : ranked) {
            ProxyScanSnapshot snap = c.profile.getLastScan();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", c.profile.getId());
            m.put("name", c.profile.getName());
            m.put("host", c.profile.getHost());
            m.put("port", c.profile.getPort());
            m.put("protocol", c.profile.getProtocol());
            m.put("localPort", c.profile.getLocalPort());
            m.put("qualityScore", c.verdict.qualityScore());
            m.put("sameCountry", !reqCc.isBlank() && snap != null && reqCc.equalsIgnoreCase(snap.countryCode));
            if (snap != null) {
                m.put("ip", snap.ip);
                m.put("countryCode", snap.countryCode);
                m.put("city", snap.city);
                m.put("ipType", snap.ipType);
                m.put("rdapCountry", snap.rdapCountry);
                m.put("edgeCountry", snap.edgeCountry);
                m.put("latencyMs", snap.latencyMs);
                m.put("checkedAt", snap.checkedAt);
            }
            out.add(m);
        }
        return out;
    }

    private record StandbyCandidate(ProxyProfile profile, ProxyGatekeeper.GatekeeperResult verdict, boolean sameCountry) {
    }

    private List<StandbyCandidate> rankStandbyProfiles(
            String excludeProfileId,
            boolean sameCountryOnly,
            String requiredCountry,
            ProxyProfileStore.Settings settings
    ) {
        String evalMode = ProxyGatekeeper.MODE_OFF.equals(settings.gatekeeperMode)
                ? ProxyGatekeeper.MODE_REGION_CLEAN
                : settings.gatekeeperMode;
        List<StandbyCandidate> list = new ArrayList<>();
        for (ProxyProfile p : profileStore.getProfiles()) {
            if (excludeProfileId != null && excludeProfileId.equals(p.getId())) continue;
            ProxySession s = sessions.get(p.getId());
            if (s != null && (s.enabled || s.connecting)) continue;
            ProxyScanSnapshot snap = p.getLastScan();
            if (snap == null || !snap.ok) continue;
            ProxyGatekeeper.GatekeeperResult v = ProxyGatekeeper.evaluate(
                    snap, evalMode, settings.allowedCountries, settings.maxScanLatencyMs);
            if (!v.passed()) continue;
            boolean sameCc = requiredCountry != null && !requiredCountry.isBlank()
                    && requiredCountry.equalsIgnoreCase(snap.countryCode);
            if (sameCountryOnly && requiredCountry != null && !requiredCountry.isBlank() && !sameCc) {
                continue;
            }
            list.add(new StandbyCandidate(p, v, sameCc));
        }
        list.sort(Comparator
                .comparing((StandbyCandidate c) -> c.sameCountry).reversed()
                .thenComparingInt((StandbyCandidate c) -> c.verdict.qualityScore()).reversed()
                .thenComparingLong(c -> c.profile.getLastScan() != null ? c.profile.getLastScan().latencyMs : Long.MAX_VALUE));
        return list;
    }

    public Map<String, Object> failoverSession(
            String profileId,
            boolean sameCountryOnly,
            String preferredStandbyId,
            String triggerReason,
            boolean automatic
    ) throws IOException {
        ProxyProfileStore.Settings settings = profileStore.getSettings();
        ProxySession activeSession = (profileId != null && !profileId.isBlank()) ? sessions.get(profileId) : findFirstActiveSession();

        // Case 1: Inactive or blocked profile -> activate a clean standby on the requested profile's localPort
        if (activeSession == null || !activeSession.enabled) {
            ProxyProfile orig = (profileId != null && !profileId.isBlank())
                    ? profileStore.findById(profileId).orElse(null)
                    : null;
            int targetPort = (orig != null && orig.getLocalPort() >= 1024) ? orig.getLocalPort() : suggestNextFreePort();
            String reason = (triggerReason != null && !triggerReason.isBlank())
                    ? triggerReason
                    : "Chuyển sang proxy dự phòng sạch";
            Map<String, Object> activatedState = activateCleanStandbyForInactive(orig, targetPort, null, reason, preferredStandbyId);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("swapped", true);
            out.put("automatic", automatic);
            out.put("reason", reason);
            out.put("state", activatedState);
            return out;
        }

        // Case 2: Active session -> hot-swap upstream in-place on the SAME port & SAME browser window!
        String oldProfileId = activeSession.profileId;
        ProxyProfile oldActiveProfile = activeSession.activeProfile;
        String oldName = oldActiveProfile != null ? oldActiveProfile.getName() : oldProfileId;
        String currentCountry = activeSession.geoProfile != null ? activeSession.geoProfile.getCountryCode() : "";
        int activePort = activeSession.bridge != null ? activeSession.bridge.getPort() : activeSession.localPort;
        int activeCdp = activeSession.cdpPort;

        List<ProxyProfile> candidatesToTry = new ArrayList<>();
        if (preferredStandbyId != null && !preferredStandbyId.isBlank() && !preferredStandbyId.equals(oldProfileId)) {
            profileStore.findById(preferredStandbyId).ifPresent(p -> {
                ProxySession ps = sessions.get(p.getId());
                if (ps == null || (!ps.enabled && !ps.connecting)) {
                    candidatesToTry.add(p);
                }
            });
        }
        for (StandbyCandidate sc : rankStandbyProfiles(oldProfileId, sameCountryOnly, currentCountry, settings)) {
            if (candidatesToTry.stream().noneMatch(x -> x.getId().equals(sc.profile.getId()))) {
                candidatesToTry.add(sc.profile);
            }
        }
        if (candidatesToTry.isEmpty()) {
            String ccHint = (sameCountryOnly && !currentCountry.isBlank()) ? (" cùng quốc gia " + currentCountry) : "";
            throw new IllegalStateException("Không có proxy dự phòng sạch" + ccHint
                    + " đang rảnh. Hãy bấm \"Quét tất cả Profile\" hoặc nhập thêm proxy sạch trước.");
        }

        String evalMode = ProxyGatekeeper.MODE_OFF.equals(settings.gatekeeperMode)
                ? ProxyGatekeeper.MODE_REGION_CLEAN
                : settings.gatekeeperMode;
        StringBuilder failures = new StringBuilder();
        int tried = 0;

        for (ProxyProfile cand : candidatesToTry) {
            if (++tried > 5) break;
            long t0 = System.nanoTime();
            try {
                GeoIpResolver.ResolveOutcome outcome = GeoIpResolver.resolveThroughProxy(cand, 7_000, 9_000);
                ProxyScanSnapshot snap = ProxyScanSnapshot.fromOutcome(outcome);
                try {
                    profileStore.updateProfileScanSnapshot(cand.getId(), snap);
                } catch (IOException ignored) {
                }
                ProxyGatekeeper.GatekeeperResult verdict = ProxyGatekeeper.evaluate(
                        outcome.geoProfile(), outcome.latencyMs(), evalMode, settings.allowedCountries, settings.maxScanLatencyMs);
                if (!verdict.passed()) {
                    failures.append(cand.getName()).append(": ").append(String.join(", ", verdict.reasons())).append("; ");
                    continue;
                }
                if (sameCountryOnly && !currentCountry.isBlank()
                        && !currentCountry.equalsIgnoreCase(outcome.geoProfile().getCountryCode())) {
                    failures.append(cand.getName()).append(": lệch nước (").append(outcome.geoProfile().getCountryCode())
                            .append(" != ").append(currentCountry).append("); ");
                    continue;
                }

                // Hot-swap on the SAME bridge port & SAME browser instance!
                LocalForwardProxyBridge bridge = activeSession.bridge != null
                        ? activeSession.bridge
                        : getOrCreateBridgeForPort(activePort);
                BrowserController existingBrowser = activeSession.browser;
                ProxyProfile runtimeProfile = cand
                        .withProtocol(outcome.detectedProtocol())
                        .withBrowserIdentityFrom(oldActiveProfile, activePort);

                synchronized (this) {
                    if (!activeSession.enabled) {
                        throw new IllegalStateException("Phiên gốc đã tắt trước khi hoàn tất chuyển dự phòng");
                    }
                    bridge.configure(true, runtimeProfile, outcome.geoProfile(), settings);
                    attachFailureListener(bridge, cand.getId());

                    ProxySession nextSession = sessions.computeIfAbsent(cand.getId(),
                            id -> new ProxySession(id, activePort, activeCdp));
                    nextSession.localPort = activePort;
                    nextSession.cdpPort = activeCdp;
                    nextSession.bridge = bridge;
                    nextSession.browser = existingBrowser;
                    nextSession.activeProfile = runtimeProfile;
                    nextSession.detectedProtocol = outcome.detectedProtocol();
                    nextSession.geoProfile = outcome.geoProfile();
                    nextSession.latencyMs = outcome.latencyMs();
                    nextSession.activatedAt = Instant.now().toString();
                    nextSession.lastError = "";
                    nextSession.failoverFrom = oldName;
                    nextSession.enabled = true;
                    nextSession.connecting = false;

                    activeSession.enabled = false;
                    activeSession.connecting = false;
                    activeSession.bridge = null;
                    activeSession.browser = null;
                    activeSession.lastError = "Đã chuyển dự phòng sang " + cand.getName() + " (" + outcome.geoProfile().getIp() + ")";
                }

                profileStore.setLastSelectedProfileId(cand.getId());
                stateRevision.incrementAndGet();
                writeExtensionRuntimeConfigQuietly();

                if (existingBrowser != null && settings.autoLaunchBrowser) {
                    existingBrowser.ensureRunningAndApply(
                            runtimeProfile,
                            outcome.geoProfile(),
                            settings,
                            activePort,
                            activeCdp,
                            controlPort,
                            cand.getId(),
                            settings.autoReloadTab
                    );
                }

                Map<String, Object> foEvent = new LinkedHashMap<>();
                foEvent.put("fromProfileId", oldProfileId);
                foEvent.put("fromName", oldName);
                foEvent.put("toProfileId", cand.getId());
                foEvent.put("toName", cand.getName());
                foEvent.put("bridgePort", activePort);
                foEvent.put("exitIp", outcome.geoProfile().getIp());
                foEvent.put("countryCode", outcome.geoProfile().getCountryCode());
                foEvent.put("city", outcome.geoProfile().getCity());
                foEvent.put("reason", triggerReason == null ? "" : triggerReason);
                foEvent.put("automatic", automatic);
                if (logHub != null) {
                    logHub.broadcastCustomEvent("failover", JsonCodec.stringify(foEvent));
                }
                broadcastState();

                Map<String, Object> result = new LinkedHashMap<>(foEvent);
                result.put("ok", true);
                result.put("swapped", true);
                result.put("state", getStateSnapshot(cand.getId()));
                return result;
            } catch (Exception ex) {
                long elapsed = (System.nanoTime() - t0) / 1_000_000L;
                try {
                    profileStore.updateProfileScanSnapshot(cand.getId(),
                            ProxyScanSnapshot.fromError(ex.getMessage(), elapsed));
                } catch (IOException ignored) {
                }
                failures.append(cand.getName()).append(": ").append(ex.getMessage()).append("; ");
            }
        }

        broadcastState();
        throw new IOException("Không tìm được proxy dự phòng sạch khả dụng (" + failures + ")");
    }

    private Map<String, Object> activateCleanStandbyForInactive(
            ProxyProfile blockedOrDead,
            int targetLocalPort,
            Integer requestedCdpPort,
            String reason
    ) throws IOException {
        return activateCleanStandbyForInactive(blockedOrDead, targetLocalPort, requestedCdpPort, reason, null);
    }

    private Map<String, Object> activateCleanStandbyForInactive(
            ProxyProfile blockedOrDead,
            int targetLocalPort,
            Integer requestedCdpPort,
            String reason,
            String preferredStandbyId
    ) throws IOException {
        ProxyProfileStore.Settings settings = profileStore.getSettings();
        String excludeId = blockedOrDead != null ? blockedOrDead.getId() : null;
        List<ProxyProfile> candidates = new ArrayList<>();
        if (preferredStandbyId != null && !preferredStandbyId.isBlank() && !preferredStandbyId.equals(excludeId)) {
            profileStore.findById(preferredStandbyId).ifPresent(p -> {
                ProxySession ps = sessions.get(p.getId());
                if (ps == null || (!ps.enabled && !ps.connecting)) candidates.add(p);
            });
        }
        for (StandbyCandidate sc : rankStandbyProfiles(excludeId, false, "", settings)) {
            if (candidates.stream().noneMatch(x -> x.getId().equals(sc.profile.getId()))) {
                candidates.add(sc.profile);
            }
        }
        if (candidates.isEmpty()) {
            throw new IllegalStateException("Không có proxy dự phòng sạch nào sẵn sàng để tự nhảy. Hãy quét hoặc nhập thêm proxy sạch.");
        }
        StringBuilder errs = new StringBuilder();
        int tried = 0;
        for (ProxyProfile cand : candidates) {
            if (++tried > 5) break;
            try {
                Map<String, Object> stateSnap = activate(cand, true, targetLocalPort, requestedCdpPort, false, false);
                ProxySession s = sessions.get(cand.getId());
                if (s != null && blockedOrDead != null) {
                    s.failoverFrom = blockedOrDead.getName();
                }
                if (logHub != null) {
                    Map<String, Object> fo = new LinkedHashMap<>();
                    fo.put("fromProfileId", excludeId == null ? "" : excludeId);
                    fo.put("fromName", blockedOrDead != null ? blockedOrDead.getName() : "");
                    fo.put("toProfileId", cand.getId());
                    fo.put("toName", cand.getName());
                    fo.put("bridgePort", targetLocalPort);
                    fo.put("exitIp", s != null && s.geoProfile != null ? s.geoProfile.getIp() : "");
                    fo.put("countryCode", s != null && s.geoProfile != null ? s.geoProfile.getCountryCode() : "");
                    fo.put("reason", reason == null ? "" : reason);
                    fo.put("automatic", false);
                    logHub.broadcastCustomEvent("failover", JsonCodec.stringify(fo));
                }
                broadcastState();
                return stateSnap;
            } catch (Exception ex) {
                errs.append(cand.getName()).append(": ").append(ex.getMessage()).append("; ");
            }
        }
        throw new IOException("Tất cả proxy dự phòng sạch đều thất bại: " + errs);
    }

    private void attachFailureListener(LocalForwardProxyBridge bridge, String profileId) {
        if (bridge == null || profileId == null || profileId.isBlank()) return;
        bridge.setUpstreamFailureListener((consecutiveFails, errMsg) ->
                triggerRuntimeAutoFailoverAsync(profileId, bridge.getPort(), consecutiveFails, errMsg));
    }

    private void triggerRuntimeAutoFailoverAsync(String profileId, int bridgePort, int consecutiveFails, String errMsg) {
        ProxyProfileStore.Settings settings = profileStore.getSettings();
        if (!settings.autoFailoverOnRuntime) {
            return;
        }
        long now = System.currentTimeMillis();
        long prev = lastRuntimeFailoverMs.getOrDefault(bridgePort, 0L);
        if (now - prev < 15_000L) {
            return;
        }
        if (!failoverInFlight.add(profileId)) {
            return;
        }
        failoverExecutor.submit(() -> {
            try {
                ProxySession s = sessions.get(profileId);
                if (s == null || !s.enabled) return;
                lastRuntimeFailoverMs.put(bridgePort, System.currentTimeMillis());
                failoverSession(
                        profileId,
                        true, // strict same-country safety for live runtime auto-failover
                        null,
                        "Auto-Failover sau " + consecutiveFails + " lỗi liên tiếp: " + errMsg,
                        true
                );
            } catch (Exception ex) {
                ProxySession s = sessions.get(profileId);
                if (s != null) {
                    s.lastError = "Auto-Failover thất bại: " + ex.getMessage();
                    broadcastState();
                }
            } finally {
                failoverInFlight.remove(profileId);
            }
        });
    }

    public synchronized Map<String, Object> updateSettings(ProxyProfileStore.Settings newSettings) throws IOException {
        ProxyProfileStore.Settings saved = profileStore.updateSettings(newSettings);
        for (LocalForwardProxyBridge b : bridgesByPort.values()) {
            b.updateSettings(saved);
        }

        ProxySession firstActive = findFirstActiveSession();
        if (systemProxyManager != null) {
            if (saved.syncSystemProxy && firstActive != null) {
                systemProxyManager.applyProxy("127.0.0.1", firstActive.bridge.getPort(), saved.systemProxyBypass);
            } else if (!saved.syncSystemProxy && systemProxyManager.isActive()) {
                systemProxyManager.restoreOriginal();
            }
        }

        // Live-update CDP settings on all active browser sessions
        for (ProxySession s : sessions.values()) {
            if (s.enabled && s.browser != null && s.geoProfile != null && saved.autoLaunchBrowser) {
                s.browser.ensureRunningAndApply(
                        s.activeProfile, s.geoProfile, saved, s.bridge.getPort(), s.cdpPort, controlPort, s.profileId, false);
            }
        }

        bumpRevisionAndSync();
        return getStateSnapshot(null);
    }

    public synchronized void onProfileUpdated(ProxyProfile updated) {
        if (updated == null) return;
        ProxySession s = sessions.get(updated.getId());
        if (s != null) {
            s.activeProfile = updated;
            ProxyProfileStore.Settings settings = profileStore.getSettings();
            if (s.enabled && s.browser != null && s.geoProfile != null && settings.autoLaunchBrowser) {
                s.browser.ensureRunningAndApply(
                        updated, s.geoProfile, settings, s.bridge.getPort(), s.cdpPort, controlPort, s.profileId, false);
            }
        }
        bumpRevisionAndSync();
    }

    public Map<String, Object> launchManagedBrowser(String profileId, Integer requestedPort) throws IOException {
        if (!browserLaunchEnabled) {
            throw new IllegalStateException("Browser controller không khả dụng trong chế độ này");
        }
        ProxyProfileStore.Settings s = profileStore.getSettings();
        ProxySession session = (profileId != null && !profileId.isBlank()) ? sessions.get(profileId) : findFirstActiveSession();
        int portToUse;
        int cdpToUse;
        String effectiveId = profileId != null ? profileId : "";
        GeoProfile geo = null;

        if (session != null) {
            portToUse = (requestedPort != null && requestedPort >= 1024) ? requestedPort : session.localPort;
            cdpToUse = session.cdpPort;
            effectiveId = session.profileId;
            geo = session.enabled ? session.geoProfile : null;
            ProxyProfile latestProf = profileStore.findById(effectiveId).orElse(session.activeProfile);
            if (latestProf != null) session.activeProfile = latestProf;
            BrowserController bc = getOrCreateBrowserController(session);
            getOrCreateBridgeForPort(portToUse);
            bc.launchOrFocusOnly(session.activeProfile, portToUse, cdpToUse, controlPort, effectiveId, geo, s);
        } else {
            ProxyProfile prof = profileStore.findById(effectiveId).orElse(null);
            portToUse = (requestedPort != null && requestedPort >= 1024)
                    ? requestedPort
                    : (prof != null && prof.getLocalPort() >= 1024 ? prof.getLocalPort() : suggestNextFreePort());
            cdpToUse = allocateUniqueCdpPort(portToUse, null, effectiveId);
            ProxySession created = sessions.computeIfAbsent(effectiveId.isBlank() ? "port-" + portToUse : effectiveId,
                    k -> new ProxySession(k, portToUse, cdpToUse));
            created.activeProfile = prof;
            created.bridge = getOrCreateBridgeForPort(portToUse);
            BrowserController bc = getOrCreateBrowserController(created);
            bc.launchOrFocusOnly(prof, portToUse, cdpToUse, controlPort, created.profileId, null, s);
        }
        broadcastState();
        return getStateSnapshot(effectiveId);
    }

    public Map<String, Object> resetBrowserProfileCache(String profileId, Integer requestedPort) throws IOException {
        if (!browserLaunchEnabled) {
            throw new IllegalStateException("Browser controller không khả dụng");
        }
        ProxySession session = (profileId != null && !profileId.isBlank()) ? sessions.get(profileId) : null;
        int portToClean = (requestedPort != null && requestedPort >= 1024) ? requestedPort : 0;
        if (portToClean == 0 && session != null) {
            portToClean = session.localPort;
        }
        if (portToClean == 0 && profileId != null) {
            portToClean = profileStore.findById(profileId).map(ProxyProfile::getLocalPort).orElse(8888);
        }
        if (session != null && session.browser != null) {
            session.browser.resetProfileCacheForPort(portToClean, null);
        } else {
            BrowserController tmp = new BrowserController(browserExtensionDir, browserProfilesBaseDir);
            try {
                tmp.resetProfileCacheForPort(portToClean, null);
            } finally {
                tmp.shutdown();
            }
        }
        broadcastState();
        return getStateSnapshot(profileId);
    }

    public synchronized boolean deleteProfile(String id) throws IOException {
        ProxySession existing = sessions.remove(id);
        if (existing != null) {
            deactivateSessionUnlocked(existing, profileStore.getSettings());
            if (existing.browser != null) {
                existing.browser.shutdown();
            }
        }
        boolean removed = profileStore.deleteProfile(id);
        if (removed) {
            bumpRevisionAndSync();
        }
        return removed;
    }

    public synchronized Map<String, Object> forceRestoreSystemProxy() throws IOException {
        if (systemProxyManager != null) {
            systemProxyManager.restoreOriginal();
        }
        broadcastState();
        return getStateSnapshot(null);
    }

    public void recordExtensionHeartbeat(String version) {
        this.extensionLastSeenEpochMs = System.currentTimeMillis();
        if (version != null && !version.isBlank()) {
            this.extensionVersion = version.trim();
        }
    }

    public Map<String, Object> getStateSnapshot() {
        return getStateSnapshot(null);
    }

    public Map<String, Object> getStateSnapshot(String focusProfileId) {
        ProxyProfileStore.Settings settings = profileStore.getSettings();
        long extAgeMs = extensionLastSeenEpochMs == 0 ? -1 : (System.currentTimeMillis() - extensionLastSeenEpochMs);
        boolean extConnected = extAgeMs >= 0 && extAgeMs < 45_000;

        ProxySession focused = null;
        if (focusProfileId != null && !focusProfileId.isBlank()) {
            focused = sessions.get(focusProfileId);
        }
        if (focused == null) {
            focused = findFirstActiveSession();
        }

        Map<String, Object> sessionsMap = new LinkedHashMap<>();
        int activeCount = 0;
        long totalTunnels = 0;
        long totalBytes = 0;
        for (ProxySession s : sessions.values()) {
            sessionsMap.put(s.profileId, s.toMap());
            if (s.enabled) activeCount++;
            if (s.bridge != null) {
                Map<String, Object> bm = s.bridge.getMetrics();
                totalTunnels += ((Number) bm.getOrDefault("totalTunnels", 0L)).longValue();
                totalBytes += ((Number) bm.getOrDefault("bytesIn", 0L)).longValue()
                        + ((Number) bm.getOrDefault("bytesOut", 0L)).longValue();
            }
        }

        Map<String, Object> state = new LinkedHashMap<>();
        state.put("revision", stateRevision.get());
        state.put("activeCount", activeCount);
        state.put("suggestedNextPort", suggestNextFreePort());
        state.put("sessions", sessionsMap);
        state.put("totalBridgeTunnels", totalTunnels);
        state.put("totalBridgeBytes", totalBytes);

        // Top-level focused session fields (used by /__proxy/check?profileId=... and backward compatibility)
        state.put("enabled", focused != null && focused.enabled);
        state.put("connecting", focused != null && focused.connecting);
        state.put("bridgeHost", "127.0.0.1");
        state.put("bridgePort", focused != null && focused.bridge != null ? focused.bridge.getPort() : primaryBridge.getPort());
        state.put("detectedProtocol", focused != null ? focused.detectedProtocol : "");
        state.put("latencyMs", focused != null ? focused.latencyMs : 0L);
        state.put("activatedAt", focused != null ? focused.activatedAt : "");
        state.put("lastError", focused != null ? focused.lastError : "");
        state.put("activeProfile", focused != null && focused.activeProfile != null ? focused.activeProfile.toMap() : null);
        state.put("geo", focused != null && focused.geoProfile != null ? focused.geoProfile.toMap() : null);
        state.put("metrics", focused != null && focused.bridge != null ? focused.bridge.getMetrics() : primaryBridge.getMetrics());
        state.put("managedBrowser", focused != null && focused.browser != null
                ? focused.browser.getStatus()
                : Map.of("cdpConnected", false, "attachedTabs", 0, "launchedBridgePort", 0));

        state.put("settings", settings.toMap());
        state.put("lastSelectedProfileId", profileStore.getLastSelectedProfileId());

        List<Map<String, Object>> profilesList = new ArrayList<>();
        int scannedCount = 0;
        int cleanStandbyCount = 0;
        int deadCount = 0;
        int rdapVnCount = 0;
        int failedGatekeeperCount = 0;
        for (ProxyProfile p : profileStore.getProfiles()) {
            Map<String, Object> pm = p.toMap();
            ProxyScanSnapshot snap = p.getLastScan();
            if (snap != null) {
                scannedCount++;
                ProxyGatekeeper.GatekeeperResult gv = ProxyGatekeeper.evaluate(snap, settings);
                pm.put("gatekeeper", gv.toMap());
                ProxySession ps = sessions.get(p.getId());
                boolean isRunning = ps != null && (ps.enabled || ps.connecting);
                if (!snap.ok) {
                    deadCount++;
                } else {
                    if (ProxyGatekeeper.isRdapOrGeoVn(snap)) {
                        rdapVnCount++;
                    }
                    if (!gv.passed()) {
                        failedGatekeeperCount++;
                    } else if (!isRunning) {
                        cleanStandbyCount++;
                    }
                }
            }
            profilesList.add(pm);
        }
        state.put("profiles", profilesList);
        Map<String, Object> screening = new LinkedHashMap<>();
        screening.put("scannedCount", scannedCount);
        screening.put("cleanStandbyCount", cleanStandbyCount);
        screening.put("deadCount", deadCount);
        screening.put("rdapVnCount", rdapVnCount);
        screening.put("failedGatekeeperCount", failedGatekeeperCount);
        state.put("screening", screening);

        Map<String, Object> extInfo = new LinkedHashMap<>();
        extInfo.put("connected", extConnected);
        extInfo.put("version", extensionVersion);
        extInfo.put("lastSeenAgeMs", extAgeMs);
        state.put("extension", extInfo);

        state.put("systemProxy", systemProxyManager != null ? systemProxyManager.getStatus() : Map.of("supported", false, "active", false));
        return state;
    }

    public Map<String, Object> getExtensionSpoofPayload() {
        ProxyProfileStore.Settings s = profileStore.getSettings();
        ProxySession active = findFirstActiveSession();
        boolean isOn = active != null && active.enabled;
        GeoProfile geo = isOn ? active.geoProfile : null;

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("revision", stateRevision.get());
        payload.put("controlUrl", "http://127.0.0.1:" + controlPort);
        payload.put("controlPort", controlPort);
        payload.put("enabled", isOn);
        payload.put("webrtcMode", s.webrtcMode);
        payload.put("spoofTimezone", s.spoofTimezone);
        payload.put("spoofLanguage", s.spoofLanguage);
        payload.put("spoofGeolocation", s.spoofGeolocation);
        payload.put("autoReloadTab", s.autoReloadTab);
        payload.put("bridgeHost", "127.0.0.1");
        payload.put("bridgePort", active != null && active.bridge != null ? active.bridge.getPort() : primaryBridge.getPort());
        if (geo != null) {
            payload.put("timezone", geo.getTimezone());
            payload.put("utcOffsetSeconds", geo.getUtcOffsetSeconds());
            payload.put("locale", geo.getLocale());
            payload.put("languages", geo.getLanguages());
            payload.put("acceptLanguage", geo.getAcceptLanguage());
            payload.put("latitude", geo.getLatitude());
            payload.put("longitude", geo.getLongitude());
            payload.put("accuracyMeters", geo.getAccuracyMeters());
            payload.put("ip", geo.getIp());
            payload.put("city", geo.getCity());
            payload.put("countryCode", geo.getCountryCode());
        } else {
            payload.put("timezone", "");
            payload.put("utcOffsetSeconds", 0);
            payload.put("locale", "");
            payload.put("languages", List.of());
            payload.put("acceptLanguage", "");
            payload.put("latitude", 0.0);
            payload.put("longitude", 0.0);
            payload.put("accuracyMeters", 35.0);
            payload.put("ip", "");
            payload.put("city", "");
            payload.put("countryCode", "");
        }
        return payload;
    }

    private synchronized LocalForwardProxyBridge getOrCreateBridgeForPort(int port) throws IOException {
        LocalForwardProxyBridge existing = bridgesByPort.get(port);
        if (existing != null) {
            return existing;
        }
        LocalForwardProxyBridge created = new LocalForwardProxyBridge(port, logHub);
        created.updateSettings(profileStore.getSettings());
        created.start();
        bridgesByPort.put(created.getPort(), created);
        return created;
    }

    private synchronized BrowserController getOrCreateBrowserController(ProxySession session) {
        if (session.browser == null) {
            session.browser = new BrowserController(browserExtensionDir, browserProfilesBaseDir);
        }
        return session.browser;
    }

    private int suggestNextFreePort() {
        Set<Integer> used = new HashSet<>();
        for (ProxyProfile p : profileStore.getProfiles()) {
            if (p.getLocalPort() >= 1024) used.add(p.getLocalPort());
        }
        for (ProxySession s : sessions.values()) {
            if (s.enabled && s.localPort >= 1024) used.add(s.localPort);
        }
        int port = 9088;
        while (used.contains(port) && port < 65000) {
            port++;
        }
        return port;
    }

    private int allocateUniqueCdpPort(int localPort, Integer preferredCdp, String ignoreProfileId) {
        Set<Integer> used = new HashSet<>();
        for (ProxySession s : sessions.values()) {
            if (!s.profileId.equals(ignoreProfileId) && s.cdpPort > 0) {
                used.add(s.cdpPort);
            }
        }
        int candidate;
        if (preferredCdp != null && preferredCdp >= 1024 && preferredCdp <= 65535 && !used.contains(preferredCdp)) {
            return preferredCdp;
        }
        candidate = (localPort <= 50000) ? (10000 + localPort) : (20000 + (localPort % 30000));
        while ((used.contains(candidate) || candidate == localPort || candidate == controlPort) && candidate < 65500) {
            candidate++;
        }
        return candidate;
    }

    private ProxySession resolveActiveSession(String profileId) {
        if (profileId != null && !profileId.isBlank()) {
            ProxySession s = sessions.get(profileId);
            if (s != null && s.enabled) return s;
            throw new IllegalStateException("Profile này hiện đang tắt — hãy bật Proxy trước");
        }
        ProxySession first = findFirstActiveSession();
        if (first != null) return first;
        throw new IllegalStateException("Chưa có Proxy nào đang bật");
    }

    private ProxySession findFirstActiveSession() {
        for (ProxySession s : sessions.values()) {
            if (s.enabled) return s;
        }
        return null;
    }

    private int countActiveSessions() {
        int n = 0;
        for (ProxySession s : sessions.values()) {
            if (s.enabled) n++;
        }
        return n;
    }

    private void bumpRevisionAndSync() {
        stateRevision.incrementAndGet();
        writeExtensionRuntimeConfigQuietly();
        broadcastState();
    }

    private void broadcastState() {
        if (logHub != null) {
            logHub.broadcastCustomEvent("proxy_state", JsonCodec.stringify(getStateSnapshot(null)));
        }
    }

    private void writeExtensionRuntimeConfigQuietly() {
        if (extensionRuntimeConfigPath == null) {
            return;
        }
        try {
            Path parent = extensionRuntimeConfigPath.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            String js = "// Auto-generated by Java Web Proxy Local — do not edit manually\n"
                    + "globalThis.__PROXY_LOCAL_CONFIG__ = "
                    + JsonCodec.stringify(getExtensionSpoofPayload())
                    + ";\n";
            Path tmp = extensionRuntimeConfigPath.resolveSibling(extensionRuntimeConfigPath.getFileName() + ".tmp");
            Files.writeString(tmp, js, StandardCharsets.UTF_8);
            try {
                Files.move(tmp, extensionRuntimeConfigPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicUnsupported) {
                Files.move(tmp, extensionRuntimeConfigPath, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException ignored) {
        }
    }
}
