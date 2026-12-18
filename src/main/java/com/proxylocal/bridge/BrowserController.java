package com.proxylocal.bridge;

import com.proxylocal.json.JsonCodec;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.stream.Stream;

/**
 * Launches and controls a dedicated, visible Brave/Chrome/Edge browser window bound
 * exclusively to the user-entered Local Proxy Bridge port (--proxy-server=http://127.0.0.1:<port>).
 *
 * Maintains PERSISTENT Chrome DevTools Protocol (CDP) WebSocket sessions per tab while Proxy is ON
 * (required by Chromium so Emulation.setTimezoneOverride, setLocaleOverride, setGeolocationOverride,
 * Network.setExtraHTTPHeaders, and Page.addScriptToEvaluateOnNewDocument remain active!).
 * Closing the persistent sessions on Deactivate cleanly restores 100% native OS/browser behavior.
 */
public final class BrowserController {

    private static final class PersistentCdpSession {
        final String targetId;
        final String wsUrl;
        final WebSocket webSocket;
        final AtomicInteger idGen = new AtomicInteger(1);
        final Map<Integer, CompletableFuture<Map<String, Object>>> pending = new ConcurrentHashMap<>();
        volatile boolean open = true;
        volatile String injectedScriptId = "";

        PersistentCdpSession(String targetId, String wsUrl, HttpClient httpClient) throws Exception {
            this(targetId, wsUrl, httpClient, null);
        }

        PersistentCdpSession(
                String targetId,
                String wsUrl,
                HttpClient httpClient,
                BiConsumer<String, Map<String, Object>> eventHandler
        ) throws Exception {
            this.targetId = targetId;
            this.wsUrl = wsUrl;
            StringBuilder frameBuf = new StringBuilder();
            WebSocket.Listener listener = new WebSocket.Listener() {
                @Override
                public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
                    frameBuf.append(data);
                    if (last) {
                        String msg = frameBuf.toString();
                        frameBuf.setLength(0);
                        try {
                            Map<String, Object> parsed = JsonCodec.parseObject(msg);
                            int id = JsonCodec.asInt(parsed, "id", -1);
                            if (id >= 0) {
                                CompletableFuture<Map<String, Object>> fut = pending.remove(id);
                                if (fut != null) fut.complete(parsed);
                            } else if (eventHandler != null) {
                                String method = JsonCodec.asString(parsed, "method", "");
                                if (!method.isBlank()) {
                                    eventHandler.accept(method, parsed);
                                }
                            }
                        } catch (Exception ignored) {
                        }
                    }
                    ws.request(1);
                    return null;
                }

                @Override
                public CompletionStage<?> onClose(WebSocket ws, int statusCode, String reason) {
                    open = false;
                    failAllPending();
                    return null;
                }

                @Override
                public void onError(WebSocket ws, Throwable error) {
                    open = false;
                    failAllPending();
                }
            };

            this.webSocket = httpClient.newWebSocketBuilder()
                    .connectTimeout(Duration.ofSeconds(3))
                    .buildAsync(URI.create(wsUrl), listener)
                    .get(3, TimeUnit.SECONDS);
        }

        Map<String, Object> send(String method, Map<String, Object> params) throws Exception {
            return send(method, params, null);
        }

        Map<String, Object> send(String method, Map<String, Object> params, String sessionId) throws Exception {
            if (!open) {
                throw new IOException("CDP session closed");
            }
            int id = idGen.getAndIncrement();
            Map<String, Object> packet = new LinkedHashMap<>();
            packet.put("id", id);
            packet.put("method", method);
            packet.put("params", params == null ? Map.of() : params);
            if (sessionId != null && !sessionId.isBlank()) {
                packet.put("sessionId", sessionId);
            }

            CompletableFuture<Map<String, Object>> fut = new CompletableFuture<>();
            pending.put(id, fut);
            try {
                synchronized (webSocket) {
                    webSocket.sendText(JsonCodec.stringify(packet), true).get(2, TimeUnit.SECONDS);
                }
                return fut.get(3, TimeUnit.SECONDS);
            } catch (Exception e) {
                pending.remove(id);
                throw e;
            }
        }

        void closeQuietly() {
            open = false;
            failAllPending();
            try {
                synchronized (webSocket) {
                    webSocket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(1, TimeUnit.SECONDS);
                }
            } catch (Exception ignored) {
                try {
                    webSocket.abort();
                } catch (Exception ignored2) {
                }
            }
        }

