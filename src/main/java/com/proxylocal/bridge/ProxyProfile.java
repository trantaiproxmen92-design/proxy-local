package com.proxylocal.bridge;

import com.proxylocal.json.JsonCodec;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Upstream proxy profile supporting HTTP/HTTPS and SOCKS5 (or AUTO detection),
 * quick parsing from host:port:user:pass or URI formats, and per-profile
 * browser engine / CDP / deterministic fingerprint isolation settings.
 */
public final class ProxyProfile {
    private static final int[][] WINDOW_PRESETS = {
            {1366, 768},
            {1440, 900},
            {1536, 864},
            {1600, 900},
            {1920, 1080}
    };

    private final String id;
    private final String name;
    private final String protocol; // AUTO, HTTP, SOCKS5
    private final String host;
    private final int port;
    private final String username;
    private final String password;
    private final int localPort; // Dedicated local bridge & browser profile port (0 = auto)

    // Per-profile stealth & engine configuration
    private final String browserEngine;      // auto, chrome, edge, brave, custom
    private final String customBrowserPath;  // executable path when browserEngine == "custom"
    private final String cdpMode;            // emulation_only, zero_cdp
    private final boolean fingerprintNoise;  // false = Zero-JS Native (default), true = Deterministic Seeded Noise
    private final String fingerprintSeed;    // persistent 16-hex seed per profile
    private final String windowSize;         // "auto" or "WxH" (e.g. "1440x900")
    private final ProxyScanSnapshot lastScan; // persisted most recent GeoIP + RDAP + CF Edge scan

    public ProxyProfile(
            String id,
            String name,
            String protocol,
            String host,
            int port,
            String username,
            String password
    ) {
        this(id, name, protocol, host, port, username, password, 0);
    }

    public ProxyProfile(
            String id,
            String name,
            String protocol,
            String host,
            int port,
            String username,
            String password,
            int localPort
    ) {
        this(id, name, protocol, host, port, username, password, localPort,
                "auto", "", "emulation_only", false, null, "auto", null);
    }

    public ProxyProfile(
            String id,
            String name,
            String protocol,
            String host,
            int port,
            String username,
            String password,
            int localPort,
            String browserEngine,
            String customBrowserPath,
            String cdpMode,
            boolean fingerprintNoise,
            String fingerprintSeed,
            String windowSize
    ) {
        this(id, name, protocol, host, port, username, password, localPort,
                browserEngine, customBrowserPath, cdpMode, fingerprintNoise, fingerprintSeed, windowSize, null);
    }

