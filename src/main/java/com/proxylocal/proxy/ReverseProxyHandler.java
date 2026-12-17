package com.proxylocal.proxy;

import com.proxylocal.config.ConfigStore;
import com.proxylocal.config.ProxyConfig;
import com.proxylocal.config.ProxyRoute;
import com.proxylocal.json.JsonCodec;
import com.proxylocal.log.TrafficEntry;
import com.proxylocal.log.TrafficLogHub;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedTrustManager;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.KeyManagementException;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.zip.GZIPInputStream;

/**
 * Core HTTP/HTTPS reverse proxy handler with CORS support, custom headers,
 * loop protection, self-signed TLS option, and realtime traffic logging.
 */
public final class ReverseProxyHandler implements HttpHandler {

    private static final String HOP_HEADER = "X-Proxy-Local-Hop";
    private static final int MAX_HOPS = 3;
    private static final int MAX_REQUEST_BODY_BYTES = 50 * 1024 * 1024; // 50 MB

    private static final Set<String> RESTRICTED_REQUEST_HEADERS = Set.of(
            "connection",
            "keep-alive",
            "proxy-authenticate",
            "proxy-authorization",
            "te",
            "trailers",
            "transfer-encoding",
            "upgrade",
            "host",
            "content-length",
            "expect",
            "proxy-connection"
    );

    private static final Set<String> HOP_BY_HOP_RESPONSE_HEADERS = Set.of(
            "connection",
            "keep-alive",
            "proxy-authenticate",
            "proxy-authorization",
            "te",
            "trailers",
            "transfer-encoding",
            "upgrade",
            "content-length",
            "proxy-connection"
    );

    private final ConfigStore configStore;
    private final TrafficLogHub logHub;
    private final HttpClient strictNoRedirectClient;
    private final HttpClient strictFollowRedirectClient;
    private final HttpClient insecureNoRedirectClient;
    private final HttpClient insecureFollowRedirectClient;

