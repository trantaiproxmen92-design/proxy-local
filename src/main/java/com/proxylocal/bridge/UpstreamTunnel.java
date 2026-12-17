package com.proxylocal.bridge;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * Low-level TCP tunnel connector through an authenticated upstream HTTP/HTTPS proxy
 * or SOCKS5 proxy (RFC 1928 + RFC 1929), with optional AUTO protocol detection.
 */
public final class UpstreamTunnel {

    public record TunnelResult(Socket socket, String resolvedProtocol) {
    }

    private UpstreamTunnel() {
    }

    /**
     * Opens a TCP tunnel to targetHost:targetPort strictly through the configured upstream proxy.
     */
    public static TunnelResult open(
            ProxyProfile profile,
            String targetHost,
            int targetPort,
            int connectTimeoutMs,
            int readTimeoutMs
    ) throws IOException {
        String proto = profile.getProtocol();
        if ("SOCKS5".equalsIgnoreCase(proto)) {
            Socket s = openViaSocks5(profile, targetHost, targetPort, connectTimeoutMs, readTimeoutMs);
            return new TunnelResult(s, "SOCKS5");
        }
        if ("HTTP".equalsIgnoreCase(proto)) {
            Socket s = openViaHttpConnect(profile, targetHost, targetPort, connectTimeoutMs, readTimeoutMs);
            return new TunnelResult(s, "HTTP");
        }

        // AUTO: Try HTTP CONNECT first; if protocol mismatch or failed handshake, try SOCKS5.
        IOException httpError;
        try {
            Socket s = openViaHttpConnect(profile, targetHost, targetPort, connectTimeoutMs, readTimeoutMs);
            return new TunnelResult(s, "HTTP");
        } catch (IOException e) {
            httpError = e;
        }

        try {
            Socket s = openViaSocks5(profile, targetHost, targetPort, connectTimeoutMs, readTimeoutMs);
            return new TunnelResult(s, "SOCKS5");
        } catch (IOException socksError) {
            throw new IOException("Upstream proxy failed (HTTP: " + httpError.getMessage()
                    + " | SOCKS5: " + socksError.getMessage() + ")", socksError);
        }
    }

