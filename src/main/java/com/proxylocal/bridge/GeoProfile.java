package com.proxylocal.bridge;

import com.proxylocal.json.JsonCodec;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Resolved geographic & browser fingerprint alignment profile matched to the proxy exit IP.
 */
public final class GeoProfile {
    private final String ip;
    private final String country;
    private final String countryCode;
    private final String region;
    private final String city;
    private final String isp;
    private final String timezone;
    private final int utcOffsetSeconds;
    private final double latitude;
    private final double longitude;
    private final double rawLatitude;
    private final double rawLongitude;
    private final double accuracyMeters;
    private final String locale;
    private final List<String> languages;
    private final String acceptLanguage;
    private final String provider;
    private final String resolvedAt;
    private final boolean manualOverride;

    public GeoProfile(
            String ip,
            String country,
            String countryCode,
            String region,
            String city,
            String isp,
            String timezone,
            int utcOffsetSeconds,
            double latitude,
            double longitude,
            double rawLatitude,
            double rawLongitude,
            double accuracyMeters,
            String locale,
            List<String> languages,
            String acceptLanguage,
            String provider,
            String resolvedAt,
            boolean manualOverride
    ) {
        this.ip = nonNull(ip);
        this.country = nonNull(country);
        this.countryCode = nonNull(countryCode);
        this.region = nonNull(region);
        this.city = nonNull(city);
        this.isp = nonNull(isp);
        this.timezone = (timezone == null || timezone.isBlank()) ? "UTC" : timezone.trim();
        this.utcOffsetSeconds = utcOffsetSeconds;
        this.latitude = latitude;
        this.longitude = longitude;
        this.rawLatitude = rawLatitude;
        this.rawLongitude = rawLongitude;
        this.accuracyMeters = accuracyMeters > 0 ? accuracyMeters : 35.0;
        this.locale = (locale == null || locale.isBlank()) ? "en-US" : locale.trim();
        this.languages = (languages == null || languages.isEmpty()) ? List.of(this.locale, "en") : List.copyOf(languages);
        this.acceptLanguage = (acceptLanguage == null || acceptLanguage.isBlank())
                ? this.locale + ",en;q=0.9" : acceptLanguage.trim();
        this.provider = nonNull(provider);
        this.resolvedAt = nonNull(resolvedAt);
        this.manualOverride = manualOverride;
    }

    public String getIp() {
        return ip;
    }

    public String getCountry() {
        return country;
    }

    public String getCountryCode() {
        return countryCode;
    }

    public String getRegion() {
        return region;
    }

    public String getCity() {
        return city;
    }

    public String getIsp() {
        return isp;
    }

    public String getTimezone() {
        return timezone;
    }

    public int getUtcOffsetSeconds() {
        return utcOffsetSeconds;
    }

    public double getLatitude() {
        return latitude;
    }

    public double getLongitude() {
        return longitude;
    }

    public double getRawLatitude() {
        return rawLatitude;
    }

    public double getRawLongitude() {
        return rawLongitude;
    }

    public double getAccuracyMeters() {
        return accuracyMeters;
    }

    public String getLocale() {
        return locale;
    }

    public List<String> getLanguages() {
        return languages;
    }

    public String getAcceptLanguage() {
        return acceptLanguage;
    }

    public String getProvider() {
        return provider;
    }

    public String getResolvedAt() {
        return resolvedAt;
    }

    public boolean isManualOverride() {
        return manualOverride;
    }