    public ReverseProxyHandler(ConfigStore configStore, TrafficLogHub logHub) {
        this.configStore = configStore;
        this.logHub = logHub;

        this.strictNoRedirectClient = buildClient(false, HttpClient.Redirect.NEVER);
        this.strictFollowRedirectClient = buildClient(false, HttpClient.Redirect.NORMAL);
        this.insecureNoRedirectClient = buildClient(true, HttpClient.Redirect.NEVER);
        this.insecureFollowRedirectClient = buildClient(true, HttpClient.Redirect.NORMAL);
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        long startNanos = System.nanoTime();
        String method = exchange.getRequestMethod();
        URI requestUri = exchange.getRequestURI();
        String path = requestUri.getRawPath();
        if (path == null || path.isEmpty()) {
            path = "/";
        }
        String query = requestUri.getRawQuery();
        String clientIp = resolveClientIp(exchange);
        Map<String, List<String>> incomingHeaders = copyHeaders(exchange.getRequestHeaders());

        Optional<ProxyRoute> matchedOpt = configStore.matchRoute(path);

        // If user opens "/" directly and no root route is configured, redirect straight to dashboard.
        if (matchedOpt.isEmpty() && "/".equals(path) && ("GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method))) {
            exchange.getResponseHeaders().set("Location", "/__proxy/");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
            return;
        }

        if (matchedOpt.isEmpty()) {
            byte[] reqBody = readRequestBodyQuietly(exchange);
            Map<String, Object> errorObj = new LinkedHashMap<>();
            errorObj.put("error", "No matching proxy route");
            errorObj.put("path", path);
            errorObj.put("hint", "Configure routes in the Web Dashboard at /__proxy/");
            byte[] body = JsonCodec.stringifyPretty(errorObj).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
            recordLog(
                    method, path, query, "", null, 404, elapsedMs(startNanos),
                    reqBody, body, incomingHeaders, copyHeaders(exchange.getResponseHeaders()),
                    false, clientIp, "No route matched path: " + path
            );
            writeResponse(exchange, method, 404, body);
            return;
        }

        ProxyRoute route = matchedOpt.get();

        // Loop protection
        int currentHop = parseHopHeader(exchange.getRequestHeaders().getFirst(HOP_HEADER));
        if (currentHop >= MAX_HOPS) {
            byte[] reqBody = readRequestBodyQuietly(exchange);
            byte[] body = JsonCodec.stringifyPretty(Map.of(
                    "error", "Proxy loop detected",
                    "route", route.getName(),
                    "hops", currentHop
            )).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            if (route.isEnableCors()) {
                applyCorsHeaders(exchange.getRequestHeaders(), exchange.getResponseHeaders(), false);
            }
            recordLog(
                    method, path, query, route.getTargetUrl(), route, 508, elapsedMs(startNanos),
                    reqBody, body, incomingHeaders, copyHeaders(exchange.getResponseHeaders()),
                    false, clientIp, "Proxy loop detected (" + currentHop + " hops)"
            );
            writeResponse(exchange, method, 508, body);
            return;
        }

        // CORS preflight handling
        if (route.isEnableCors()
                && "OPTIONS".equalsIgnoreCase(method)
                && exchange.getRequestHeaders().getFirst("Access-Control-Request-Method") != null) {
            applyCorsHeaders(exchange.getRequestHeaders(), exchange.getResponseHeaders(), true);
            exchange.getResponseHeaders().set("X-Proxied-By", "java-proxy-local");
            recordLog(
                    method, path, query, route.resolveTargetUri(path, query).toString(), route,
                    204, elapsedMs(startNanos), new byte[0], new byte[0],
                    incomingHeaders, copyHeaders(exchange.getResponseHeaders()),
                    true, clientIp, null
            );
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
            return;
        }

        URI targetUri;
        try {
            targetUri = route.resolveTargetUri(path, query);
        } catch (IllegalArgumentException e) {
            byte[] reqBody = readRequestBodyQuietly(exchange);
            byte[] body = JsonCodec.stringifyPretty(Map.of(
                    "error", "Invalid resolved target URI",
                    "detail", e.getMessage()
            )).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            writeResponse(exchange, method, 502, body);
            recordLog(
                    method, path, query, route.getTargetUrl(), route, 502, elapsedMs(startNanos),
                    reqBody, body, incomingHeaders, copyHeaders(exchange.getResponseHeaders()),
                    false, clientIp, e.getMessage()
            );
            return;
        }

        byte[] requestBody;
        try {
            requestBody = readRequestBody(exchange.getRequestBody());
        } catch (IOException e) {
            byte[] body = JsonCodec.stringifyPretty(Map.of(
                    "error", "Failed reading request body",
                    "detail", e.getMessage()
            )).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            writeResponse(exchange, method, 413, body);
            recordLog(
                    method, path, query, targetUri.toString(), route, 413, elapsedMs(startNanos),
                    new byte[0], body, incomingHeaders, copyHeaders(exchange.getResponseHeaders()),
                    false, clientIp, e.getMessage()
            );
            return;
        }

        ProxyConfig cfg = configStore.getConfig();
        int timeoutMs = route.getTimeoutMs() > 0 ? route.getTimeoutMs() : cfg.getDefaultTimeoutMs();

        HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                .uri(targetUri)
                .timeout(Duration.ofMillis(timeoutMs));

        HttpRequest.BodyPublisher publisher = shouldSendBody(method, requestBody)
                ? HttpRequest.BodyPublishers.ofByteArray(requestBody)
                : HttpRequest.BodyPublishers.noBody();
        reqBuilder.method(method.toUpperCase(Locale.ROOT), publisher);

        // Track custom request headers (case-insensitive) so incoming ones don't duplicate them
        Set<String> customReqKeysLower = lowerCaseKeys(route.getRequestHeaders().keySet());
        for (Map.Entry<String, List<String>> entry : exchange.getRequestHeaders().entrySet()) {
            String headerName = entry.getKey();
            if (headerName == null) {
                continue;
            }
            String lower = headerName.toLowerCase(Locale.ROOT);
            if (RESTRICTED_REQUEST_HEADERS.contains(lower)
                    || HOP_HEADER.equalsIgnoreCase(headerName)
                    || customReqKeysLower.contains(lower)) {
                continue;
            }
            for (String value : entry.getValue()) {
                if (value != null) {
                    try {
                        reqBuilder.header(headerName, value);
                    } catch (IllegalArgumentException ignored) {
                        // Skip any JVM-restricted header gracefully
                    }
                }
            }
        }

        // Standard forwarding headers
        String existingXff = exchange.getRequestHeaders().getFirst("X-Forwarded-For");
        String xff = (existingXff == null || existingXff.isBlank()) ? clientIp : existingXff + ", " + clientIp;
        reqBuilder.setHeader("X-Forwarded-For", xff);
        String originalHost = exchange.getRequestHeaders().getFirst("Host");
        if (originalHost != null && !originalHost.isBlank()) {
            reqBuilder.setHeader("X-Forwarded-Host", originalHost);
        }
        reqBuilder.setHeader("X-Forwarded-Proto", "http");
        reqBuilder.setHeader(HOP_HEADER, String.valueOf(currentHop + 1));

        // Route-configured custom request headers
        for (Map.Entry<String, String> custom : route.getRequestHeaders().entrySet()) {
            String key = custom.getKey();
            String val = custom.getValue();
            if (key != null && !key.isBlank() && val != null
                    && !RESTRICTED_REQUEST_HEADERS.contains(key.toLowerCase(Locale.ROOT))) {
                try {
                    reqBuilder.setHeader(key.trim(), val);
                } catch (IllegalArgumentException ignored) {
                }
            }
        }

        HttpClient client = selectClient(route);
        try {
            HttpResponse<byte[]> upstream = client.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofByteArray());
            int status = upstream.statusCode();
            byte[] responseBody = upstream.body() == null ? new byte[0] : upstream.body();

            Headers resHeaders = exchange.getResponseHeaders();
            Set<String> customResKeysLower = lowerCaseKeys(route.getResponseHeaders().keySet());

            for (Map.Entry<String, List<String>> entry : upstream.headers().map().entrySet()) {
                String name = entry.getKey();
                if (name == null || name.startsWith(":")) {
                    continue;
                }
                String lower = name.toLowerCase(Locale.ROOT);
                if (HOP_BY_HOP_RESPONSE_HEADERS.contains(lower)) {
                    continue;
                }
                if (route.isEnableCors() && lower.startsWith("access-control-")) {
                    continue;
                }
                if (customResKeysLower.contains(lower)) {
                    continue;
                }
                for (String value : entry.getValue()) {
                    resHeaders.add(name, value);
                }
            }

            if (route.isEnableCors()) {
                applyCorsHeaders(exchange.getRequestHeaders(), resHeaders, false);
            }

            for (Map.Entry<String, String> custom : route.getResponseHeaders().entrySet()) {
                if (custom.getKey() != null && !custom.getKey().isBlank() && custom.getValue() != null) {
                    resHeaders.set(custom.getKey().trim(), custom.getValue());
                }
            }
            resHeaders.set("X-Proxied-By", "java-proxy-local");

            recordLog(
                    method, path, query, targetUri.toString(), route, status, elapsedMs(startNanos),
                    requestBody, responseBody, incomingHeaders, copyHeaders(resHeaders),
                    false, clientIp, null
            );

            writeResponse(exchange, method, status, responseBody);
        } catch (HttpTimeoutException e) {
            handleUpstreamError(exchange, method, path, query, targetUri.toString(), route,
                    504, "Gateway Timeout: upstream did not respond within " + timeoutMs + "ms",
                    startNanos, requestBody, incomingHeaders, clientIp);
        } catch (ConnectException e) {
            handleUpstreamError(exchange, method, path, query, targetUri.toString(), route,
                    502, "Bad Gateway: cannot connect to " + targetUri.getHost()
                            + (targetUri.getPort() > 0 ? ":" + targetUri.getPort() : "")
                            + (e.getMessage() != null ? " (" + e.getMessage() + ")" : ""),
                    startNanos, requestBody, incomingHeaders, clientIp);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            handleUpstreamError(exchange, method, path, query, targetUri.toString(), route,
                    502, "Proxy request interrupted",
                    startNanos, requestBody, incomingHeaders, clientIp);
        } catch (Exception e) {
            String message = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            handleUpstreamError(exchange, method, path, query, targetUri.toString(), route,
                    502, "Bad Gateway: " + message,
                    startNanos, requestBody, incomingHeaders, clientIp);
        }
    }

