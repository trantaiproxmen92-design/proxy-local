package com.proxylocal.config;

import com.proxylocal.json.JsonCodec;

import java.net.URI;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Represents a single reverse proxy routing rule.
 */
public final class ProxyRoute {
    private final String id;
    private final String name;
    private final String pathPrefix;
    private final String targetUrl;
    private final boolean stripPrefix;
    private final boolean enableCors;
    private final boolean enabled;
    private final boolean insecureSsl;
    private final boolean followRedirects;
    private final int timeoutMs;
    private final Map<String, String> requestHeaders;
    private final Map<String, String> responseHeaders;

    public ProxyRoute(
            String id,
            String name,
            String pathPrefix,
            String targetUrl,
            boolean stripPrefix,
            boolean enableCors,
            boolean enabled,
            boolean insecureSsl,
            boolean followRedirects,
            int timeoutMs,
            Map<String, String> requestHeaders,
            Map<String, String> responseHeaders
    ) {
        this.id = (id == null || id.isBlank()) ? UUID.randomUUID().toString().substring(0, 8) : id.trim();
        this.name = (name == null || name.isBlank()) ? "Unnamed Route" : name.trim();
        this.pathPrefix = normalizePrefix(pathPrefix);
        this.targetUrl = normalizeTargetUrl(targetUrl);
        this.stripPrefix = stripPrefix;
        this.enableCors = enableCors;
        this.enabled = enabled;
        this.insecureSsl = insecureSsl;
        this.followRedirects = followRedirects;
        this.timeoutMs = timeoutMs > 0 ? timeoutMs : 30000;
        this.requestHeaders = Collections.unmodifiableMap(new LinkedHashMap<>(
                requestHeaders == null ? Map.of() : requestHeaders));
        this.responseHeaders = Collections.unmodifiableMap(new LinkedHashMap<>(
                responseHeaders == null ? Map.of() : responseHeaders));
    }

    public static String normalizePrefix(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("pathPrefix is required");
        }
        String p = raw.trim();
        if (!p.startsWith("/")) {
            p = "/" + p;
        }
        while (p.length() > 1 && p.endsWith("/")) {
            p = p.substring(0, p.length() - 1);
        }
        if (p.equals("/__proxy") || p.startsWith("/__proxy/")) {
            throw new IllegalArgumentException("pathPrefix cannot conflict with reserved /__proxy path");
        }
        return p;
    }

    public static String normalizeTargetUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("targetUrl is required");
        }
        String url = raw.trim();
        while (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid targetUrl: " + raw);
        }
        String scheme = uri.getScheme();
        if (scheme == null || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))) {
            throw new IllegalArgumentException("targetUrl must start with http:// or https://");
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException("targetUrl must contain a valid host");
        }
        return url;
    }

    /**
     * Checks if an incoming request path matches this route's pathPrefix on a path-segment boundary.
     */
    public boolean matches(String requestPath) {
        if (!enabled || requestPath == null) {
            return false;
        }
        if ("/".equals(pathPrefix)) {
            return true;
        }
        if (requestPath.equals(pathPrefix)) {
            return true;
        }
        return requestPath.startsWith(pathPrefix + "/");
    }

    /**
     * Builds the full upstream URI from the incoming request path and raw query string.
     */
    public URI resolveTargetUri(String requestPath, String rawQuery) {
        String forwardPath;
        if (stripPrefix) {
            if ("/".equals(pathPrefix)) {
                forwardPath = requestPath;
            } else if (requestPath.equals(pathPrefix)) {
                forwardPath = "";
            } else {
                forwardPath = requestPath.substring(pathPrefix.length());
            }
        } else {
            forwardPath = requestPath;
        }

        if (!forwardPath.isEmpty() && !forwardPath.startsWith("/")) {
            forwardPath = "/" + forwardPath;
        }

        StringBuilder full = new StringBuilder(targetUrl);
        full.append(forwardPath);
        if (rawQuery != null && !rawQuery.isEmpty()) {
            full.append('?').append(rawQuery);
        }
        return URI.create(full.toString());
    }

    public String getId() {
        return id;
    }

    public String getName() {
        return name;
    }

    public String getPathPrefix() {
        return pathPrefix;
    }

    public String getTargetUrl() {
        return targetUrl;
    }

    public boolean isStripPrefix() {
        return stripPrefix;
    }

    public boolean isEnableCors() {
        return enableCors;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public boolean isInsecureSsl() {
        return insecureSsl;
    }

    public boolean isFollowRedirects() {
        return followRedirects;
    }

    public int getTimeoutMs() {
        return timeoutMs;
    }

    public Map<String, String> getRequestHeaders() {
        return requestHeaders;
    }

    public Map<String, String> getResponseHeaders() {
        return responseHeaders;
    }

    public ProxyRoute withEnabled(boolean nextEnabled) {
        return new ProxyRoute(
                id, name, pathPrefix, targetUrl, stripPrefix, enableCors,
                nextEnabled, insecureSsl, followRedirects, timeoutMs,
                requestHeaders, responseHeaders
        );
    }

    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", id);
        map.put("name", name);
        map.put("pathPrefix", pathPrefix);
        map.put("targetUrl", targetUrl);
        map.put("stripPrefix", stripPrefix);
        map.put("enableCors", enableCors);
        map.put("enabled", enabled);
        map.put("insecureSsl", insecureSsl);
        map.put("followRedirects", followRedirects);
        map.put("timeoutMs", timeoutMs);
        map.put("requestHeaders", new LinkedHashMap<>(requestHeaders));
        map.put("responseHeaders", new LinkedHashMap<>(responseHeaders));
        return map;
    }

    public static ProxyRoute fromMap(Map<String, Object> map) {
        return new ProxyRoute(
                JsonCodec.asString(map, "id", null),
                JsonCodec.asString(map, "name", "Route"),
                JsonCodec.asString(map, "pathPrefix", ""),
                JsonCodec.asString(map, "targetUrl", ""),
                JsonCodec.asBoolean(map, "stripPrefix", true),
                JsonCodec.asBoolean(map, "enableCors", true),
                JsonCodec.asBoolean(map, "enabled", true),
                JsonCodec.asBoolean(map, "insecureSsl", false),
                JsonCodec.asBoolean(map, "followRedirects", false),
                JsonCodec.asInt(map, "timeoutMs", 30000),
                JsonCodec.asStringMap(map, "requestHeaders"),
                JsonCodec.asStringMap(map, "responseHeaders")
        );
    }
}
