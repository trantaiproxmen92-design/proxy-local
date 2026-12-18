package com.proxylocal.bridge;

import com.proxylocal.log.TrafficEntry;
import com.proxylocal.log.TrafficLogHub;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;

/**
 * Local Forward HTTP/HTTPS Proxy Bridge (default 127.0.0.1:8888).
 * - Requires NO auth from the browser (eliminating browser password popups).
 * - Silently injects upstream Proxy-Authorization (HTTP/HTTPS) or SOCKS5 user/pass auth.
 * - Enforces Fail-Closed Kill-Switch when active so real IP never leaks if upstream fails.
 */
public final class LocalForwardProxyBridge {

    private static final int CONNECT_TIMEOUT_MS = 12_000;
    private static final int HEADER_READ_TIMEOUT_MS = 20_000;

    private final TrafficLogHub logHub;
    private final ExecutorService executor;
    private final Object bindLock = new Object();
    private volatile ServerSocket serverSocket;
    private volatile int boundPort;

    private volatile boolean running = true;
    private volatile boolean active = false;
    private volatile ProxyProfile activeProfile;
    private volatile GeoProfile activeGeoProfile;
    private volatile ProxyProfileStore.Settings settings = ProxyProfileStore.Settings.defaults();

    private final AtomicLong totalTunnels = new AtomicLong(0);
    private final AtomicLong activeConnections = new AtomicLong(0);
    private final AtomicLong blockedByKillSwitch = new AtomicLong(0);
    private final AtomicLong bytesInTotal = new AtomicLong(0);
    private final AtomicLong bytesOutTotal = new AtomicLong(0);
    private final AtomicInteger consecutiveUpstreamFailures = new AtomicInteger(0);
    private volatile BiConsumer<Integer, String> upstreamFailureListener;

    public LocalForwardProxyBridge(int port, TrafficLogHub logHub) throws IOException {
        this.logHub = logHub;
        this.serverSocket = new ServerSocket(port, 128, InetAddress.getByName("127.0.0.1"));
        this.boundPort = serverSocket.getLocalPort();

        AtomicInteger counter = new AtomicInteger(0);
        this.executor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "proxy-bridge-" + counter.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
    }

    public void start() {
        startAcceptLoop(this.serverSocket);
    }

    private void startAcceptLoop(ServerSocket socketToAccept) {
        Thread acceptThread = new Thread(() -> acceptLoop(socketToAccept), "proxy-bridge-acceptor-" + socketToAccept.getLocalPort());
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    /**
     * Dynamically rebinds the Local Forward Proxy Bridge to a new user-selected port without restarting the server.
     */
    public int rebind(int newPort) throws IOException {
        if (newPort <= 0 || newPort > 65535) {
            throw new IllegalArgumentException("Port proxy phải nằm trong khoảng 1 - 65535");
        }
        synchronized (bindLock) {
            if (newPort == this.boundPort && this.serverSocket != null && !this.serverSocket.isClosed()) {
                return this.boundPort;
            }
            ServerSocket nextSocket;
            try {
                nextSocket = new ServerSocket(newPort, 128, InetAddress.getByName("127.0.0.1"));
            } catch (IOException e) {
                throw new IOException("Không thể mở port " + newPort + " (có thể đang được ứng dụng khác sử dụng): " + e.getMessage(), e);
            }
            ServerSocket oldSocket = this.serverSocket;
            this.serverSocket = nextSocket;
            this.boundPort = nextSocket.getLocalPort();
            if (oldSocket != null) {
                try {
                    oldSocket.close();
                } catch (IOException ignored) {
                }
            }
            startAcceptLoop(nextSocket);
            return this.boundPort;
        }
    }

    public void stop() {
        running = false;
        ServerSocket sock = this.serverSocket;
        if (sock != null) {
            try {
                sock.close();
            } catch (IOException ignored) {
            }
        }
        executor.shutdownNow();
    }

    public int getPort() {
        return boundPort;
    }

    public void configure(boolean enabled, ProxyProfile profile, GeoProfile geoProfile, ProxyProfileStore.Settings newSettings) {
        this.activeProfile = profile;
        this.activeGeoProfile = geoProfile;
        if (newSettings != null) {
            this.settings = newSettings;
        }
        this.consecutiveUpstreamFailures.set(0);
        this.active = enabled && profile != null;
    }

    public void setUpstreamFailureListener(BiConsumer<Integer, String> listener) {
        this.upstreamFailureListener = listener;
    }

    public int getConsecutiveUpstreamFailures() {
        return consecutiveUpstreamFailures.get();
    }

    public void updateSettings(ProxyProfileStore.Settings newSettings) {
        if (newSettings != null) {
            this.settings = newSettings;
        }
    }

    public void updateGeoProfile(GeoProfile geoProfile) {
        this.activeGeoProfile = geoProfile;
    }

    public boolean isActive() {
        return active;
    }

    public Map<String, Object> getMetrics() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("bridgeHost", "127.0.0.1");
        m.put("bridgePort", boundPort);
        m.put("activeConnections", activeConnections.get());
        m.put("totalTunnels", totalTunnels.get());
        m.put("blockedByKillSwitch", blockedByKillSwitch.get());
        m.put("bytesIn", bytesInTotal.get());
        m.put("bytesOut", bytesOutTotal.get());
        m.put("consecutiveUpstreamFailures", consecutiveUpstreamFailures.get());
        return m;
    }

