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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Multi-instance One-Click Proxy session manager.
 * Allows running MULTIPLE upstream proxies simultaneously — each on its own
 * LocalForwardProxyBridge port (127.0.0.1:<localPort>), its own unique CDP port,
 * and its own isolated browser data directory (out/browser-profiles/port-<localPort>)
 * so cookies, logins, WebRTC, Timezone, Language, and GPS never mix between ports.
 */
public final class ProxyBridgeController {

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
        ProxyProfile profile = profileStore.findById(profileId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy proxy profile: " + profileId));
        return activate(profile, true, requestedLocalPort, requestedCdpPort);
    }

    public Map<String, Object> activateQuick(
            String rawProxyString,
            String optionalName,
            String optionalProtocol,
            boolean saveToList,
            Integer requestedLocalPort,
            Integer requestedCdpPort
    ) throws IOException {
        int portToAssign = (requestedLocalPort != null && requestedLocalPort >= 1024 && requestedLocalPort <= 65535)
                ? requestedLocalPort
                : suggestNextFreePort();
        ProxyProfile parsed = ProxyProfile.parseQuickString(rawProxyString, optionalName, optionalProtocol)
                .withLocalPort(portToAssign);
        if (saveToList) {
            parsed = profileStore.addOrUpdateProfile(parsed);
        }
        return activate(parsed, saveToList, parsed.getLocalPort(), requestedCdpPort);
    }

    public Map<String, Object> activate(
            ProxyProfile profile,
            boolean rememberSelected,
            Integer requestedLocalPort,
            Integer requestedCdpPort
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
        if (profileStore.findById(profile.getId()).isPresent() && profile.getLocalPort() != targetLocalPort) {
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

        try {
            // 1. Bind / obtain dedicated LocalForwardProxyBridge on 127.0.0.1:<targetLocalPort>
            LocalForwardProxyBridge portBridge = getOrCreateBridgeForPort(targetLocalPort);

            // 2. Resolve GeoIP strictly through the upstream proxy
            GeoIpResolver.ResolveOutcome outcome = GeoIpResolver.resolveThroughProxy(effectiveProfile);
            ProxyProfile resolvedProfile = effectiveProfile.withProtocol(outcome.detectedProtocol());
            ProxyProfileStore.Settings settings = profileStore.getSettings();

            portBridge.configure(true, resolvedProfile, outcome.geoProfile(), settings);

            session.bridge = portBridge;
            session.activeProfile = resolvedProfile;
            session.detectedProtocol = outcome.detectedProtocol();
            session.geoProfile = outcome.geoProfile();
            session.latencyMs = outcome.latencyMs();
            session.activatedAt = Instant.now().toString();
            session.lastError = "";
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
        } catch (Exception e) {
            session.connecting = false;
            session.lastError = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            if (!session.enabled && session.bridge != null) {
                session.bridge.configure(false, null, null, profileStore.getSettings());
            }
            bumpRevisionAndSync();
            throw new IOException(session.lastError, e);
        }
    }

    public synchronized Map<String, Object> deactivate(String profileId) {
        ProxyProfileStore.Settings settings = profileStore.getSettings();
        if (profileId == null || profileId.isBlank()) {
            // Deactivate ALL active sessions
            for (ProxySession s : sessions.values()) {
                deactivateSessionUnlocked(s, settings);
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
            session.browser.clearOverridesAndRestore(settings.autoReloadTab);
        }
    }

    public Map<String, Object> refreshGeoIp(String profileId) throws IOException {
        ProxySession session = resolveActiveSession(profileId);
        GeoIpResolver.ResolveOutcome outcome = GeoIpResolver.resolveThroughProxy(session.activeProfile);
        session.detectedProtocol = outcome.detectedProtocol();
        session.geoProfile = outcome.geoProfile();
        session.latencyMs = outcome.latencyMs();
        session.lastError = "";
        if (session.bridge != null) {
            session.bridge.updateGeoProfile(session.geoProfile);
        }

        ProxyProfileStore.Settings settings = profileStore.getSettings();
        bumpRevisionAndSync();
        if (session.browser != null && settings.autoLaunchBrowser) {
            session.browser.ensureRunningAndApply(
                    session.geoProfile, settings, session.bridge.getPort(),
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
                    session.geoProfile, settings, session.bridge.getPort(),
                    session.cdpPort, controlPort, session.profileId, settings.autoReloadTab);
            broadcastState();
        }
        return getStateSnapshot(session.profileId);
    }

    public Map<String, Object> testProfile(ProxyProfile profile) throws IOException {
        GeoIpResolver.ResolveOutcome outcome = GeoIpResolver.resolveThroughProxy(profile);
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("ok", true);
        res.put("detectedProtocol", outcome.detectedProtocol());
        res.put("latencyMs", outcome.latencyMs());
        res.put("geo", outcome.geoProfile().toMap());
        return res;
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
                        s.geoProfile, saved, s.bridge.getPort(), s.cdpPort, controlPort, s.profileId, false);
            }
        }

        bumpRevisionAndSync();
        return getStateSnapshot(null);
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
            BrowserController bc = getOrCreateBrowserController(session);
            getOrCreateBridgeForPort(portToUse);
            bc.launchOrFocusOnly(portToUse, cdpToUse, controlPort, effectiveId, geo, s);
        } else {
            ProxyProfile prof = profileStore.findById(effectiveId).orElse(null);
            portToUse = (requestedPort != null && requestedPort >= 1024)
                    ? requestedPort
                    : (prof != null && prof.getLocalPort() >= 1024 ? prof.getLocalPort() : suggestNextFreePort());
            cdpToUse = allocateUniqueCdpPort(portToUse, null, effectiveId);
            ProxySession created = sessions.computeIfAbsent(effectiveId.isBlank() ? "port-" + portToUse : effectiveId,
                    k -> new ProxySession(k, portToUse, cdpToUse));
            created.bridge = getOrCreateBridgeForPort(portToUse);
            BrowserController bc = getOrCreateBrowserController(created);
            bc.launchOrFocusOnly(portToUse, cdpToUse, controlPort, created.profileId, null, s);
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
            session.browser.resetProfileCacheForPort(portToClean);
        } else {
            BrowserController tmp = new BrowserController(browserExtensionDir, browserProfilesBaseDir);
            try {
                tmp.resetProfileCacheForPort(portToClean);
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
        for (ProxyProfile p : profileStore.getProfiles()) {
            profilesList.add(p.toMap());
        }
        state.put("profiles", profilesList);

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
