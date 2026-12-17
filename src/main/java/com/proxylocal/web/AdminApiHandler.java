package com.proxylocal.web;

import com.proxylocal.bridge.ProxyBridgeController;
import com.proxylocal.bridge.ProxyProfile;
import com.proxylocal.bridge.ProxyProfileStore;
import com.proxylocal.config.ConfigStore;
import com.proxylocal.config.ProxyConfig;
import com.proxylocal.config.ProxyRoute;
import com.proxylocal.json.JsonCodec;
import com.proxylocal.log.TrafficLogHub;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * REST API + SSE event stream powering both the /__proxy Web Dashboard
 * and the Chrome/Edge Manifest V3 Companion Extension.
 */
public final class AdminApiHandler implements HttpHandler {
    private static final String API_PREFIX = "/__proxy/api";

    private final ConfigStore configStore;
    private final TrafficLogHub logHub;
    private final ProxyBridgeController bridgeController;
    private final String bindHost;
    private final int boundPort;

    public AdminApiHandler(
            ConfigStore configStore,
            TrafficLogHub logHub,
            ProxyBridgeController bridgeController,
            String bindHost,
            int boundPort
    ) {
        this.configStore = configStore;
        this.logHub = logHub;
        this.bridgeController = bridgeController;
        this.bindHost = bindHost;
        this.boundPort = boundPort;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        URI uri = exchange.getRequestURI();
        String fullPath = uri.getRawPath();
        String subPath = fullPath.startsWith(API_PREFIX) ? fullPath.substring(API_PREFIX.length()) : fullPath;
        if (subPath.isEmpty()) {
            subPath = "/";
        }

        // Allow Dashboard & Chrome/Edge extension origins cleanly
        Headers resHeaders = exchange.getResponseHeaders();
        resHeaders.set("Cache-Control", "no-store");
        resHeaders.set("Access-Control-Allow-Origin", "*");
        resHeaders.set("Access-Control-Allow-Methods", "GET, POST, PUT, PATCH, DELETE, OPTIONS");
        resHeaders.set("Access-Control-Allow-Headers", "Content-Type, Accept, X-Extension-Version");

        if (subPath.equals("/echo") || subPath.startsWith("/echo/")) {
            handleEcho(exchange, method, subPath, uri.getRawQuery());
            return;
        }

        if ("OPTIONS".equalsIgnoreCase(method)) {
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
            return;
        }

        try {
            if ("/events".equals(subPath) && "GET".equalsIgnoreCase(method)) {
                handleSseStream(exchange);
                return;
            }

            if (subPath.equals("/bridge") || subPath.startsWith("/bridge/")) {
                handleBridgeApi(exchange, method, subPath.substring("/bridge".length()), uri.getRawQuery());
                return;
            }

            if ("/status".equals(subPath) && "GET".equalsIgnoreCase(method)) {
                handleGetStatus(exchange);
                return;
            }

            if ("/routes".equals(subPath)) {
                if ("GET".equalsIgnoreCase(method)) {
                    List<Map<String, Object>> routes = new ArrayList<>();
                    for (ProxyRoute r : configStore.getConfig().getRoutes()) {
                        routes.add(r.toMap());
                    }
                    sendJson(exchange, 200, Map.of("routes", routes));
                    return;
                }
                if ("POST".equalsIgnoreCase(method)) {
                    Map<String, Object> body = readJsonBody(exchange);
                    ProxyRoute created = configStore.addRoute(ProxyRoute.fromMap(body));
                    sendJson(exchange, 201, Map.of("route", created.toMap()));
                    return;
                }
            }

            if ("/routes/import".equals(subPath) && "PUT".equalsIgnoreCase(method)) {
                handleImportRoutes(exchange);
                return;
            }

            if (subPath.startsWith("/routes/")) {
                handleSingleRoute(exchange, method, subPath.substring("/routes/".length()));
                return;
            }

            if ("/settings".equals(subPath)) {
                if ("GET".equalsIgnoreCase(method)) {
                    ProxyConfig cfg = configStore.getConfig();
                    sendJson(exchange, 200, Map.of(
                            "host", bindHost,
                            "port", boundPort,
                            "defaultTimeoutMs", cfg.getDefaultTimeoutMs(),
                            "maxLogEntries", cfg.getMaxLogEntries(),
                            "maxBodyPreviewBytes", cfg.getMaxBodyPreviewBytes()
                    ));
                    return;
                }
                if ("PUT".equalsIgnoreCase(method)) {
                    Map<String, Object> body = readJsonBody(exchange);
                    ProxyConfig current = configStore.getConfig();
                    int timeout = JsonCodec.asInt(body, "defaultTimeoutMs", current.getDefaultTimeoutMs());
                    int maxLogs = JsonCodec.asInt(body, "maxLogEntries", current.getMaxLogEntries());
                    int maxPreview = JsonCodec.asInt(body, "maxBodyPreviewBytes", current.getMaxBodyPreviewBytes());
                    ProxyConfig updated = configStore.updateSettings(timeout, maxLogs, maxPreview);
                    sendJson(exchange, 200, Map.of("config", updated.toMap()));
                    return;
                }
            }

            if ("/logs".equals(subPath)) {
                if ("GET".equalsIgnoreCase(method)) {
                    int limit = parseQueryInt(uri.getRawQuery(), "limit", 300);
                    sendJson(exchange, 200, Map.of(
                            "logs", logHub.getRecentEntries(limit),
                            "stats", logHub.getStats()
                    ));
                    return;
                }
                if ("DELETE".equalsIgnoreCase(method)) {
                    logHub.clear();
                    sendJson(exchange, 200, Map.of(
                            "cleared", true,
                            "stats", logHub.getStats()
                    ));
                    return;
                }
            }

            sendJson(exchange, 404, Map.of("error", "API endpoint not found: " + subPath));
        } catch (IllegalArgumentException | IllegalStateException e) {
            sendJson(exchange, 400, Map.of("error", e.getMessage()));
        } catch (IOException e) {
            sendJson(exchange, 502, Map.of("error", e.getMessage()));
        } catch (Exception e) {
            sendJson(exchange, 500, Map.of("error", "Internal server error: " + e.getMessage()));
        }
    }

