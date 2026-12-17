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
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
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
            if (!open) {
                throw new IOException("CDP session closed");
            }
            int id = idGen.getAndIncrement();
            Map<String, Object> packet = new LinkedHashMap<>();
            packet.put("id", id);
            packet.put("method", method);
            packet.put("params", params == null ? Map.of() : params);

            CompletableFuture<Map<String, Object>> fut = new CompletableFuture<>();
            pending.put(id, fut);
            synchronized (webSocket) {
                webSocket.sendText(JsonCodec.stringify(packet), true).get(2, TimeUnit.SECONDS);
            }
            return fut.get(3, TimeUnit.SECONDS);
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
    private final Map<String, PersistentCdpSession> activeTabSessions = new ConcurrentHashMap<>();

    private volatile PersistentCdpSession browserSession;
    private volatile int cdpPort = 9222;
    private volatile int launchedBridgePort = 0;
    private volatile String browserExecutable = "";
    private volatile String browserName = "";
    private volatile String defaultUserAgent = "";
    private volatile boolean cdpConnected = false;
    private volatile int attachedTabs = 0;
    private volatile String lastError = "";

    private volatile boolean activeProtection = false;
    private volatile GeoProfile activeGeo;
    private volatile ProxyProfileStore.Settings activeSettings;

    public BrowserController(Path extensionDir, Path profileBaseDir) {
        this.extensionDir = extensionDir.toAbsolutePath().normalize();
        this.profileBaseDir = profileBaseDir.toAbsolutePath().normalize();
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .build();
        this.watcher = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "proxy-cdp-watcher");
            t.setDaemon(true);
            return t;
        });
        this.watcher.scheduleAtFixedRate(this::pollAndSyncNewTargets, 1500, 1500, TimeUnit.MILLISECONDS);
    }

    public void shutdown() {
        watcher.shutdownNow();
        closeAllCdpSessions();
    }

    public Map<String, Object> getStatus() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("cdpPort", cdpPort);
        map.put("launchedBridgePort", launchedBridgePort);
        map.put("cdpConnected", cdpConnected);
        map.put("attachedTabs", attachedTabs);
        map.put("browserName", browserName);
        map.put("browserExecutable", browserExecutable);
        map.put("profileDir", resolveProfileDir(launchedBridgePort > 0 ? launchedBridgePort : 8888).toString());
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
        int previousCdpPort = this.cdpPort;
        this.cdpPort = targetCdpPort > 0 ? targetCdpPort : settings.cdpPort;
        this.activeGeo = geo;
        this.activeSettings = settings;
        this.activeProtection = geo != null;
        this.lastError = "";

        try {
            boolean portChanged = (this.launchedBridgePort > 0 && this.launchedBridgePort != bridgePort)
                    || (previousCdpPort > 0 && previousCdpPort != this.cdpPort);
            if (portChanged && isCdpAlive(previousCdpPort)) {
                closeBrowserGracefully(previousCdpPort);
            }

            boolean alreadyUp = isCdpAlive(cdpPort);
            if (!alreadyUp) {
                closeAllCdpSessions();
                launchBrowserProcess(bridgePort, cdpPort, controlPort, profileId, settings.systemProxyBypass);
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
        int previousCdpPort = this.cdpPort;
        this.cdpPort = cdpPortToUse > 0 ? cdpPortToUse : 9222;
        this.lastError = "";
        boolean portChanged = (this.launchedBridgePort > 0 && this.launchedBridgePort != bridgePort)
                || (previousCdpPort > 0 && previousCdpPort != this.cdpPort);
        if (portChanged && isCdpAlive(previousCdpPort)) {
            closeBrowserGracefully(previousCdpPort);
        }

        String checkUrl = buildCheckUrl(controlPort, profileId);
        boolean alreadyUp = isCdpAlive(this.cdpPort);
        if (!alreadyUp) {
            closeAllCdpSessions();
            String bypass = settings != null ? settings.systemProxyBypass : "localhost;127.0.0.1;::1;<local>";
            launchBrowserProcess(bridgePort, this.cdpPort, controlPort, profileId, bypass);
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
            // Reset permissions at browser level
            PersistentCdpSession bSession = getOrOpenBrowserSession(cdpPort);
            if (bSession != null) {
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
                        if (!defaultUserAgent.isBlank()) {
                            sess.send("Emulation.setUserAgentOverride", Map.of("userAgent", defaultUserAgent));
                        }
                        sess.send("Network.setExtraHTTPHeaders", Map.of("headers", Map.of()));
                    } catch (Exception ignored) {
                    } finally {
                        sess.closeQuietly();
                    }
                }
                // Reload using a short-lived reload call AFTER session close so Chromium loads 100% natively!
                if (reloadContentTabs && (url.startsWith("http://") || url.startsWith("https://"))) {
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
            closeAllCdpSessions();
            this.cdpConnected = true;
            this.attachedTabs = targets.size();
            this.lastError = "";
        } catch (Exception e) {
            closeAllCdpSessions();
            this.lastError = "CDP restore warning: " + e.getMessage();
        }
    }

    public synchronized void resetProfileCacheForPort(int targetPort) throws IOException {
        if (isCdpAlive(cdpPort)) {
            closeBrowserGracefully(cdpPort);
        }
        int portToClean = targetPort > 0 ? targetPort : (launchedBridgePort > 0 ? launchedBridgePort : 8888);
        Path dirToClean = resolveProfileDir(portToClean);
        deleteDirectoryQuietly(dirToClean);
        Files.createDirectories(dirToClean);
    }

    public synchronized void resetProfileCache() throws IOException {
        resetProfileCacheForPort(launchedBridgePort > 0 ? launchedBridgePort : 8888);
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
    }

    private void closeAllCdpSessions() {
        for (PersistentCdpSession s : activeTabSessions.values()) {
            s.closeQuietly();
        }
        activeTabSessions.clear();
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
            PersistentCdpSession created = new PersistentCdpSession("browser", ws, httpClient);
            this.browserSession = created;
            return created;
        } catch (Exception e) {
            return null;
        }
    }

    private void pollAndSyncNewTargets() {
        if (!isCdpAlive(cdpPort)) {
            if (!activeTabSessions.isEmpty()) {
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
                PersistentCdpSession existing = activeTabSessions.get(id);
                if (existing == null || !existing.open) {
                    applyOverridesToTarget(id, wsUrl, activeGeo, activeSettings, false);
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
        if (geo == null || !isCdpAlive(cdpPort)) {
            this.cdpConnected = false;
            return;
        }
        try {
            if (settings.spoofGeolocation) {
                PersistentCdpSession bSession = getOrOpenBrowserSession(cdpPort);
                if (bSession != null) {
                    try {
                        bSession.send("Browser.grantPermissions", Map.of(
                                "permissions", List.of("geolocation")
                        ));
                    } catch (Exception ignored) {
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
                applyOverridesToTarget(id, wsUrl, geo, settings, shouldReload);
                count++;
            }
            this.cdpConnected = true;
            this.attachedTabs = count;
            this.lastError = "";
        } catch (Exception e) {
            this.lastError = "CDP apply warning: " + e.getMessage();
        }
    }

    private void applyOverridesToTarget(
            String targetId,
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

            sess.send("Page.enable", Map.of());

            if (!sess.injectedScriptId.isBlank()) {
                try {
                    sess.send("Page.removeScriptToEvaluateOnNewDocument", Map.of("identifier", sess.injectedScriptId));
                } catch (Exception ignored) {
                }
                sess.injectedScriptId = "";
            }

            String bootstrapScript = buildCdpBootstrapScript(geo, settings);
            Map<String, Object> scriptResp = sess.send("Page.addScriptToEvaluateOnNewDocument", Map.of(
                    "source", bootstrapScript
            ));
            if (scriptResp != null && scriptResp.get("result") instanceof Map<?, ?> resMap) {
                Object ident = resMap.get("identifier");
                if (ident != null) {
                    sess.injectedScriptId = String.valueOf(ident);
                }
            }

            if (settings.spoofTimezone && !geo.getTimezone().isBlank()) {
                sess.send("Emulation.setTimezoneOverride", Map.of("timezoneId", geo.getTimezone()));
            }
            if (settings.spoofLanguage && !geo.getLocale().isBlank()) {
                sess.send("Emulation.setLocaleOverride", Map.of("locale", geo.getLocale()));
                if (!defaultUserAgent.isBlank()) {
                    sess.send("Emulation.setUserAgentOverride", Map.of(
                            "userAgent", defaultUserAgent,
                            "acceptLanguage", geo.getAcceptLanguage()
                    ));
                }
                sess.send("Network.enable", Map.of());
                sess.send("Network.setExtraHTTPHeaders", Map.of(
                        "headers", Map.of("Accept-Language", geo.getAcceptLanguage())
                ));
            }
            if (settings.spoofGeolocation) {
                sess.send("Emulation.setGeolocationOverride", Map.of(
                        "latitude", geo.getLatitude(),
                        "longitude", geo.getLongitude(),
                        "accuracy", geo.getAccuracyMeters()
                ));
            }
            if (reload) {
                sess.send("Page.reload", Map.of("ignoreCache", true));
            }
        } catch (Exception e) {
            PersistentCdpSession bad = activeTabSessions.remove(targetId);
            if (bad != null) bad.closeQuietly();
        }
    }

    private static String buildCdpBootstrapScript(GeoProfile geo, ProxyProfileStore.Settings settings) {
        boolean hardBlock = !"relay_filter".equalsIgnoreCase(settings.webrtcMode);
        StringBuilder js = new StringBuilder();
        js.append("(() => {\n");
        js.append("  globalThis.__PROXY_LOCAL_CDP_ACTIVE__ = true;\n");
        if (hardBlock) {
            js.append("  for (const k of ['RTCPeerConnection','webkitRTCPeerConnection','mozRTCPeerConnection','RTCDataChannel']) {\n");
            js.append("    try { Object.defineProperty(globalThis, k, { value: undefined, configurable: true, writable: false }); } catch (_) {}\n");
            js.append("  }\n");
            js.append("  if (navigator.mediaDevices && navigator.mediaDevices.enumerateDevices) {\n");
            js.append("    try { Object.defineProperty(navigator.mediaDevices, 'enumerateDevices', { value: () => Promise.resolve([]), configurable: true }); } catch (_) {}\n");
            js.append("  }\n");
        } else {
            js.append("  const BasePC = globalThis.RTCPeerConnection;\n");
            js.append("  if (BasePC) {\n");
            js.append("    const clean = (s) => typeof s === 'string' ? s.split(/\\r?\\n/).filter(l => !l.startsWith('a=candidate:') || /\\btyp relay\\b/i.test(l)).join('\\r\\n') : s;\n");
            js.append("    const W = function RTCPeerConnection(cfg, c) {\n");
            js.append("      const pc = new BasePC(Object.assign({}, cfg, { iceTransportPolicy: 'relay' }), c);\n");
            js.append("      const origAdd = pc.addEventListener.bind(pc);\n");
            js.append("      pc.addEventListener = function(t, fn, o) {\n");
            js.append("        if (t === 'icecandidate' && typeof fn === 'function') {\n");
            js.append("          return origAdd(t, (ev) => { if (ev?.candidate?.candidate && !/\\btyp relay\\b/i.test(ev.candidate.candidate)) return; fn.call(this, ev); }, o);\n");
            js.append("        }\n");
            js.append("        return origAdd(t, fn, o);\n");
            js.append("      };\n");
            js.append("      const origOffer = pc.createOffer.bind(pc);\n");
            js.append("      pc.createOffer = async (...a) => { const r = await origOffer(...a); return r && r.sdp ? new RTCSessionDescription({ type: r.type, sdp: clean(r.sdp) }) : r; };\n");
            js.append("      return pc;\n");
            js.append("    };\n");
            js.append("    W.prototype = BasePC.prototype;\n");
            js.append("    try { Object.defineProperty(globalThis, 'RTCPeerConnection', { value: W, configurable: true }); } catch (_) {}\n");
            js.append("  }\n");
        }

        if (settings.spoofLanguage && geo != null && !geo.getLocale().isBlank()) {
            String localeJson = JsonCodec.stringify(geo.getLocale());
            String langsJson = JsonCodec.stringify(geo.getLanguages());
            js.append("  try {\n");
            js.append("    Object.defineProperty(Navigator.prototype, 'language', { get: () => ").append(localeJson).append(", configurable: true });\n");
            js.append("    Object.defineProperty(Navigator.prototype, 'languages', { get: () => Object.freeze(").append(langsJson).append("), configurable: true });\n");
            js.append("  } catch (_) {}\n");
        }

        if (settings.spoofGeolocation && geo != null) {
            js.append("  if (navigator.permissions && navigator.permissions.query) {\n");
            js.append("    const origQ = navigator.permissions.query.bind(navigator.permissions);\n");
            js.append("    navigator.permissions.query = function(desc) {\n");
            js.append("      if (desc && desc.name === 'geolocation') return Promise.resolve({ name: 'geolocation', state: 'granted', onchange: null, addEventListener(){}, removeEventListener(){} });\n");
            js.append("      return origQ(desc);\n");
            js.append("    };\n");
            js.append("  }\n");
        }
        js.append("})();\n");
        return js.toString();
    }

    private void launchBrowserProcess(int bridgePort, int debugPort, int controlPort, String profileId, String bypassList) throws IOException {
        Path exe = findBrowserExecutable();
        if (exe == null) {
            throw new IOException("Không tìm thấy Brave Browser, Google Chrome hoặc Microsoft Edge trên máy.");
        }
        this.browserExecutable = exe.toString();
        this.launchedBridgePort = bridgePort;
        String lowerExe = exe.getFileName().toString().toLowerCase();
        if (lowerExe.contains("brave")) {
            this.browserName = "Brave Browser";
        } else if (lowerExe.contains("edge")) {
            this.browserName = "Microsoft Edge";
        } else {
            this.browserName = "Google Chrome";
        }

        Path portProfileDir = resolveProfileDir(bridgePort);
        Files.createDirectories(portProfileDir);

        String effectiveBypass = SystemProxyManager.normalizeBypass(bypassList);
        List<String> args = new ArrayList<>();
        args.add("--user-data-dir=" + portProfileDir);
        args.add("--remote-debugging-port=" + debugPort);
        args.add("--proxy-server=http://127.0.0.1:" + bridgePort);
        args.add("--proxy-bypass-list=" + effectiveBypass);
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
                psArgs.append("'").append(args.get(i).replace("'", "''")).append("'");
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

    private void bringWindowToFront(int debugPort) {
        for (PersistentCdpSession s : activeTabSessions.values()) {
            if (s.open) {
                try {
                    s.send("Page.bringToFront", Map.of());
                    break;
                } catch (Exception ignored) {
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

    private Path resolveProfileDir(int bridgePort) {
        return profileBaseDir.resolve("port-" + bridgePort);
    }

    private Path findBrowserExecutable() {
        String localAppData = System.getenv("LOCALAPPDATA");
        List<Path> candidates = new ArrayList<>();
        candidates.add(Path.of("C:\\Program Files\\BraveSoftware\\Brave-Browser\\Application\\brave.exe"));
        candidates.add(Path.of("C:\\Program Files (x86)\\BraveSoftware\\Brave-Browser\\Application\\brave.exe"));
        if (localAppData != null && !localAppData.isBlank()) {
            candidates.add(Path.of(localAppData, "BraveSoftware", "Brave-Browser", "Application", "brave.exe"));
        }
        candidates.add(Path.of("C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe"));
        candidates.add(Path.of("C:\\Program Files (x86)\\Google\\Chrome\\Application\\chrome.exe"));
        if (localAppData != null && !localAppData.isBlank()) {
            candidates.add(Path.of(localAppData, "Google", "Chrome", "Application", "chrome.exe"));
        }
        candidates.add(Path.of("C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe"));
        candidates.add(Path.of("C:\\Program Files\\Microsoft\\Edge\\Application\\msedge.exe"));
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
}
