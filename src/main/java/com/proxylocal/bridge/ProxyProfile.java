package com.proxylocal.bridge;

import com.proxylocal.json.JsonCodec;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Upstream proxy profile supporting HTTP/HTTPS and SOCKS5 (or AUTO detection)
 * and quick parsing from host:port:user:pass or URI formats.
 */
public final class ProxyProfile {
    private final String id;
    private final String name;
    private final String protocol; // AUTO, HTTP, SOCKS5
    private final String host;
    private final int port;
    private final String username;
    private final String password;
    private final int localPort; // Dedicated local bridge & browser profile port (0 = auto)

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
        return new ProxyProfile(id, name, newProtocol, host, port, username, password, localPort);
    }

    public ProxyProfile withLocalPort(int newLocalPort) {
        return new ProxyProfile(id, name, protocol, host, port, username, password, newLocalPort);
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
        return map;
    }

    public static ProxyProfile fromMap(Map<String, Object> map) {
        int lp = JsonCodec.asInt(map, "localPort", 0);
        String raw = JsonCodec.asString(map, "raw", "");
        if (!raw.isBlank() && JsonCodec.asString(map, "host", "").isBlank()) {
            ProxyProfile parsed = parseQuickString(
                    raw,
                    JsonCodec.asString(map, "name", null),
                    JsonCodec.asString(map, "protocol", "AUTO")
            );
            String id = JsonCodec.asString(map, "id", parsed.getId());
            return new ProxyProfile(id, parsed.getName(), parsed.getProtocol(),
                    parsed.getHost(), parsed.getPort(), parsed.getUsername(), parsed.getPassword(), lp);
        }
        return new ProxyProfile(
                JsonCodec.asString(map, "id", null),
                JsonCodec.asString(map, "name", ""),
                JsonCodec.asString(map, "protocol", "AUTO"),
                JsonCodec.asString(map, "host", ""),
                JsonCodec.asInt(map, "port", 0),
                JsonCodec.asString(map, "username", ""),
                JsonCodec.asString(map, "password", ""),
                lp
        );
    }
}