    private void handleBridgeApi(HttpExchange exchange, String method, String path, String query) throws IOException {
        if (bridgeController == null) {
            sendJson(exchange, 503, Map.of("error", "Proxy Bridge controller is not enabled"));
            return;
        }
        String extVerHeader = exchange.getRequestHeaders().getFirst("X-Extension-Version");
        String extVerQuery = parseQueryString(query, "extVersion");
        if (extVerHeader != null && !extVerHeader.isBlank()) {
            bridgeController.recordExtensionHeartbeat(extVerHeader);
        } else if (extVerQuery != null && !extVerQuery.isBlank()) {
            bridgeController.recordExtensionHeartbeat(extVerQuery);
        }

        if (("/state".equals(path) || "".equals(path) || "/".equals(path)) && "GET".equalsIgnoreCase(method)) {
            String focusProfileId = parseQueryString(query, "profileId");
            sendJson(exchange, 200, bridgeController.getStateSnapshot(focusProfileId));
            return;
        }

        if ("/spoof-config".equals(path) && "GET".equalsIgnoreCase(method)) {
            sendJson(exchange, 200, bridgeController.getExtensionSpoofPayload());
            return;
        }

        if ("/heartbeat".equals(path) && "POST".equalsIgnoreCase(method)) {
            Map<String, Object> body = readJsonBody(exchange);
            bridgeController.recordExtensionHeartbeat(JsonCodec.asString(body, "version", "1.0.0"));
            sendJson(exchange, 200, Map.of(
                    "ok", true,
                    "state", bridgeController.getStateSnapshot()
            ));
            return;
        }

        if ("/activate".equals(path) && "POST".equalsIgnoreCase(method)) {
            Map<String, Object> body = readJsonBody(exchange);
            String profileId = JsonCodec.asString(body, "profileId", "");
            String raw = JsonCodec.asString(body, "raw", "");
            int reqBridgePort = JsonCodec.asInt(body, "bridgePort", 0);
            int reqCdpPort = JsonCodec.asInt(body, "cdpPort", 0);
            Integer bridgePortOpt = reqBridgePort > 0 ? reqBridgePort : null;
            Integer cdpPortOpt = reqCdpPort > 0 ? reqCdpPort : null;

            Map<String, Object> snapshot;
            if (!raw.isBlank()) {
                String name = JsonCodec.asString(body, "name", "");
                String proto = JsonCodec.asString(body, "protocol", "AUTO");
                boolean save = JsonCodec.asBoolean(body, "save", true);
                snapshot = bridgeController.activateQuick(raw, name, proto, save, bridgePortOpt, cdpPortOpt);
            } else if (!profileId.isBlank()) {
                snapshot = bridgeController.activateByProfileId(profileId, bridgePortOpt, cdpPortOpt);
            } else {
                String fallbackId = bridgeController.getProfileStore().getLastSelectedProfileId();
                if (fallbackId == null || fallbackId.isBlank()) {
                    List<ProxyProfile> all = bridgeController.getProfileStore().getProfiles();
                    if (all.isEmpty()) {
                        throw new IllegalArgumentException("Chưa có proxy profile nào. Hãy dán chuỗi host:port:user:pass.");
                    }
                    fallbackId = all.get(0).getId();
                }
                snapshot = bridgeController.activateByProfileId(fallbackId, bridgePortOpt, cdpPortOpt);
            }
            sendJson(exchange, 200, snapshot);
            return;
        }

        if ("/deactivate".equals(path) && "POST".equalsIgnoreCase(method)) {
            Map<String, Object> body = readJsonBody(exchange);
            String profileId = JsonCodec.asString(body, "profileId", "");
            sendJson(exchange, 200, bridgeController.deactivate(profileId));
            return;
        }

        if ("/refresh-geo".equals(path) && "POST".equalsIgnoreCase(method)) {
            Map<String, Object> body = readJsonBody(exchange);
            String profileId = JsonCodec.asString(body, "profileId", "");
            sendJson(exchange, 200, bridgeController.refreshGeoIp(profileId));
            return;
        }

        if ("/geo-override".equals(path) && "PUT".equalsIgnoreCase(method)) {
            Map<String, Object> body = readJsonBody(exchange);
            String profileId = JsonCodec.asString(body, "profileId", "");
            String tz = JsonCodec.asString(body, "timezone", null);
            String locale = JsonCodec.asString(body, "locale", null);
            String acceptLang = JsonCodec.asString(body, "acceptLanguage", null);
            Double lat = asOptionalDouble(body.get("latitude"));
            Double lon = asOptionalDouble(body.get("longitude"));
            Double acc = asOptionalDouble(body.get("accuracyMeters"));
            sendJson(exchange, 200, bridgeController.applyManualGeoOverride(profileId, tz, locale, acceptLang, lat, lon, acc));
            return;
        }

        if ("/test".equals(path) && "POST".equalsIgnoreCase(method)) {
            Map<String, Object> body = readJsonBody(exchange);
            String profileId = JsonCodec.asString(body, "profileId", "");
            ProxyProfile target;
            if (!profileId.isBlank()) {
                target = bridgeController.getProfileStore().findById(profileId)
                        .orElseThrow(() -> new IllegalArgumentException("Profile not found: " + profileId));
            } else {
                target = ProxyProfile.fromMap(body);
            }
            sendJson(exchange, 200, bridgeController.testProfile(target));
            return;
        }

        if ("/settings".equals(path) && "PUT".equalsIgnoreCase(method)) {
            Map<String, Object> body = readJsonBody(exchange);
            ProxyProfileStore.Settings cur = bridgeController.getProfileStore().getSettings();
            ProxyProfileStore.Settings next = new ProxyProfileStore.Settings(
                    JsonCodec.asInt(body, "bridgePort", cur.bridgePort),
                    JsonCodec.asString(body, "webrtcMode", cur.webrtcMode),
                    JsonCodec.asBoolean(body, "killSwitch", cur.killSwitch),
                    JsonCodec.asBoolean(body, "autoReloadTab", cur.autoReloadTab),
                    JsonCodec.asBoolean(body, "spoofTimezone", cur.spoofTimezone),
                    JsonCodec.asBoolean(body, "spoofLanguage", cur.spoofLanguage),
                    JsonCodec.asBoolean(body, "spoofGeolocation", cur.spoofGeolocation),
                    JsonCodec.asBoolean(body, "syncSystemProxy", cur.syncSystemProxy),
                    JsonCodec.asBoolean(body, "autoLaunchBrowser", cur.autoLaunchBrowser),
                    JsonCodec.asInt(body, "cdpPort", cur.cdpPort),
                    JsonCodec.asString(body, "systemProxyBypass", cur.systemProxyBypass)
            );
            sendJson(exchange, 200, bridgeController.updateSettings(next));
            return;
        }

        if ("/launch-browser".equals(path) && "POST".equalsIgnoreCase(method)) {
            Map<String, Object> body = readJsonBody(exchange);
            String profileId = JsonCodec.asString(body, "profileId", "");
            int reqPort = JsonCodec.asInt(body, "bridgePort", 0);
            sendJson(exchange, 200, bridgeController.launchManagedBrowser(profileId, reqPort > 0 ? reqPort : null));
            return;
        }

        if ("/reset-profile".equals(path) && "POST".equalsIgnoreCase(method)) {
            Map<String, Object> body = readJsonBody(exchange);
            String profileId = JsonCodec.asString(body, "profileId", "");
            int reqPort = JsonCodec.asInt(body, "bridgePort", 0);
            sendJson(exchange, 200, bridgeController.resetBrowserProfileCache(profileId, reqPort > 0 ? reqPort : null));
            return;
        }

        if ("/restore-system-proxy".equals(path) && "POST".equalsIgnoreCase(method)) {
            sendJson(exchange, 200, bridgeController.forceRestoreSystemProxy());
            return;
        }

        if ("/profiles/bulk".equals(path) && "POST".equalsIgnoreCase(method)) {
            Map<String, Object> body = readJsonBody(exchange);
            List<String> lines = new ArrayList<>();
            Object rawLines = body.get("lines");
            if (rawLines instanceof List<?> list) {
                for (Object item : list) {
                    if (item != null) lines.add(String.valueOf(item));
                }
            } else {
                String text = JsonCodec.asString(body, "text", "");
                for (String l : text.split("\\r?\\n")) {
                    lines.add(l);
                }
            }
            String proto = JsonCodec.asString(body, "protocol", "AUTO");
            int startPort = JsonCodec.asInt(body, "startPort", 0);
            Map<String, Object> res = bridgeController.getProfileStore().bulkAddFromLines(lines, proto, startPort);
            res.put("state", bridgeController.getStateSnapshot());
            sendJson(exchange, 200, res);
            return;
        }

        if ("/profiles".equals(path)) {
            if ("GET".equalsIgnoreCase(method)) {
                List<Map<String, Object>> list = new ArrayList<>();
                for (ProxyProfile p : bridgeController.getProfileStore().getProfiles()) {
                    list.add(p.toMap());
                }
                sendJson(exchange, 200, Map.of("profiles", list));
                return;
            }
            if ("POST".equalsIgnoreCase(method)) {
                Map<String, Object> body = readJsonBody(exchange);
                ProxyProfile saved = bridgeController.getProfileStore().addOrUpdateProfile(ProxyProfile.fromMap(body));
                sendJson(exchange, 201, Map.of(
                        "profile", saved.toMap(),
                        "state", bridgeController.getStateSnapshot()
                ));
                return;
            }
        }

        if (path.startsWith("/profiles/")) {
            String id = urlDecode(path.substring("/profiles/".length()));
            if ("DELETE".equalsIgnoreCase(method)) {
                boolean removed = bridgeController.deleteProfile(id);
                if (!removed) {
                    sendJson(exchange, 404, Map.of("error", "Profile not found: " + id));
                    return;
                }
                sendJson(exchange, 200, Map.of(
                        "deleted", true,
                        "id", id,
                        "state", bridgeController.getStateSnapshot()
                ));
                return;
            }
            if ("PUT".equalsIgnoreCase(method)) {
                Map<String, Object> body = readJsonBody(exchange);
                body.put("id", id);
                ProxyProfile saved = bridgeController.getProfileStore().addOrUpdateProfile(ProxyProfile.fromMap(body));
                sendJson(exchange, 200, Map.of(
                        "profile", saved.toMap(),
                        "state", bridgeController.getStateSnapshot()
                ));
                return;
            }
        }

        sendJson(exchange, 404, Map.of("error", "Bridge API endpoint not found: " + path));
    }

