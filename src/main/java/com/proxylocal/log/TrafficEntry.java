package com.proxylocal.log;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Immutable record representing a single proxied HTTP request/response transaction.
 */
public final class TrafficEntry {
    private final long id;
    private final String timestamp;
    private final String method;
    private final String requestPath;
    private final String query;
    private final String targetUrl;
    private final String routeId;
    private final String routeName;
    private final int status;
    private final long durationMs;
    private final int requestBytes;
    private final int responseBytes;
    private final Map<String, List<String>> requestHeaders;
    private final Map<String, List<String>> responseHeaders;
    private final String requestBodyPreview;
    private final String responseBodyPreview;
    private final boolean preflight;
    private final String clientIp;
    private final String error;

    public TrafficEntry(
            long id,
            String timestamp,
            String method,
            String requestPath,
            String query,
            String targetUrl,
            String routeId,
            String routeName,
            int status,
            long durationMs,
            int requestBytes,
            int responseBytes,
            Map<String, List<String>> requestHeaders,
            Map<String, List<String>> responseHeaders,
            String requestBodyPreview,
            String responseBodyPreview,
            boolean preflight,
            String clientIp,
            String error
    ) {
        this.id = id;
        this.timestamp = timestamp;
        this.method = method;
        this.requestPath = requestPath;
        this.query = query;
        this.targetUrl = targetUrl;
        this.routeId = routeId;
        this.routeName = routeName;
        this.status = status;
        this.durationMs = durationMs;
        this.requestBytes = requestBytes;
        this.responseBytes = responseBytes;
        this.requestHeaders = requestHeaders == null ? Map.of() : requestHeaders;
        this.responseHeaders = responseHeaders == null ? Map.of() : responseHeaders;
        this.requestBodyPreview = requestBodyPreview == null ? "" : requestBodyPreview;
        this.responseBodyPreview = responseBodyPreview == null ? "" : responseBodyPreview;
        this.preflight = preflight;
        this.clientIp = clientIp == null ? "" : clientIp;
        this.error = error;
    }

    public long getId() {
        return id;
    }

    public int getStatus() {
        return status;
    }

    public long getDurationMs() {
        return durationMs;
    }

    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", id);
        map.put("timestamp", timestamp);
        map.put("method", method);
        map.put("requestPath", requestPath);
        map.put("query", query == null ? "" : query);
        map.put("targetUrl", targetUrl == null ? "" : targetUrl);
        map.put("routeId", routeId == null ? "" : routeId);
        map.put("routeName", routeName == null ? "" : routeName);
        map.put("status", status);
        map.put("durationMs", durationMs);
        map.put("requestBytes", requestBytes);
        map.put("responseBytes", responseBytes);
        map.put("requestHeaders", flattenHeaders(requestHeaders));
        map.put("responseHeaders", flattenHeaders(responseHeaders));
        map.put("requestBodyPreview", requestBodyPreview);
        map.put("responseBodyPreview", responseBodyPreview);
        map.put("preflight", preflight);
        map.put("clientIp", clientIp);
        map.put("error", error);
        return map;
    }

    private static Map<String, Object> flattenHeaders(Map<String, List<String>> headers) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            if (entry.getKey() == null) {
                continue;
            }
            List<String> values = entry.getValue();
            if (values == null || values.isEmpty()) {
                out.put(entry.getKey(), "");
            } else if (values.size() == 1) {
                out.put(entry.getKey(), values.get(0));
            } else {
                out.put(entry.getKey(), String.join(", ", values));
            }
        }
        return out;
    }
}
