package com.proxylocal;

import com.proxylocal.bridge.LocaleMapper;
import com.proxylocal.bridge.ProxyProfile;
import com.proxylocal.bridge.ProxyProfileStore;
import com.proxylocal.bridge.UpstreamTunnel;
import com.proxylocal.config.ConfigStore;
import com.proxylocal.config.ProxyRoute;
import com.proxylocal.json.JsonCodec;
import com.proxylocal.proxy.ProxyServer;
import com.sun.net.httpserver.HttpServer;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPOutputStream;

/**
 * Self-contained unit & live end-to-end verification suite for Java Web Proxy Local
 * (Reverse Proxy + Local Forward Proxy Bridge + Silent Auth + Kill-Switch + Extension Config Sync).
 */
public final class ProxyEndToEndTest {

    private static int passed = 0;

    public static void main(String[] args) throws Exception {
        System.out.println("=== Running Java Web Proxy Local Test Suite ===");
        testJsonCodec();
        testRouteMatchingAndValidation();
        testProxyProfileParserAndLocaleMapper();
        testLiveProxyAndBridgeEndToEnd();
        System.out.println("=== ALL " + passed + " TEST CASES PASSED ===");
    }

    private static void testJsonCodec() {
        String sample = "{\"name\":\"Xin ch\\u00e0o Vi\\u1ec7t Nam\",\"count\":42,\"ratio\":3.14,\"ok\":true,\"none\":null,\"arr\":[1,\"two\",{\"nested\":false}]}";
        Map<String, Object> parsed = JsonCodec.parseObject(sample);
        assertEquals("Xin chào Việt Nam", parsed.get("name"), "unicode decode");
        assertEquals(42L, parsed.get("count"), "integer parse");
        assertEquals(3.14, parsed.get("ratio"), "double parse");
        assertEquals(Boolean.TRUE, parsed.get("ok"), "boolean parse");
        assertTrue(parsed.containsKey("none") && parsed.get("none") == null, "null parse");

        String roundTrip = JsonCodec.stringify(parsed);
        Map<String, Object> reparsed = JsonCodec.parseObject(roundTrip);
        assertEquals(parsed.get("name"), reparsed.get("name"), "json round-trip");
        pass("JsonCodec parse/stringify & Unicode round-trip");
    }

    private static void testRouteMatchingAndValidation() {
        ProxyRoute apiRoute = new ProxyRoute(
                "r1", "API", "/api/", "http://localhost:3000/",
                true, true, true, false, false, 5000, Map.of(), Map.of());
        assertEquals("/api", apiRoute.getPathPrefix(), "prefix normalized");
        assertEquals("http://localhost:3000", apiRoute.getTargetUrl(), "targetUrl normalized");
        assertTrue(apiRoute.matches("/api"), "exact prefix match");
        assertTrue(apiRoute.matches("/api/users"), "subpath match");
        assertTrue(!apiRoute.matches("/apiv2"), "segment boundary enforced");
        assertEquals("http://localhost:3000/users?page=2",
                apiRoute.resolveTargetUri("/api/users", "page=2").toString(),
                "stripPrefix + query");

        ProxyRoute keepPrefix = new ProxyRoute(
                "r2", "Keep", "/v1", "http://localhost:4000",
                false, true, true, false, false, 5000, Map.of(), Map.of());
        assertEquals("http://localhost:4000/v1/orders",
                keepPrefix.resolveTargetUri("/v1/orders", null).toString(),
                "keep prefix");

        boolean rejectedReserved = false;
        try {
            ProxyRoute.normalizePrefix("/__proxy/hack");
        } catch (IllegalArgumentException expected) {
            rejectedReserved = true;
        }
        assertTrue(rejectedReserved, "reserved /__proxy prefix rejected");
        pass("ProxyRoute normalization, boundary matching, and URI resolution");
    }