    private void handleGetStatus(HttpExchange exchange) throws IOException {
        ProxyConfig cfg = configStore.getConfig();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("service", "java-web-proxy-local");
        payload.put("host", bindHost);
        payload.put("port", boundPort);
        payload.put("configFile", configStore.getConfigFile().toAbsolutePath().toString());
        payload.put("javaVersion", System.getProperty("java.version"));
        payload.put("config", cfg.toMap());
        payload.put("stats", logHub.getStats());
        if (bridgeController != null) {
            payload.put("bridge", bridgeController.getStateSnapshot());
        }
        sendJson(exchange, 200, payload);
    }

    private void handleSingleRoute(HttpExchange exchange, String method, String tail) throws IOException {
        if (tail.endsWith("/toggle") && ("PATCH".equalsIgnoreCase(method) || "POST".equalsIgnoreCase(method))) {
            String id = urlDecode(tail.substring(0, tail.length() - "/toggle".length()));
            Map<String, Object> body = readJsonBody(exchange);
            boolean enabled = JsonCodec.asBoolean(body, "enabled", true);
            ProxyRoute updated = configStore.toggleRoute(id, enabled);
            sendJson(exchange, 200, Map.of("route", updated.toMap()));
            return;
        }

        String id = urlDecode(tail);
        if (id.contains("/")) {
            sendJson(exchange, 404, Map.of("error", "Unknown route action: " + tail));
            return;
        }

        if ("PUT".equalsIgnoreCase(method)) {
            Map<String, Object> body = readJsonBody(exchange);
            body.put("id", id);
            ProxyRoute updated = configStore.updateRoute(id, ProxyRoute.fromMap(body));
            sendJson(exchange, 200, Map.of("route", updated.toMap()));
            return;
        }

        if ("DELETE".equalsIgnoreCase(method)) {
            boolean removed = configStore.deleteRoute(id);
            if (!removed) {
                sendJson(exchange, 404, Map.of("error", "Route not found: " + id));
                return;
            }
            sendJson(exchange, 200, Map.of("deleted", true, "id", id));
            return;
        }

        sendJson(exchange, 405, Map.of("error", "Method not allowed: " + method));
    }