    private void handleUpstreamError(
            HttpExchange exchange,
            String method,
            String path,
            String query,
            String targetUrl,
            ProxyRoute route,
            int status,
            String message,
            long startNanos,
            byte[] requestBody,
            Map<String, List<String>> incomingHeaders,
            String clientIp
    ) throws IOException {
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("error", status == 504 ? "Gateway Timeout" : "Bad Gateway");
        err.put("message", message);
        err.put("route", route.getName());
        err.put("targetUrl", targetUrl);
        byte[] body = JsonCodec.stringifyPretty(err).getBytes(StandardCharsets.UTF_8);

        Headers resHeaders = exchange.getResponseHeaders();
        resHeaders.set("Content-Type", "application/json; charset=utf-8");
        resHeaders.set("X-Proxied-By", "java-proxy-local");
        if (route.isEnableCors()) {
            applyCorsHeaders(exchange.getRequestHeaders(), resHeaders, false);
        }
        recordLog(
                method, path, query, targetUrl, route, status, elapsedMs(startNanos),
                requestBody, body, incomingHeaders, copyHeaders(resHeaders),
                false, clientIp, message
        );
        writeResponse(exchange, method, status, body);
    }

    private void recordLog(
            String method,
            String path,
            String query,
            String targetUrl,
            ProxyRoute route,
            int status,
            long durationMs,
            byte[] requestBody,
            byte[] responseBody,
            Map<String, List<String>> requestHeaders,
            Map<String, List<String>> responseHeaders,
            boolean preflight,
            String clientIp,
            String error
    ) {
        int maxPreview = configStore.getConfig().getMaxBodyPreviewBytes();
        String reqPreview = buildBodyPreview(requestBody, requestHeaders, maxPreview);
        String resPreview = buildBodyPreview(responseBody, responseHeaders, maxPreview);

        TrafficEntry entry = new TrafficEntry(
                logHub.nextId(),
                Instant.now().toString(),
                method,
                path,
                query,
                targetUrl,
                route != null ? route.getId() : "",
                route != null ? route.getName() : "(unmatched)",
                status,
                durationMs,
                requestBody.length,
                responseBody.length,
                requestHeaders,
                responseHeaders,
                reqPreview,
                resPreview,
                preflight,
                clientIp,
                error
        );
        logHub.record(entry);
    }

