package com.proxylocal.bridge;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Maps ISO-3166 country codes to realistic browser locale, navigator.languages,
 * and Accept-Language HTTP header values.
 */
public final class LocaleMapper {

    public record LocaleSpec(String primaryLocale, List<String> languages, String acceptLanguage) {
    }

    private static final Map<String, List<String>> COUNTRY_LANGUAGES = Map.ofEntries(
            Map.entry("US", List.of("en-US", "en")),
            Map.entry("GB", List.of("en-GB", "en")),
            Map.entry("UK", List.of("en-GB", "en")),
            Map.entry("AU", List.of("en-AU", "en-GB", "en")),
            Map.entry("CA", List.of("en-CA", "en", "fr-CA")),
            Map.entry("NZ", List.of("en-NZ", "en")),
            Map.entry("IE", List.of("en-IE", "en")),
            Map.entry("SG", List.of("en-SG", "en", "zh-SG")),
            Map.entry("VN", List.of("vi-VN", "vi", "en-US", "en")),
            Map.entry("JP", List.of("ja-JP", "ja", "en-US", "en")),
            Map.entry("KR", List.of("ko-KR", "ko", "en-US", "en")),
            Map.entry("CN", List.of("zh-CN", "zh", "en")),
            Map.entry("TW", List.of("zh-TW", "zh", "en")),
            Map.entry("HK", List.of("zh-HK", "zh-TW", "zh", "en-US", "en")),
            Map.entry("TH", List.of("th-TH", "th", "en")),
            Map.entry("ID", List.of("id-ID", "id", "en")),
            Map.entry("MY", List.of("ms-MY", "ms", "en-US", "en")),
            Map.entry("PH", List.of("en-PH", "en", "fil")),
            Map.entry("IN", List.of("en-IN", "en", "hi-IN")),
            Map.entry("DE", List.of("de-DE", "de", "en-US", "en")),
            Map.entry("AT", List.of("de-AT", "de", "en")),
            Map.entry("CH", List.of("de-CH", "de", "fr-CH", "en")),
            Map.entry("FR", List.of("fr-FR", "fr", "en-US", "en")),
            Map.entry("BE", List.of("nl-BE", "fr-BE", "en")),
            Map.entry("NL", List.of("nl-NL", "nl", "en-US", "en")),
            Map.entry("ES", List.of("es-ES", "es", "en")),
            Map.entry("MX", List.of("es-MX", "es", "en")),
            Map.entry("AR", List.of("es-AR", "es", "en")),
            Map.entry("CO", List.of("es-CO", "es", "en")),
            Map.entry("CL", List.of("es-CL", "es", "en")),
            Map.entry("IT", List.of("it-IT", "it", "en")),
            Map.entry("PT", List.of("pt-PT", "pt", "en")),
            Map.entry("BR", List.of("pt-BR", "pt", "en-US", "en")),
            Map.entry("PL", List.of("pl-PL", "pl", "en")),
            Map.entry("CZ", List.of("cs-CZ", "cs", "en")),
            Map.entry("SK", List.of("sk-SK", "sk", "en")),
            Map.entry("HU", List.of("hu-HU", "hu", "en")),
            Map.entry("RO", List.of("ro-RO", "ro", "en")),
            Map.entry("BG", List.of("bg-BG", "bg", "en")),
            Map.entry("GR", List.of("el-GR", "el", "en")),
            Map.entry("TR", List.of("tr-TR", "tr", "en")),
            Map.entry("RU", List.of("ru-RU", "ru", "en")),
            Map.entry("UA", List.of("uk-UA", "uk", "en")),
            Map.entry("SE", List.of("sv-SE", "sv", "en")),
            Map.entry("NO", List.of("nb-NO", "nb", "no", "en")),
            Map.entry("DK", List.of("da-DK", "da", "en")),
            Map.entry("FI", List.of("fi-FI", "fi", "en")),
            Map.entry("IL", List.of("he-IL", "he", "en")),
            Map.entry("AE", List.of("ar-AE", "ar", "en-US", "en")),
            Map.entry("SA", List.of("ar-SA", "ar", "en")),
            Map.entry("EG", List.of("ar-EG", "ar", "en")),
            Map.entry("ZA", List.of("en-ZA", "en")),
            Map.entry("NG", List.of("en-NG", "en")),
            Map.entry("KE", List.of("en-KE", "sw-KE", "en")),
            Map.entry("PK", List.of("en-PK", "ur-PK", "en")),
            Map.entry("BD", List.of("bn-BD", "bn", "en")),
            Map.entry("KH", List.of("km-KH", "km", "en")),
            Map.entry("LA", List.of("lo-LA", "lo", "en")),
            Map.entry("MM", List.of("my-MM", "my", "en"))
    );

    private LocaleMapper() {
    }

    public static LocaleSpec forCountry(String countryCode) {
        String code = countryCode == null ? "" : countryCode.trim().toUpperCase(Locale.ROOT);
        List<String> langs = COUNTRY_LANGUAGES.get(code);
        if (langs == null || langs.isEmpty()) {
            langs = List.of("en-US", "en");
        }
        String primary = langs.get(0);
        return new LocaleSpec(primary, new ArrayList<>(langs), buildAcceptLanguage(langs));
    }

    public static String buildAcceptLanguage(List<String> languages) {
        if (languages == null || languages.isEmpty()) {
            return "en-US,en;q=0.9";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < languages.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(languages.get(i));
            if (i > 0) {
                int q = Math.max(1, 10 - i);
                sb.append(";q=0.").append(q);
            }
        }
        return sb.toString();
    }
}