    public static String buildBasicProxyAuthHeader(ProxyProfile profile) {
        if (!profile.hasAuth()) {
            return null;
        }
        String raw = profile.getUsername() + ":" + profile.getPassword();
        return "Basic " + Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    public static Socket openViaHttpConnect(
            ProxyProfile profile,
            String targetHost,
            int targetPort,
            int connectTimeoutMs,
            int readTimeoutMs
    ) throws IOException {
        Socket socket = new Socket();
        try {
            socket.setTcpNoDelay(true);
            socket.connect(new InetSocketAddress(profile.getHost(), profile.getPort()), connectTimeoutMs);
            socket.setSoTimeout(readTimeoutMs);

            String authority = formatAuthority(targetHost, targetPort);
            StringBuilder req = new StringBuilder();
            req.append("CONNECT ").append(authority).append(" HTTP/1.1\r\n");
            req.append("Host: ").append(authority).append("\r\n");
            req.append("Proxy-Connection: keep-alive\r\n");
            String auth = buildBasicProxyAuthHeader(profile);
            if (auth != null) {
                req.append("Proxy-Authorization: ").append(auth).append("\r\n");
            }
            req.append("\r\n");

            OutputStream out = socket.getOutputStream();
            out.write(req.toString().getBytes(StandardCharsets.ISO_8859_1));
            out.flush();

            String responseHeader = readHttpHeaderBlock(socket.getInputStream());
            if (responseHeader.isEmpty()) {
                throw new IOException("Upstream HTTP proxy closed connection without response");
            }
            int firstLineEnd = responseHeader.indexOf("\r\n");
            String statusLine = firstLineEnd > 0 ? responseHeader.substring(0, firstLineEnd) : responseHeader;
            if (!statusLine.startsWith("HTTP/")) {
                throw new IOException("Not an HTTP proxy response: " + statusLine);
            }
            String[] parts = statusLine.split(" ", 3);
            int code = parts.length >= 2 ? parseStatusCode(parts[1]) : 0;
            if (code == 407) {
                throw new IOException("Upstream proxy rejected credentials (407 Proxy Authentication Required)");
            }
            if (code < 200 || code >= 300) {
                throw new IOException("Upstream HTTP CONNECT failed: " + statusLine);
            }
            return socket;
        } catch (IOException e) {
            closeQuietly(socket);
            throw e;
        }
    }

    public static Socket openViaSocks5(
            ProxyProfile profile,
            String targetHost,
            int targetPort,
            int connectTimeoutMs,
            int readTimeoutMs
    ) throws IOException {
        Socket socket = new Socket();
        try {
            socket.setTcpNoDelay(true);
            socket.connect(new InetSocketAddress(profile.getHost(), profile.getPort()), connectTimeoutMs);
            socket.setSoTimeout(readTimeoutMs);

            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();

            // 1. Method negotiation
            if (profile.hasAuth()) {
                out.write(new byte[]{0x05, 0x02, 0x00, 0x02}); // NO_AUTH or USER/PASS
            } else {
                out.write(new byte[]{0x05, 0x01, 0x00}); // NO_AUTH
            }
            out.flush();

            byte[] methodResp = readExactly(in, 2);
            if (methodResp[0] != 0x05) {
                throw new IOException("Invalid SOCKS5 version byte: " + (methodResp[0] & 0xFF));
            }
            int chosenMethod = methodResp[1] & 0xFF;
            if (chosenMethod == 0xFF) {
                throw new IOException("SOCKS5 proxy rejected authentication methods");
            }

            // 2. Username/Password auth (RFC 1929)
            if (chosenMethod == 0x02) {
                byte[] userBytes = profile.getUsername().getBytes(StandardCharsets.UTF_8);
                byte[] passBytes = profile.getPassword().getBytes(StandardCharsets.UTF_8);
                if (userBytes.length > 255 || passBytes.length > 255) {
                    throw new IOException("SOCKS5 username/password exceeds 255 bytes");
                }
                ByteArrayOutputStream authBuf = new ByteArrayOutputStream();
                authBuf.write(0x01);
                authBuf.write(userBytes.length);
                authBuf.write(userBytes);
                authBuf.write(passBytes.length);
                authBuf.write(passBytes);
                out.write(authBuf.toByteArray());
                out.flush();

                byte[] authResp = readExactly(in, 2);
                if (authResp[1] != 0x00) {
                    throw new IOException("SOCKS5 username/password authentication failed (status=" + (authResp[1] & 0xFF) + ")");
                }
            } else if (chosenMethod != 0x00) {
                throw new IOException("Unsupported SOCKS5 auth method: " + chosenMethod);
            }

            // 3. CONNECT command using DOMAINNAME (ATYP = 0x03) so DNS resolves at proxy exit, preventing local DNS leaks!
            byte[] hostBytes = targetHost.getBytes(StandardCharsets.US_ASCII);
            if (hostBytes.length > 255) {
                throw new IOException("Target host too long for SOCKS5");
            }
            ByteArrayOutputStream req = new ByteArrayOutputStream();
            req.write(0x05); // VER
            req.write(0x01); // CMD = CONNECT
            req.write(0x00); // RSV
            req.write(0x03); // ATYP = DOMAINNAME (remote DNS resolution!)
            req.write(hostBytes.length);
            req.write(hostBytes);
            req.write((targetPort >> 8) & 0xFF);
            req.write(targetPort & 0xFF);
            out.write(req.toByteArray());
            out.flush();

            byte[] replyHead = readExactly(in, 4);
            if (replyHead[0] != 0x05) {
                throw new IOException("Invalid SOCKS5 reply version");
            }
            int rep = replyHead[1] & 0xFF;
            if (rep != 0x00) {
                throw new IOException("SOCKS5 CONNECT rejected with code 0x" + Integer.toHexString(rep));
            }
            int atyp = replyHead[3] & 0xFF;
            if (atyp == 0x01) {
                readExactly(in, 4 + 2);
            } else if (atyp == 0x04) {
                readExactly(in, 16 + 2);
            } else if (atyp == 0x03) {
                int len = in.read();
                if (len < 0) {
                    throw new IOException("Unexpected EOF reading SOCKS5 bound domain");
                }
                readExactly(in, len + 2);
            } else {
                throw new IOException("Unknown SOCKS5 ATYP: " + atyp);
            }
            return socket;
        } catch (IOException e) {
            closeQuietly(socket);
            throw e;
        }
    }

    public static String readHttpHeaderBlock(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(512);
        int state = 0; // tracks \r\n\r\n
        int b;
        int maxBytes = 65536;
        while ((b = in.read()) != -1) {
            baos.write(b);
            if (baos.size() > maxBytes) {
                throw new IOException("HTTP header block too large");
            }
            if (state == 0 && b == '\r') state = 1;
            else if (state == 1 && b == '\n') state = 2;
            else if (state == 2 && b == '\r') state = 3;
            else if (state == 3 && b == '\n') break;
            else state = (b == '\r') ? 1 : 0;
        }
        return baos.toString(StandardCharsets.ISO_8859_1);
    }

    private static byte[] readExactly(InputStream in, int length) throws IOException {
        byte[] buf = new byte[length];
        int offset = 0;
        while (offset < length) {
            int n = in.read(buf, offset, length - offset);
            if (n < 0) {
                throw new IOException("Unexpected EOF from upstream proxy");
            }
            offset += n;
        }
        return buf;
    }

    private static int parseStatusCode(String token) {
        try {
            return Integer.parseInt(token.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String formatAuthority(String host, int port) {
        if (host.contains(":") && !host.startsWith("[")) {
            return "[" + host + "]:" + port;
        }
        return host + ":" + port;
    }

    public static void closeQuietly(Socket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }
}
