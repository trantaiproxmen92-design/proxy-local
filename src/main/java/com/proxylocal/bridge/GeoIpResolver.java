package com.proxylocal.bridge;

import com.proxylocal.json.JsonCodec;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Locale;
import java.util.Map;

/**
 * Resolves exit IP, city, country, timezone, GPS coordinates, and matching browser locale
 * strictly THROUGH the configured upstream proxy (never using the host's direct internet).
 */
public final class GeoIpResolver {

    public record ResolveOutcome(GeoProfile geoProfile, String detectedProtocol, long latencyMs) {
    }

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int READ_TIMEOUT_MS = 12_000;

    private GeoIpResolver() {
    }

    public static ResolveOutcome resolveThroughProxy(ProxyProfile profile) throws IOException {
        long start = System.nanoTime();
        StringBuilder errors = new StringBuilder();

        // Provider 1: ipwho.is (HTTPS, clean JSON, includes timezone & coordinates)
        try {
            HttpFetchResult res = fetchThroughProxy(profile, "https", "ipwho.is", 443, "/");
            Map<String, Object> json = JsonCodec.parseObject(res.body());
            if (Boolean.TRUE.equals(json.get("success"))) {
                GeoProfile geo = parseIpWhoIs(json);
                return new ResolveOutcome(geo, res.detectedProtocol(), elapsedMs(start));
            }
            errors.append("ipwho.is: ").append(json.get("message")).append("; ");
        } catch (Exception e) {
            errors.append("ipwho.is: ").append(e.getMessage()).append("; ");
        }

        // Provider 2: ip-api.com (HTTP, fast, reliable fallback)
        try {
            HttpFetchResult res = fetchThroughProxy(profile, "http", "ip-api.com", 80,
                    "/json/?fields=status,message,country,countryCode,regionName,city,lat,lon,timezone,offset,isp,query");
            Map<String, Object> json = JsonCodec.parseObject(res.body());
            if ("success".equalsIgnoreCase(JsonCodec.asString(json, "status", ""))) {
                GeoProfile geo = parseIpApiCom(json);
                return new ResolveOutcome(geo, res.detectedProtocol(), elapsedMs(start));
            }
            errors.append("ip-api.com: ").append(json.get("message")).append("; ");
        } catch (Exception e) {
            errors.append("ip-api.com: ").append(e.getMessage()).append("; ");
        }

        // Provider 3: ipapi.co (HTTPS fallback)
        try {
            HttpFetchResult res = fetchThroughProxy(profile, "https", "ipapi.co", 443, "/json/");
            Map<String, Object> json = JsonCodec.parseObject(res.body());
            if (!Boolean.TRUE.equals(json.get("error")) && !JsonCodec.asString(json, "ip", "").isBlank()) {
                GeoProfile geo = parseIpApiCo(json);
                return new ResolveOutcome(geo, res.detectedProtocol(), elapsedMs(start));
            }
            errors.append("ipapi.co: ").append(json.get("reason")).append("; ");
        } catch (Exception e) {
            errors.append("ipapi.co: ").append(e.getMessage()).append("; ");
        }

        throw new IOException("Không thể kết nối hoặc tra cứu GeoIP qua proxy "
                + profile.getHost() + ":" + profile.getPort() + " (" + errors + ")");
    }

    @SuppressWarnings("unchecked")
    private static GeoProfile parseIpWhoIs(Map<String, Object> json) {
        String ip = JsonCodec.asString(json, "ip", "");
        String country = JsonCodec.asString(json, "country", "");
        String countryCode = JsonCodec.asString(json, "country_code", "US");
        String region = JsonCodec.asString(json, "region", "");
        String city = JsonCodec.asString(json, "city", "");
        double rawLat = asDouble(json.get("latitude"), 0.0);
        double rawLon = asDouble(json.get("longitude"), 0.0);

        String timezone = "UTC";
        int offsetSec = 0;
        if (json.get("timezone") instanceof Map<?, ?> tzMap) {
            Map<String, Object> tz = (Map<String, Object>) tzMap;
            timezone = JsonCodec.asString(tz, "id", "UTC");
            offsetSec = JsonCodec.asInt(tz, "offset", computeOffsetSeconds(timezone));
        } else {
            offsetSec = computeOffsetSeconds(timezone);
        }

        String isp = "";
        if (json.get("connection") instanceof Map<?, ?> connMap) {
            Map<String, Object> conn = (Map<String, Object>) connMap;
            isp = JsonCodec.asString(conn, "isp", JsonCodec.asString(conn, "org", ""));
        }

        return buildGeoProfile(ip, country, countryCode, region, city, isp, timezone, offsetSec, rawLat, rawLon, "ipwho.is");
    }