        private void failAllPending() {
            for (CompletableFuture<Map<String, Object>> f : pending.values()) {
                f.completeExceptionally(new IOException("CDP session closed"));
            }
            pending.clear();
        }
    }

    private final Path extensionDir;
    private final Path profileBaseDir;
    private final HttpClient httpClient;
    private final ScheduledExecutorService watcher;
    private final ExecutorService cdpEventExecutor;
    private final Map<String, PersistentCdpSession> activeTabSessions = new ConcurrentHashMap<>();
    private final Map<String, String> autoAttachedSessions = new ConcurrentHashMap<>();
    private final Map<String, String> autoAttachedScriptIds = new ConcurrentHashMap<>();
    private final Map<String, String> autoAttachedTargetTypes = new ConcurrentHashMap<>();

    private volatile PersistentCdpSession browserSession;
    private volatile boolean autoAttachEnabled = false;
    private volatile int cdpPort = 9222;
    private volatile int launchedBridgePort = 0;
    private volatile String browserExecutable = "";
    private volatile String browserName = "";
    private volatile String launchedEngineSlug = "chrome";
    private volatile String launchedCustomPath = "";
    private volatile boolean launchedZeroCdp = false;
    private volatile String defaultUserAgent = "";
    private volatile String defaultBrowserVersion = "";
    private volatile String launchedLocale = "";
    private volatile boolean cdpConnected = false;
    private volatile int attachedTabs = 0;
    private volatile String lastError = "";

    private volatile boolean activeProtection = false;
    private volatile int activeControlPort = 8090;
    private volatile GeoProfile activeGeo;
    private volatile ProxyProfile activeProfile;
    private volatile ProxyProfileStore.Settings activeSettings;

    public BrowserController(Path extensionDir, Path profileBaseDir) {
        this.extensionDir = extensionDir.toAbsolutePath().normalize();
        this.profileBaseDir = profileBaseDir.toAbsolutePath().normalize();
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .build();
        this.cdpEventExecutor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "proxy-cdp-event");
            t.setDaemon(true);
            return t;
        });
        this.watcher = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "proxy-cdp-watcher");
            t.setDaemon(true);
            return t;
        });
        this.watcher.scheduleAtFixedRate(this::pollAndSyncNewTargets, 1500, 1500, TimeUnit.MILLISECONDS);
    }

    public void shutdown() {
        watcher.shutdownNow();
        cdpEventExecutor.shutdownNow();
        closeAllCdpSessions();
    }

    public Map<String, Object> getStatus() {
        Map<String, Object> map = new LinkedHashMap<>();
        ProxyProfile prof = this.activeProfile;
        String engineSlug = this.launchedEngineSlug != null && !this.launchedEngineSlug.isBlank()
                ? this.launchedEngineSlug
                : resolveRequestedEngineSlug(prof);
        map.put("cdpPort", cdpPort);
        map.put("cdpMode", prof != null ? prof.getCdpMode() : (launchedZeroCdp ? "zero_cdp" : "emulation_only"));
        map.put("launchedBridgePort", launchedBridgePort);
        map.put("cdpConnected", cdpConnected);
        map.put("attachedTabs", attachedTabs);
        map.put("browserName", browserName);
        map.put("browserEngine", engineSlug);
        map.put("browserExecutable", browserExecutable);
        map.put("fingerprintNoise", prof != null && prof.isFingerprintNoise());
        map.put("fingerprintSeed", prof != null ? prof.getFingerprintSeed() : "");
        if (prof != null) {
            int[] win = prof.resolveEffectiveWindowSize();
            map.put("windowSize", win[0] + "x" + win[1]);
        } else {
            map.put("windowSize", "");
        }
        map.put("profileDir", resolveProfileDir(launchedBridgePort > 0 ? launchedBridgePort : 8888, engineSlug).toString());
        map.put("lastError", lastError);
        return map;
    }

    public synchronized void ensureRunningAndApply(
            GeoProfile geo,
            ProxyProfileStore.Settings settings,
            int bridgePort,
            int targetCdpPort,
            int controlPort,
            String profileId,
            boolean triggerReload
    ) {
        ensureRunningAndApply(null, geo, settings, bridgePort, targetCdpPort, controlPort, profileId, triggerReload);
    }

    public synchronized void ensureRunningAndApply(
            ProxyProfile profile,
            GeoProfile geo,
            ProxyProfileStore.Settings settings,
            int bridgePort,
            int targetCdpPort,
            int controlPort,
            String profileId,
            boolean triggerReload
    ) {
        int previousCdpPort = this.cdpPort;
        String prevEngine = this.launchedEngineSlug;
        String prevCustomPath = this.launchedCustomPath;
        boolean prevZeroCdp = this.launchedZeroCdp;

        this.cdpPort = targetCdpPort > 0 ? targetCdpPort : settings.cdpPort;
        if (controlPort > 0) this.activeControlPort = controlPort;
        if (profile != null) this.activeProfile = profile;
        this.activeGeo = geo;
        this.activeSettings = settings;
        this.activeProtection = geo != null;
        this.lastError = "";

        boolean wantZeroCdp = profile != null && profile.isZeroCdp();
        try {
            Path resolvedExe = resolveBrowserExecutable(profile);
            if (resolvedExe == null) {
                throw new IOException(buildMissingBrowserMessage(profile));
            }
            String wantEngine = resolveEngineSlug(resolvedExe, profile);
            String wantCustomPath = (profile != null && "custom".equals(profile.getBrowserEngine()))
                    ? profile.getCustomBrowserPath() : "";

            boolean engineOrModeChanged = (this.launchedBridgePort > 0) && (
                    !wantEngine.equalsIgnoreCase(prevEngine)
                            || wantZeroCdp != prevZeroCdp
                            || !wantCustomPath.equals(prevCustomPath)
            );
            boolean portChanged = (this.launchedBridgePort > 0 && this.launchedBridgePort != bridgePort)
                    || (previousCdpPort > 0 && previousCdpPort != this.cdpPort);
            if ((portChanged || engineOrModeChanged) && !prevZeroCdp && isCdpAlive(previousCdpPort)) {
                closeBrowserGracefully(previousCdpPort);
            }

            if (wantZeroCdp) {
                closeAllCdpSessions();
                launchBrowserProcess(resolvedExe, wantEngine, profile, bridgePort, cdpPort, controlPort, profileId, settings.systemProxyBypass, geo, true);
                this.cdpConnected = false;
                this.attachedTabs = 0;
                this.lastError = "";
                return;
            }

            boolean alreadyUp = isCdpAlive(cdpPort);
            if (!alreadyUp) {
                closeAllCdpSessions();
                launchBrowserProcess(resolvedExe, wantEngine, profile, bridgePort, cdpPort, controlPort, profileId, settings.systemProxyBypass, geo, false);
                waitForCdpReady(cdpPort, 10000);
                try {
                    Thread.sleep(700);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            } else {
                this.launchedBridgePort = bridgePort;
            }

            fetchAndCacheVersionMetadata(cdpPort);
            applyOverridesToAllTargets(geo, settings, true);
            bringWindowToFront(cdpPort);
        } catch (Exception e) {
            this.lastError = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
        }
    }

    public synchronized void launchOrFocusOnly(
            int bridgePort,
            int cdpPortToUse,
            int controlPort,
            String profileId,
            GeoProfile currentGeo,
            ProxyProfileStore.Settings settings
    ) throws IOException {
        launchOrFocusOnly(null, bridgePort, cdpPortToUse, controlPort, profileId, currentGeo, settings);
    }

    public synchronized void launchOrFocusOnly(
            ProxyProfile profile,
            int bridgePort,
            int cdpPortToUse,
            int controlPort,
            String profileId,
            GeoProfile currentGeo,
            ProxyProfileStore.Settings settings
    ) throws IOException {
        int previousCdpPort = this.cdpPort;
        String prevEngine = this.launchedEngineSlug;
        boolean prevZeroCdp = this.launchedZeroCdp;

        this.cdpPort = cdpPortToUse > 0 ? cdpPortToUse : 9222;
        if (controlPort > 0) this.activeControlPort = controlPort;
        if (profile != null) this.activeProfile = profile;
        this.lastError = "";

        boolean wantZeroCdp = profile != null && profile.isZeroCdp();
        Path resolvedExe = resolveBrowserExecutable(profile);
        if (resolvedExe == null) {
            throw new IOException(buildMissingBrowserMessage(profile));
        }
        String wantEngine = resolveEngineSlug(resolvedExe, profile);

        boolean portOrEngineChanged = (this.launchedBridgePort > 0 && this.launchedBridgePort != bridgePort)
                || (previousCdpPort > 0 && previousCdpPort != this.cdpPort)
                || (this.launchedBridgePort > 0 && (!wantEngine.equalsIgnoreCase(prevEngine) || wantZeroCdp != prevZeroCdp));
        if (portOrEngineChanged && !prevZeroCdp && isCdpAlive(previousCdpPort)) {
            closeBrowserGracefully(previousCdpPort);
        }

        if (wantZeroCdp) {
            closeAllCdpSessions();
            String bypass = settings != null ? settings.systemProxyBypass : "localhost;127.0.0.1;::1;<local>";
            launchBrowserProcess(resolvedExe, wantEngine, profile, bridgePort, this.cdpPort, controlPort, profileId, bypass, currentGeo, true);
            this.cdpConnected = false;
            this.attachedTabs = 0;
            return;
        }

        String checkUrl = buildCheckUrl(controlPort, profileId);
        boolean alreadyUp = isCdpAlive(this.cdpPort);
        if (!alreadyUp) {
            closeAllCdpSessions();
            String bypass = settings != null ? settings.systemProxyBypass : "localhost;127.0.0.1;::1;<local>";
            launchBrowserProcess(resolvedExe, wantEngine, profile, bridgePort, this.cdpPort, controlPort, profileId, bypass, currentGeo, false);
            waitForCdpReady(this.cdpPort, 10000);
            try {
                Thread.sleep(600);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        } else {
            this.launchedBridgePort = bridgePort;
            openNewTab(this.cdpPort, checkUrl);
        }

        fetchAndCacheVersionMetadata(this.cdpPort);
        if (currentGeo != null && settings != null) {
            this.activeProtection = true;
            this.activeGeo = currentGeo;
            this.activeSettings = settings;
            applyOverridesToAllTargets(currentGeo, settings, true);
        }
        bringWindowToFront(this.cdpPort);
    }

    public synchronized void clearOverridesAndRestore(boolean reloadContentTabs) {
        this.activeProtection = false;
        this.activeGeo = null;

        if (!isCdpAlive(cdpPort)) {
            closeAllCdpSessions();
            this.cdpConnected = false;
            this.attachedTabs = 0;
            return;
        }

        try {
            // Disable auto-attach and reset permissions at browser level
            PersistentCdpSession bSession = getOrOpenBrowserSession(cdpPort);
            if (bSession != null) {
                try {
                    Map<String, Object> detachParams = new LinkedHashMap<>();
                    detachParams.put("autoAttach", false);
                    detachParams.put("waitForDebuggerOnStart", false);
                    detachParams.put("flatten", true);
                    bSession.send("Target.setAutoAttach", detachParams);
                } catch (Exception ignored) {
                }
                this.autoAttachEnabled = false;
                for (String sid : new ArrayList<>(autoAttachedSessions.keySet())) {
                    try {
                        String scriptId = autoAttachedScriptIds.remove(sid);
                        if (scriptId != null && !scriptId.isBlank()) {
                            bSession.send("Page.removeScriptToEvaluateOnNewDocument", Map.of("identifier", scriptId), sid);
                        }
                        bSession.send("Emulation.setTimezoneOverride", Map.of("timezoneId", ""), sid);
                        bSession.send("Emulation.setLocaleOverride", Map.of("locale", ""), sid);
                        bSession.send("Emulation.clearGeolocationOverride", Map.of(), sid);
                        bSession.send("Emulation.setUserAgentOverride", Map.of("userAgent", ""), sid);
                        bSession.send("Network.setExtraHTTPHeaders", Map.of("headers", Map.of()), sid);
                    } catch (Exception ignored) {
                    }
                }
                try {
                    bSession.send("Browser.resetPermissions", Map.of());
                } catch (Exception ignored) {
                }
            }

            // Explicitly clear and reload every active tab session, THEN close persistent CDP sessions!
            // Closing the CDP WebSocket also guarantees Chromium drops all Emulation/Network overrides.
            List<Map<String, Object>> targets = fetchPageTargets(cdpPort);
            for (Map<String, Object> target : targets) {
                String id = JsonCodec.asString(target, "id", "");
                String url = JsonCodec.asString(target, "url", "");
                String wsUrl = JsonCodec.asString(target, "webSocketDebuggerUrl", "");
                if (wsUrl.isBlank() || isDashboardAdminUrl(url)) {
                    continue;
                }
                PersistentCdpSession sess = activeTabSessions.remove(id);
                if (sess != null && sess.open) {
                    try {
                        if (!sess.injectedScriptId.isBlank()) {
                            sess.send("Page.removeScriptToEvaluateOnNewDocument", Map.of("identifier", sess.injectedScriptId));
                        }
                        sess.send("Emulation.setTimezoneOverride", Map.of("timezoneId", ""));
                        sess.send("Emulation.setLocaleOverride", Map.of("locale", ""));
                        sess.send("Emulation.clearGeolocationOverride", Map.of());
                        sess.send("Emulation.setUserAgentOverride", Map.of("userAgent", ""));
                        sess.send("Network.setExtraHTTPHeaders", Map.of("headers", Map.of()));
                    } catch (Exception ignored) {
                    } finally {
                        sess.closeQuietly();
                    }
                }
            }
            closeAllCdpSessions();
            if (reloadContentTabs) {
                for (Map<String, Object> target : targets) {
                    String id = JsonCodec.asString(target, "id", "");
                    String url = JsonCodec.asString(target, "url", "");
                    String wsUrl = JsonCodec.asString(target, "webSocketDebuggerUrl", "");
                    if (wsUrl.isBlank() || isDashboardAdminUrl(url)) {
                        continue;
                    }
                    // Reload using a short-lived reload call AFTER session close so Chromium loads 100% natively!
                    if (url.startsWith("http://") || url.startsWith("https://")) {
                        try {
                            PersistentCdpSession tmp = new PersistentCdpSession(id, wsUrl, httpClient);
                            try {
                                tmp.send("Page.reload", Map.of("ignoreCache", true));
                            } finally {
                                tmp.closeQuietly();
                            }
                        } catch (Exception ignored) {
                        }
                    }
                }
            }
            this.cdpConnected = true;
            this.attachedTabs = targets.size();
            this.lastError = "";
        } catch (Exception e) {
            closeAllCdpSessions();
            this.lastError = "CDP restore warning: " + e.getMessage();
        }
    }

    public synchronized void resetProfileCacheForPort(int targetPort) throws IOException {
        resetProfileCacheForPort(targetPort, null);
    }

    public synchronized void resetProfileCacheForPort(int targetPort, String engineSlug) throws IOException {
        if (!launchedZeroCdp && isCdpAlive(cdpPort)) {
            closeBrowserGracefully(cdpPort);
        }
        int portToClean = targetPort > 0 ? targetPort : (launchedBridgePort > 0 ? launchedBridgePort : 8888);
        if (engineSlug != null && !engineSlug.isBlank()) {
            Path dirToClean = resolveProfileDir(portToClean, engineSlug);
            deleteDirectoryQuietly(dirToClean);
            Files.createDirectories(dirToClean);
            return;
        }
        // Clean all engine variants & legacy port-<port> directory for this port
        String prefix = "port-" + portToClean;
        if (Files.isDirectory(profileBaseDir)) {
            try (Stream<Path> entries = Files.list(profileBaseDir)) {
                List<Path> matches = entries
                        .filter(p -> {
                            String name = p.getFileName().toString();
                            return name.equals(prefix) || name.startsWith(prefix + "-");
                        })
                        .toList();
                for (Path p : matches) {
                    deleteDirectoryQuietly(p);
                }
            }
        }
        String slug = resolveRequestedEngineSlug(activeProfile);
        Files.createDirectories(resolveProfileDir(portToClean, slug));
    }

    public synchronized void resetProfileCache() throws IOException {
        resetProfileCacheForPort(launchedBridgePort > 0 ? launchedBridgePort : 8888, launchedEngineSlug);
    }

    private void closeBrowserGracefully(int targetCdpPort) {
        try {
            String browserWs = fetchBrowserWebSocketUrl(targetCdpPort);
            if (browserWs != null) {
                PersistentCdpSession tmp = new PersistentCdpSession("browser", browserWs, httpClient);
                try {
                    tmp.send("Browser.close", Map.of());
                } finally {
                    tmp.closeQuietly();
                }
            }
            long deadline = System.currentTimeMillis() + 4000;
            while (System.currentTimeMillis() < deadline && isCdpAlive(targetCdpPort)) {
                Thread.sleep(200);
            }
        } catch (Exception ignored) {
        }
        closeAllCdpSessions();
        this.cdpConnected = false;
        this.attachedTabs = 0;
        this.launchedBridgePort = 0;
        this.launchedLocale = "";
        this.launchedZeroCdp = false;
    }

    private void closeAllCdpSessions() {
        for (PersistentCdpSession s : activeTabSessions.values()) {
            s.closeQuietly();
        }
        activeTabSessions.clear();
        autoAttachedSessions.clear();
        autoAttachedScriptIds.clear();
        autoAttachedTargetTypes.clear();
        autoAttachEnabled = false;
        PersistentCdpSession b = this.browserSession;
        this.browserSession = null;
        if (b != null) {
            b.closeQuietly();
        }
    }

    private PersistentCdpSession getOrOpenBrowserSession(int port) {
        PersistentCdpSession cur = this.browserSession;
        if (cur != null && cur.open) {
            return cur;
        }
        try {
            String ws = fetchBrowserWebSocketUrl(port);
            if (ws == null) return null;
            this.autoAttachEnabled = false;
            this.autoAttachedSessions.clear();
            this.autoAttachedScriptIds.clear();
            this.autoAttachedTargetTypes.clear();
            PersistentCdpSession created = new PersistentCdpSession("browser", ws, httpClient, this::onBrowserCdpEvent);
            this.browserSession = created;
            return created;
        } catch (Exception e) {
            return null;
        }
    }

    private void ensureBrowserAutoAttach(int port) {
        PersistentCdpSession bSession = getOrOpenBrowserSession(port);
        if (bSession == null || !bSession.open || this.autoAttachEnabled) {
            return;
        }
        try {
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("autoAttach", true);
            params.put("waitForDebuggerOnStart", true);
            params.put("flatten", true);
            bSession.send("Target.setAutoAttach", params);
            this.autoAttachEnabled = true;
        } catch (Exception ignored) {
        }
    }

    @SuppressWarnings("unchecked")
    private void onBrowserCdpEvent(String method, Map<String, Object> msg) {
        if ("Target.detachedFromTarget".equals(method)) {
            Object rawParams = msg.get("params");
            if (rawParams instanceof Map<?, ?> p) {
                String sid = JsonCodec.asString((Map<String, Object>) p, "sessionId", "");
                if (!sid.isBlank()) {
                    autoAttachedSessions.remove(sid);
                    autoAttachedScriptIds.remove(sid);
                    autoAttachedTargetTypes.remove(sid);
                }
            }
            return;
        }
        if (!"Target.attachedToTarget".equals(method)) {
            return;
        }
        Object rawParams = msg.get("params");
        if (!(rawParams instanceof Map<?, ?>)) {
            return;
        }
        Map<String, Object> params = (Map<String, Object>) rawParams;
        String sessionId = JsonCodec.asString(params, "sessionId", "");
        boolean waiting = JsonCodec.asBoolean(params, "waitingForDebugger", false);
        String targetId = "";
        String type = "";
        String url = "";
        Object rawInfo = params.get("targetInfo");
        if (rawInfo instanceof Map<?, ?> infoObj) {
            Map<String, Object> info = (Map<String, Object>) infoObj;
            targetId = JsonCodec.asString(info, "targetId", "");
            type = JsonCodec.asString(info, "type", "");
            url = JsonCodec.asString(info, "url", "");
        }
        if (sessionId.isBlank()) {
            return;
        }

        final String fSid = sessionId;
        final String fTargetId = targetId;
        final String fType = type;
        final String fUrl = url;
        final boolean fWaiting = waiting;
        final PersistentCdpSession bSession = this.browserSession;

        cdpEventExecutor.execute(() -> {
            try {
                GeoProfile geo = this.activeGeo;
                ProxyProfileStore.Settings settings = this.activeSettings;
                if (this.activeProtection && geo != null && settings != null && bSession != null && bSession.open) {
                    boolean skipUrl = isDashboardAdminUrl(fUrl)
                            || fUrl.startsWith("devtools://")
                            || fUrl.startsWith("chrome-extension://");
                    if (!skipUrl && ("page".equals(fType) || "iframe".equals(fType))) {
                        applyOverridesOnFlattenedSession(bSession, fSid, fType, fUrl, geo, settings, false, !fWaiting);
                        autoAttachedSessions.put(fSid, fTargetId);
                        autoAttachedTargetTypes.put(fSid, fType);
                    } else if (!skipUrl && ("worker".equals(fType) || "service_worker".equals(fType))) {
                        applyWorkerOverridesOnFlattenedSession(bSession, fSid, geo, settings);
                        autoAttachedSessions.put(fSid, fTargetId);
                        autoAttachedTargetTypes.put(fSid, fType);
                    }
                }
            } catch (Exception ignored) {
            } finally {
                if (fWaiting && bSession != null && bSession.open) {
                    try {
                        bSession.send("Runtime.runIfWaitingForDebugger", Map.of(), fSid);
                    } catch (Exception ignored) {
                    }
                }
            }
        });
    }

    private void pollAndSyncNewTargets() {
        if (launchedZeroCdp) {
            cdpConnected = false;
            attachedTabs = 0;
            return;
        }
        if (!isCdpAlive(cdpPort)) {
            if (!activeTabSessions.isEmpty() || this.browserSession != null) {
                closeAllCdpSessions();
            }
            cdpConnected = false;
            attachedTabs = 0;
            return;
        }
        cdpConnected = true;
        if (!activeProtection || activeGeo == null || activeSettings == null) {
            try {
                attachedTabs = fetchPageTargets(cdpPort).size();
            } catch (Exception ignored) {
            }
            return;
        }

        try {
            ensureBrowserAutoAttach(cdpPort);

            List<Map<String, Object>> targets = fetchPageTargets(cdpPort);
            attachedTabs = targets.size();
            Set<String> liveIds = ConcurrentHashMap.newKeySet();
            for (Map<String, Object> target : targets) {
                String id = JsonCodec.asString(target, "id", "");
                String url = JsonCodec.asString(target, "url", "");
                String wsUrl = JsonCodec.asString(target, "webSocketDebuggerUrl", "");
                if (id.isBlank() || wsUrl.isBlank() || isDashboardAdminUrl(url)) {
                    continue;
                }
                liveIds.add(id);
                if (autoAttachedSessions.containsValue(id)) {
                    continue;
                }
                PersistentCdpSession existing = activeTabSessions.get(id);
                if (existing == null || !existing.open) {
                    applyOverridesToTarget(id, url, wsUrl, activeGeo, activeSettings, false);
                }
            }
            // Cleanup closed tabs
            for (String storedId : new ArrayList<>(activeTabSessions.keySet())) {
                if (!liveIds.contains(storedId)) {
                    PersistentCdpSession removed = activeTabSessions.remove(storedId);
                    if (removed != null) removed.closeQuietly();
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void applyOverridesToAllTargets(GeoProfile geo, ProxyProfileStore.Settings settings, boolean reloadTabs) {
        if (geo == null || launchedZeroCdp || !isCdpAlive(cdpPort)) {
            this.cdpConnected = false;
            return;
        }
        try {
            PersistentCdpSession bSession = getOrOpenBrowserSession(cdpPort);
            if (bSession != null) {
                if (settings.spoofGeolocation) {
                    // Scope auto-grant strictly to local /__proxy/check so external sites see natural "prompt" permission
                    for (String localOrigin : List.of("http://localhost:" + activeControlPort, "http://127.0.0.1:" + activeControlPort)) {
                        try {
                            Map<String, Object> gp = new LinkedHashMap<>();
                            gp.put("origin", localOrigin);
                            gp.put("permissions", List.of("geolocation"));
                            bSession.send("Browser.grantPermissions", gp);
                        } catch (Exception ignored) {
                        }
                    }
                }
                ensureBrowserAutoAttach(cdpPort);
                // Re-apply updated geo/settings on already auto-attached flattened sessions
                for (Map.Entry<String, String> entry : new ArrayList<>(autoAttachedSessions.entrySet())) {
                    String sid = entry.getKey();
                    String type = autoAttachedTargetTypes.getOrDefault(sid, "page");
                    if ("page".equals(type) || "iframe".equals(type)) {
                        applyOverridesOnFlattenedSession(bSession, sid, type, "", geo, settings, false, true);
                    } else if ("worker".equals(type) || "service_worker".equals(type)) {
                        applyWorkerOverridesOnFlattenedSession(bSession, sid, geo, settings);
                    }
                }
            }

            List<Map<String, Object>> targets = fetchPageTargets(cdpPort);
            int count = 0;
            for (Map<String, Object> target : targets) {
                String id = JsonCodec.asString(target, "id", "");
                String url = JsonCodec.asString(target, "url", "");
                String wsUrl = JsonCodec.asString(target, "webSocketDebuggerUrl", "");
                if (wsUrl.isBlank() || isDashboardAdminUrl(url)) {
                    continue;
                }
                boolean shouldReload = reloadTabs && (url.startsWith("http://") || url.startsWith("https://"));
                applyOverridesToTarget(id, url, wsUrl, geo, settings, shouldReload);
                count++;
            }
            this.cdpConnected = true;
            this.attachedTabs = count;
            this.lastError = "";
        } catch (Exception e) {
            this.lastError = "CDP apply warning: " + e.getMessage();
        }
    }

    private void applyOverridesOnFlattenedSession(
            PersistentCdpSession bSession,
            String sessionId,
            String targetType,
            String targetUrl,
            GeoProfile geo,
            ProxyProfileStore.Settings settings,
            boolean reload,
            boolean evaluateNow
    ) {
        try {
            ProxyProfile prof = this.activeProfile;
            boolean needsExternalJs = needsExternalJsInjection(prof, settings);
            boolean localCheckTab = isLocalCheckUrl(targetUrl);

            String prevScriptId = autoAttachedScriptIds.remove(sessionId);
            if (prevScriptId != null && !prevScriptId.isBlank()) {
                try {
                    bSession.send("Page.removeScriptToEvaluateOnNewDocument", Map.of("identifier", prevScriptId), sessionId);
                } catch (Exception ignored) {
                }
            }

            // Emulation-only minimalism: DO NOT call Page.enable or inject ANY JS into external targets in Zero-JS mode!
            if (needsExternalJs || localCheckTab) {
                try {
                    bSession.send("Page.enable", Map.of(), sessionId);
                } catch (Exception ignored) {
                }
                String bootstrapScript = buildCdpBootstrapScript(geo, settings, prof);
                if (!bootstrapScript.isBlank()) {
                    try {
                        Map<String, Object> scriptResp = bSession.send("Page.addScriptToEvaluateOnNewDocument", Map.of(
                                "source", bootstrapScript
                        ), sessionId);
                        if (scriptResp != null && scriptResp.get("result") instanceof Map<?, ?> resMap) {
                            Object ident = resMap.get("identifier");
                            if (ident != null) {
                                autoAttachedScriptIds.put(sessionId, String.valueOf(ident));
                            }
                        }
                    } catch (Exception ignored) {
                    }
                    if (evaluateNow && needsExternalJs) {
                        try {
                            bSession.send("Runtime.evaluate", Map.of("expression", bootstrapScript), sessionId);
                        } catch (Exception ignored) {
                        }
                    }
                }
            }

            if (settings.spoofTimezone && !geo.getTimezone().isBlank()) {
                try {
                    bSession.send("Emulation.setTimezoneOverride", Map.of("timezoneId", geo.getTimezone()), sessionId);
                } catch (Exception ignored) {
                }
            }
            if (settings.spoofLanguage && !geo.getLocale().isBlank()) {
                try {
                    bSession.send("Emulation.setLocaleOverride", Map.of("locale", geo.getLocale()), sessionId);
                } catch (Exception ignored) {
                }
                String plainLangs = formatCdpAcceptLanguage(geo);
                boolean needsUaLangOverride = !geo.getLocale().equalsIgnoreCase(this.launchedLocale);
                if (needsUaLangOverride && !defaultUserAgent.isBlank()) {
                    try {
                        bSession.send("Emulation.setUserAgentOverride", buildUserAgentOverrideParams(plainLangs), sessionId);
                    } catch (Exception ignored) {
                    }
                } else if (needsUaLangOverride) {
                    try {
                        bSession.send("Network.enable", Map.of(), sessionId);
                        bSession.send("Network.setExtraHTTPHeaders", Map.of(
                                "headers", Map.of("Accept-Language", geo.getAcceptLanguage())
                        ), sessionId);
                    } catch (Exception ignored) {
                    }
                }
            }
            if (settings.spoofGeolocation) {
                try {
                    bSession.send("Emulation.setGeolocationOverride", Map.of(
                            "latitude", geo.getLatitude(),
                            "longitude", geo.getLongitude(),
                            "accuracy", geo.getAccuracyMeters()
                    ), sessionId);
                } catch (Exception ignored) {
                }
            }
            if ("page".equals(targetType)) {
                try {
                    Map<String, Object> childAutoAttach = new LinkedHashMap<>();
                    childAutoAttach.put("autoAttach", true);
                    childAutoAttach.put("waitForDebuggerOnStart", true);
                    childAutoAttach.put("flatten", true);
                    bSession.send("Target.setAutoAttach", childAutoAttach, sessionId);
                } catch (Exception ignored) {
                }
            }
            if (reload) {
                try {
                    bSession.send("Page.reload", Map.of("ignoreCache", true), sessionId);
                } catch (Exception ignored) {
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void applyWorkerOverridesOnFlattenedSession(
            PersistentCdpSession bSession,
            String sessionId,
            GeoProfile geo,
            ProxyProfileStore.Settings settings
    ) {
        if (settings.spoofTimezone && !geo.getTimezone().isBlank()) {
            try {
                bSession.send("Emulation.setTimezoneOverride", Map.of("timezoneId", geo.getTimezone()), sessionId);
            } catch (Exception ignored) {
            }
        }
        if (settings.spoofLanguage && !geo.getLocale().isBlank()) {
            try {
                bSession.send("Emulation.setLocaleOverride", Map.of("locale", geo.getLocale()), sessionId);
            } catch (Exception ignored) {
            }
            if (!geo.getLocale().equalsIgnoreCase(this.launchedLocale) && !defaultUserAgent.isBlank()) {
                try {
                    bSession.send("Emulation.setUserAgentOverride", buildUserAgentOverrideParams(formatCdpAcceptLanguage(geo)), sessionId);
                } catch (Exception ignored) {
                }
            }
        }
    }

    private void applyOverridesToTarget(
            String targetId,
            String targetUrl,
            String wsUrl,
            GeoProfile geo,
            ProxyProfileStore.Settings settings,
            boolean reload
    ) {
        try {
            PersistentCdpSession sess = activeTabSessions.get(targetId);
            if (sess == null || !sess.open) {
                sess = new PersistentCdpSession(targetId, wsUrl, httpClient);
                activeTabSessions.put(targetId, sess);
            }

            ProxyProfile prof = this.activeProfile;
            boolean needsExternalJs = needsExternalJsInjection(prof, settings);
            boolean localCheckTab = isLocalCheckUrl(targetUrl);

            if (!sess.injectedScriptId.isBlank()) {
                try {
                    sess.send("Page.removeScriptToEvaluateOnNewDocument", Map.of("identifier", sess.injectedScriptId));
                } catch (Exception ignored) {
                }
                sess.injectedScriptId = "";
            }

            // Emulation-only minimalism: NEVER call Page.enable / Page.addScriptToEvaluateOnNewDocument on external sites in Zero-JS mode!
            if (needsExternalJs || localCheckTab) {
                try {
                    sess.send("Page.enable", Map.of());
                } catch (Exception ignored) {
                }
                String bootstrapScript = buildCdpBootstrapScript(geo, settings, prof);
                if (!bootstrapScript.isBlank()) {
                    Map<String, Object> scriptResp = sess.send("Page.addScriptToEvaluateOnNewDocument", Map.of(
                            "source", bootstrapScript
                    ));
                    if (scriptResp != null && scriptResp.get("result") instanceof Map<?, ?> resMap) {
                        Object ident = resMap.get("identifier");
                        if (ident != null) {
                            sess.injectedScriptId = String.valueOf(ident);
                        }
                    }
                    if (!reload && needsExternalJs) {
                        try {
                            sess.send("Runtime.evaluate", Map.of("expression", bootstrapScript));
                        } catch (Exception ignored) {
                        }
                    }
                }
            }

            if (settings.spoofTimezone && !geo.getTimezone().isBlank()) {
                try {
                    sess.send("Emulation.setTimezoneOverride", Map.of("timezoneId", geo.getTimezone()));
                } catch (Exception ignored) {
                }
            }
            if (settings.spoofLanguage && !geo.getLocale().isBlank()) {
                try {
                    sess.send("Emulation.setLocaleOverride", Map.of("locale", geo.getLocale()));
                } catch (Exception ignored) {
                }
                String plainLangs = formatCdpAcceptLanguage(geo);
                boolean needsUaLangOverride = !geo.getLocale().equalsIgnoreCase(this.launchedLocale);
                if (needsUaLangOverride && !defaultUserAgent.isBlank()) {
                    try {
                        sess.send("Emulation.setUserAgentOverride", buildUserAgentOverrideParams(plainLangs));
                    } catch (Exception ignored) {
                    }
                } else if (needsUaLangOverride) {
                    try {
                        sess.send("Network.enable", Map.of());
                        sess.send("Network.setExtraHTTPHeaders", Map.of(
                                "headers", Map.of("Accept-Language", geo.getAcceptLanguage())
                        ));
                    } catch (Exception ignored) {
                    }
                }
            }
            if (settings.spoofGeolocation) {
                try {
                    sess.send("Emulation.setGeolocationOverride", Map.of(
                            "latitude", geo.getLatitude(),
                            "longitude", geo.getLongitude(),
                            "accuracy", geo.getAccuracyMeters()
                    ));
                } catch (Exception ignored) {
                }
            }
            if (reload) {
                sess.send("Page.reload", Map.of("ignoreCache", true));
            }
        } catch (Exception e) {
            PersistentCdpSession bad = activeTabSessions.remove(targetId);
            if (bad != null) bad.closeQuietly();
        }
    }

    public static boolean needsExternalJsInjection(ProxyProfile profile, ProxyProfileStore.Settings settings) {
        boolean nativeWebrtc = settings == null || "native_engine".equalsIgnoreCase(settings.webrtcMode);
        boolean seededNoise = profile != null && profile.isFingerprintNoise();
        return !nativeWebrtc || seededNoise;
    }

    public static String buildCdpBootstrapScript(GeoProfile geo, ProxyProfileStore.Settings settings) {
        return buildCdpBootstrapScript(geo, settings, null);
    }

    public static String buildCdpBootstrapScript(GeoProfile geo, ProxyProfileStore.Settings settings, ProxyProfile profile) {
        String mode = settings != null ? settings.webrtcMode : "native_engine";
        boolean nativeEngine = "native_engine".equalsIgnoreCase(mode);
        boolean hardBlock = "hard_block".equalsIgnoreCase(mode);
        boolean relayFilter = "relay_filter".equalsIgnoreCase(mode);
        boolean seededNoise = profile != null && profile.isFingerprintNoise();

        StringBuilder js = new StringBuilder();
        js.append("(() => {\n");
        // Expose diagnostic marker ONLY on local /__proxy/* pages (zero global footprint on external sites)
        js.append("  try {\n");
        js.append("    const loc = globalThis.location;\n");
        js.append("    if (loc && (loc.hostname === 'localhost' || loc.hostname === '127.0.0.1') && String(loc.pathname || '').startsWith('/__proxy/')) {\n");
        js.append("      Object.defineProperty(globalThis, '__PROXY_LOCAL_CDP_ACTIVE__', { value: true, configurable: true, enumerable: false });\n");
        js.append("    }\n");
        js.append("  } catch (_) {}\n");

        if (nativeEngine && !seededNoise) {
            // Zero-JS mode: WebRTC, Timezone, Locale, Accept-Language, Sec-CH-UA, and GPS stay 100% C++ native.
            js.append("})();\n");
            return js.toString();
        }

        // Non-constructible concise method Function.prototype.toString wrapper
        js.append("  const nativeMap = new WeakMap();\n");
        js.append("  const origToString = Function.prototype.toString;\n");
        js.append("  const maskNative = (fn, name) => {\n");
        js.append("    try { nativeMap.set(fn, name ? ('function ' + name + '() { [native code] }') : 'function () { [native code] }'); } catch (_) {}\n");
        js.append("    return fn;\n");
        js.append("  };\n");
        js.append("  const patchedToString = ({\n");
        js.append("    toString() {\n");
        js.append("      if (typeof this === 'function' && nativeMap.has(this)) return nativeMap.get(this);\n");
        js.append("      return origToString.call(this);\n");
        js.append("    }\n");
        js.append("  }).toString;\n");
        js.append("  maskNative(patchedToString, 'toString');\n");
        js.append("  try { Object.defineProperty(Function.prototype, 'toString', { value: patchedToString, writable: true, configurable: true }); } catch (_) {}\n");

        if (hardBlock) {
            js.append("  for (const k of ['RTCPeerConnection','webkitRTCPeerConnection','mozRTCPeerConnection','RTCDataChannel','RTCSessionDescription','RTCIceCandidate']) {\n");
            js.append("    try { Object.defineProperty(globalThis, k, { value: undefined, configurable: true, writable: false }); } catch (_) {}\n");
            js.append("  }\n");
            js.append("  if (navigator.mediaDevices && typeof navigator.mediaDevices.enumerateDevices === 'function') {\n");
            js.append("    const emptyEnum = maskNative(({ enumerateDevices() { return Promise.resolve([]); } }).enumerateDevices, 'enumerateDevices');\n");
            js.append("    try { Object.defineProperty(navigator.mediaDevices, 'enumerateDevices', { value: emptyEnum, writable: true, configurable: true }); } catch (_) {}\n");
            js.append("  }\n");
        } else if (relayFilter) {
            js.append("  const BasePC = globalThis.RTCPeerConnection;\n");
            js.append("  if (BasePC) {\n");
            js.append("    const cleanSdp = (s) => typeof s === 'string' ? s.split(/\\r?\\n/).filter(l => !l.startsWith('a=candidate:') || /\\btyp relay\\b/i.test(l)).join('\\r\\n') : s;\n");
            js.append("    const cleanDesc = (d) => (d && d.sdp) ? new RTCSessionDescription({ type: d.type, sdp: cleanSdp(d.sdp) }) : d;\n");
            js.append("    const W = maskNative(function RTCPeerConnection(cfg, c) {\n");
            js.append("      const pc = new BasePC(Object.assign({}, cfg, { iceTransportPolicy: 'relay' }), c);\n");
            js.append("      const origAdd = pc.addEventListener.bind(pc);\n");
            js.append("      pc.addEventListener = maskNative(({ addEventListener(t, fn, o) {\n");
            js.append("        if (t === 'icecandidate' && typeof fn === 'function') {\n");
            js.append("          return origAdd(t, (ev) => { if (ev?.candidate?.candidate && !/\\btyp relay\\b/i.test(ev.candidate.candidate)) return; fn.call(this, ev); }, o);\n");
            js.append("        }\n");
            js.append("        return origAdd(t, fn, o);\n");
            js.append("      } }).addEventListener, 'addEventListener');\n");
            js.append("      let onIce = null;\n");
            js.append("      const iceDesc = Object.getOwnPropertyDescriptor(BasePC.prototype, 'onicecandidate');\n");
            js.append("      if (iceDesc && iceDesc.set) {\n");
            js.append("        const iceAcc = Object.getOwnPropertyDescriptor({\n");
            js.append("          get onicecandidate() { return onIce; },\n");
            js.append("          set onicecandidate(fn) {\n");
            js.append("            onIce = typeof fn === 'function' ? fn : null;\n");
            js.append("            iceDesc.set.call(pc, onIce ? (ev) => { if (ev?.candidate?.candidate && !/\\btyp relay\\b/i.test(ev.candidate.candidate)) return; onIce.call(pc, ev); } : null);\n");
            js.append("          }\n");
            js.append("        }, 'onicecandidate');\n");
            js.append("        maskNative(iceAcc.get, 'get onicecandidate');\n");
            js.append("        maskNative(iceAcc.set, 'set onicecandidate');\n");
            js.append("        Object.defineProperty(pc, 'onicecandidate', { configurable: true, enumerable: true, get: iceAcc.get, set: iceAcc.set });\n");
            js.append("      }\n");
            js.append("      const origOffer = pc.createOffer.bind(pc);\n");
            js.append("      pc.createOffer = maskNative(({ async createOffer(...a) { return cleanDesc(await origOffer(...a)); } }).createOffer, 'createOffer');\n");
            js.append("      const origAnswer = pc.createAnswer.bind(pc);\n");
            js.append("      pc.createAnswer = maskNative(({ async createAnswer(...a) { return cleanDesc(await origAnswer(...a)); } }).createAnswer, 'createAnswer');\n");
            js.append("      for (const prop of ['localDescription', 'currentLocalDescription', 'pendingLocalDescription']) {\n");
            js.append("        const d = Object.getOwnPropertyDescriptor(BasePC.prototype, prop);\n");
            js.append("        if (d && d.get) {\n");
            js.append("          const g = Object.getOwnPropertyDescriptor({ get [prop]() { return cleanDesc(d.get.call(pc)); } }, prop).get;\n");
            js.append("          maskNative(g, 'get ' + prop);\n");
            js.append("          Object.defineProperty(pc, prop, { configurable: true, enumerable: true, get: g });\n");
            js.append("        }\n");
            js.append("      }\n");
            js.append("      return pc;\n");
            js.append("    }, 'RTCPeerConnection');\n");
            js.append("    W.prototype = BasePC.prototype;\n");
            js.append("    try { Object.defineProperty(globalThis, 'RTCPeerConnection', { value: W, writable: true, configurable: true }); } catch (_) {}\n");
            js.append("    if (globalThis.webkitRTCPeerConnection) {\n");
            js.append("      try { Object.defineProperty(globalThis, 'webkitRTCPeerConnection', { value: W, writable: true, configurable: true }); } catch (_) {}\n");
            js.append("    }\n");
            js.append("  }\n");
        }

        if (!nativeEngine && settings != null && settings.spoofLanguage && geo != null && !geo.getLocale().isBlank()) {
            String localeJson = JsonCodec.stringify(geo.getLocale());
            String langsJson = JsonCodec.stringify(geo.getLanguages());
            js.append("  try {\n");
            js.append("    const expLocale = ").append(localeJson).append(";\n");
            js.append("    const expLangs = Object.freeze(").append(langsJson).append(");\n");
            js.append("    if (navigator.language !== expLocale) {\n");
            js.append("      const langGet = maskNative(Object.getOwnPropertyDescriptor({ get language() { return expLocale; } }, 'language').get, 'get language');\n");
            js.append("      Object.defineProperty(Navigator.prototype, 'language', { get: langGet, configurable: true, enumerable: true });\n");
            js.append("    }\n");
            js.append("    const curLangs = Array.isArray(navigator.languages) ? navigator.languages.join(',') : '';\n");
            js.append("    if (curLangs !== expLangs.join(',')) {\n");
            js.append("      const langsGet = maskNative(Object.getOwnPropertyDescriptor({ get languages() { return expLangs; } }, 'languages').get, 'get languages');\n");
            js.append("      Object.defineProperty(Navigator.prototype, 'languages', { get: langsGet, configurable: true, enumerable: true });\n");
            js.append("    }\n");
            js.append("  } catch (_) {}\n");
        }

        if (seededNoise) {
            ProfilePrivacyScript.appendSeededNoiseBlock(js, profile.getFingerprintSeed());
        }

        js.append("})();\n");
        return js.toString();
    }

    private void launchBrowserProcess(
            Path exe,
            String engineSlug,
            ProxyProfile profile,
            int bridgePort,
            int debugPort,
            int controlPort,
            String profileId,
            String bypassList,
            GeoProfile geo,
            boolean zeroCdp
    ) throws IOException {
        this.browserExecutable = exe.toString();
        this.launchedBridgePort = bridgePort;
        this.launchedEngineSlug = engineSlug;
        this.launchedCustomPath = (profile != null && "custom".equals(profile.getBrowserEngine()))
                ? profile.getCustomBrowserPath() : "";
        this.launchedZeroCdp = zeroCdp;
        String lowerExe = exe.getFileName().toString().toLowerCase();
        if (lowerExe.contains("brave")) {
            this.browserName = "Brave Browser";
        } else if (lowerExe.contains("edge") || lowerExe.contains("msedge")) {
            this.browserName = "Microsoft Edge";
        } else if (lowerExe.contains("chrome")) {
            this.browserName = "Google Chrome";
        } else {
            this.browserName = exe.getFileName().toString();
        }

        Path portProfileDir = resolveProfileDir(bridgePort, engineSlug);
        Files.createDirectories(portProfileDir);
        ensureProfilePreferences(portProfileDir, geo);

        String effectiveBypass = SystemProxyManager.normalizeBypass(bypassList);
        List<String> args = new ArrayList<>();
        args.add("--user-data-dir=" + portProfileDir);
        if (!zeroCdp) {
            args.add("--remote-debugging-port=" + debugPort);
        }
        args.add("--proxy-server=http://127.0.0.1:" + bridgePort);
        args.add("--proxy-bypass-list=" + effectiveBypass);
        if (geo != null && !geo.getLocale().isBlank()) {
            this.launchedLocale = geo.getLocale();
            args.add("--lang=" + geo.getLocale());
        } else {
            this.launchedLocale = "";
        }
        String plainAcceptLang = formatCdpAcceptLanguage(geo);
        if (!plainAcceptLang.isBlank()) {
            args.add("--accept-lang=" + plainAcceptLang);
        }
        if (profile != null) {
            int[] win = profile.resolveEffectiveWindowSize();
            args.add("--window-size=" + win[0] + "," + win[1]);
        }
        args.add("--force-webrtc-ip-handling-policy=disable_non_proxied_udp");
        args.add("--enforce-webrtc-ip-permission-check");
        args.add("--disable-quic");
        args.add("--no-first-run");
        args.add("--no-default-browser-check");
        args.add("--new-window");
        args.add(buildCheckUrl(controlPort, profileId));

        if (isWindows()) {
            StringBuilder psArgs = new StringBuilder("@(");
            for (int i = 0; i < args.size(); i++) {
                if (i > 0) psArgs.append(", ");
                String arg = args.get(i);
                if (arg.contains(" ")) {
                    arg = "\"" + arg.replace("\"", "\\\"") + "\"";
                }
                psArgs.append("'").append(arg.replace("'", "''")).append("'");
            }
            psArgs.append(")");
            String ps = "Start-Process -FilePath '" + exe.toString().replace("'", "''") + "' "
                    + "-ArgumentList " + psArgs + " -WindowStyle Normal;";
            runPowerShellQuietly(ps);
        } else {
            List<String> cmd = new ArrayList<>();
            cmd.add(exe.toString());
            cmd.addAll(args);
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
            pb.redirectError(ProcessBuilder.Redirect.DISCARD);
            pb.start();
        }
    }

    private static String buildCheckUrl(int controlPort, String profileId) {
        String base = "http://localhost:" + controlPort + "/__proxy/check";
        if (profileId != null && !profileId.isBlank()) {
            return base + "?profileId=" + java.net.URLEncoder.encode(profileId, StandardCharsets.UTF_8);
        }
        return base;
    }

    /**
     * Layer 1 native Chromium/Chrome/Edge/Brave protection:
     * 1. Default/Preferences: locks webrtc.ip_handling_policy=disable_non_proxied_udp, intl.accept_languages,
     *    and disables DNS prefetching, network prediction, alternate error pages, and SafeBrowsing telemetry.
     * 2. Local State: disables built-in DNS-over-HTTPS (DoH), async DNS, and metrics reporting while preserving
     *    existing keys (such as os_crypt).
     */
    public static void ensureWebRtcProfilePreference(Path profileDir) {
        ensureProfilePreferences(profileDir, null);
    }

    public static void ensureProfilePreferences(Path profileDir, GeoProfile geo) {
        if (profileDir == null) return;
        try {
            Path defaultDir = profileDir.resolve("Default");
            Files.createDirectories(defaultDir);
            Path prefsPath = defaultDir.resolve("Preferences");

            Map<String, Object> root = readJsonObjectQuietly(prefsPath);

            Map<String, Object> webrtc = copySubMap(root, "webrtc");
            webrtc.put("ip_handling_policy", "disable_non_proxied_udp");
            webrtc.put("multiple_routes_enabled", false);
            webrtc.put("nonproxied_udp_enabled", false);
            root.put("webrtc", webrtc);

            Map<String, Object> net = copySubMap(root, "net");
            net.put("network_prediction_options", 2); // NETWORK_PREDICTION_NEVER
            root.put("net", net);

            Map<String, Object> dnsPrefetch = copySubMap(root, "dns_prefetching");
            dnsPrefetch.put("enabled", false);
            root.put("dns_prefetching", dnsPrefetch);

            Map<String, Object> altErr = copySubMap(root, "alternate_error_pages");
            altErr.put("enabled", false);
            root.put("alternate_error_pages", altErr);

            Map<String, Object> safeBrowsing = copySubMap(root, "safebrowsing");
            safeBrowsing.put("enabled", false);
            safeBrowsing.put("enhanced", false);
            safeBrowsing.put("scout_reporting_enabled", false);
            root.put("safebrowsing", safeBrowsing);

            if (geo != null && !geo.getAcceptLanguage().isBlank()) {
                Map<String, Object> intl = copySubMap(root, "intl");
                String langsCsv = String.join(",", geo.getLanguages());
                intl.put("accept_languages", langsCsv.isBlank() ? geo.getLocale() : langsCsv);
                intl.put("selected_languages", langsCsv.isBlank() ? geo.getLocale() : langsCsv);
                root.put("intl", intl);

                // Prevent Chrome from inheriting Windows host vi-VN spellcheck dictionary or translate prompts
                Map<String, Object> spellcheck = copySubMap(root, "spellcheck");
                spellcheck.put("dictionaries", List.of(geo.getLocale()));
                spellcheck.put("dictionary", geo.getLocale());
                root.put("spellcheck", spellcheck);

                Map<String, Object> translate = copySubMap(root, "translate");
                translate.put("enabled", false);
                root.put("translate", translate);
            }

            writeJsonObjectAtomic(prefsPath, root);

            // Local State: disable built-in DoH, async DNS, and telemetry, and align app_locale while preserving os_crypt
            Path localStatePath = profileDir.resolve("Local State");
            Map<String, Object> localState = readJsonObjectQuietly(localStatePath);
            Map<String, Object> doh = copySubMap(localState, "dns_over_https");
            doh.put("mode", "off");
            localState.put("dns_over_https", doh);

            Map<String, Object> asyncDns = copySubMap(localState, "async_dns");
            asyncDns.put("enabled", false);
            localState.put("async_dns", asyncDns);

            Map<String, Object> uxm = copySubMap(localState, "user_experience_metrics");
            uxm.put("reporting_enabled", false);
            localState.put("user_experience_metrics", uxm);

            if (geo != null && !geo.getLocale().isBlank()) {
                Map<String, Object> lsIntl = copySubMap(localState, "intl");
                lsIntl.put("app_locale", geo.getLocale());
                localState.put("intl", lsIntl);
            }

            writeJsonObjectAtomic(localStatePath, localState);
        } catch (Exception ignored) {
        }
    }

    private static Map<String, Object> readJsonObjectQuietly(Path path) {
        Map<String, Object> root = new LinkedHashMap<>();
        if (Files.isRegularFile(path)) {
            try {
                String existing = Files.readString(path, StandardCharsets.UTF_8).trim();
                if (!existing.isEmpty()) {
                    root.putAll(JsonCodec.parseObject(existing));
                }
            } catch (Exception ignored) {
            }
        }
        return root;
    }

    private static Map<String, Object> copySubMap(Map<String, Object> parent, String key) {
        Map<String, Object> sub = new LinkedHashMap<>();
        Object raw = parent.get(key);
        if (raw instanceof Map<?, ?> m) {
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (e.getKey() != null) {
                    sub.put(String.valueOf(e.getKey()), e.getValue());
                }
            }
        }
        return sub;
    }

    private static void writeJsonObjectAtomic(Path targetPath, Map<String, Object> root) throws IOException {
        Path tmp = targetPath.resolveSibling(targetPath.getFileName().toString() + ".proxy-local.tmp");
        Files.writeString(tmp, JsonCodec.stringify(root), StandardCharsets.UTF_8);
        try {
            Files.move(tmp, targetPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException atomicUnsupported) {
            Files.move(tmp, targetPath, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private void bringWindowToFront(int debugPort) {
        boolean brought = false;
        for (PersistentCdpSession s : activeTabSessions.values()) {
            if (s.open) {
                try {
                    s.send("Page.bringToFront", Map.of());
                    brought = true;
                    break;
                } catch (Exception ignored) {
                }
            }
        }
        if (!brought) {
            PersistentCdpSession b = this.browserSession;
            if (b != null && b.open) {
                for (Map.Entry<String, String> entry : autoAttachedTargetTypes.entrySet()) {
                    if ("page".equals(entry.getValue())) {
                        try {
                            b.send("Page.bringToFront", Map.of(), entry.getKey());
                            break;
                        } catch (Exception ignored) {
                        }
                    }
                }
            }
        }

        if (isWindows()) {
            String ps = "$ErrorActionPreference = 'SilentlyContinue';\n"
                    + "$procs = Get-CimInstance Win32_Process | Where-Object { $_.CommandLine -like '*--remote-debugging-port=" + debugPort + "*' };\n"
                    + "if (-not $procs) { exit 0 }\n"
                    + "$sig = '[DllImport(\"user32.dll\")] public static extern bool ShowWindow(IntPtr hWnd, int nCmdShow); [DllImport(\"user32.dll\")] public static extern bool SetForegroundWindow(IntPtr hWnd);';\n"
                    + "$u = Add-Type -MemberDefinition $sig -Name 'WinFocus' -Namespace 'ProxyLocal' -PassThru;\n"
                    + "foreach ($p in $procs) {\n"
                    + "  $gp = Get-Process -Id $p.ProcessId -ErrorAction SilentlyContinue;\n"
                    + "  if ($gp -and $gp.MainWindowHandle -ne 0) {\n"
                    + "    [void]$u::ShowWindow($gp.MainWindowHandle, 9);\n"
                    + "    [void]$u::SetForegroundWindow($gp.MainWindowHandle);\n"
                    + "    break;\n"
                    + "  }\n"
                    + "}";
            runPowerShellQuietly(ps);
        }
    }

    private void runPowerShellQuietly(String script) {
        try {
            String encoded = Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_16LE));
            ProcessBuilder pb = new ProcessBuilder(
                    "powershell.exe",
                    "-NoProfile",
                    "-NonInteractive",
                    "-ExecutionPolicy", "Bypass",
                    "-EncodedCommand", encoded
            );
            pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
            pb.redirectError(ProcessBuilder.Redirect.DISCARD);
            Process p = pb.start();
            p.waitFor(8, TimeUnit.SECONDS);
        } catch (Exception ignored) {
        }
    }

    public Path resolveProfileDir(int bridgePort, String engineSlug) {
        String slug = (engineSlug == null || engineSlug.isBlank()) ? "chrome" : engineSlug.trim().toLowerCase();
        return profileBaseDir.resolve("port-" + bridgePort + "-" + slug);
    }

    private String resolveRequestedEngineSlug(ProxyProfile profile) {
        if (profile == null) return "chrome";
        String eng = profile.getBrowserEngine();
        if (!"auto".equals(eng)) return eng;
        Path exe = resolveBrowserExecutable(profile);
        return resolveEngineSlug(exe, profile);
    }

    private static String resolveEngineSlug(Path exe, ProxyProfile profile) {
        if (profile != null && "custom".equals(profile.getBrowserEngine())) {
            return "custom";
        }
        if (exe != null) {
            String lower = exe.getFileName().toString().toLowerCase();
            if (lower.contains("brave")) return "brave";
            if (lower.contains("edge") || lower.contains("msedge")) return "edge";
            if (lower.contains("chrome")) return "chrome";
            return "custom";
        }
        return profile != null && !"auto".equals(profile.getBrowserEngine()) ? profile.getBrowserEngine() : "chrome";
    }

    private static String buildMissingBrowserMessage(ProxyProfile profile) {
        if (profile != null && "custom".equals(profile.getBrowserEngine())) {
            return "Không tìm thấy file thực thi custom browser: " + profile.getCustomBrowserPath();
        }
        if (profile != null && !"auto".equals(profile.getBrowserEngine())) {
            return "Không tìm thấy trình duyệt đã chọn (" + profile.getBrowserEngine() + ") trên máy.";
        }
        return "Không tìm thấy Google Chrome, Microsoft Edge hoặc Brave Browser trên máy.";
    }

    public Path resolveBrowserExecutable(ProxyProfile profile) {
        String engine = profile != null ? profile.getBrowserEngine() : "auto";
        if ("custom".equals(engine)) {
            String customPath = profile.getCustomBrowserPath();
            if (customPath != null && !customPath.isBlank()) {
                Path p = Path.of(customPath);
                if (Files.isRegularFile(p)) return p;
            }
            return null;
        }
        if ("chrome".equals(engine)) return findFirstExisting(chromeCandidates());
        if ("edge".equals(engine)) return findFirstExisting(edgeCandidates());
        if ("brave".equals(engine)) return findFirstExisting(braveCandidates());

        // AUTO default priority: Google Chrome > Microsoft Edge > Brave Browser
        Path chrome = findFirstExisting(chromeCandidates());
        if (chrome != null) return chrome;
        Path edge = findFirstExisting(edgeCandidates());
        if (edge != null) return edge;
        return findFirstExisting(braveCandidates());
    }

    private Path findBrowserExecutable() {
        return resolveBrowserExecutable(this.activeProfile);
    }

    private static List<Path> chromeCandidates() {
        String localAppData = System.getenv("LOCALAPPDATA");
        List<Path> list = new ArrayList<>();
        list.add(Path.of("C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe"));
        list.add(Path.of("C:\\Program Files (x86)\\Google\\Chrome\\Application\\chrome.exe"));
        if (localAppData != null && !localAppData.isBlank()) {
            list.add(Path.of(localAppData, "Google", "Chrome", "Application", "chrome.exe"));
        }
        return list;
    }

    private static List<Path> edgeCandidates() {
        List<Path> list = new ArrayList<>();
        list.add(Path.of("C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe"));
        list.add(Path.of("C:\\Program Files\\Microsoft\\Edge\\Application\\msedge.exe"));
        return list;
    }

    private static List<Path> braveCandidates() {
        String localAppData = System.getenv("LOCALAPPDATA");
        List<Path> list = new ArrayList<>();
        list.add(Path.of("C:\\Program Files\\BraveSoftware\\Brave-Browser\\Application\\brave.exe"));
        list.add(Path.of("C:\\Program Files (x86)\\BraveSoftware\\Brave-Browser\\Application\\brave.exe"));
        if (localAppData != null && !localAppData.isBlank()) {
            list.add(Path.of(localAppData, "BraveSoftware", "Brave-Browser", "Application", "brave.exe"));
        }
        return list;
    }

    private static Path findFirstExisting(List<Path> candidates) {
        for (Path p : candidates) {
            if (Files.isRegularFile(p)) {
                return p;
            }
        }
        return null;
    }

    private boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    private boolean isCdpAlive(int port) {
        try {
            HttpResponse<String> res = httpClient.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/json/version"))
                            .timeout(Duration.ofMillis(800))
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            return res.statusCode() == 200;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Chromium --accept-lang and CDP Emulation.setUserAgentOverride.acceptLanguage both expect
     * plain comma-separated BCP-47 tags (e.g. "en-US,en"), NOT pre-weighted ";q=0.9" strings —
     * Chromium computes q-weights automatically and passing ";q=0.9" produces duplicate ";q=0.9;q=0.9".
     */
    private static String formatCdpAcceptLanguage(GeoProfile geo) {
        if (geo == null) return "";
        if (geo.getLanguages() != null && !geo.getLanguages().isEmpty()) {
            return String.join(",", geo.getLanguages());
        }
        return geo.getLocale() != null ? geo.getLocale() : "";
    }

    private Map<String, Object> buildUserAgentOverrideParams(String acceptLanguage) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("userAgent", defaultUserAgent);
        if (acceptLanguage != null && !acceptLanguage.isBlank()) {
            params.put("acceptLanguage", acceptLanguage);
        }
        params.put("platform", isWindows() ? "Win32" : "Linux x86_64");
        params.put("userAgentMetadata", buildUserAgentMetadata());
        return params;
    }

    private Map<String, Object> buildUserAgentMetadata() {
        String fullVersion = extractChromiumVersion(defaultBrowserVersion, defaultUserAgent);
        String major = fullVersion.contains(".") ? fullVersion.substring(0, fullVersion.indexOf('.')) : fullVersion;

        String primaryBrand = "Google Chrome";
        String bName = this.browserName != null ? this.browserName.toLowerCase() : "";
        if (bName.contains("brave")) {
            primaryBrand = "Brave";
        } else if (bName.contains("edge")) {
            primaryBrand = "Microsoft Edge";
        }

        List<Map<String, Object>> brands = List.of(
                Map.of("brand", "Chromium", "version", major),
                Map.of("brand", primaryBrand, "version", major),
                Map.of("brand", "Not=A?Brand", "version", "24")
        );
        List<Map<String, Object>> fullVersionList = List.of(
                Map.of("brand", "Chromium", "version", fullVersion),
                Map.of("brand", primaryBrand, "version", fullVersion),
                Map.of("brand", "Not=A?Brand", "version", "24.0.0.0")
        );

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("brands", brands);
        meta.put("fullVersionList", fullVersionList);
        meta.put("fullVersion", fullVersion);
        meta.put("platform", isWindows() ? "Windows" : "Linux");
        meta.put("platformVersion", isWindows() ? "15.0.0" : "6.5.0");
        meta.put("architecture", "x86");
        meta.put("model", "");
        meta.put("mobile", false);
        meta.put("bitness", "64");
        meta.put("wow64", false);
        return meta;
    }

    private static String extractChromiumVersion(String browserField, String ua) {
        for (String src : new String[]{browserField, ua}) {
            if (src == null || src.isBlank()) continue;
            int idx = src.indexOf("Chrome/");
            if (idx >= 0) {
                String tail = src.substring(idx + 7);
                int end = 0;
                while (end < tail.length()) {
                    char c = tail.charAt(end);
                    if ((c >= '0' && c <= '9') || c == '.') end++;
                    else break;
                }
                if (end > 0) return tail.substring(0, end);
            }
        }
        return "135.0.0.0";
    }

    private void fetchAndCacheVersionMetadata(int port) {
        try {
            HttpResponse<String> res = httpClient.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/json/version"))
                            .timeout(Duration.ofSeconds(2))
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() == 200) {
                Map<String, Object> json = JsonCodec.parseObject(res.body());
                String ua = JsonCodec.asString(json, "User-Agent", "");
                if (!ua.isBlank()) {
                    this.defaultUserAgent = ua;
                }
                String browserField = JsonCodec.asString(json, "Browser", "");
                if (!browserField.isBlank()) {
                    this.defaultBrowserVersion = browserField;
                }
                if (this.browserName.isBlank()) {
                    Path exe = findBrowserExecutable();
                    if (exe != null) {
                        this.browserExecutable = exe.toString();
                        String lowerExe = exe.getFileName().toString().toLowerCase();
                        if (lowerExe.contains("brave")) this.browserName = "Brave Browser";
                        else if (lowerExe.contains("edge")) this.browserName = "Microsoft Edge";
                        else this.browserName = "Google Chrome";
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void waitForCdpReady(int port, long timeoutMs) throws IOException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (isCdpAlive(port)) {
                return;
            }
            try {
                Thread.sleep(250);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted waiting for Browser CDP");
            }
        }
        throw new IOException("Trình duyệt đã gọi khởi chạy nhưng không mở được cổng CDP :" + port);
    }

    private String fetchBrowserWebSocketUrl(int port) throws IOException, InterruptedException {
        HttpResponse<String> res = httpClient.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/json/version"))
                        .timeout(Duration.ofSeconds(2))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        if (res.statusCode() != 200) return null;
        Map<String, Object> json = JsonCodec.parseObject(res.body());
        return JsonCodec.asString(json, "webSocketDebuggerUrl", null);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> fetchPageTargets(int port) throws IOException, InterruptedException {
        HttpResponse<String> res = httpClient.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/json/list"))
                        .timeout(Duration.ofSeconds(2))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        List<Map<String, Object>> pages = new ArrayList<>();
        if (res.statusCode() != 200) return pages;
        Object parsed = JsonCodec.parse(res.body());
        if (parsed instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> m) {
                    Map<String, Object> map = (Map<String, Object>) m;
                    if ("page".equals(JsonCodec.asString(map, "type", ""))) {
                        pages.add(map);
                    }
                }
            }
        }
        return pages;
    }

    private void openNewTab(int port, String url) {
        try {
            httpClient.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/json/new?" + url))
                            .timeout(Duration.ofSeconds(2))
                            .PUT(HttpRequest.BodyPublishers.noBody())
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
        } catch (Exception ignored) {
        }
    }

    private static void deleteDirectoryQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) return;
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }

    private static boolean isDashboardAdminUrl(String url) {
        if (url == null) return false;
        return url.matches("^https?://(localhost|127\\.0\\.0\\.1)(:\\d+)?/__proxy/(index\\.html)?$");
    }

    public static boolean isLocalCheckUrl(String url) {
        if (url == null) return false;
        return url.matches("^https?://(localhost|127\\.0\\.0\\.1)(:\\d+)?/__proxy/check([/?#].*)?$");
    }
}
