package com.proxylocal.bridge;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Deterministic Proxy Screening & Activation Gatekeeper policy evaluator.
 *
 * Presets:
 * - "off"                : Never blocks activation; still computes quality score.
 * - "region_clean"       : Blocks dead proxies, VN exit IP, VN ARIN/RDAP registrant,
 *                          GeoIP != RDAP or GeoIP != Cloudflare Edge mismatch, disallowed countries,
 *                          and excessive latency. Allows clean-region Hosting (e.g. OVH US, Montreal CA).
 * - "strict_residential" : Enforces everything in "region_clean" PLUS rejects hosting/datacenter
 *                          and proxy/VPN IPs (Residential / Mobile carrier only).
 */
public final class ProxyGatekeeper {

    public static final String MODE_OFF = "off";
    public static final String MODE_REGION_CLEAN = "region_clean";
    public static final String MODE_STRICT_RESIDENTIAL = "strict_residential";
    public static final String DEFAULT_ALLOWED_COUNTRIES = "US,CA";
    public static final int DEFAULT_MAX_LATENCY_MS = 3500;

    public record GatekeeperResult(
            boolean passed,
            String mode,
            List<String> reasons,
            List<String> codes,
            int qualityScore
    ) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("passed", passed);
            m.put("mode", mode);
            m.put("reasons", reasons);
            m.put("codes", codes);
            m.put("qualityScore", qualityScore);
            return m;
        }
    }

    private ProxyGatekeeper() {
    }

    public static String normalizeMode(String raw) {
        if (raw == null || raw.isBlank()) {
            return MODE_REGION_CLEAN;
        }
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        return switch (lower) {
            case "off", "none", "disabled" -> MODE_OFF;
            case "strict", "strict_residential", "residential" -> MODE_STRICT_RESIDENTIAL;
            default -> MODE_REGION_CLEAN;
        };
    }

    public static String normalizeAllowedCountries(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        Set<String> set = parseAllowedCountries(raw);
        return String.join(",", set);
    }

    public static Set<String> parseAllowedCountries(String raw) {
        Set<String> out = new LinkedHashSet<>();
        if (raw == null || raw.isBlank()) {
            return out;
        }
        for (String token : raw.split("[,;\\s]+")) {
            String cc = token.trim().toUpperCase(Locale.ROOT);
            if (cc.length() == 2 && cc.matches("^[A-Z]{2}$")) {
                out.add(cc);
            }
        }
        return out;
    }

    public static GatekeeperResult evaluate(
            GeoProfile geo,
            long latencyMs,
            ProxyProfileStore.Settings settings
    ) {
        if (settings == null) {
            return evaluate(geo, latencyMs, MODE_REGION_CLEAN, DEFAULT_ALLOWED_COUNTRIES, DEFAULT_MAX_LATENCY_MS);
        }
        return evaluate(geo, latencyMs, settings.gatekeeperMode, settings.allowedCountries, settings.maxScanLatencyMs);
    }

    public static GatekeeperResult evaluate(
            GeoProfile geo,
            long latencyMs,
            String mode,
            String allowedCountries,
            int maxLatencyMs
    ) {
        if (geo == null) {
            return evaluateRaw(false, "", "", "", "unknown", "high", List.of("proxy_dead"), latencyMs,
                    "Không lấy được thông tin GeoIP", mode, allowedCountries, maxLatencyMs);
        }
        return evaluateRaw(
                true,
                geo.getCountryCode(),
                geo.getRdapCountry(),
                geo.getEdgeCountry(),
                geo.getIpType(),
                geo.getRiskLevel(),
                geo.getRiskFlags(),
                latencyMs,
                "",
                mode,
                allowedCountries,
                maxLatencyMs
        );
    }

    public static GatekeeperResult evaluate(
            ProxyScanSnapshot snap,
            ProxyProfileStore.Settings settings
    ) {
        if (settings == null) {
            return evaluate(snap, MODE_REGION_CLEAN, DEFAULT_ALLOWED_COUNTRIES, DEFAULT_MAX_LATENCY_MS);
        }
        return evaluate(snap, settings.gatekeeperMode, settings.allowedCountries, settings.maxScanLatencyMs);
    }

    public static GatekeeperResult evaluate(
            ProxyScanSnapshot snap,
            String mode,
            String allowedCountries,
            int maxLatencyMs
    ) {
        if (snap == null) {
            return new GatekeeperResult(false, normalizeMode(mode),
                    List.of("Chưa quét kiểm tra proxy"), List.of("unscanned"), 0);
        }
        return evaluateRaw(
                snap.ok,
                snap.countryCode,
                snap.rdapCountry,
                snap.edgeCountry,
                snap.ipType,
                snap.riskLevel,
                snap.riskFlags,
                snap.latencyMs,
                snap.error,
                mode,
                allowedCountries,
                maxLatencyMs
        );
    }

    public static boolean isRdapOrGeoVn(ProxyScanSnapshot snap) {
        if (snap == null || !snap.ok) return false;
        if ("VN".equalsIgnoreCase(snap.countryCode) || "VN".equalsIgnoreCase(snap.rdapCountry) || "VN".equalsIgnoreCase(snap.edgeCountry)) {
            return true;
        }
        return snap.riskFlags != null && snap.riskFlags.contains("rdap_vn_registrant");
    }

    private static GatekeeperResult evaluateRaw(
            boolean ok,
            String countryCode,
            String rdapCountry,
            String edgeCountry,
            String ipType,
            String riskLevel,
            List<String> riskFlags,
            long latencyMs,
            String errorMsg,
            String rawMode,
            String allowedCountriesRaw,
            int maxLatencyMs
    ) {
        String mode = normalizeMode(rawMode);
        String geoCc = countryCode == null ? "" : countryCode.trim().toUpperCase(Locale.ROOT);
        String rdapCc = rdapCountry == null ? "" : rdapCountry.trim().toUpperCase(Locale.ROOT);
        String edgeCc = edgeCountry == null ? "" : edgeCountry.trim().toUpperCase(Locale.ROOT);
        String type = ipType == null ? "unknown" : ipType.trim().toLowerCase(Locale.ROOT);
        String risk = riskLevel == null ? "low" : riskLevel.trim().toLowerCase(Locale.ROOT);
        List<String> flags = riskFlags == null ? List.of() : riskFlags;

        int score = computeQualityScore(ok, geoCc, rdapCc, edgeCc, type, flags, latencyMs);

        if (!ok) {
            String msg = (errorMsg == null || errorMsg.isBlank()) ? "Proxy không kết nối được (Die)" : ("Proxy Die: " + errorMsg);
            return new GatekeeperResult(false, mode, List.of(msg), List.of("proxy_dead"), 0);
        }

        if (MODE_OFF.equals(mode)) {
            return new GatekeeperResult(true, mode, List.of(), List.of(), score);
        }

        List<String> reasons = new ArrayList<>();
        List<String> codes = new ArrayList<>();
        Set<String> allowed = parseAllowedCountries(allowedCountriesRaw);

        // 1. Block VN directly or via RDAP/Edge unless explicitly whitelisted in allowedCountries
        boolean vnAllowedExplicitly = allowed.contains("VN");
        if (!vnAllowedExplicitly && "VN".equals(geoCc)) {
            codes.add("country_vn");
            reasons.add("IP thoát đang báo quốc gia Việt Nam (VN)");
        }
        if (!vnAllowedExplicitly && ("VN".equals(rdapCc) || flags.contains("rdap_vn_registrant"))) {
            codes.add("rdap_vn");
            reasons.add("ARIN/RDAP đăng ký chủ sở hữu dải IP tại Việt Nam (RDAP=VN)");
        }
        if (!vnAllowedExplicitly && "VN".equals(edgeCc)) {
            codes.add("edge_vn");
            reasons.add("Cloudflare Edge định vị IP tại Việt Nam (CF Edge=VN)");
        }

        // 2. Block GeoIP vs RDAP mismatch (even if non-VN)
        boolean rdapMismatch = (!geoCc.isBlank() && !rdapCc.isBlank() && !geoCc.equals(rdapCc))
                || flags.contains("rdap_country_mismatch");
        if (rdapMismatch && !codes.contains("rdap_vn")) {
            codes.add("rdap_mismatch");
            reasons.add("Lệch quốc gia GeoIP (" + geoCc + ") ≠ RDAP/WHOIS (" + (rdapCc.isBlank() ? "?" : rdapCc) + ")");
        }

        // 3. Block GeoIP vs Cloudflare Edge mismatch
        boolean edgeMismatch = (!geoCc.isBlank() && !edgeCc.isBlank() && !geoCc.equals(edgeCc))
                || flags.contains("edge_country_mismatch");
        if (edgeMismatch && !codes.contains("edge_vn")) {
            codes.add("edge_mismatch");
            reasons.add("Lệch quốc gia GeoIP (" + geoCc + ") ≠ Cloudflare Edge (" + (edgeCc.isBlank() ? "?" : edgeCc) + ")");
        }

        // 4. Allowed countries filter (if non-empty)
        if (!allowed.isEmpty() && (geoCc.isBlank() || !allowed.contains(geoCc))) {
            codes.add("country_not_allowed");
            reasons.add("Quốc gia " + (geoCc.isBlank() ? "N/A" : geoCc) + " nằm ngoài danh sách cho phép (" + String.join(", ", allowed) + ")");
        }

        // 5. Latency cap (if > 0)
        if (maxLatencyMs > 0 && latencyMs > maxLatencyMs) {
            codes.add("high_latency");
            reasons.add("Latency " + latencyMs + "ms vượt ngưỡng tối đa " + maxLatencyMs + "ms");
        }

        // 6. Strict Residential preset checks
        if (MODE_STRICT_RESIDENTIAL.equals(mode)) {
            if ("hosting".equals(type) || flags.contains("hosting_dc")) {
                codes.add("hosting_blocked");
                reasons.add("IP Datacenter / Hosting (bị chặn ở chế độ Siêu sạch Tạo Nick)");
            }
            if ("proxy".equals(type) || flags.contains("proxy_vpn")) {
                codes.add("proxy_blocked");
                reasons.add("IP bị gắn cờ Proxy / VPN (bị chặn ở chế độ Siêu sạch Tạo Nick)");
            }
            if ("high".equals(risk) && !codes.contains("hosting_blocked") && !codes.contains("proxy_blocked")
                    && !codes.contains("rdap_vn") && !codes.contains("rdap_mismatch") && !codes.contains("edge_mismatch")) {
                codes.add("high_risk");
                reasons.add("IP bị đánh giá rủi ro cao");
            }
        }

        return new GatekeeperResult(reasons.isEmpty(), mode, List.copyOf(reasons), List.copyOf(codes), score);
    }

    private static int computeQualityScore(
            boolean ok,
            String geoCc,
            String rdapCc,
            String edgeCc,
            String ipType,
            List<String> flags,
            long latencyMs
    ) {
        if (!ok) return 0;
        int score = 100;
        if ("mobile".equals(ipType)) {
            score += 0;
        } else if ("residential".equals(ipType)) {
            score -= 2;
        } else if ("hosting".equals(ipType)) {
            score -= 20;
        } else if ("proxy".equals(ipType)) {
            score -= 35;
        } else {
            score -= 12;
        }
        if ("VN".equals(geoCc) || "VN".equals(rdapCc) || flags.contains("rdap_vn_registrant")) {
            score -= 60;
        }
        if ((!geoCc.isBlank() && !rdapCc.isBlank() && !geoCc.equals(rdapCc)) || flags.contains("rdap_country_mismatch")) {
            score -= 40;
        }
        if ((!geoCc.isBlank() && !edgeCc.isBlank() && !geoCc.equals(edgeCc)) || flags.contains("edge_country_mismatch")) {
            score -= 30;
        }
        int latPenalty = (int) Math.min(25L, Math.max(0L, latencyMs) / 200L);
        score -= latPenalty;
        return Math.max(1, Math.min(100, score));
    }
}