    private void acceptLoop(ServerSocket listenSocket) {
        while (running && listenSocket == this.serverSocket && !listenSocket.isClosed()) {
            try {
                Socket client = listenSocket.accept();
                executor.submit(() -> handleClient(client));
            } catch (IOException e) {
                if (!running || listenSocket != this.serverSocket || listenSocket.isClosed()) {
                    break;
                }
            }
        }
    }

    private void handleClient(Socket client) {
        long startNanos = System.nanoTime();
        activeConnections.incrementAndGet();
        try {
            client.setTcpNoDelay(true);
            client.setSoTimeout(HEADER_READ_TIMEOUT_MS);

            InputStream clientIn = client.getInputStream();
            OutputStream clientOut = client.getOutputStream();

            String headerBlock = UpstreamTunnel.readHttpHeaderBlock(clientIn);
            if (headerBlock.isEmpty()) {
                return;
            }

            int lineEnd = headerBlock.indexOf("\r\n");
            String requestLine = lineEnd > 0 ? headerBlock.substring(0, lineEnd) : headerBlock.trim();
            String[] parts = requestLine.split(" ", 3);
            if (parts.length < 3) {
                sendSimpleError(clientOut, 400, "Bad Request", "Malformed proxy request line");
                return;
            }

            String method = parts[0].toUpperCase(Locale.ROOT);
            String target = parts[1];
            String httpVersion = parts[2];

            boolean proxyActive = this.active;
            ProxyProfile profile = this.activeProfile;
            GeoProfile geo = this.activeGeoProfile;
            ProxyProfileStore.Settings cfg = this.settings;

            if ("CONNECT".equals(method)) {
                handleConnect(client, clientIn, clientOut, target, proxyActive, profile, cfg, startNanos);
            } else {
                handlePlainHttp(client, clientIn, clientOut, method, target, httpVersion, headerBlock,
                        proxyActive, profile, geo, cfg, startNanos);
            }
        } catch (IOException ignored) {
            // Normal client disconnect or socket reset
        } finally {
            activeConnections.decrementAndGet();
            UpstreamTunnel.closeQuietly(client);
        }
    }