    private static GeoProfile parseIpApiCom(Map<String, Object> json) {
        String ip = JsonCodec.asString(json, "query", "");
        String country = JsonCodec.asString(json, "country", "");
        String countryCode = JsonCodec.asString(json, "countryCode", "US");
        String region = JsonCodec.asString(json, "regionName", "");
        String city = JsonCodec.asString(json, "city", "");
        String isp = JsonCodec.asString(json, "isp", "");
        String timezone = JsonCodec.asString(json, "timezone", "UTC");
        int offsetSec = JsonCodec.asInt(json, "offset", computeOffsetSeconds(timezone));
        double rawLat = asDouble(json.get("lat"), 0.0);
        double rawLon = asDouble(json.get("lon"), 0.0);

        return buildGeoProfile(ip, country, countryCode, region, city, isp, timezone, offsetSec, rawLat, rawLon, "ip-api.com");
    }

    private static GeoProfile parseIpApiCo(Map<String, Object> json) {
        String ip = JsonCodec.asString(json, "ip", "");
        String country = JsonCodec.asString(json, "country_name", "");
        String countryCode = JsonCodec.asString(json, "country_code", "US");
        String region = JsonCodec.asString(json, "region", "");
        String city = JsonCodec.asString(json, "city", "");
        String isp = JsonCodec.asString(json, "org", "");
        String timezone = JsonCodec.asString(json, "timezone", "UTC");
        int offsetSec = computeOffsetSeconds(timezone);
        double rawLat = asDouble(json.get("latitude"), 0.0);
        double rawLon = asDouble(json.get("longitude"), 0.0);

        return buildGeoProfile(ip, country, countryCode, region, city, isp, timezone, offsetSec, rawLat, rawLon, "ipapi.co");
    }

    private static GeoProfile buildGeoProfile(
            String ip,
            String country,
            String countryCode,
            String region,
            String city,
            String isp,
            String timezone,
            int offsetSec,
            double rawLat,
            double rawLon,
            String provider
    ) {
        // Add subtle realistic jitter (~150m to 400m) around the city coordinates
        double distanceMeters = 150.0 + RANDOM.nextDouble() * 250.0;
        double bearingRad = RANDOM.nextDouble() * 2.0 * Math.PI;
        double deltaLat = (distanceMeters * Math.cos(bearingRad)) / 111_320.0;
        double cosLat = Math.max(0.1, Math.cos(Math.toRadians(rawLat)));
        double deltaLon = (distanceMeters * Math.sin(bearingRad)) / (111_320.0 * cosLat);

        double jitterLat = roundCoord(rawLat + deltaLat);
        double jitterLon = roundCoord(rawLon + deltaLon);
        double accuracy = Math.round((18.0 + RANDOM.nextDouble() * 35.0) * 10.0) / 10.0;

        LocaleMapper.LocaleSpec localeSpec = LocaleMapper.forCountry(countryCode);
        int resolvedOffset = offsetSec != 0 ? offsetSec : computeOffsetSeconds(timezone);

        return new GeoProfile(
                ip,
                country,
                countryCode,
                region,
                city,
                isp,
                timezone,
                resolvedOffset,
                jitterLat,
                jitterLon,
                rawLat,
                rawLon,
                accuracy,
                localeSpec.primaryLocale(),
                localeSpec.languages(),
                localeSpec.acceptLanguage(),
                provider,
                Instant.now().toString(),
                false
        );
    }

    private record HttpFetchResult(String body, String detectedProtocol) {
    }

