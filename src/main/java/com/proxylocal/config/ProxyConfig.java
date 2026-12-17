package com.proxylocal.config;

import com.proxylocal.json.JsonCodec;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Top-level proxy server configuration persisted in config/routes.json.
 */
public final class ProxyConfig {
    private final String host;
    private final int port;
    private final int defaultTimeoutMs;
    private final int maxLogEntries;
    private final int maxBodyPreviewBytes;
    private final List<ProxyRoute> routes;

    public ProxyConfig(
            String host,
            int port,
            int defaultTimeoutMs,
            int maxLogEntries,
            int maxBodyPreviewBytes,
            List<ProxyRoute> routes
    ) {
        this.host = (host == null || host.isBlank()) ? "0.0.0.0" : host.trim();
        this.port = (port > 0 && port <= 65535) ? port : 8080;
        this.defaultTimeoutMs = defaultTimeoutMs > 0 ? defaultTimeoutMs : 30000;
        this.maxLogEntries = maxLogEntries > 0 ? Math.min(maxLogEntries, 5000) : 500;
        this.maxBodyPreviewBytes = maxBodyPreviewBytes > 0 ? Math.min(maxBodyPreviewBytes, 262144) : 16384;
        this.routes = Collections.unmodifiableList(new ArrayList<>(routes == null ? List.of() : routes));
    }

    public static ProxyConfig createDefault() {
        List<ProxyRoute> defaults = List.of(
                new ProxyRoute(
                        "local-echo",
                        "Local Echo Demo (Offline)",
                        "/local-echo",
                        "http://127.0.0.1:8080/__proxy/api/echo",
                        true,
                        true,
                        true,
                        false,
                        false,
                        10000,
                        Map.of(),
                        Map.of("X-Demo-Route", "local-echo")
                ),
                new ProxyRoute(
                        "local-api",
                        "Local Backend API (Port 3000)",
                        "/api",
                        "http://localhost:3000",
                        true,
                        true,
                        true,
                        false,
                        false,
                        30000,
                        Map.of(),
                        Map.of()
                ),
                new ProxyRoute(
                        "demo-jsonplaceholder",
                        "JSONPlaceholder Public API",
                        "/demo",
                        "https://jsonplaceholder.typicode.com",
                        true,
                        true,
                        true,
                        false,
                        false,
                        15000,
                        Map.of(),
                        Map.of()
                )
        );
        return new ProxyConfig("0.0.0.0", 8080, 30000, 500, 16384, defaults);
    }

    public String getHost() {
        return host;
    }

    public int getPort() {
        return port;
    }

    public int getDefaultTimeoutMs() {
        return defaultTimeoutMs;
    }

    public int getMaxLogEntries() {
        return maxLogEntries;
    }

    public int getMaxBodyPreviewBytes() {
        return maxBodyPreviewBytes;
    }

    public List<ProxyRoute> getRoutes() {
        return routes;
    }

    public ProxyConfig withRoutes(List<ProxyRoute> newRoutes) {
        return new ProxyConfig(host, port, defaultTimeoutMs, maxLogEntries, maxBodyPreviewBytes, newRoutes);
    }

    public ProxyConfig withSettings(int newDefaultTimeoutMs, int newMaxLogEntries, int newMaxBodyPreviewBytes) {
        return new ProxyConfig(host, port, newDefaultTimeoutMs, newMaxLogEntries, newMaxBodyPreviewBytes, routes);
    }

    public ProxyConfig withPortAndHost(String newHost, int newPort) {
        return new ProxyConfig(newHost, newPort, defaultTimeoutMs, maxLogEntries, maxBodyPreviewBytes, routes);
    }

    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("host", host);
        map.put("port", port);
        map.put("defaultTimeoutMs", defaultTimeoutMs);
        map.put("maxLogEntries", maxLogEntries);
        map.put("maxBodyPreviewBytes", maxBodyPreviewBytes);
        List<Map<String, Object>> routeMaps = new ArrayList<>();
        for (ProxyRoute route : routes) {
            routeMaps.add(route.toMap());
        }
        map.put("routes", routeMaps);
        return map;
    }

    @SuppressWarnings("unchecked")
    public static ProxyConfig fromMap(Map<String, Object> map) {
        String host = JsonCodec.asString(map, "host", "0.0.0.0");
        int port = JsonCodec.asInt(map, "port", 8080);
        int defaultTimeoutMs = JsonCodec.asInt(map, "defaultTimeoutMs", 30000);
        int maxLogEntries = JsonCodec.asInt(map, "maxLogEntries", 500);
        int maxBodyPreviewBytes = JsonCodec.asInt(map, "maxBodyPreviewBytes", 16384);

        List<ProxyRoute> routes = new ArrayList<>();
        Object rawRoutes = map.get("routes");
        if (rawRoutes instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> routeMap) {
                    routes.add(ProxyRoute.fromMap((Map<String, Object>) routeMap));
                }
            }
        }
        return new ProxyConfig(host, port, defaultTimeoutMs, maxLogEntries, maxBodyPreviewBytes, routes);
    }
}