    private void handleConnect(
            Socket client,
            InputStream clientIn,
            OutputStream clientOut,
            String authority,
            boolean proxyActive,
            ProxyProfile profile,
            ProxyProfileStore.Settings cfg,
            long startNanos
    ) throws IOException {
        HostPort hp = parseAuthority(authority, 443);
        if (hp == null) {
            sendSimpleError(clientOut, 400, "Bad Request", "Invalid CONNECT host:port: " + authority);
            return;
        }

        totalTunnels.incrementAndGet();
        Socket upstream = null;
        String routeLabel = proxyActive && profile != null
                ? "Bridge → " + profile.getName()
                : "Bridge (DIRECT)";
        try {
            if (proxyActive && profile != null) {
                UpstreamTunnel.TunnelResult res = UpstreamTunnel.open(
                        profile, hp.host(), hp.port(), CONNECT_TIMEOUT_MS, 0);
                upstream = res.socket();
                consecutiveUpstreamFailures.set(0);
            } else {
                if (cfg.strictKillSwitch && !isLoopbackHost(hp.host())) {
                    blockedByKillSwitch.incrementAndGet();
                    String errMsg = "[Strict Kill-Switch] Proxy đang tắt — chặn kết nối trực tiếp để chống rò IP gốc";
                    sendSimpleError(clientOut, 503, "Service Unavailable", errMsg);
                    recordBridgeLog("CONNECT", authority, "BLOCKED (Strict Kill-Switch)",
                            "Bridge (STRICT BLOCK)", 503, elapsedMs(startNanos), 0, 0, errMsg);
                    return;
                }
                // Proxy is OFF & Strict Kill-Switch disabled -> pass through DIRECT cleanly
                upstream = new Socket();
                upstream.setTcpNoDelay(true);
                upstream.connect(new InetSocketAddress(hp.host(), hp.port()), CONNECT_TIMEOUT_MS);
            }

            client.setSoTimeout(0);
            upstream.setSoTimeout(0);

            String ok = "HTTP/1.1 200 Connection Established\r\nProxy-Agent: java-proxy-local\r\n\r\n";
            clientOut.write(ok.getBytes(StandardCharsets.ISO_8859_1));
            clientOut.flush();

            long[] transferred = relayBidirectional(client, clientIn, clientOut, upstream);
            bytesOutTotal.addAndGet(transferred[0]);
            bytesInTotal.addAndGet(transferred[1]);

            recordBridgeLog("CONNECT", authority,
                    proxyActive && profile != null ? profile.getProtocol() + "://" + profile.getHost() + ":" + profile.getPort() : "DIRECT",
                    routeLabel, 200, elapsedMs(startNanos),
                    (int) Math.min(Integer.MAX_VALUE, transferred[0]),
                    (int) Math.min(Integer.MAX_VALUE, transferred[1]),
                    null);
        } catch (IOException e) {
            if (proxyActive && cfg.killSwitch) {
                blockedByKillSwitch.incrementAndGet();
            }
            if (proxyActive && profile != null) {
                onUpstreamConnectFailure(cfg, e.getMessage());
            }
            String errMsg = (proxyActive && cfg.killSwitch ? "[Kill-Switch] " : "") + e.getMessage();
            sendSimpleError(clientOut, 502, "Bad Gateway", errMsg);
            recordBridgeLog("CONNECT", authority,
                    proxyActive && profile != null ? profile.getHost() + ":" + profile.getPort() : "DIRECT",
                    routeLabel, 502, elapsedMs(startNanos), 0, 0, errMsg);
        } finally {
            UpstreamTunnel.closeQuietly(upstream);
        }
    }

