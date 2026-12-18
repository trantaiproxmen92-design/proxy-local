package com.proxylocal.bridge;

import com.proxylocal.json.JsonCodec;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Persisted result of the most recent GeoIP + RDAP + Cloudflare Edge probe for a ProxyProfile.
 * Stored in config/proxy-profiles.json so the dashboard can immediately show proxy health,
 * RDAP mismatches, Gatekeeper verdicts, and standby failover candidates even when offline.
 */
public final class ProxyScanSnapshot {
    public final boolean ok;
    public final String checkedAt;
    public final String detectedProtocol;
    public final long latencyMs;
    public final String ip;
    public final String country;
    public final String countryCode;
    public final String region;
    public final String city;
    public final String timezone;
    public final String isp;
    public final String asn;
    public final String ipType;
    public final String riskLevel;
    public final List<String> riskFlags;
    public final String riskSummary;
    public final String rdapCountry;
    public final String rdapOrg;
    public final String edgeCountry;
    public final String error;

    public ProxyScanSnapshot(
            boolean ok,
            String checkedAt,
            String detectedProtocol,
            long latencyMs,
            String ip,
            String country,
            String countryCode,
            String region,
            String city,
            String timezone,
            String isp,
            String asn,
            String ipType,
            String riskLevel,
            List<String> riskFlags,
            String riskSummary,
            String rdapCountry,
            String rdapOrg,
            String edgeCountry,
            String error
    ) {
        this.ok = ok;
        this.checkedAt = (checkedAt == null || checkedAt.isBlank()) ? Instant.now().toString() : checkedAt.trim();
        this.detectedProtocol = nonNull(detectedProtocol).toUpperCase(Locale.ROOT);
        this.latencyMs = Math.max(0L, latencyMs);
        this.ip = nonNull(ip);
        this.country = nonNull(country);
        this.countryCode = nonNull(countryCode).trim().toUpperCase(Locale.ROOT);
        this.region = nonNull(region);
        this.city = nonNull(city);
        this.timezone = nonNull(timezone);
        this.isp = nonNull(isp);
        this.asn = nonNull(asn);
        this.ipType = (ipType == null || ipType.isBlank()) ? "unknown" : ipType.trim().toLowerCase(Locale.ROOT);
        this.riskLevel = (riskLevel == null || riskLevel.isBlank()) ? (ok ? "low" : "high") : riskLevel.trim().toLowerCase(Locale.ROOT);
        this.riskFlags = riskFlags == null ? List.of() : List.copyOf(riskFlags);
        this.riskSummary = nonNull(riskSummary);
        this.rdapCountry = nonNull(rdapCountry).trim().toUpperCase(Locale.ROOT);
        this.rdapOrg = nonNull(rdapOrg);
        this.edgeCountry = nonNull(edgeCountry).trim().toUpperCase(Locale.ROOT);
        this.error = nonNull(error);
    }

    public static ProxyScanSnapshot fromOutcome(GeoIpResolver.ResolveOutcome outcome) {
        if (outcome == null || outcome.geoProfile() == null) {
            return fromError("Không lấy được hồ sơ GeoIP", 0L);
        }
        GeoProfile g = outcome.geoProfile();
        return new ProxyScanSnapshot(
                true,
                g.getResolvedAt().isBlank() ? Instant.now().toString() : g.getResolvedAt(),
                outcome.detectedProtocol(),
                outcome.latencyMs(),
                g.getIp(),
                g.getCountry(),
                g.getCountryCode(),
                g.getRegion(),
                g.getCity(),
                g.getTimezone(),
                g.getIsp(),
                g.getAsn(),
                g.getIpType(),
                g.getRiskLevel(),
                g.getRiskFlags(),
                g.getRiskSummary(),
                g.getRdapCountry(),
                g.getRdapOrg(),
                g.getEdgeCountry(),
                ""
        );
    }

    public static ProxyScanSnapshot fromError(String errorMessage, long latencyMs) {
        return new ProxyScanSnapshot(
                false,
                Instant.now().toString(),
                "",
                latencyMs,
                "", "", "", "", "", "", "", "",
                "unknown", "high", List.of("proxy_dead"),
                "Proxy không kết nối được",
                "", "", "",
                errorMessage == null ? "Proxy unreachable" : errorMessage
        );
    }

    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("ok", ok);
        map.put("checkedAt", checkedAt);
        map.put("detectedProtocol", detectedProtocol);
        map.put("latencyMs", latencyMs);
        map.put("ip", ip);
        map.put("country", country);
        map.put("countryCode", countryCode);
        map.put("region", region);
        map.put("city", city);
        map.put("timezone", timezone);
        map.put("isp", isp);
        map.put("asn", asn);
        map.put("ipType", ipType);
        map.put("riskLevel", riskLevel);
        map.put("riskFlags", riskFlags);
        map.put("riskSummary", riskSummary);
        map.put("rdapCountry", rdapCountry);
        map.put("rdapOrg", rdapOrg);
        map.put("edgeCountry", edgeCountry);
        map.put("error", error);
        return map;
    }

    public static ProxyScanSnapshot fromMap(Map<String, Object> map) {
        if (map == null || map.isEmpty()) {
            return null;
        }
        List<String> flags = new ArrayList<>();
        Object rawFlags = map.get("riskFlags");
        if (rawFlags instanceof List<?> list) {
            for (Object item : list) {
                if (item != null) {
                    flags.add(String.valueOf(item));
                }
            }
        }
        long latency = 0L;
        Object rawLat = map.get("latencyMs");
        if (rawLat instanceof Number n) {
            latency = n.longValue();
        }
        return new ProxyScanSnapshot(
                JsonCodec.asBoolean(map, "ok", false),
                JsonCodec.asString(map, "checkedAt", ""),
                JsonCodec.asString(map, "detectedProtocol", ""),
                latency,
                JsonCodec.asString(map, "ip", ""),
                JsonCodec.asString(map, "country", ""),
                JsonCodec.asString(map, "countryCode", ""),
                JsonCodec.asString(map, "region", ""),
                JsonCodec.asString(map, "city", ""),
                JsonCodec.asString(map, "timezone", ""),
                JsonCodec.asString(map, "isp", ""),
                JsonCodec.asString(map, "asn", ""),
                JsonCodec.asString(map, "ipType", "unknown"),
                JsonCodec.asString(map, "riskLevel", "low"),
                flags,
                JsonCodec.asString(map, "riskSummary", ""),
                JsonCodec.asString(map, "rdapCountry", ""),
                JsonCodec.asString(map, "rdapOrg", ""),
                JsonCodec.asString(map, "edgeCountry", ""),
                JsonCodec.asString(map, "error", "")
        );
    }

    private static String nonNull(String s) {
        return s == null ? "" : s;
    }
}
