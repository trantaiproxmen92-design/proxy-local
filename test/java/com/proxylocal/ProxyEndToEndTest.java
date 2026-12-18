package com.proxylocal;

import com.proxylocal.bridge.BrowserController;
import com.proxylocal.bridge.GeoIpResolver;
import com.proxylocal.bridge.GeoProfile;
import com.proxylocal.bridge.LocaleMapper;
import com.proxylocal.bridge.ProxyGatekeeper;
import com.proxylocal.bridge.ProxyProfile;
import com.proxylocal.bridge.ProxyProfileStore;
import com.proxylocal.bridge.ProxyScanSnapshot;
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
        testGatekeeperAndScanSnapshotPersistence();
        testBrowserWebRtcPreferencePatch();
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

        // Legacy profile JSON migration + per-profile stealth fields round-trip
        Map<String, Object> legacyMap = Map.of(
                "id", "legacy01", "name", "Old Profile", "protocol", "HTTP",
                "host", "10.0.0.1", "port", 8080, "localPort", 9091
        );
        ProxyProfile migratedA = ProxyProfile.fromMap(legacyMap);
        ProxyProfile migratedB = ProxyProfile.fromMap(legacyMap);
        assertEquals("auto", migratedA.getBrowserEngine(), "default engine auto (Chrome priority)");
        assertEquals("emulation_only", migratedA.getCdpMode(), "default cdpMode emulation_only");
        assertEquals(false, migratedA.isFingerprintNoise(), "default Zero-JS (fingerprintNoise=false)");
        assertEquals(migratedA.getFingerprintSeed(), migratedB.getFingerprintSeed(), "deterministic seed migration");
        assertEquals("auto", migratedA.getWindowSize(), "default windowSize auto");
        assertTrue(migratedA.resolveEffectiveWindowSize()[0] >= 1366, "valid effective window width");

        ProxyProfile customProf = ProxyProfile.fromMap(Map.ofEntries(
                Map.entry("id", "cust01"), Map.entry("name", "Custom"), Map.entry("protocol", "SOCKS5"),
                Map.entry("host", "1.2.3.4"), Map.entry("port", 1080), Map.entry("localPort", 9099),
                Map.entry("browserEngine", "brave"), Map.entry("cdpMode", "zero_cdp"),
                Map.entry("fingerprintNoise", true), Map.entry("fingerprintSeed", "deadbeef12345678"),
                Map.entry("windowSize", "1440x900")
        ));
        assertEquals("brave", customProf.getBrowserEngine(), "explicit brave engine");
        assertTrue(customProf.isZeroCdp(), "zero_cdp parsed");
        assertTrue(customProf.isFingerprintNoise(), "fingerprintNoise true");
        assertEquals("deadbeef12345678", customProf.getFingerprintSeed(), "explicit seed preserved");
        assertEquals(1440, customProf.resolveEffectiveWindowSize()[0], "explicit window width");
        assertEquals(900, customProf.resolveEffectiveWindowSize()[1], "explicit window height");

        // IP Risk Scoring classifier
        GeoIpResolver.IpRiskAssessment resClean = GeoIpResolver.classifyIpRisk("Comcast Cable", "Comcast", "AS7922", false, false, false);
        assertEquals("residential", resClean.ipType(), "residential ipType");
        assertEquals("low", resClean.riskLevel(), "residential riskLevel low");

        GeoIpResolver.IpRiskAssessment resMob = GeoIpResolver.classifyIpRisk("T-Mobile USA", "T-Mobile", "AS21928", false, false, true);
        assertEquals("mobile", resMob.ipType(), "mobile ipType");

        GeoIpResolver.IpRiskAssessment resHost = GeoIpResolver.classifyIpRisk("Example Cloud LLC", "Example Org", "AS64512", true, false, false);
        assertEquals("hosting", resHost.ipType(), "hosting ipType");
        assertEquals("medium", resHost.riskLevel(), "hosting riskLevel medium");

        GeoIpResolver.IpRiskAssessment resProxy = GeoIpResolver.classifyIpRisk("M247", "M247", "AS9009", true, true, false);
        assertEquals("proxy", resProxy.ipType(), "proxy ipType");
        assertEquals("high", resProxy.riskLevel(), "proxy riskLevel high");

        // ARIN RDAP vCard VN registrant mismatch detection
        Map<String, Object> rdapSample = JsonCodec.parseObject(
                "{\"handle\":\"NET-198-51-100-0-1\",\"entities\":[{\"handle\":\"C00000001\",\"roles\":[\"registrant\"],"
                        + "\"vcardArray\":[\"vcard\",[[\"version\",{},\"text\",\"4.0\"],[\"fn\",{},\"text\",\"Private Customer\"],"
                        + "[\"adr\",{\"label\":\"Private Residence\\nSample District\\n\\n420000\\nViet Nam\"},\"text\",[\"\",\"\",\"\",\"\",\"\",\"\",\"\"]]]]}]}");
        GeoIpResolver.RdapInfo rdapParsed = GeoIpResolver.parseRdapRegistrant(rdapSample);
        assertEquals("VN", rdapParsed.countryCode(), "RDAP registrant VN extracted");
        assertTrue(rdapParsed.registrantSummary().contains("Sample District"), "RDAP summary preserved");
        GeoIpResolver.IpRiskAssessment resMismatch = GeoIpResolver.classifyIpRisk(
                "Example Hosting LLC", "Private Customer", "AS64512", true, false, false, "US", rdapParsed.countryCode(), "US");
        assertEquals("high", resMismatch.riskLevel(), "RDAP VN mismatch escalated to high risk");
        assertTrue(resMismatch.flags().contains("rdap_country_mismatch") && resMismatch.flags().contains("rdap_vn_registrant"),
                "RDAP VN mismatch flags set");

        pass("ProxyProfile parser, stealth migration, LocaleMapper & IP Risk + RDAP mismatch classifier");
    }

    private static void testGatekeeperAndScanSnapshotPersistence() throws Exception {
        // 1. Snapshot representing GeoIP=US, RDAP=VN, CF=US, hosting
        ProxyScanSnapshot rdapVnSnap = new ProxyScanSnapshot(
                true, "2026-12-17T10:00:00Z", "HTTP", 1200L,
                "198.51.100.91", "United States", "US", "California", "San Jose", "America/Los_Angeles",
                "Example Hosting LLC", "AS64512", "hosting", "high",
                List.of("hosting_dc", "rdap_country_mismatch", "rdap_vn_registrant"),
                "RDAP VN mismatch", "VN", "Private Customer (Sample District, Viet Nam)", "US", ""
        );
        ProxyGatekeeper.GatekeeperResult vnInRegion = ProxyGatekeeper.evaluate(rdapVnSnap, "region_clean", "US,CA", 3500);
        assertEquals(false, vnInRegion.passed(), "RDAP=VN blocked in region_clean");
        assertTrue(vnInRegion.codes().contains("rdap_vn"), "rdap_vn code present");
        ProxyGatekeeper.GatekeeperResult vnInOff = ProxyGatekeeper.evaluate(rdapVnSnap, "off", "US,CA", 3500);
        assertEquals(true, vnInOff.passed(), "RDAP=VN allowed when gatekeeperMode=off");

        // 2. Snapshot representing clean-region US hosting (GeoIP=US, RDAP=US, CF=US, hosting)
        ProxyScanSnapshot ovhUsSnap = new ProxyScanSnapshot(
                true, "2026-12-17T10:00:00Z", "SOCKS5", 1300L,
                "203.0.113.226", "United States", "US", "Oregon", "Portland", "America/Los_Angeles",
                "OVH SAS", "AS16276", "hosting", "medium",
                List.of("hosting_dc"),
                "Hosting US", "US", "OVH US LLC (Reston, VA, United States)", "US", ""
        );
        ProxyGatekeeper.GatekeeperResult ovhRegion = ProxyGatekeeper.evaluate(ovhUsSnap, "region_clean", "US,CA", 3500);
        assertEquals(true, ovhRegion.passed(), "OVH US passes region_clean (Video preset)");
        ProxyGatekeeper.GatekeeperResult ovhStrict = ProxyGatekeeper.evaluate(ovhUsSnap, "strict_residential", "US,CA", 3500);
        assertEquals(false, ovhStrict.passed(), "OVH US blocked in strict_residential");
        assertTrue(ovhStrict.codes().contains("hosting_blocked"), "hosting_blocked code present");

        // 3. Clean Residential US passes BOTH presets
        ProxyScanSnapshot resUsSnap = new ProxyScanSnapshot(
                true, "2026-12-17T10:00:00Z", "HTTP", 850L,
                "192.0.2.10", "United States", "US", "Texas", "Austin", "America/Chicago",
                "Example Residential ISP", "AS64513", "residential", "low",
                List.of(), "Residential US", "US", "Example Residential ISP (US)", "US", ""
        );
        assertTrue(ProxyGatekeeper.evaluate(resUsSnap, "region_clean", "US,CA", 3500).passed(), "Res US passes region_clean");
        assertTrue(ProxyGatekeeper.evaluate(resUsSnap, "strict_residential", "US,CA", 3500).passed(), "Res US passes strict_residential");

        // 4. Allowed countries & latency threshold
        ProxyScanSnapshot deSnap = new ProxyScanSnapshot(
                true, "2026-12-17T10:00:00Z", "HTTP", 4200L,
                "192.0.2.44", "Germany", "DE", "Hesse", "Frankfurt", "Europe/Berlin",
                "Example DE ISP", "AS64514", "residential", "low",
                List.of(), "Res DE", "DE", "Example DE ISP (DE)", "DE", ""
        );
        ProxyGatekeeper.GatekeeperResult deBlocked = ProxyGatekeeper.evaluate(deSnap, "region_clean", "US,CA", 3500);
        assertEquals(false, deBlocked.passed(), "DE blocked by US,CA + latency");
        assertTrue(deBlocked.codes().contains("country_not_allowed") && deBlocked.codes().contains("high_latency"),
                "country_not_allowed and high_latency codes");
        assertTrue(ProxyGatekeeper.evaluate(deSnap, "region_clean", "", 0).passed(),
                "DE passes when allowedCountries is blank (any non-VN) and maxLatencyMs=0");

        // 5. Dead proxy always fails
        ProxyScanSnapshot deadSnap = ProxyScanSnapshot.fromError("Connection refused", 500L);
        assertEquals(false, ProxyGatekeeper.evaluate(deadSnap, "off", "", 0).passed(), "dead proxy blocked even when mode=off");

        // 6. Store persistence of lastScan & preservation on non-endpoint edits
        Path tmpDir = Files.createTempDirectory("proxy-local-gk-store-");
        Path storePath = tmpDir.resolve("proxy-profiles.json");
        try {
            ProxyProfileStore store = new ProxyProfileStore(storePath);
            assertEquals("region_clean", store.getSettings().gatekeeperMode, "default gatekeeperMode");
            assertEquals("US,CA", store.getSettings().allowedCountries, "default allowedCountries");
            assertEquals(3500, store.getSettings().maxScanLatencyMs, "default maxScanLatencyMs");
            assertEquals(false, store.getSettings().autoFailoverOnRuntime, "default autoFailoverOnRuntime=false");

            ProxyProfile p = store.addOrUpdateProfile(new ProxyProfile("gk1", "OVH US", "SOCKS5", "203.0.113.226", 55556, "u", "p", 9101));
            store.updateProfileScanSnapshot(p.getId(), ovhUsSnap);

            // Reload from disk and verify lastScan round-trip
            ProxyProfileStore reloaded = new ProxyProfileStore(storePath);
            ProxyProfile loaded = reloaded.findById("gk1").orElseThrow();
            assertTrue(loaded.getLastScan() != null && loaded.getLastScan().ok, "lastScan persisted on disk");
            assertEquals("US", loaded.getLastScan().rdapCountry, "lastScan rdapCountry persisted");
            assertEquals(1300L, loaded.getLastScan().latencyMs, "lastScan latencyMs persisted");

            // Rename without changing host/port preserves lastScan; changing host clears stale lastScan
            ProxyProfile renamed = reloaded.addOrUpdateProfile(new ProxyProfile("gk1", "OVH US Renamed", "SOCKS5", "203.0.113.226", 55556, "u", "p", 9101));
            assertTrue(renamed.getLastScan() != null && "203.0.113.226".equals(renamed.getLastScan().ip), "lastScan preserved on rename");
            ProxyProfile changedHost = reloaded.addOrUpdateProfile(new ProxyProfile("gk1", "Other Host", "SOCKS5", "198.51.100.99", 55556, "u", "p", 9101));
            assertTrue(changedHost.getLastScan() == null, "stale lastScan cleared when host changes");
        } finally {
            Files.deleteIfExists(storePath);
            Files.deleteIfExists(tmpDir);
        }

        pass("ProxyGatekeeper policies (region_clean vs strict_residential), RDAP=VN block & lastScan JSON persistence");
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

            // Update profile with per-profile stealth fields and verify persistence
            String addedId = String.valueOf(addedProf.get("id"));
            String originalSeed = String.valueOf(addedProf.get("fingerprintSeed"));
            HttpResponse<String> updProfRes = client.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/__proxy/api/bridge/profiles/" + addedId))
                            .header("Content-Type", "application/json")
                            .PUT(HttpRequest.BodyPublishers.ofString("{\"name\":\"Second Proxy Stealth\",\"host\":\"1.2.3.4\",\"port\":8080,\"localPort\":" + secondPort + ",\"browserEngine\":\"chrome\",\"cdpMode\":\"emulation_only\",\"fingerprintNoise\":true,\"windowSize\":\"1440x900\"}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, updProfRes.statusCode(), "PUT profile stealth settings 200");
            Map<String, Object> updProf = (Map<String, Object>) JsonCodec.parseObject(updProfRes.body()).get("profile");
            assertEquals("chrome", updProf.get("browserEngine"), "persisted browserEngine");
            assertEquals(Boolean.TRUE, updProf.get("fingerprintNoise"), "persisted fingerprintNoise");
            assertEquals("1440x900", updProf.get("windowSize"), "persisted windowSize");
            assertEquals(originalSeed, updProf.get("fingerprintSeed"), "seed preserved when omitted in PUT");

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
            assertTrue(bridgeState.containsKey("screening"), "screening summary present");
            Map<String, Object> extInfo = (Map<String, Object>) bridgeState.get("extension");
            assertEquals(Boolean.TRUE, extInfo.get("connected"), "extension heartbeat recorded");
            assertTrue(Files.exists(tempExtConfig), "extension runtime-config.js generated");
            pass("Bridge REST API multi-session state, distinct localPort assignment & runtime-config.js sync");

            // B2. Gatekeeper settings PUT, Standby candidate ranking, Bulk Scan API & Prune API
            HttpResponse<String> setGkRes = client.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/__proxy/api/bridge/settings"))
                            .header("Content-Type", "application/json")
                            .PUT(HttpRequest.BodyPublishers.ofString("{\"gatekeeperMode\":\"region_clean\",\"allowedCountries\":\"US, CA\",\"maxScanLatencyMs\":3500,\"autoFailoverOnRuntime\":false,\"failoverFailureThreshold\":3}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, setGkRes.statusCode(), "PUT bridge settings Gatekeeper 200");
            Map<String, Object> savedSettings = (Map<String, Object>) JsonCodec.parseObject(setGkRes.body()).get("settings");
            assertEquals("region_clean", savedSettings.get("gatekeeperMode"), "persisted gatekeeperMode");
            assertEquals("US,CA", savedSettings.get("allowedCountries"), "normalized allowedCountries");

            // Seed lastScan snapshots onto the 3 saved profiles: 1 clean US, 1 RDAP=VN, 1 dead
            String cleanId = String.valueOf(bulkAdded.get(0).get("id"));
            String vnId = String.valueOf(bulkAdded.get(1).get("id"));
            profileStore.updateProfileScanSnapshot(cleanId, new ProxyScanSnapshot(
                    true, "2026-12-17T10:00:00Z", "SOCKS5", 900L,
                    "203.0.113.226", "United States", "US", "Oregon", "Portland", "America/Los_Angeles",
                    "OVH SAS", "AS16276", "hosting", "medium", List.of("hosting_dc"), "OVH US", "US", "OVH US LLC", "US", ""));
            profileStore.updateProfileScanSnapshot(vnId, new ProxyScanSnapshot(
                    true, "2026-12-17T10:00:00Z", "HTTP", 1100L,
                    "198.51.100.91", "United States", "US", "California", "San Jose", "America/Los_Angeles",
                    "Example Hosting", "AS64512", "hosting", "high", List.of("hosting_dc", "rdap_country_mismatch", "rdap_vn_registrant"),
                    "RDAP VN", "VN", "Viet Nam", "US", ""));
            profileStore.updateProfileScanSnapshot(addedId, ProxyScanSnapshot.fromError("Connection refused", 400L));

            HttpResponse<String> standbyRes = client.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/__proxy/api/bridge/standby")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, standbyRes.statusCode(), "GET standby 200");
            List<Map<String, Object>> candidates = (List<Map<String, Object>>) JsonCodec.parseObject(standbyRes.body()).get("candidates");
            assertEquals(1, candidates.size(), "only 1 clean standby candidate (RDAP=VN & dead excluded)");
            assertEquals(cleanId, candidates.get(0).get("id"), "clean US standby ranked #1");

            // Prune dead + RDAP VN profiles while preserving clean US standby
            HttpResponse<String> pruneRes = client.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/__proxy/api/bridge/profiles/prune"))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("{\"mode\":\"dead_and_bad\"}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, pruneRes.statusCode(), "POST prune 200");
            Map<String, Object> pruneBody = JsonCodec.parseObject(pruneRes.body());
            assertEquals(2L, pruneBody.get("deletedCount"), "pruned dead + RDAP=VN (2 profiles)");
            assertTrue(profileStore.findById(cleanId).isPresent(), "clean standby survived prune");
            assertTrue(profileStore.findById(vnId).isEmpty() && profileStore.findById(addedId).isEmpty(), "bad profiles deleted");

            // Bulk Scan job start + poll + cancel (syntax error + unreachable localhost port 1)
            HttpResponse<String> scanStartRes = client.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/__proxy/api/bridge/scan/start"))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("{\"text\":\"badline\\n127.0.0.1:1:u:p\",\"protocol\":\"HTTP\",\"concurrency\":2}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(202, scanStartRes.statusCode(), "POST scan/start 202");
            Map<String, Object> scanJob = JsonCodec.parseObject(scanStartRes.body());
            String jobId = String.valueOf(scanJob.get("jobId"));
            assertTrue(jobId.startsWith("scan-"), "valid scan jobId");
            long deadline = System.currentTimeMillis() + 8000L;
            while (System.currentTimeMillis() < deadline) {
                HttpResponse<String> poll = client.send(
                        HttpRequest.newBuilder(URI.create(baseUrl + "/__proxy/api/bridge/scan/" + jobId)).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                scanJob = JsonCodec.parseObject(poll.body());
                if (!"running".equals(scanJob.get("status"))) break;
                Thread.sleep(100L);
            }
            assertEquals("completed", scanJob.get("status"), "scan job completed cleanly");
            assertEquals(2L, scanJob.get("deadCount"), "both invalid/unreachable entries marked dead");
            pass("Gatekeeper settings API, Standby ranking, Bulk Prune & Bulk Scanner job lifecycle");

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
            // Strict Kill-Switch (default ON): external CONNECT must return 503 even when proxy is OFF (no DIRECT IP leak)
            try (Socket clientToBridge = new Socket("127.0.0.1", bridgePort)) {
                clientToBridge.setSoTimeout(5000);
                clientToBridge.getOutputStream().write("CONNECT example.com:443 HTTP/1.1\r\nHost: example.com:443\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                clientToBridge.getOutputStream().flush();
                String bridgeHdr = UpstreamTunnel.readHttpHeaderBlock(clientToBridge.getInputStream());
                assertTrue(bridgeHdr.startsWith("HTTP/1.1 503"), "strict kill-switch blocked direct fallback with 503");
            }
            pass("Kill-Switch Fail-Closed (502 dead upstream + 503 strict block when OFF)");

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

    @SuppressWarnings("unchecked")
    private static void testBrowserWebRtcPreferencePatch() throws Exception {
        Path tempProfile = Files.createTempDirectory("proxy-local-webrtc-pref-");
        Path defaultDir = tempProfile.resolve("Default");
        Path prefsFile = defaultDir.resolve("Preferences");
        Path localStateFile = tempProfile.resolve("Local State");
        try {
            Files.createDirectories(defaultDir);
            Files.writeString(prefsFile, "{\"browser\":{\"check_default_browser\":false},\"webrtc\":{\"custom_flag\":true}}", StandardCharsets.UTF_8);
            Files.writeString(localStateFile, "{\"os_crypt\":{\"encrypted_key\":\"KEEP_ME\"}}", StandardCharsets.UTF_8);

            GeoProfile jpGeo = new GeoProfile(
                    "203.0.113.5", "Japan", "JP", "Tokyo", "Tokyo", "Example ISP",
                    "Asia/Tokyo", 32400, 35.68, 139.76, 35.68, 139.76, 25.0,
                    "ja-JP", List.of("ja-JP", "ja", "en-US", "en"), "ja-JP,ja;q=0.9,en-US;q=0.8,en;q=0.7",
                    "test", "2026-01-01T00:00:00Z", false
            );
            BrowserController.ensureProfilePreferences(tempProfile, jpGeo);

            Map<String, Object> parsed = JsonCodec.parseObject(Files.readString(prefsFile, StandardCharsets.UTF_8));
            Map<String, Object> browser = (Map<String, Object>) parsed.get("browser");
            assertEquals(Boolean.FALSE, browser.get("check_default_browser"), "existing pref preserved");

            Map<String, Object> webrtc = (Map<String, Object>) parsed.get("webrtc");
            assertEquals("disable_non_proxied_udp", webrtc.get("ip_handling_policy"), "webrtc ip policy");
            assertEquals(Boolean.FALSE, webrtc.get("multiple_routes_enabled"), "webrtc multiple_routes_enabled");
            assertEquals(Boolean.FALSE, webrtc.get("nonproxied_udp_enabled"), "webrtc nonproxied_udp_enabled");
            assertEquals(Boolean.TRUE, webrtc.get("custom_flag"), "existing webrtc subkey preserved");

            Map<String, Object> net = (Map<String, Object>) parsed.get("net");
            assertEquals(2L, net.get("network_prediction_options"), "network prediction disabled");
            Map<String, Object> dnsPref = (Map<String, Object>) parsed.get("dns_prefetching");
            assertEquals(Boolean.FALSE, dnsPref.get("enabled"), "dns prefetch disabled");
            Map<String, Object> sb = (Map<String, Object>) parsed.get("safebrowsing");
            assertEquals(Boolean.FALSE, sb.get("enabled"), "safebrowsing telemetry disabled");

            Map<String, Object> intl = (Map<String, Object>) parsed.get("intl");
            assertEquals("ja-JP,ja,en-US,en", intl.get("accept_languages"), "intl accept_languages");
            Map<String, Object> spell = (Map<String, Object>) parsed.get("spellcheck");
            assertEquals("ja-JP", spell.get("dictionary"), "spellcheck dictionary locked to geo locale");
            Map<String, Object> translate = (Map<String, Object>) parsed.get("translate");
            assertEquals(Boolean.FALSE, translate.get("enabled"), "chrome translate prompt disabled");

            Map<String, Object> localState = JsonCodec.parseObject(Files.readString(localStateFile, StandardCharsets.UTF_8));
            Map<String, Object> osCrypt = (Map<String, Object>) localState.get("os_crypt");
            assertEquals("KEEP_ME", osCrypt.get("encrypted_key"), "Local State os_crypt preserved");
            Map<String, Object> doh = (Map<String, Object>) localState.get("dns_over_https");
            assertEquals("off", doh.get("mode"), "Local State DoH disabled");
            Map<String, Object> asyncDns = (Map<String, Object>) localState.get("async_dns");
            assertEquals(Boolean.FALSE, asyncDns.get("enabled"), "Local State async_dns disabled");
            Map<String, Object> lsIntl = (Map<String, Object>) localState.get("intl");
            assertEquals("ja-JP", lsIntl.get("app_locale"), "Local State app_locale aligned");

            // Engine-isolated profile directories never collide between Chrome and Brave
            BrowserController bc = new BrowserController(tempProfile, tempProfile);
            try {
                Path chromeDir = bc.resolveProfileDir(9093, "chrome");
                Path braveDir = bc.resolveProfileDir(9093, "brave");
                assertTrue(chromeDir.getFileName().toString().equals("port-9093-chrome"), "chrome profile dir slug");
                assertTrue(braveDir.getFileName().toString().equals("port-9093-brave"), "brave profile dir slug");
                assertTrue(!chromeDir.equals(braveDir), "engine dirs isolated");
            } finally {
                bc.shutdown();
            }

            // Zero-JS default mode: zero external JS injection
            ProxyProfile zeroJsProf = new ProxyProfile("p0", "ZeroJS", "HTTP", "1.1.1.1", 8080, "", "", 9093,
                    "chrome", "", "emulation_only", false, "aabbccdd11223344", "auto");
            assertEquals(false, BrowserController.needsExternalJsInjection(zeroJsProf, ProxyProfileStore.Settings.defaults()),
                    "native_engine + fingerprintNoise=false requires ZERO external JS injection");

            String nativeJs = BrowserController.buildCdpBootstrapScript(jpGeo, ProxyProfileStore.Settings.defaults(), zeroJsProf);
            assertTrue(nativeJs.contains("startsWith('/__proxy/')"), "diagnostic marker scoped strictly to local /__proxy/");
            assertTrue(!nativeJs.contains("Function.prototype") && !nativeJs.contains("RTCPeerConnection"), "native_engine touches ZERO built-in JS prototypes on external sites");

            // Opt-in Deterministic Seeded Noise mode: balanced safe tier (Canvas + WebGL readPixels + Audio + ClientRects, NO GPU/CPU/RAM lies)
            ProxyProfile noiseProf = new ProxyProfile("p1", "Seeded", "HTTP", "1.1.1.1", 8080, "", "", 9094,
                    "chrome", "", "emulation_only", true, "0123456789abcdef", "1440x900");
            assertEquals(true, BrowserController.needsExternalJsInjection(noiseProf, ProxyProfileStore.Settings.defaults()),
                    "fingerprintNoise=true enables deterministic noise injection");
            String noiseJs = BrowserController.buildCdpBootstrapScript(jpGeo, ProxyProfileStore.Settings.defaults(), noiseProf);
            assertTrue(noiseJs.contains("0123456789abcdef") && noiseJs.contains("getImageData") && noiseJs.contains("readPixels")
                    && noiseJs.contains("getChannelData") && noiseJs.contains("getBoundingClientRect"),
                    "seeded noise covers Canvas 2D, WebGL readPixels, AudioContext & ClientRects");
            assertTrue(!noiseJs.contains("hardwareConcurrency") && !noiseJs.contains("deviceMemory") && !noiseJs.contains("UNMASKED_RENDERER"),
                    "balanced seeded noise does NOT spoof CPU/RAM/GPU strings");

            ProxyProfileStore.Settings relaySettings = new ProxyProfileStore.Settings(
                    8888, "relay_filter", true, true, true, true, true, true, false, true, 9222, "localhost;127.0.0.1;::1;<local>");
            String relayJs = BrowserController.buildCdpBootstrapScript(jpGeo, relaySettings);
            assertTrue(relayJs.contains("onicecandidate") && relayJs.contains("currentLocalDescription"), "relay_filter scrubs onicecandidate & SDP getters");
            assertTrue(relayJs.contains("[native code]") && !relayJs.contains("function toString()"), "toString patch uses non-constructible concise method");

            pass("BrowserController prefs + Local State lockdown, engine dirs, Zero-JS & balanced Seeded Noise");
        } finally {
            Files.deleteIfExists(localStateFile);
            Files.deleteIfExists(prefsFile);
            Files.deleteIfExists(defaultDir);
            Files.deleteIfExists(tempProfile);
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