    private void handlePlainHttp(
            Socket client,
            InputStream clientIn,
            OutputStream clientOut,
            String method,
            String target,
            String httpVersion,
            String rawHeaderBlock,
            boolean proxyActive,
            ProxyProfile profile,
            GeoProfile geo,
            ProxyProfileStore.Settings cfg,
            long startNanos
    ) throws IOException {
        URI uri;
        try {
            uri = URI.create(target);
        } catch (IllegalArgumentException e) {
            sendSimpleError(clientOut, 400, "Bad Request", "Invalid HTTP proxy URI: " + target);
            return;
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            sendSimpleError(clientOut, 400, "Bad Request", "Missing host in proxy URI: " + target);
            return;
        }
        int port = uri.getPort() > 0 ? uri.getPort() : ("https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80);
        String originPath = (uri.getRawPath() == null || uri.getRawPath().isEmpty()) ? "/" : uri.getRawPath();
        if (uri.getRawQuery() != null && !uri.getRawQuery().isEmpty()) {
            originPath += "?" + uri.getRawQuery();
        }

        totalTunnels.incrementAndGet();
        Socket upstream = null;
        String routeLabel = proxyActive && profile != null
                ? "Bridge → " + profile.getName()
                : "Bridge (DIRECT)";
        String acceptLangOverride = (proxyActive && cfg.spoofLanguage && geo != null)
                ? geo.getAcceptLanguage()
                : null;

        try {
            String outboundHeaders;
            if (proxyActive && profile != null) {
                if ("SOCKS5".equalsIgnoreCase(profile.getProtocol())) {
                    upstream = UpstreamTunnel.openViaSocks5(profile, host, port, CONNECT_TIMEOUT_MS, 0);
                    outboundHeaders = rewriteHeadersForOrigin(method, originPath, httpVersion, rawHeaderBlock, acceptLangOverride);
                } else {
                    // Forward directly to upstream HTTP proxy with silent Proxy-Authorization
                    upstream = new Socket();
                    upstream.setTcpNoDelay(true);
                    upstream.connect(new InetSocketAddress(profile.getHost(), profile.getPort()), CONNECT_TIMEOUT_MS);
                    outboundHeaders = rewriteHeadersForHttpProxy(
                            method, target, httpVersion, rawHeaderBlock,
                            UpstreamTunnel.buildBasicProxyAuthHeader(profile),
                            acceptLangOverride);
                }
                consecutiveUpstreamFailures.set(0);
            } else {
                if (cfg.strictKillSwitch && !isLoopbackHost(host)) {
                    blockedByKillSwitch.incrementAndGet();
                    String errMsg = "[Strict Kill-Switch] Proxy đang tắt — chặn kết nối trực tiếp để chống rò IP gốc";
                    sendSimpleError(clientOut, 503, "Service Unavailable", errMsg);
                    recordBridgeLog(method, target, "BLOCKED (Strict Kill-Switch)",
                            "Bridge (STRICT BLOCK)", 503, elapsedMs(startNanos), 0, 0, errMsg);
                    return;
                }
                // Proxy OFF & Strict Kill-Switch disabled -> DIRECT
                upstream = new Socket();
                upstream.setTcpNoDelay(true);
                upstream.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
                outboundHeaders = rewriteHeadersForOrigin(method, originPath, httpVersion, rawHeaderBlock, null);
            }

            client.setSoTimeout(0);
            upstream.setSoTimeout(0);

            OutputStream upOut = upstream.getOutputStream();
            byte[] headerBytes = outboundHeaders.getBytes(StandardCharsets.ISO_8859_1);
            upOut.write(headerBytes);
            upOut.flush();

            long[] transferred = relayBidirectional(client, clientIn, clientOut, upstream);
            long sent = headerBytes.length + transferred[0];
            long received = transferred[1];
            bytesOutTotal.addAndGet(sent);
            bytesInTotal.addAndGet(received);

            recordBridgeLog(method, target,
                    proxyActive && profile != null ? profile.getProtocol() + "://" + profile.getHost() + ":" + profile.getPort() : "DIRECT",
                    routeLabel, 200, elapsedMs(startNanos),
                    (int) Math.min(Integer.MAX_VALUE, sent),
                    (int) Math.min(Integer.MAX_VALUE, received),
                    null);
        } catch (IOException e) {
            if (proxyActive && cfg.killSwitch) {
                blockedByKillSwitch.incrementAndGet();
            }
            if (proxyActive && profile != null) {
                onUpstreamConnectFailure(cfg, e.getMessage());
            }
            String errMsg = (proxyActive && cfg.killSwitch ? "[Kill-Switch] " : "") + e.getMessage();
            sendSimpleError(clientOut, 502, "Bad Gateway", errMsg);
            recordBridgeLog(method, target,
                    proxyActive && profile != null ? profile.getHost() + ":" + profile.getPort() : "DIRECT",
                    routeLabel, 502, elapsedMs(startNanos), 0, 0, errMsg);
        } finally {
            UpstreamTunnel.closeQuietly(upstream);
        }
    }

    private void onUpstreamConnectFailure(ProxyProfileStore.Settings cfg, String errMsg) {
        int fails = consecutiveUpstreamFailures.incrementAndGet();
        BiConsumer<Integer, String> listener = this.upstreamFailureListener;
        if (listener != null && cfg != null && cfg.autoFailoverOnRuntime && fails >= cfg.failoverFailureThreshold) {
            executor.submit(() -> {
                try {
                    listener.accept(fails, errMsg == null ? "Upstream connection failed" : errMsg);
                } catch (Exception ignored) {
                }
            });
        }
    }

    private long[] relayBidirectional(Socket client, InputStream clientIn, OutputStream clientOut, Socket upstream) {
        AtomicLong c2u = new AtomicLong(0);
        AtomicLong u2c = new AtomicLong(0);
        Future<?> f1 = executor.submit(() -> {
            try {
                c2u.set(pump(clientIn, upstream.getOutputStream()));
                try {
                    upstream.shutdownOutput();
                } catch (IOException ignored) {
                }
            } catch (IOException ignored) {
            }
        });
        try {
            u2c.set(pump(upstream.getInputStream(), clientOut));
            try {
                client.shutdownOutput();
            } catch (IOException ignored) {
            }
        } catch (IOException ignored) {
        } finally {
            f1.cancel(true);
        }
        return new long[]{c2u.get(), u2c.get()};
    }

    private static long pump(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[16384];
        long total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            out.write(buf, 0, n);
            out.flush();
            total += n;
        }
        return total;
    }