    @SuppressWarnings("unchecked")
    private void handleImportRoutes(HttpExchange exchange) throws IOException {
        Map<String, Object> body = readJsonBody(exchange);
        Object rawRoutes = body.get("routes");
        if (!(rawRoutes instanceof List<?> list)) {
            throw new IllegalArgumentException("Expected JSON object with 'routes' array");
        }
        List<ProxyRoute> parsed = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof Map<?, ?> map) {
                parsed.add(ProxyRoute.fromMap((Map<String, Object>) map));
            }
        }
        ProxyConfig updated = configStore.replaceAllRoutes(parsed);
        sendJson(exchange, 200, Map.of("config", updated.toMap()));
    }

    private void handleSseStream(HttpExchange exchange) throws IOException {
        Headers headers = exchange.getResponseHeaders();
        headers.set("Content-Type", "text/event-stream; charset=utf-8");
        headers.set("Cache-Control", "no-cache, no-transform");
        headers.set("Connection", "keep-alive");
        headers.set("X-Accel-Buffering", "no");

        exchange.sendResponseHeaders(200, 0);
        OutputStream out = exchange.getResponseBody();
        TrafficLogHub.SseClient client = logHub.registerSseClient(out);
        try {
            if (bridgeController != null) {
                client.sendEvent("proxy_state", JsonCodec.stringify(bridgeController.getStateSnapshot()));
            }
            while (client.isOpen()) {
                Thread.sleep(1000L);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            logHub.unregisterSseClient(client);
            exchange.close();
        }
    }

    private void handleEcho(HttpExchange exchange, String method, String subPath, String query) throws IOException {
        byte[] reqBytes = exchange.getRequestBody().readAllBytes();
        Map<String, Object> headersMap = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> entry : exchange.getRequestHeaders().entrySet()) {
            headersMap.put(entry.getKey(), String.join(", ", entry.getValue()));
        }
        Map<String, Object> echo = new LinkedHashMap<>();
        echo.put("service", "proxy-local-builtin-echo");
        echo.put("timestamp", Instant.now().toString());
        echo.put("method", method);
        echo.put("path", subPath);
        echo.put("query", query == null ? "" : query);
        echo.put("headers", headersMap);
        echo.put("body", new String(reqBytes, StandardCharsets.UTF_8));
        sendJson(exchange, 200, echo);
    }

    private static Map<String, Object> readJsonBody(HttpExchange exchange) throws IOException {
        byte[] bytes = exchange.getRequestBody().readAllBytes();
        String text = new String(bytes, StandardCharsets.UTF_8).trim();
        if (text.isEmpty()) {
            return new LinkedHashMap<>();
        }
        return JsonCodec.parseObject(text);
    }

    private static void sendJson(HttpExchange exchange, int status, Object payload) throws IOException {
        byte[] bytes = JsonCodec.stringify(payload).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static Double asOptionalDouble(Object val) {
        if (val == null) return null;
        if (val instanceof Number n) return n.doubleValue();
        String s = String.valueOf(val).trim();
        if (s.isEmpty()) return null;
        try {
            return Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static int parseQueryInt(String query, String key, int defaultValue) {
        String val = parseQueryString(query, key);
        if (val == null) return defaultValue;
        try {
            return Integer.parseInt(val);
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    private static String parseQueryString(String query, String key) {
        if (query == null || query.isBlank()) {
            return null;
        }
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equals(key)) {
                return urlDecode(pair.substring(eq + 1));
            }
        }
        return null;
    }

    private static String urlDecode(String value) {
        return URLDecoder.decode(value, StandardCharsets.UTF_8);
    }
}
