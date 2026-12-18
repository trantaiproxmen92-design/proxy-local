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
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Resolves exit IP, city, country, timezone, GPS coordinates, IP reputation/risk metadata
 * (ASN, org, residential/mobile/hosting/proxy classification, ARIN/RIR RDAP registrant country,
 * and Cloudflare edge country cross-check), and matching browser locale
 * strictly THROUGH the configured upstream proxy (never using the host's direct internet).
 */
public final class GeoIpResolver {

    public record ResolveOutcome(GeoProfile geoProfile, String detectedProtocol, long latencyMs) {
    }

    public record IpRiskAssessment(String ipType, String riskLevel, List<String> flags, String summary) {
    }

    public record RdapInfo(String countryCode, String registrantSummary) {
    }

    private record EnrichmentBundle(Map<String, Object> ipApi, RdapInfo rdap, String edgeCountry) {
    }

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int READ_TIMEOUT_MS = 12_000;
    private static final int RISK_ENRICH_TIMEOUT_MS = 3_500;
    private static final AtomicInteger ENRICH_THREAD_SEQ = new AtomicInteger(0);
    private static final ExecutorService ENRICH_POOL = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "geo-enrich-" + ENRICH_THREAD_SEQ.incrementAndGet());
        t.setDaemon(true);
        return t;
    });
    private static final List<String> HOSTING_KEYWORDS = List.of(
            "digitalocean", "amazon", "aws", "google cloud", "microsoft azure", "hetzner",
            "ovh", "linode", "akamai", "vultr", "choopa", "contabo", "datacamp", "m247",
            "ddps", "hosting", "datacenter", "data center", "vps", "cloud", "server",
            "leaseweb", "cogent", "psychz", "sharktech", "tzulo", "colocrossing",
            "packethub", "quadranet", "zenlayer", "alibaba", "tencent", "oracle",
            "cloudflare", "fastly", "scaleway", "kamatera", "ionos", "rackspace", "serverius"
    );
    private static final List<String> PROXY_VPN_KEYWORDS = List.of(
            "vpn", "proxy", "tor exit", "anonymizer", "nordvpn", "expressvpn", "surfshark",
            "mullvad", "proton", "private internet access"
    );

    private GeoIpResolver() {
    }

    public static ResolveOutcome resolveThroughProxy(ProxyProfile profile) throws IOException {
        return resolveThroughProxy(profile, CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS);
    }

    public static ResolveOutcome resolveThroughProxy(
            ProxyProfile profile,
            int connectTimeoutMs,
            int readTimeoutMs
    ) throws IOException {
        long start = System.nanoTime();
        StringBuilder errors = new StringBuilder();
        int connMs = connectTimeoutMs > 0 ? connectTimeoutMs : CONNECT_TIMEOUT_MS;
        int readMs = readTimeoutMs > 0 ? readTimeoutMs : READ_TIMEOUT_MS;
        int enrichMs = Math.min(RISK_ENRICH_TIMEOUT_MS, Math.max(2_000, readMs / 2));

        // Provider 1: ipwho.is (HTTPS, clean JSON, includes timezone, coordinates & connection ASN/org)
        try {
            HttpFetchResult res = fetchThroughProxy(profile, "https", "ipwho.is", 443, "/", connMs, readMs);
            long primaryLatencyMs = elapsedMs(start);
            Map<String, Object> json = JsonCodec.parseObject(res.body());
            if (Boolean.TRUE.equals(json.get("success"))) {
                String exitIp = JsonCodec.asString(json, "ip", "");
                ProxyProfile resolvedProtoProfile = profile.withProtocol(res.detectedProtocol());
                EnrichmentBundle enrich = fetchParallelEnrichment(resolvedProtoProfile, exitIp, true, enrichMs);
                GeoProfile geo = parseIpWhoIs(json, enrich);
                return new ResolveOutcome(geo, res.detectedProtocol(), primaryLatencyMs);
            }
            errors.append("ipwho.is: ").append(json.get("message")).append("; ");
        } catch (Exception e) {
            errors.append("ipwho.is: ").append(e.getMessage()).append("; ");
        }

        // Provider 2: ip-api.com (HTTP, fast, includes mobile/proxy/hosting/as/org)
        try {
            long p2Start = System.nanoTime();
            HttpFetchResult res = fetchThroughProxy(profile, "http", "ip-api.com", 80,
                    "/json/?fields=status,message,country,countryCode,regionName,city,lat,lon,timezone,offset,isp,org,as,mobile,proxy,hosting,query",
                    connMs, readMs);
            long primaryLatencyMs = elapsedMs(p2Start);
            Map<String, Object> json = JsonCodec.parseObject(res.body());
            if ("success".equalsIgnoreCase(JsonCodec.asString(json, "status", ""))) {
                String exitIp = JsonCodec.asString(json, "query", "");
                ProxyProfile resolvedProtoProfile = profile.withProtocol(res.detectedProtocol());
                EnrichmentBundle enrich = fetchParallelEnrichment(resolvedProtoProfile, exitIp, false, enrichMs);
                GeoProfile geo = parseIpApiCom(json, enrich);
                return new ResolveOutcome(geo, res.detectedProtocol(), primaryLatencyMs);
            }
            errors.append("ip-api.com: ").append(json.get("message")).append("; ");
        } catch (Exception e) {
            errors.append("ip-api.com: ").append(e.getMessage()).append("; ");
        }

        // Provider 3: ipapi.co (HTTPS fallback)
        try {
            long p3Start = System.nanoTime();
            HttpFetchResult res = fetchThroughProxy(profile, "https", "ipapi.co", 443, "/json/", connMs, readMs);
            long primaryLatencyMs = elapsedMs(p3Start);
            Map<String, Object> json = JsonCodec.parseObject(res.body());
            if (!Boolean.TRUE.equals(json.get("error")) && !JsonCodec.asString(json, "ip", "").isBlank()) {
                String exitIp = JsonCodec.asString(json, "ip", "");
                ProxyProfile resolvedProtoProfile = profile.withProtocol(res.detectedProtocol());
                EnrichmentBundle enrich = fetchParallelEnrichment(resolvedProtoProfile, exitIp, true, enrichMs);
                GeoProfile geo = parseIpApiCo(json, enrich);
                return new ResolveOutcome(geo, res.detectedProtocol(), primaryLatencyMs);
            }
            errors.append("ipapi.co: ").append(json.get("reason")).append("; ");
        } catch (Exception e) {
            errors.append("ipapi.co: ").append(e.getMessage()).append("; ");
        }

        throw new IOException("Không thể kết nối hoặc tra cứu GeoIP qua proxy "
                + profile.getHost() + ":" + profile.getPort() + " (" + errors + ")");
    }

    private static EnrichmentBundle fetchParallelEnrichment(ProxyProfile profile, String exitIp, boolean includeIpApi, int enrichTimeoutMs) {
        CompletableFuture<Map<String, Object>> ipApiFut = includeIpApi
                ? CompletableFuture.supplyAsync(() -> fetchIpApiRiskBestEffort(profile, enrichTimeoutMs), ENRICH_POOL)
                : CompletableFuture.completedFuture(null);
        CompletableFuture<RdapInfo> rdapFut = CompletableFuture.supplyAsync(() -> fetchRdapBestEffort(profile, exitIp, enrichTimeoutMs), ENRICH_POOL);
        CompletableFuture<String> edgeFut = CompletableFuture.supplyAsync(() -> fetchCloudflareLocBestEffort(profile, enrichTimeoutMs), ENRICH_POOL);

        Map<String, Object> ipApi = null;
        RdapInfo rdap = new RdapInfo("", "");
        String edge = "";
        try {
            ipApi = ipApiFut.get(enrichTimeoutMs + 500L, TimeUnit.MILLISECONDS);
        } catch (Exception ignored) {
        }
        try {
            RdapInfo r = rdapFut.get(enrichTimeoutMs + 500L, TimeUnit.MILLISECONDS);
            if (r != null) rdap = r;
        } catch (Exception ignored) {
        }
        try {
            String e = edgeFut.get(enrichTimeoutMs + 500L, TimeUnit.MILLISECONDS);
            if (e != null) edge = e;
        } catch (Exception ignored) {
        }
        return new EnrichmentBundle(ipApi, rdap, edge);
    }

    private static Map<String, Object> fetchIpApiRiskBestEffort(ProxyProfile profile, int timeoutMs) {
        try {
            HttpFetchResult res = fetchThroughProxy(
                    profile, "http", "ip-api.com", 80,
                    "/json/?fields=status,mobile,proxy,hosting,as,org,isp",
                    timeoutMs, timeoutMs);
            Map<String, Object> json = JsonCodec.parseObject(res.body());
            if ("success".equalsIgnoreCase(JsonCodec.asString(json, "status", ""))) {
                return json;
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static String fetchCloudflareLocBestEffort(ProxyProfile profile, int timeoutMs) {
        try {
            HttpFetchResult res = fetchThroughProxy(
                    profile, "https", "www.cloudflare.com", 443, "/cdn-cgi/trace",
                    timeoutMs, timeoutMs);
            for (String line : res.body().split("\\r?\\n")) {
                if (line.startsWith("loc=")) {
                    String cc = line.substring(4).trim().toUpperCase(Locale.ROOT);
                    if (cc.length() == 2 && cc.matches("^[A-Z]{2}$")) {
                        return cc;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    private static RdapInfo fetchRdapBestEffort(ProxyProfile profile, String exitIp, int timeoutMs) {
        if (exitIp == null || exitIp.isBlank() || !exitIp.matches("^[0-9a-fA-F.:]+$")) {
            return new RdapInfo("", "");
        }
        String[][] rirs = {
                {"rdap.arin.net", "/registry/ip/" + exitIp},
                {"rdap.apnic.net", "/ip/" + exitIp},
                {"rdap.db.ripe.net", "/ip/" + exitIp}
        };
        for (String[] rir : rirs) {
            try {
                HttpFetchResult res = fetchThroughProxy(
                        profile, "https", rir[0], 443, rir[1],
                        timeoutMs, timeoutMs);
                Map<String, Object> json = JsonCodec.parseObject(res.body());
                RdapInfo parsed = parseRdapRegistrant(json);
                if (!parsed.countryCode().isBlank() || !parsed.registrantSummary().isBlank()) {
                    return parsed;
                }
            } catch (Exception ignored) {
            }
        }
        return new RdapInfo("", "");
    }

    @SuppressWarnings("unchecked")
    public static RdapInfo parseRdapRegistrant(Map<String, Object> rdapJson) {
        if (rdapJson == null || rdapJson.isEmpty()) {
            return new RdapInfo("", "");
        }
        String topCountry = normalizeCountryNameOrCode(JsonCodec.asString(rdapJson, "country", ""));
        String registrantName = "";
        String registrantAdr = "";
        String vcardCountry = "";

        if (rdapJson.get("entities") instanceof List<?> entities) {
            for (Object item : entities) {
                if (!(item instanceof Map<?, ?> em)) continue;
                Map<String, Object> entity = (Map<String, Object>) em;
                boolean isRegistrant = false;
                if (entity.get("roles") instanceof List<?> roles) {
                    for (Object r : roles) {
                        if ("registrant".equalsIgnoreCase(String.valueOf(r))) {
                            isRegistrant = true;
                            break;
                        }
                    }
                }
                if (!isRegistrant && !registrantName.isBlank()) continue;

                Object rawVcard = entity.get("vcardArray");
                if (rawVcard instanceof List<?> vcardArr && vcardArr.size() >= 2 && vcardArr.get(1) instanceof List<?> props) {
                    for (Object pObj : props) {
                        if (!(pObj instanceof List<?> prop) || prop.size() < 4) continue;
                        String field = String.valueOf(prop.get(0)).toLowerCase(Locale.ROOT);
                        if ("fn".equals(field) && registrantName.isBlank()) {
                            registrantName = String.valueOf(prop.get(3)).trim();
                        } else if ("adr".equals(field)) {
                            String label = "";
                            if (prop.get(1) instanceof Map<?, ?> params) {
                                Object lbl = params.get("label");
                                if (lbl != null) label = String.valueOf(lbl).trim();
                            }
                            if (label.isBlank() && prop.get(3) instanceof List<?> adrParts) {
                                List<String> nonEmpty = new ArrayList<>();
                                for (Object ap : adrParts) {
                                    String s = ap == null ? "" : String.valueOf(ap).trim();
                                    if (!s.isBlank()) nonEmpty.add(s);
                                }
                                label = String.join(", ", nonEmpty);
                            }
                            if (!label.isBlank()) {
                                String cleaned = label.replaceAll("\\r?\\n+", ", ").replaceAll(",\\s*,+", ", ").trim();
                                if (registrantAdr.isBlank() || isRegistrant) {
                                    registrantAdr = cleaned;
                                }
                                String detected = extractCountryFromAddress(label);
                                if (!detected.isBlank() && (vcardCountry.isBlank() || isRegistrant)) {
                                    vcardCountry = detected;
                                }
                            }
                        }
                    }
                }
            }
        }

        String finalCountry = !vcardCountry.isBlank() ? vcardCountry : topCountry;
        String summary = registrantName;
        if (!registrantAdr.isBlank()) {
            summary = summary.isBlank() ? registrantAdr : (summary + " (" + registrantAdr + ")");
        }
        return new RdapInfo(finalCountry, summary);
    }

    public static String extractCountryFromAddress(String rawAddress) {
        if (rawAddress == null || rawAddress.isBlank()) return "";
        String[] lines = rawAddress.split("[\\r\\n,]+");
        for (int i = lines.length - 1; i >= 0; i--) {
            String cc = normalizeCountryNameOrCode(lines[i]);
            if (!cc.isBlank()) return cc;
        }
        return "";
    }

    private static String normalizeCountryNameOrCode(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String s = raw.trim();
        String up = s.toUpperCase(Locale.ROOT);
        if (up.length() == 2 && up.matches("^[A-Z]{2}$")) {
            return up;
        }
        String lower = s.toLowerCase(Locale.ROOT).replaceAll("[^a-z\\s]", "").replaceAll("\\s+", " ").trim();
        return switch (lower) {
            case "viet nam", "vietnam", "socialist republic of viet nam" -> "VN";
            case "united states", "united states of america", "usa", "us" -> "US";
            case "canada" -> "CA";
            case "united kingdom", "great britain", "uk", "england" -> "GB";
            case "singapore" -> "SG";
            case "japan" -> "JP";
            case "germany", "deutschland" -> "DE";
            case "france" -> "FR";
            case "australia" -> "AU";
            case "netherlands", "holland" -> "NL";
            case "south korea", "korea", "republic of korea" -> "KR";
            case "china", "peoples republic of china" -> "CN";
            case "hong kong" -> "HK";
            case "taiwan" -> "TW";
            case "india" -> "IN";
            case "russia", "russian federation" -> "RU";
            case "thailand" -> "TH";
            case "indonesia" -> "ID";
            case "malaysia" -> "MY";
            case "philippines" -> "PH";
            case "brazil" -> "BR";
            case "mexico" -> "MX";
            case "ireland" -> "IE";
            case "switzerland" -> "CH";
            case "sweden" -> "SE";
            case "poland" -> "PL";
            case "italy" -> "IT";
            case "spain" -> "ES";
            default -> "";
        };
    }

    public static IpRiskAssessment classifyIpRisk(
            String isp,
            String org,
            String asn,
            Boolean apiHosting,
            Boolean apiProxy,
            Boolean apiMobile
    ) {
        return classifyIpRisk(isp, org, asn, apiHosting, apiProxy, apiMobile, "", "", "");
    }

    public static IpRiskAssessment classifyIpRisk(
            String isp,
            String org,
            String asn,
            Boolean apiHosting,
            Boolean apiProxy,
            Boolean apiMobile,
            String geoCountryCode,
            String rdapCountry,
            String edgeCountry
    ) {
        List<String> flags = new ArrayList<>();
        boolean isHosting = Boolean.TRUE.equals(apiHosting);
        boolean isProxy = Boolean.TRUE.equals(apiProxy);
        boolean isMobile = Boolean.TRUE.equals(apiMobile);

        String combined = ((isp == null ? "" : isp) + " " + (org == null ? "" : org) + " " + (asn == null ? "" : asn))
                .toLowerCase(Locale.ROOT);

        if (isProxy) {
            flags.add("proxy_vpn");
        }
        if (isHosting) {
            flags.add("hosting_dc");
        }
        if (isMobile) {
            flags.add("mobile_carrier");
        }

        for (String kw : PROXY_VPN_KEYWORDS) {
            if (combined.contains(kw)) {
                if (!flags.contains("proxy_vpn")) flags.add("proxy_vpn");
                isProxy = true;
                break;
            }
        }
        for (String kw : HOSTING_KEYWORDS) {
            if (combined.contains(kw)) {
                if (!flags.contains("hosting_dc")) flags.add("hosting_dc");
                isHosting = true;
                break;
            }
        }

        String geoCc = geoCountryCode == null ? "" : geoCountryCode.trim().toUpperCase(Locale.ROOT);
        String rdapCc = rdapCountry == null ? "" : rdapCountry.trim().toUpperCase(Locale.ROOT);
        String edgeCc = edgeCountry == null ? "" : edgeCountry.trim().toUpperCase(Locale.ROOT);

        boolean rdapMismatch = !geoCc.isBlank() && !rdapCc.isBlank() && !geoCc.equalsIgnoreCase(rdapCc);
        boolean edgeMismatch = !geoCc.isBlank() && !edgeCc.isBlank() && !geoCc.equalsIgnoreCase(edgeCc);
        if (rdapMismatch) {
            flags.add("rdap_country_mismatch");
            if ("VN".equalsIgnoreCase(rdapCc)) {
                flags.add("rdap_vn_registrant");
            }
        }
        if (edgeMismatch) {
            flags.add("edge_country_mismatch");
        }

        String ipType = isProxy ? "proxy" : (isHosting ? "hosting" : (isMobile ? "mobile" : "residential"));
        if (rdapMismatch) {
            String msg = "VN".equalsIgnoreCase(rdapCc)
                    ? ("Rủi ro cao: GeoIP báo " + geoCc + " nhưng ARIN/RDAP đăng ký chủ IP tại VN (Meta/Google dễ phát hiện VN!)")
                    : ("Rủi ro cao: Lệch quốc gia GeoIP (" + geoCc + ") ≠ RDAP/WHOIS (" + rdapCc + ")");
            return new IpRiskAssessment(ipType, "high", flags, msg);
        }
        if (edgeMismatch) {
            return new IpRiskAssessment(ipType, "high", flags,
                    "Rủi ro cao: Lệch quốc gia GeoIP (" + geoCc + ") ≠ Cloudflare Edge (" + edgeCc + ")");
        }
        if (isProxy) {
            return new IpRiskAssessment("proxy", "high", flags,
                    isHosting ? "Rủi ro cao: Proxy/VPN + Hosting" : "Rủi ro cao: Proxy / VPN / Exit Node");
        }
        if (isHosting) {
            return new IpRiskAssessment("hosting", "medium", flags,
                    "Cảnh báo: IP Datacenter / Hosting (dễ bị Meta/Google soi)");
        }
        if (isMobile) {
            return new IpRiskAssessment("mobile", "low", flags, "Rất sạch (Mobile / 4G-5G Carrier)");
        }
        if (apiHosting != null && apiProxy != null) {
            return new IpRiskAssessment("residential", "low", flags, "Sạch (Residential / ISP dân cư)");
        }
        return new IpRiskAssessment("residential", "low", flags, "ISP dân cư (chưa có cờ hosting/proxy)");
    }

    private static String normalizeAsn(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String t = raw.trim();
        int sp = t.indexOf(' ');
        String head = sp > 0 ? t.substring(0, sp) : t;
        if (head.matches("^\\d+$")) {
            return "AS" + head;
        }
        return head.toUpperCase(Locale.ROOT);
    }

    @SuppressWarnings("unchecked")
    private static GeoProfile parseIpWhoIs(Map<String, Object> json, EnrichmentBundle enrich) {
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
        String org = "";
        String asn = "";
        if (json.get("connection") instanceof Map<?, ?> connMap) {
            Map<String, Object> conn = (Map<String, Object>) connMap;
            isp = JsonCodec.asString(conn, "isp", JsonCodec.asString(conn, "org", ""));
            org = JsonCodec.asString(conn, "org", "");
            Object rawAsn = conn.get("asn");
            if (rawAsn != null) {
                asn = normalizeAsn(String.valueOf(rawAsn));
            }
        }

        Boolean apiHosting = null;
        Boolean apiProxy = null;
        Boolean apiMobile = null;
        Map<String, Object> riskExtra = enrich != null ? enrich.ipApi() : null;
        if (riskExtra != null) {
            if (riskExtra.get("hosting") instanceof Boolean b) apiHosting = b;
            if (riskExtra.get("proxy") instanceof Boolean b) apiProxy = b;
            if (riskExtra.get("mobile") instanceof Boolean b) apiMobile = b;
            if (asn.isBlank()) asn = normalizeAsn(JsonCodec.asString(riskExtra, "as", ""));
            if (org.isBlank()) org = JsonCodec.asString(riskExtra, "org", "");
            if (isp.isBlank()) isp = JsonCodec.asString(riskExtra, "isp", "");
        }

        String rdapCc = enrich != null && enrich.rdap() != null ? enrich.rdap().countryCode() : "";
        String rdapOrg = enrich != null && enrich.rdap() != null ? enrich.rdap().registrantSummary() : "";
        String edgeCc = enrich != null ? enrich.edgeCountry() : "";

        IpRiskAssessment risk = classifyIpRisk(isp, org, asn, apiHosting, apiProxy, apiMobile, countryCode, rdapCc, edgeCc);
        return buildGeoProfile(ip, country, countryCode, region, city, isp, timezone, offsetSec, rawLat, rawLon,
                riskExtra != null ? "ipwho.is+ip-api+rdap" : "ipwho.is+rdap", asn, org, risk, rdapCc, rdapOrg, edgeCc);
    }

    private static GeoProfile parseIpApiCom(Map<String, Object> json, EnrichmentBundle enrich) {
        String ip = JsonCodec.asString(json, "query", "");
        String country = JsonCodec.asString(json, "country", "");
        String countryCode = JsonCodec.asString(json, "countryCode", "US");
        String region = JsonCodec.asString(json, "regionName", "");
        String city = JsonCodec.asString(json, "city", "");
        String isp = JsonCodec.asString(json, "isp", "");
        String org = JsonCodec.asString(json, "org", "");
        String asn = normalizeAsn(JsonCodec.asString(json, "as", ""));
        String timezone = JsonCodec.asString(json, "timezone", "UTC");
        int offsetSec = JsonCodec.asInt(json, "offset", computeOffsetSeconds(timezone));
        double rawLat = asDouble(json.get("lat"), 0.0);
        double rawLon = asDouble(json.get("lon"), 0.0);

        Boolean apiHosting = json.get("hosting") instanceof Boolean b ? b : null;
        Boolean apiProxy = json.get("proxy") instanceof Boolean b ? b : null;
        Boolean apiMobile = json.get("mobile") instanceof Boolean b ? b : null;
        String rdapCc = enrich != null && enrich.rdap() != null ? enrich.rdap().countryCode() : "";
        String rdapOrg = enrich != null && enrich.rdap() != null ? enrich.rdap().registrantSummary() : "";
        String edgeCc = enrich != null ? enrich.edgeCountry() : "";

        IpRiskAssessment risk = classifyIpRisk(isp, org, asn, apiHosting, apiProxy, apiMobile, countryCode, rdapCc, edgeCc);
        return buildGeoProfile(ip, country, countryCode, region, city, isp, timezone, offsetSec, rawLat, rawLon,
                "ip-api.com+rdap", asn, org, risk, rdapCc, rdapOrg, edgeCc);
    }

    private static GeoProfile parseIpApiCo(Map<String, Object> json, EnrichmentBundle enrich) {
        String ip = JsonCodec.asString(json, "ip", "");
        String country = JsonCodec.asString(json, "country_name", "");
        String countryCode = JsonCodec.asString(json, "country_code", "US");
        String region = JsonCodec.asString(json, "region", "");
        String city = JsonCodec.asString(json, "city", "");
        String isp = JsonCodec.asString(json, "org", "");
        String asn = normalizeAsn(JsonCodec.asString(json, "asn", ""));
        String timezone = JsonCodec.asString(json, "timezone", "UTC");
        int offsetSec = computeOffsetSeconds(timezone);
        double rawLat = asDouble(json.get("latitude"), 0.0);
        double rawLon = asDouble(json.get("longitude"), 0.0);

        Boolean apiHosting = null;
        Boolean apiProxy = null;
        Boolean apiMobile = null;
        Map<String, Object> riskExtra = enrich != null ? enrich.ipApi() : null;
        if (riskExtra != null) {
            if (riskExtra.get("hosting") instanceof Boolean b) apiHosting = b;
            if (riskExtra.get("proxy") instanceof Boolean b) apiProxy = b;
            if (riskExtra.get("mobile") instanceof Boolean b) apiMobile = b;
        }
        String rdapCc = enrich != null && enrich.rdap() != null ? enrich.rdap().countryCode() : "";
        String rdapOrg = enrich != null && enrich.rdap() != null ? enrich.rdap().registrantSummary() : "";
        String edgeCc = enrich != null ? enrich.edgeCountry() : "";

        IpRiskAssessment risk = classifyIpRisk(isp, isp, asn, apiHosting, apiProxy, apiMobile, countryCode, rdapCc, edgeCc);
        return buildGeoProfile(ip, country, countryCode, region, city, isp, timezone, offsetSec, rawLat, rawLon,
                "ipapi.co+rdap", asn, isp, risk, rdapCc, rdapOrg, edgeCc);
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
            String provider,
            String asn,
            String org,
            IpRiskAssessment risk,
            String rdapCountry,
            String rdapOrg,
            String edgeCountry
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
                false,
                asn,
                org,
                risk.ipType(),
                risk.riskLevel(),
                risk.flags(),
                risk.summary(),
                rdapCountry,
                rdapOrg,
                edgeCountry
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
        return fetchThroughProxy(profile, scheme, host, port, path, CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS);
    }

    private static HttpFetchResult fetchThroughProxy(
            ProxyProfile profile,
            String scheme,
            String host,
            int port,
            String path,
            int connectTimeoutMs,
            int readTimeoutMs
    ) throws IOException {
        UpstreamTunnel.TunnelResult tunnel = UpstreamTunnel.open(
                profile, host, port, connectTimeoutMs, readTimeoutMs);
        Socket rawSocket = tunnel.socket();
        Socket ioSocket = rawSocket;
        try {
            if ("https".equalsIgnoreCase(scheme)) {
                SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
                SSLSocket ssl = (SSLSocket) factory.createSocket(rawSocket, host, port, true);
                ssl.setSoTimeout(readTimeoutMs);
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