    private static void testProxyProfileParserAndLocaleMapper() {
        ProxyProfile p1 = ProxyProfile.parseQuickString("198.51.100.10:56249:demo_user:demo_pass", "Test", "AUTO");
        assertEquals("198.51.100.10", p1.getHost(), "parsed host");
        assertEquals(56249, p1.getPort(), "parsed port");
        assertEquals("demo_user", p1.getUsername(), "parsed username");
        assertEquals("demo_pass", p1.getPassword(), "parsed password");
        assertEquals("AUTO", p1.getProtocol(), "parsed protocol");

        ProxyProfile p2 = ProxyProfile.parseQuickString("socks5://alice:s3cr3t@1.2.3.4:1080", null, null);
        assertEquals("SOCKS5", p2.getProtocol(), "socks5 uri protocol");
        assertEquals("alice", p2.getUsername(), "socks5 uri user");
        assertEquals("s3cr3t", p2.getPassword(), "socks5 uri pass");
        assertEquals("1.2.3.4", p2.getHost(), "socks5 uri host");
        assertEquals(1080, p2.getPort(), "socks5 uri port");

        LocaleMapper.LocaleSpec us = LocaleMapper.forCountry("US");
        assertEquals("en-US", us.primaryLocale(), "US locale");
        assertEquals("en-US,en;q=0.9", us.acceptLanguage(), "US Accept-Language");

        LocaleMapper.LocaleSpec jp = LocaleMapper.forCountry("JP");
        assertEquals("ja-JP", jp.primaryLocale(), "JP locale");
        assertTrue(jp.acceptLanguage().startsWith("ja-JP,ja;q=0.9"), "JP Accept-Language");
        pass("ProxyProfile parser (host:port:user:pass & URI) & LocaleMapper");
    }

    @SuppressWarnings("unchecked")
    private static void testLiveProxyAndBridgeEndToEnd() throws Exception {
        // 1. Start mock upstream backend for reverse proxy tests
        HttpServer mockBackend = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int backendPort = mockBackend.getAddress().getPort();

        mockBackend.createContext("/echo", exchange -> {
            byte[] reqBody = exchange.getRequestBody().readAllBytes();
            Map<String, Object> out = Map.of(
                    "method", exchange.getRequestMethod(),
                    "path", exchange.getRequestURI().getRawPath(),
                    "query", exchange.getRequestURI().getRawQuery() == null ? "" : exchange.getRequestURI().getRawQuery(),
                    "injectedHeader", String.valueOf(exchange.getRequestHeaders().getFirst("X-Injected-Req")),
                    "forwardedProto", String.valueOf(exchange.getRequestHeaders().getFirst("X-Forwarded-Proto")),
                    "body", new String(reqBody, StandardCharsets.UTF_8)
            );
            byte[] bytes = JsonCodec.stringify(out).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "https://upstream-only.example");
            if ("HEAD".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(200, -1);
                exchange.close();
                return;
            }
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });

        mockBackend.createContext("/no-content", exchange -> {
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });

        mockBackend.createContext("/empty-200", exchange -> {
            exchange.getResponseHeaders().set("X-Empty", "yes");
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().close();
        });

        mockBackend.createContext("/gzip", exchange -> {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            try (GZIPOutputStream gos = new GZIPOutputStream(baos)) {
                gos.write("{\"gzipped\":\"Xin chao gzip\"}".getBytes(StandardCharsets.UTF_8));
            }
            byte[] gz = baos.toByteArray();
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.getResponseHeaders().set("Content-Encoding", "gzip");
            exchange.sendResponseHeaders(200, gz.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(gz);
            }
        });
        mockBackend.start();