    public ProxyProfile(
            String id,
            String name,
            String protocol,
            String host,
            int port,
            String username,
            String password,
            int localPort,
            String browserEngine,
            String customBrowserPath,
            String cdpMode,
            boolean fingerprintNoise,
            String fingerprintSeed,
            String windowSize,
            ProxyScanSnapshot lastScan
    ) {
        this.id = (id == null || id.isBlank()) ? UUID.randomUUID().toString().substring(0, 8) : id.trim();
        this.name = (name == null || name.isBlank()) ? (host + ":" + port) : name.trim();
        this.protocol = normalizeProtocol(protocol);
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("Proxy host is required");
        }
        if (port <= 0 || port > 65535) {
            throw new IllegalArgumentException("Proxy port must be between 1 and 65535");
        }
        this.host = host.trim();
        this.port = port;
        this.username = username == null ? "" : username;
        this.password = password == null ? "" : password;
        this.localPort = (localPort >= 1024 && localPort <= 65535) ? localPort : 0;
        this.browserEngine = normalizeBrowserEngine(browserEngine);
        this.customBrowserPath = customBrowserPath == null ? "" : customBrowserPath.trim();
        this.cdpMode = normalizeCdpMode(cdpMode);
        this.fingerprintNoise = fingerprintNoise;
        this.fingerprintSeed = (fingerprintSeed == null || fingerprintSeed.isBlank())
                ? deriveDeterministicSeed(this.id)
                : sanitizeSeed(fingerprintSeed);
        this.windowSize = normalizeWindowSize(windowSize);
        this.lastScan = lastScan;
    }

    public static String normalizeBrowserEngine(String raw) {
        if (raw == null || raw.isBlank()) return "auto";
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        return switch (lower) {
            case "chrome", "google-chrome" -> "chrome";
            case "brave" -> "brave";
            case "edge", "msedge" -> "edge";
            case "custom" -> "custom";
            default -> "auto";
        };
    }

    public static String normalizeCdpMode(String raw) {
        if (raw == null || raw.isBlank()) return "emulation_only";
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        if ("zero_cdp".equals(lower) || "none".equals(lower) || "off".equals(lower)) {
            return "zero_cdp";
        }
        return "emulation_only";
    }

    public static String normalizeWindowSize(String raw) {
        if (raw == null || raw.isBlank() || "auto".equalsIgnoreCase(raw.trim())) {
            return "auto";
        }
        int[] parsed = parseWindowSize(raw.trim());
        return parsed != null ? (parsed[0] + "x" + parsed[1]) : "auto";
    }

    public static int[] parseWindowSize(String raw) {
        if (raw == null) return null;
        String clean = raw.trim().toLowerCase(Locale.ROOT).replace(',', 'x');
        int x = clean.indexOf('x');
        if (x <= 0 || x >= clean.length() - 1) return null;
        try {
            int w = Integer.parseInt(clean.substring(0, x).trim());
            int h = Integer.parseInt(clean.substring(x + 1).trim());
            if (w >= 800 && w <= 3840 && h >= 600 && h <= 2160) {
                return new int[]{w, h};
            }
        } catch (NumberFormatException ignored) {
        }
        return null;
    }

    public static String generateRandomSeed() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    public static String deriveDeterministicSeed(String sourceId) {
        String key = (sourceId == null || sourceId.isBlank()) ? UUID.randomUUID().toString() : ("proxy-local-fp:" + sourceId.trim());
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(key.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(16);
            for (int i = 0; i < 8; i++) {
                sb.append(String.format("%02x", digest[i]));
            }
            return sb.toString();
        } catch (Exception e) {
            return String.format("%016x", key.hashCode() * 0x9E3779B97F4A7C15L);
        }
    }

    private static String sanitizeSeed(String raw) {
        StringBuilder sb = new StringBuilder(16);
        for (int i = 0; i < raw.length() && sb.length() < 32; i++) {
            char c = raw.charAt(i);
            if ((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F')) {
                sb.append(Character.toLowerCase(c));
            }
        }
        if (sb.length() < 8) {
            return deriveDeterministicSeed(raw);
        }
        return sb.toString();
    }

    public static String normalizeProtocol(String raw) {
        if (raw == null || raw.isBlank()) {
            return "AUTO";
        }
        String up = raw.trim().toUpperCase(Locale.ROOT);
        if (up.startsWith("SOCKS")) {
            return "SOCKS5";
        }
        if ("HTTP".equals(up) || "HTTPS".equals(up)) {
            return "HTTP";
        }
        return "AUTO";
    }

    /**
     * Parses proxy strings in formats:
     * - host:port:username:password
     * - host:port
     * - http://username:password@host:port
     * - socks5://username:password@host:port
     * - username:password@host:port
     */
    public static ProxyProfile parseQuickString(String raw, String optionalName, String optionalProtocol) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Proxy string is empty");
        }
        String input = raw.trim();
        String detectedProto = (optionalProtocol == null || optionalProtocol.isBlank())
                ? "AUTO" : normalizeProtocol(optionalProtocol);

        String host;
        int port;
        String user = "";
        String pass = "";

        if (input.contains("://")) {
            URI uri = URI.create(input);
            String scheme = uri.getScheme();
            if ("AUTO".equals(detectedProto) && scheme != null) {
                detectedProto = normalizeProtocol(scheme);
            }
            host = uri.getHost();
            port = uri.getPort();
            String userInfo = uri.getUserInfo();
            if (userInfo != null) {
                int colon = userInfo.indexOf(':');
                if (colon >= 0) {
                    user = userInfo.substring(0, colon);
                    pass = userInfo.substring(colon + 1);
                } else {
                    user = userInfo;
                }
            }
        } else if (input.contains("@")) {
            int at = input.lastIndexOf('@');
            String cred = input.substring(0, at);
            String hp = input.substring(at + 1);
            int cColon = cred.indexOf(':');
            if (cColon >= 0) {
                user = cred.substring(0, cColon);
                pass = cred.substring(cColon + 1);
            } else {
                user = cred;
            }
            int hColon = hp.lastIndexOf(':');
            if (hColon <= 0) {
                throw new IllegalArgumentException("Invalid host:port in proxy string");
            }
            host = hp.substring(0, hColon);
            port = parsePort(hp.substring(hColon + 1));
        } else {
            String[] parts = input.split(":", 4);
            if (parts.length == 2) {
                host = parts[0];
                port = parsePort(parts[1]);
            } else if (parts.length >= 4) {
                host = parts[0];
                port = parsePort(parts[1]);
                user = parts[2];
                pass = parts[3];
            } else {
                throw new IllegalArgumentException(
                        "Invalid proxy format. Use host:port:user:pass, host:port, or protocol://user:pass@host:port");
            }
        }

        String label = (optionalName != null && !optionalName.isBlank())
                ? optionalName.trim()
                : (host + ":" + port);
        return new ProxyProfile(null, label, detectedProto, host, port, user, pass);
    }

    private static int parsePort(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid port number: " + s);
        }
    }

    public String getId() {
        return id;
    }

    public String getName() {
        return name;
    }

    public String getProtocol() {
        return protocol;
    }

    public String getHost() {
        return host;
    }

    public int getPort() {
        return port;
    }

    public String getUsername() {
        return username;
    }

    public String getPassword() {
        return password;
    }

    public int getLocalPort() {
        return localPort;
    }

    public String getBrowserEngine() {
        return browserEngine;
    }

    public String getCustomBrowserPath() {
        return customBrowserPath;
    }

    public String getCdpMode() {
        return cdpMode;
    }

    public boolean isZeroCdp() {
        return "zero_cdp".equalsIgnoreCase(cdpMode);
    }

    public boolean isFingerprintNoise() {
        return fingerprintNoise;
    }

    public String getFingerprintSeed() {
        return fingerprintSeed;
    }

    public String getWindowSize() {
        return windowSize;
    }

    public ProxyScanSnapshot getLastScan() {
        return lastScan;
    }

    public boolean sameEndpoint(ProxyProfile other) {
        if (other == null) return false;
        return this.host.equalsIgnoreCase(other.host)
                && this.port == other.port
                && this.username.equals(other.username)
                && this.password.equals(other.password);
    }

    public int[] resolveEffectiveWindowSize() {
        if (!"auto".equalsIgnoreCase(windowSize)) {
            int[] custom = parseWindowSize(windowSize);
            if (custom != null) return custom;
        }
        int idx = Math.floorMod(fingerprintSeed.hashCode(), WINDOW_PRESETS.length);
        return WINDOW_PRESETS[idx];
    }

    public boolean hasAuth() {
        return username != null && !username.isEmpty();
    }

    public String toCompactString() {
        if (hasAuth()) {
            return host + ":" + port + ":" + username + ":" + password;
        }
        return host + ":" + port;
    }

    public ProxyProfile withProtocol(String newProtocol) {
        return new ProxyProfile(id, name, newProtocol, host, port, username, password, localPort,
                browserEngine, customBrowserPath, cdpMode, fingerprintNoise, fingerprintSeed, windowSize, lastScan);
    }

    public ProxyProfile withLocalPort(int newLocalPort) {
        return new ProxyProfile(id, name, protocol, host, port, username, password, newLocalPort,
                browserEngine, customBrowserPath, cdpMode, fingerprintNoise, fingerprintSeed, windowSize, lastScan);
    }

    public ProxyProfile withFingerprintSeed(String newSeed) {
        return new ProxyProfile(id, name, protocol, host, port, username, password, localPort,
                browserEngine, customBrowserPath, cdpMode, fingerprintNoise, newSeed, windowSize, lastScan);
    }

    public ProxyProfile withLastScan(ProxyScanSnapshot snapshot) {
        return new ProxyProfile(id, name, protocol, host, port, username, password, localPort,
                browserEngine, customBrowserPath, cdpMode, fingerprintNoise, fingerprintSeed, windowSize, snapshot);
    }

    public ProxyProfile withBrowserIdentityFrom(ProxyProfile source, int targetLocalPort) {
        if (source == null) {
            return withLocalPort(targetLocalPort);
        }
        return new ProxyProfile(id, name, protocol, host, port, username, password, targetLocalPort,
                source.browserEngine, source.customBrowserPath, source.cdpMode,
                source.fingerprintNoise, source.fingerprintSeed, source.windowSize, lastScan);
    }

    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", id);
        map.put("name", name);
        map.put("protocol", protocol);
        map.put("host", host);
        map.put("port", port);
        map.put("username", username);
        map.put("password", password);
        map.put("localPort", localPort);
        map.put("browserEngine", browserEngine);
        map.put("customBrowserPath", customBrowserPath);
        map.put("cdpMode", cdpMode);
        map.put("fingerprintNoise", fingerprintNoise);
        map.put("fingerprintSeed", fingerprintSeed);
        map.put("windowSize", windowSize);
        int[] effWin = resolveEffectiveWindowSize();
        map.put("effectiveWindowSize", effWin[0] + "x" + effWin[1]);
        if (lastScan != null) {
            map.put("lastScan", lastScan.toMap());
        }
        return map;
    }

    @SuppressWarnings("unchecked")
    public static ProxyProfile fromMap(Map<String, Object> map) {
        int lp = JsonCodec.asInt(map, "localPort", 0);
        String engine = JsonCodec.asString(map, "browserEngine", "auto");
        String customPath = JsonCodec.asString(map, "customBrowserPath", "");
        String cdpMode = JsonCodec.asString(map, "cdpMode", "emulation_only");
        boolean fpNoise = JsonCodec.asBoolean(map, "fingerprintNoise", false);
        String fpSeed = JsonCodec.asString(map, "fingerprintSeed", null);
        String winSize = JsonCodec.asString(map, "windowSize", "auto");
        ProxyScanSnapshot scan = null;
        if (map.get("lastScan") instanceof Map<?, ?> sm) {
            scan = ProxyScanSnapshot.fromMap((Map<String, Object>) sm);
        }

        String raw = JsonCodec.asString(map, "raw", "");
        if (!raw.isBlank() && JsonCodec.asString(map, "host", "").isBlank()) {
            ProxyProfile parsed = parseQuickString(
                    raw,
                    JsonCodec.asString(map, "name", null),
                    JsonCodec.asString(map, "protocol", "AUTO")
            );
            String id = JsonCodec.asString(map, "id", parsed.getId());
            return new ProxyProfile(id, parsed.getName(), parsed.getProtocol(),
                    parsed.getHost(), parsed.getPort(), parsed.getUsername(), parsed.getPassword(), lp,
                    engine, customPath, cdpMode, fpNoise, fpSeed, winSize, scan);
        }
        return new ProxyProfile(
                JsonCodec.asString(map, "id", null),
                JsonCodec.asString(map, "name", ""),
                JsonCodec.asString(map, "protocol", "AUTO"),
                JsonCodec.asString(map, "host", ""),
                JsonCodec.asInt(map, "port", 0),
                JsonCodec.asString(map, "username", ""),
                JsonCodec.asString(map, "password", ""),
                lp,
                engine,
                customPath,
                cdpMode,
                fpNoise,
                fpSeed,
                winSize,
                scan
        );
    }
}