    private static String rewriteHeadersForHttpProxy(
            String method,
            String target,
            String httpVersion,
            String rawHeaderBlock,
            String proxyAuthHeader,
            String acceptLangOverride
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append(method).append(' ').append(target).append(' ').append(httpVersion).append("\r\n");
        String[] lines = rawHeaderBlock.split("\r\n");
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            if (line.isEmpty()) continue;
            int colon = line.indexOf(':');
            if (colon <= 0) continue;
            String lower = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            if ("proxy-authorization".equals(lower) || "proxy-connection".equals(lower) || "connection".equals(lower)) {
                continue;
            }
            if (acceptLangOverride != null && "accept-language".equals(lower)) {
                continue;
            }
            sb.append(line).append("\r\n");
        }
        if (proxyAuthHeader != null) {
            sb.append("Proxy-Authorization: ").append(proxyAuthHeader).append("\r\n");
        }
        if (acceptLangOverride != null) {
            sb.append("Accept-Language: ").append(acceptLangOverride).append("\r\n");
        }
        sb.append("Proxy-Connection: close\r\n");
        sb.append("Connection: close\r\n\r\n");
        return sb.toString();
    }

    private static String rewriteHeadersForOrigin(
            String method,
            String originPath,
            String httpVersion,
            String rawHeaderBlock,
            String acceptLangOverride
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append(method).append(' ').append(originPath).append(' ').append(httpVersion).append("\r\n");
        String[] lines = rawHeaderBlock.split("\r\n");
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            if (line.isEmpty()) continue;
            int colon = line.indexOf(':');
            if (colon <= 0) continue;
            String lower = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            if (lower.startsWith("proxy-") || "connection".equals(lower)) {
                continue;
            }
            if (acceptLangOverride != null && "accept-language".equals(lower)) {
                continue;
            }
            sb.append(line).append("\r\n");
        }
        if (acceptLangOverride != null) {
            sb.append("Accept-Language: ").append(acceptLangOverride).append("\r\n");
        }
        sb.append("Connection: close\r\n\r\n");
        return sb.toString();
    }

    private void recordBridgeLog(
            String method,
            String targetPath,
            String upstreamUrl,
            String routeName,
            int status,
            long durationMs,
            int reqBytes,
            int resBytes,
            String error
    ) {
        if (logHub == null) return;
        TrafficEntry entry = new TrafficEntry(
                logHub.nextId(),
                Instant.now().toString(),
                method,
                targetPath,
                "",
                upstreamUrl,
                "__bridge__",
                routeName,
                status,
                durationMs,
                reqBytes,
                resBytes,
                Map.of("Bridge-Port", List.of("127.0.0.1:" + boundPort)),
                Map.of("Kill-Switch", List.of(String.valueOf(settings.killSwitch))),
                "",
                error == null ? ("Tunnel transferred " + reqBytes + "B up / " + resBytes + "B down") : error,
                false,
                "127.0.0.1",
                error
        );
        logHub.record(entry);
    }

    private static void sendSimpleError(OutputStream out, int code, String reason, String body) {
        try {
            byte[] bodyBytes = (body == null ? reason : body).getBytes(StandardCharsets.UTF_8);
            String resp = "HTTP/1.1 " + code + " " + reason + "\r\n"
                    + "Content-Type: text/plain; charset=utf-8\r\n"
                    + "Content-Length: " + bodyBytes.length + "\r\n"
                    + "Connection: close\r\n\r\n";
            out.write(resp.getBytes(StandardCharsets.ISO_8859_1));
            out.write(bodyBytes);
            out.flush();
        } catch (IOException ignored) {
        }
    }

    private record HostPort(String host, int port) {
    }

    private static HostPort parseAuthority(String authority, int defaultPort) {
        if (authority == null || authority.isBlank()) return null;
        String s = authority.trim();
        if (s.startsWith("[")) {
            int close = s.indexOf(']');
            if (close < 0) return null;
            String h = s.substring(1, close);
            int p = defaultPort;
            if (close + 1 < s.length() && s.charAt(close + 1) == ':') {
                p = Integer.parseInt(s.substring(close + 2));
            }
            return new HostPort(h, p);
        }
        int colon = s.lastIndexOf(':');
        if (colon > 0) {
            try {
                return new HostPort(s.substring(0, colon), Integer.parseInt(s.substring(colon + 1)));
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return new HostPort(s, defaultPort);
    }

    private static boolean isLoopbackHost(String host) {
        if (host == null || host.isBlank()) return false;
        String h = host.trim().toLowerCase(Locale.ROOT);
        if (h.startsWith("[") && h.endsWith("]")) {
            h = h.substring(1, h.length() - 1);
        }
        return "localhost".equals(h) || "127.0.0.1".equals(h) || "::1".equals(h) || h.startsWith("127.");
    }

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000L;
    }
}