        // 2. Start a mock authenticated upstream HTTP Proxy server to verify silent Proxy-Authorization injection
        AtomicReference<String> receivedProxyAuth = new AtomicReference<>("");
        ServerSocket mockUpstreamProxy = new ServerSocket(0, 16, java.net.InetAddress.getByName("127.0.0.1"));
        int mockUpstreamProxyPort = mockUpstreamProxy.getLocalPort();
        Thread mockProxyThread = new Thread(() -> {
            while (!mockUpstreamProxy.isClosed()) {
                try (Socket s = mockUpstreamProxy.accept()) {
                    String hdr = UpstreamTunnel.readHttpHeaderBlock(s.getInputStream());
                    for (String line : hdr.split("\r\n")) {
                        if (line.toLowerCase().startsWith("proxy-authorization:")) {
                            receivedProxyAuth.set(line.substring(line.indexOf(':') + 1).trim());
                        }
                    }
                    if (hdr.startsWith("CONNECT ")) {
                        String expectedAuth = "Basic " + Base64.getEncoder().encodeToString("u1:p1".getBytes(StandardCharsets.UTF_8));
                        if (!expectedAuth.equals(receivedProxyAuth.get())) {
                            s.getOutputStream().write("HTTP/1.1 407 Proxy Authentication Required\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                        } else {
                            s.getOutputStream().write("HTTP/1.1 200 Connection Established\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                            s.getOutputStream().write("TUNNEL_OK_SILENT_AUTH".getBytes(StandardCharsets.UTF_8));
                        }
                        s.getOutputStream().flush();
                    }
                } catch (Exception ignored) {
                }
            }
        }, "mock-upstream-proxy");
        mockProxyThread.setDaemon(true);
        mockProxyThread.start();

        Path tempDir = Files.createTempDirectory("proxy-local-test-");
        Path tempConfig = tempDir.resolve("routes.json");
        Path tempProfiles = tempDir.resolve("proxy-profiles.json");
        Path tempExtConfig = tempDir.resolve("runtime-config.js");
        ProxyServer proxy = null;
        try {
            ConfigStore store = new ConfigStore(tempConfig);
            ProxyProfileStore profileStore = new ProxyProfileStore(tempProfiles);
            proxy = new ProxyServer(store, profileStore, tempExtConfig, "127.0.0.1", 0, 0);
            proxy.start();

            String baseUrl = "http://127.0.0.1:" + proxy.getPort();
            int bridgePort = proxy.getBridgePort();
            HttpClient client = HttpClient.newBuilder()
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .connectTimeout(Duration.ofSeconds(5))
                    .build();

            // A. Dashboard + Leak Check page serving
            HttpResponse<String> rootRes = client.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(302, rootRes.statusCode(), "root redirects to /__proxy/");

            HttpResponse<String> dashHtml = client.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/__proxy/")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, dashHtml.statusCode(), "dashboard HTML 200");
            assertTrue(dashHtml.body().contains("Proxy Local") && dashHtml.body().contains("bulkModal"), "dashboard v2.0 HTML content");

            HttpResponse<String> checkHtml = client.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/__proxy/check")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, checkHtml.statusCode(), "leak check HTML 200");
            assertTrue(checkHtml.body().contains("WebRTC") && checkHtml.body().contains("scoreRingArc"), "leak check v2.0 HTML content");

            HttpResponse<byte[]> favIco = client.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/favicon.ico")).GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200, favIco.statusCode(), "/favicon.ico 200");
            assertEquals("image/x-icon", favIco.headers().firstValue("Content-Type").orElse(""), "/favicon.ico Content-Type");
            assertTrue(favIco.body().length > 100 && favIco.body()[0] == 0 && favIco.body()[1] == 0 && favIco.body()[2] == 1 && favIco.body()[3] == 0,
                    "/favicon.ico valid ICO header");

            HttpResponse<String> favSvg = client.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/__proxy/favicon.svg")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, favSvg.statusCode(), "/__proxy/favicon.svg 200");
            assertTrue(favSvg.body().contains("<svg"), "favicon.svg content");
            pass("Dashboard UI, /favicon.ico & /__proxy/check serving");

            // B. Bridge API state, multi-profile auto-distinct ports, extension heartbeat & runtime-config.js write
            HttpResponse<String> addProfRes = client.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/__proxy/api/bridge/profiles"))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("{\"name\":\"Second Proxy\",\"raw\":\"1.2.3.4:8080:u2:p2\"}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(201, addProfRes.statusCode(), "second profile created");
            Map<String, Object> addedProf = (Map<String, Object>) JsonCodec.parseObject(addProfRes.body()).get("profile");
            int secondPort = ((Number) addedProf.get("localPort")).intValue();
            assertTrue(secondPort >= 8888 && secondPort != 9088, "distinct localPort auto-assigned: " + secondPort);

            // Bulk import 2 dummy profiles with sequential auto-assigned ports
            HttpResponse<String> bulkRes = client.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/__proxy/api/bridge/profiles/bulk"))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("{\"text\":\"198.51.100.20:8080:ua:pa\\n# comment line\\n198.51.100.21:8081:ub:pb\",\"protocol\":\"AUTO\",\"startPort\":9200}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, bulkRes.statusCode(), "bulk import 200");
            Map<String, Object> bulkBody = JsonCodec.parseObject(bulkRes.body());
            assertEquals(2L, bulkBody.get("addedCount"), "bulk import addedCount=2");
            List<Map<String, Object>> bulkAdded = (List<Map<String, Object>>) bulkBody.get("added");
            assertEquals(9200, ((Number) bulkAdded.get(0).get("localPort")).intValue(), "bulk first port 9200");
            assertEquals(9201, ((Number) bulkAdded.get(1).get("localPort")).intValue(), "bulk second port 9201");

            HttpResponse<String> bridgeStateRes = client.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/__proxy/api/bridge/state?extVersion=1.0.0")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, bridgeStateRes.statusCode(), "bridge state 200");
            Map<String, Object> bridgeState = JsonCodec.parseObject(bridgeStateRes.body());
            assertEquals(Boolean.FALSE, bridgeState.get("enabled"), "bridge initially off");
            assertEquals(0L, bridgeState.get("activeCount"), "activeCount initially 0");
            assertTrue(bridgeState.containsKey("sessions"), "multi-session map present");
            Map<String, Object> extInfo = (Map<String, Object>) bridgeState.get("extension");
            assertEquals(Boolean.TRUE, extInfo.get("connected"), "extension heartbeat recorded");
            assertTrue(Files.exists(tempExtConfig), "extension runtime-config.js generated");
            pass("Bridge REST API multi-session state, distinct localPort assignment & runtime-config.js sync");

            // C. Local Forward Proxy Bridge dynamic rebind + silent auth CONNECT tunnel
            int reboundPort;
            try (ServerSocket freeSock = new ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
                reboundPort = freeSock.getLocalPort();
            }
            int actualBound = proxy.getBridgeController().getBridge().rebind(reboundPort);
            assertEquals(reboundPort, actualBound, "bridge rebound to custom port");
            bridgePort = actualBound;

            ProxyProfile mockAuthProf = new ProxyProfile(
                    "mock-up", "Mock Auth Proxy", "HTTP", "127.0.0.1", mockUpstreamProxyPort, "u1", "p1");
            proxy.getBridgeController().getBridge().configure(true, mockAuthProf, null, profileStore.getSettings());

            try (Socket clientToBridge = new Socket("127.0.0.1", bridgePort)) {
                clientToBridge.setSoTimeout(5000);
                // Browser sends CONNECT WITHOUT any Proxy-Authorization header
                clientToBridge.getOutputStream().write("CONNECT example.com:443 HTTP/1.1\r\nHost: example.com:443\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                clientToBridge.getOutputStream().flush();
                String bridgeHdr = UpstreamTunnel.readHttpHeaderBlock(clientToBridge.getInputStream());
                assertTrue(bridgeHdr.startsWith("HTTP/1.1 200 Connection Established"), "bridge established CONNECT silently on rebound port");
                byte[] payload = clientToBridge.getInputStream().readAllBytes();
                assertEquals("TUNNEL_OK_SILENT_AUTH", new String(payload, StandardCharsets.UTF_8), "silent auth tunnel data");
            }
            assertTrue(receivedProxyAuth.get().startsWith("Basic "), "upstream received injected Basic auth");
            pass("Local Forward Proxy Bridge dynamic port rebind & silent Proxy-Authorization CONNECT tunnel");

            // D. Kill-Switch Fail-Closed when upstream is dead (port 1 / closed)
            ProxyProfile deadProf = new ProxyProfile("dead", "Dead Proxy", "HTTP", "127.0.0.1", 1, "x", "y");
            proxy.getBridgeController().getBridge().configure(true, deadProf, null, profileStore.getSettings());
            try (Socket clientToBridge = new Socket("127.0.0.1", bridgePort)) {
                clientToBridge.setSoTimeout(5000);
                clientToBridge.getOutputStream().write("CONNECT example.com:443 HTTP/1.1\r\nHost: example.com:443\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                clientToBridge.getOutputStream().flush();
                String bridgeHdr = UpstreamTunnel.readHttpHeaderBlock(clientToBridge.getInputStream());
                assertTrue(bridgeHdr.startsWith("HTTP/1.1 502"), "kill-switch blocked dead upstream with 502");
            }
            proxy.getBridgeController().deactivate();
            pass("Kill-Switch Fail-Closed (502, zero fallback to real network)");

            // E. Dynamic Reverse Proxy Route CRUD + POST + CORS + SSE
            String createPayload = JsonCodec.stringify(Map.of(
                    "id", "backend-test",
                    "name", "Mock Backend",
                    "pathPrefix", "/svc",
                    "targetUrl", "http://127.0.0.1:" + backendPort,
                    "stripPrefix", true,
                    "enableCors", true,
                    "enabled", true,
                    "requestHeaders", Map.of("X-Injected-Req", "secret-token"),
                    "responseHeaders", Map.of("X-Injected-Res", "proxy-ok")
            ));
            HttpResponse<String> createRes = client.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/__proxy/api/routes"))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(createPayload))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(201, createRes.statusCode(), "POST /routes created");

            CompletableFuture<String> sseTrafficFrame = new CompletableFuture<>();
            HttpClient sseClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
            HttpResponse<InputStream> sseRes = sseClient.sendAsync(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/__proxy/api/events")).GET().build(),
                    HttpResponse.BodyHandlers.ofInputStream()).get(5, TimeUnit.SECONDS);
            assertEquals(200, sseRes.statusCode(), "SSE connected 200");
            Thread sseReader = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(sseRes.body(), StandardCharsets.UTF_8))) {
                    String line;
                    String lastEvent = "";
                    while ((line = br.readLine()) != null) {
                        if (line.startsWith("event: ")) lastEvent = line.substring(7).trim();
                        else if (line.startsWith("data: ") && "traffic".equals(lastEvent)) {
                            sseTrafficFrame.complete(line.substring(6));
                            return;
                        }
                    }
                } catch (Exception e) {
                    sseTrafficFrame.completeExceptionally(e);
                }
            }, "test-sse-reader");
            sseReader.setDaemon(true);
            sseReader.start();

            HttpResponse<String> postRes = client.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/svc/echo?hello=world"))
                            .header("Origin", "http://localhost:5173")
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("{\"msg\":\"Chào Proxy\"}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, postRes.statusCode(), "proxied POST 200");
            assertEquals("http://localhost:5173", postRes.headers().firstValue("Access-Control-Allow-Origin").orElse(""), "CORS override");
            assertEquals("proxy-ok", postRes.headers().firstValue("X-Injected-Res").orElse(""), "custom res header");
            Map<String, Object> echoed = JsonCodec.parseObject(postRes.body());
            assertEquals("secret-token", echoed.get("injectedHeader"), "custom req header");
            assertEquals("{\"msg\":\"Chào Proxy\"}", echoed.get("body"), "UTF-8 body");

            String sseJson = sseTrafficFrame.get(5, TimeUnit.SECONDS);
            Map<String, Object> ssePayload = JsonCodec.parseObject(sseJson);
            Map<String, Object> sseEntry = (Map<String, Object>) ssePayload.get("entry");
            assertEquals("/svc/echo", sseEntry.get("requestPath"), "SSE traffic path");
            sseRes.body().close();
            pass("Reverse proxy POST forwarding, CORS override & SSE realtime stream");

            // F. CORS Preflight, 204/HEAD/Empty-200, Gzip preview, Loop 508
            HttpResponse<String> preflight = client.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/svc/echo"))
                            .header("Origin", "http://localhost:4200")
                            .header("Access-Control-Request-Method", "DELETE")
                            .method("OPTIONS", HttpRequest.BodyPublishers.noBody()).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(204, preflight.statusCode(), "CORS preflight 204");

            assertEquals(204, client.send(HttpRequest.newBuilder(URI.create(baseUrl + "/svc/no-content")).GET().build(), HttpResponse.BodyHandlers.ofString()).statusCode(), "204");
            assertEquals(200, client.send(HttpRequest.newBuilder(URI.create(baseUrl + "/svc/empty-200")).GET().build(), HttpResponse.BodyHandlers.ofString()).statusCode(), "empty 200");
            assertEquals(200, client.send(HttpRequest.newBuilder(URI.create(baseUrl + "/svc/echo")).method("HEAD", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString()).statusCode(), "HEAD 200");

            HttpResponse<byte[]> gzRes = client.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/svc/gzip")).GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertEquals("gzip", gzRes.headers().firstValue("Content-Encoding").orElse(""), "gzip kept");

            HttpResponse<String> logsRes = client.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/__proxy/api/logs?limit=5")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            List<Map<String, Object>> logs = (List<Map<String, Object>>) JsonCodec.parseObject(logsRes.body()).get("logs");
            assertTrue(String.valueOf(logs.get(0).get("responseBodyPreview")).contains("Xin chao gzip"), "gzip preview decompressed");
            pass("CORS preflight, 204/HEAD/empty-200 & gzip log preview");
        } finally {
            if (proxy != null) proxy.stop();
            mockBackend.stop(0);
            mockUpstreamProxy.close();
            Files.deleteIfExists(tempConfig);
            Files.deleteIfExists(tempProfiles);
            Files.deleteIfExists(tempExtConfig);
            Files.deleteIfExists(tempDir);
        }
    }

    private static void pass(String name) {
        passed++;
        System.out.println("  [PASS] " + name);
    }

    private static void assertTrue(boolean condition, String msg) {
        if (!condition) throw new AssertionError("Assertion failed: " + msg);
    }

    private static void assertEquals(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("Assertion failed (" + msg + "): expected=<" + expected + "> actual=<" + actual + ">");
        }
    }
}