    public GeoProfile withOverrides(
            String newTimezone,
            String newLocale,
            String newAcceptLanguage,
            Double newLat,
            Double newLon,
            Double newAccuracy
    ) {
        String tz = (newTimezone != null && !newTimezone.isBlank()) ? newTimezone.trim() : this.timezone;
        String loc = (newLocale != null && !newLocale.isBlank()) ? newLocale.trim() : this.locale;
        String baseLang = loc.contains("-") ? loc.substring(0, loc.indexOf('-')) : loc;
        List<String> langs = new ArrayList<>();
        langs.add(loc);
        if (!langs.contains(baseLang)) {
            langs.add(baseLang);
        }
        if (!"en".equalsIgnoreCase(baseLang)) {
            langs.add("en");
        }
        String al = (newAcceptLanguage != null && !newAcceptLanguage.isBlank())
                ? newAcceptLanguage.trim()
                : LocaleMapper.buildAcceptLanguage(langs);
        double lat = newLat != null ? newLat : this.latitude;
        double lon = newLon != null ? newLon : this.longitude;
        double acc = (newAccuracy != null && newAccuracy > 0) ? newAccuracy : this.accuracyMeters;

        int offsetSec = this.utcOffsetSeconds;
        try {
            offsetSec = java.time.ZoneId.of(tz).getRules().getOffset(java.time.Instant.now()).getTotalSeconds();
        } catch (Exception ignored) {
        }

        return new GeoProfile(
                ip, country, countryCode, region, city, isp,
                tz, offsetSec, lat, lon, rawLatitude, rawLongitude, acc,
                loc, langs, al, provider, resolvedAt, true
        );
    }

    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("ip", ip);
        map.put("country", country);
        map.put("countryCode", countryCode);
        map.put("region", region);
        map.put("city", city);
        map.put("isp", isp);
        map.put("timezone", timezone);
        map.put("utcOffsetSeconds", utcOffsetSeconds);
        map.put("latitude", latitude);
        map.put("longitude", longitude);
        map.put("rawLatitude", rawLatitude);
        map.put("rawLongitude", rawLongitude);
        map.put("accuracyMeters", accuracyMeters);
        map.put("locale", locale);
        map.put("languages", languages);
        map.put("acceptLanguage", acceptLanguage);
        map.put("provider", provider);
        map.put("resolvedAt", resolvedAt);
        map.put("manualOverride", manualOverride);
        return map;
    }

    public static GeoProfile fromMap(Map<String, Object> map) {
        if (map == null || map.isEmpty()) {
            return null;
        }
        List<String> langs = new ArrayList<>();
        Object rawLangs = map.get("languages");
        if (rawLangs instanceof List<?> list) {
            for (Object item : list) {
                if (item != null) {
                    langs.add(String.valueOf(item));
                }
            }
        }
        return new GeoProfile(
                JsonCodec.asString(map, "ip", ""),
                JsonCodec.asString(map, "country", ""),
                JsonCodec.asString(map, "countryCode", ""),
                JsonCodec.asString(map, "region", ""),
                JsonCodec.asString(map, "city", ""),
                JsonCodec.asString(map, "isp", ""),
                JsonCodec.asString(map, "timezone", "UTC"),
                JsonCodec.asInt(map, "utcOffsetSeconds", 0),
                asDouble(map.get("latitude"), 0.0),
                asDouble(map.get("longitude"), 0.0),
                asDouble(map.get("rawLatitude"), asDouble(map.get("latitude"), 0.0)),
                asDouble(map.get("rawLongitude"), asDouble(map.get("longitude"), 0.0)),
                asDouble(map.get("accuracyMeters"), 35.0),
                JsonCodec.asString(map, "locale", "en-US"),
                langs,
                JsonCodec.asString(map, "acceptLanguage", "en-US,en;q=0.9"),
                JsonCodec.asString(map, "provider", ""),
                JsonCodec.asString(map, "resolvedAt", ""),
                JsonCodec.asBoolean(map, "manualOverride", false)
        );
    }

    private static double asDouble(Object val, double def) {
        if (val instanceof Number n) {
            return n.doubleValue();
        }
        if (val instanceof String s) {
            try {
                return Double.parseDouble(s.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        return def;
    }

    private static String nonNull(String s) {
        return s == null ? "" : s;
    }
}