    private static HttpFetchResult fetchThroughProxy(
            ProxyProfile profile,
            String scheme,
            String host,
            int port,
            String path
    ) throws IOException {
        UpstreamTunnel.TunnelResult tunnel = UpstreamTunnel.open(
                profile, host, port, CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS);
        Socket rawSocket = tunnel.socket();
        Socket ioSocket = rawSocket;
        try {
            if ("https".equalsIgnoreCase(scheme)) {
                SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
                SSLSocket ssl = (SSLSocket) factory.createSocket(rawSocket, host, port, true);
                ssl.setSoTimeout(READ_TIMEOUT_MS);
                ssl.startHandshake();
                ioSocket = ssl;
            }

            String req = "GET " + path + " HTTP/1.1\r\n"
                    + "Host: " + host + "\r\n"
                    + "User-Agent: Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/130.0.0.0 Safari/537.36\r\n"
                    + "Accept: application/json\r\n"
                    + "Accept-Encoding: identity\r\n"
                    + "Connection: close\r\n\r\n";

            OutputStream out = ioSocket.getOutputStream();
            out.write(req.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();

            InputStream in = ioSocket.getInputStream();
            String headerBlock = UpstreamTunnel.readHttpHeaderBlock(in);
            if (headerBlock.isEmpty()) {
                throw new IOException("Empty HTTP response from " + host);
            }
            String[] lines = headerBlock.split("\r\n");
            String statusLine = lines[0];
            String[] parts = statusLine.split(" ", 3);
            int status = parts.length >= 2 ? Integer.parseInt(parts[1]) : 0;
            if (status < 200 || status >= 300) {
                throw new IOException("HTTP " + status + " from " + host);
            }

            boolean chunked = false;
            int contentLength = -1;
            for (int i = 1; i < lines.length; i++) {
                int colon = lines[i].indexOf(':');
                if (colon > 0) {
                    String k = lines[i].substring(0, colon).trim().toLowerCase(Locale.ROOT);
                    String v = lines[i].substring(colon + 1).trim().toLowerCase(Locale.ROOT);
                    if ("transfer-encoding".equals(k) && v.contains("chunked")) {
                        chunked = true;
                    } else if ("content-length".equals(k)) {
                        try {
                            contentLength = Integer.parseInt(v);
                        } catch (NumberFormatException ignored) {
                        }
                    }
                }
            }

            byte[] bodyBytes = chunked ? readChunked(in) : readBody(in, contentLength);
            return new HttpFetchResult(new String(bodyBytes, StandardCharsets.UTF_8), tunnel.resolvedProtocol());
        } finally {
            UpstreamTunnel.closeQuietly(ioSocket);
            UpstreamTunnel.closeQuietly(rawSocket);
        }
    }

    private static byte[] readBody(InputStream in, int contentLength) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        if (contentLength >= 0) {
            int remaining = contentLength;
            while (remaining > 0) {
                int n = in.read(buf, 0, Math.min(buf.length, remaining));
                if (n < 0) break;
                baos.write(buf, 0, n);
                remaining -= n;
            }
        } else {
            int n;
            while ((n = in.read(buf)) != -1) {
                baos.write(buf, 0, n);
            }
        }
        return baos.toByteArray();
    }

    private static byte[] readChunked(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while (true) {
            String sizeLine = readLine(in);
            if (sizeLine == null) break;
            int semi = sizeLine.indexOf(';');
            String hex = (semi >= 0 ? sizeLine.substring(0, semi) : sizeLine).trim();
            if (hex.isEmpty()) continue;
            int size = Integer.parseInt(hex, 16);
            if (size == 0) break;
            byte[] chunk = new byte[size];
            int off = 0;
            while (off < size) {
                int n = in.read(chunk, off, size - off);
                if (n < 0) throw new IOException("Unexpected EOF in chunked body");
                off += n;
            }
            out.write(chunk);
            readLine(in); // consume trailing CRLF
        }
        return out.toByteArray();
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(64);
        int prev = -1;
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') {
                byte[] arr = baos.toByteArray();
                int len = (prev == '\r' && arr.length > 0) ? arr.length - 1 : arr.length;
                return new String(arr, 0, len, StandardCharsets.ISO_8859_1);
            }
            baos.write(b);
            prev = b;
        }
        return baos.size() == 0 ? null : baos.toString(StandardCharsets.ISO_8859_1);
    }

    private static int computeOffsetSeconds(String timezoneId) {
        try {
            return ZoneId.of(timezoneId).getRules().getOffset(Instant.now()).getTotalSeconds();
        } catch (Exception e) {
            return 0;
        }
    }

    private static double roundCoord(double val) {
        return Math.round(val * 1_000_000.0) / 1_000_000.0;
    }

    private static double asDouble(Object val, double def) {
        if (val instanceof Number n) return n.doubleValue();
        if (val instanceof String s) {
            try {
                return Double.parseDouble(s.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        return def;
    }

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000L;
    }
}