    private HttpClient selectClient(ProxyRoute route) {
        if (route.isInsecureSsl()) {
            return route.isFollowRedirects() ? insecureFollowRedirectClient : insecureNoRedirectClient;
        }
        return route.isFollowRedirects() ? strictFollowRedirectClient : strictNoRedirectClient;
    }

    private static HttpClient buildClient(boolean insecureSsl, HttpClient.Redirect redirect) {
        HttpClient.Builder builder = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(redirect);
        if (insecureSsl) {
            builder.sslContext(createTrustAllSslContext());
        }
        return builder.build();
    }

    private static SSLContext createTrustAllSslContext() {
        try {
            TrustManager[] trustAll = new TrustManager[]{
                    new X509ExtendedTrustManager() {
                        @Override
                        public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) {
                        }

                        @Override
                        public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) {
                        }

                        @Override
                        public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) {
                        }

                        @Override
                        public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) {
                        }

                        @Override
                        public void checkClientTrusted(X509Certificate[] chain, String authType) {
                        }

                        @Override
                        public void checkServerTrusted(X509Certificate[] chain, String authType) {
                        }

                        @Override
                        public X509Certificate[] getAcceptedIssuers() {
                            return new X509Certificate[0];
                        }
                    }
            };
            SSLContext sc = SSLContext.getInstance("TLS");
            sc.init(null, trustAll, new SecureRandom());
            return sc;
        } catch (NoSuchAlgorithmException | KeyManagementException e) {
            throw new IllegalStateException("Failed to initialize trust-all SSLContext", e);
        }
    }

    private static void applyCorsHeaders(Headers reqHeaders, Headers resHeaders, boolean preflight) {
        String origin = reqHeaders.getFirst("Origin");
        if (origin != null && !origin.isBlank()) {
            resHeaders.set("Access-Control-Allow-Origin", origin);
            resHeaders.set("Access-Control-Allow-Credentials", "true");
            resHeaders.add("Vary", "Origin");
        } else {
            resHeaders.set("Access-Control-Allow-Origin", "*");
        }
        resHeaders.set("Access-Control-Allow-Methods", "GET, POST, PUT, PATCH, DELETE, OPTIONS, HEAD");
        String reqAllowHeaders = reqHeaders.getFirst("Access-Control-Request-Headers");
        resHeaders.set("Access-Control-Allow-Headers",
                (reqAllowHeaders != null && !reqAllowHeaders.isBlank())
                        ? reqAllowHeaders
                        : "Origin, Content-Type, Accept, Authorization, X-Requested-With, X-Api-Key");
        resHeaders.set("Access-Control-Expose-Headers", "*");
        if (preflight) {
            resHeaders.set("Access-Control-Max-Age", "86400");
        }
    }

    private static void writeResponse(HttpExchange exchange, String method, int status, byte[] body) throws IOException {
        boolean noBodyAllowed = "HEAD".equalsIgnoreCase(method)
                || status == 204
                || status == 304
                || (status >= 100 && status < 200);
        if (noBodyAllowed) {
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
            return;
        }
        if (body == null || body.length == 0) {
            exchange.sendResponseHeaders(status, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                os.flush();
            }
            return;
        }
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(body);
        }
    }

    private static boolean shouldSendBody(String method, byte[] body) {
        if (body == null || body.length == 0) {
            return false;
        }
        return !"GET".equalsIgnoreCase(method)
                && !"HEAD".equalsIgnoreCase(method)
                && !"OPTIONS".equalsIgnoreCase(method);
    }

    private static byte[] readRequestBody(InputStream in) throws IOException {
        if (in == null) {
            return new byte[0];
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int total = 0;
        int read;
        while ((read = in.read(buffer)) != -1) {
            total += read;
            if (total > MAX_REQUEST_BODY_BYTES) {
                throw new IOException("Request body exceeds maximum allowed size (" + MAX_REQUEST_BODY_BYTES + " bytes)");
            }
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private static byte[] readRequestBodyQuietly(HttpExchange exchange) {
        try {
            return readRequestBody(exchange.getRequestBody());
        } catch (IOException e) {
            return new byte[0];
        }
    }

    private static String buildBodyPreview(byte[] raw, Map<String, List<String>> headers, int maxBytes) {
        if (raw == null || raw.length == 0) {
            return "";
        }
        String contentType = findHeaderIgnoreCase(headers, "Content-Type").toLowerCase(Locale.ROOT);
        String contentEncoding = findHeaderIgnoreCase(headers, "Content-Encoding").toLowerCase(Locale.ROOT);

        byte[] data = raw;
        if (contentEncoding.contains("gzip")) {
            try (GZIPInputStream gis = new GZIPInputStream(new ByteArrayInputStream(raw))) {
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                int limit = Math.max(maxBytes + 64, 4096);
                while ((n = gis.read(buf)) != -1) {
                    int toWrite = Math.min(n, limit - baos.size());
                    if (toWrite > 0) {
                        baos.write(buf, 0, toWrite);
                    }
                    if (baos.size() >= limit) {
                        break;
                    }
                }
                data = baos.toByteArray();
            } catch (IOException ignored) {
                return "[Gzip binary payload: " + raw.length + " bytes]";
            }
        }

        if (isBinaryContentType(contentType) || looksBinary(data)) {
            return "[Binary payload: " + (contentType.isEmpty() ? "application/octet-stream" : contentType)
                    + ", " + raw.length + " bytes]";
        }

        boolean truncated = data.length > maxBytes;
        int len = truncated ? maxBytes : data.length;
        String text = new String(data, 0, len, StandardCharsets.UTF_8);
        return truncated ? text + "\n... [truncated, total " + raw.length + " bytes]" : text;
    }

    private static boolean isBinaryContentType(String contentType) {
        return contentType.startsWith("image/")
                || contentType.startsWith("audio/")
                || contentType.startsWith("video/")
                || contentType.startsWith("font/")
                || contentType.contains("octet-stream")
                || contentType.contains("pdf")
                || contentType.contains("zip")
                || contentType.contains("protobuf");
    }

    private static boolean looksBinary(byte[] data) {
        int checkLen = Math.min(data.length, 512);
        int suspicious = 0;
        for (int i = 0; i < checkLen; i++) {
            int b = data[i] & 0xFF;
            if (b == 0) {
                return true;
            }
            if (b < 0x09 || (b > 0x0D && b < 0x20)) {
                suspicious++;
            }
        }
        return checkLen > 0 && ((double) suspicious / checkLen) > 0.15;
    }

    private static String findHeaderIgnoreCase(Map<String, List<String>> headers, String target) {
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(target)
                    && entry.getValue() != null && !entry.getValue().isEmpty()) {
                return entry.getValue().get(0);
            }
        }
        return "";
    }

    private static Map<String, List<String>> copyHeaders(Headers headers) {
        Map<String, List<String>> copy = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            copy.put(entry.getKey(), List.copyOf(entry.getValue()));
        }
        return copy;
    }

    private static Set<String> lowerCaseKeys(Set<String> keys) {
        if (keys == null || keys.isEmpty()) {
            return Set.of();
        }
        java.util.HashSet<String> set = new java.util.HashSet<>();
        for (String key : keys) {
            if (key != null) {
                set.add(key.toLowerCase(Locale.ROOT));
            }
        }
        return set;
    }

    private static int parseHopHeader(String value) {
        if (value == null || value.isBlank()) {
            return 0;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String resolveClientIp(HttpExchange exchange) {
        InetSocketAddress remote = exchange.getRemoteAddress();
        if (remote == null || remote.getAddress() == null) {
            return "unknown";
        }
        return remote.getAddress().getHostAddress();
    }

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000L;
    }
}
