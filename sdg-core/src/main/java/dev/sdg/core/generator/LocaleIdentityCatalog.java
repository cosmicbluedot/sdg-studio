package dev.sdg.core.generator;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.random.RandomGenerator;

/**
 * Immutable in-memory ISO-3166-1 40-country locale identity catalog for {@code LOCALE_IDENTITY}
 * and {@code GLOBAL_ADDRESS} correlated functional dependencies (zero external CSVs).
 */
public final class LocaleIdentityCatalog {

    public record CountryIdentity(
            String countryCode,
            String countryName,
            String currency,
            String phonePrefix,
            String phoneMask,
            String postalMask,
            String timezone,
            List<String> states,
            String ibanCountryCode,
            int ibanLength,
            String ibanBbanMask,
            String localeTag
    ) {
        public boolean supportsIban() {
            return ibanCountryCode != null && ibanLength > 4 && ibanBbanMask != null;
        }
    }

    private static final String UPPER = "ABCDEFGHIJKLMNOPQRSTUVWXYZ";
    private static final String ALPHANUM_UPPER = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";

    private static final List<CountryIdentity> COUNTRIES = List.of(
            id("US", "United States", "USD", "+1", "+1-###-###-####", "#####", "America/New_York",
                    List.of("CA", "NY", "TX", "FL", "IL", "WA", "MA", "CO"), null, 0, null, "en-US"),
            id("CA", "Canada", "CAD", "+1", "+1-###-###-####", "?#? #?#", "America/Toronto",
                    List.of("ON", "QC", "BC", "AB", "MB"), null, 0, null, "en-CA"),
            id("GB", "United Kingdom", "GBP", "+44", "+44-7###-######", "??# #??", "Europe/London",
                    List.of("ENG", "SCT", "WLS", "NIR"), "GB", 22, "????##############", "en-GB"),
            id("DE", "Germany", "EUR", "+49", "+49-15#-#######", "#####", "Europe/Berlin",
                    List.of("BY", "BE", "NW", "BW", "HE"), "DE", 22, "##################", "de-DE"),
            id("FR", "France", "EUR", "+33", "+33-6-##-##-##-##", "#####", "Europe/Paris",
                    List.of("IDF", "ARA", "NAQ", "OCC"), "FR", 27, "##########***********##", "fr-FR"),
            id("ES", "Spain", "EUR", "+34", "+34-6##-###-###", "#####", "Europe/Madrid",
                    List.of("MD", "CT", "AN", "VC"), "ES", 24, "####################", "es-ES"),
            id("IT", "Italy", "EUR", "+39", "+39-3##-#######", "#####", "Europe/Rome",
                    List.of("MI", "RM", "TO", "NA"), "IT", 27, "?######################", "it-IT"),
            id("NL", "Netherlands", "EUR", "+31", "+31-6-########", "#### ??", "Europe/Amsterdam",
                    List.of("NH", "ZH", "UT", "NB"), "NL", 18, "????##########", "nl-NL"),
            id("BE", "Belgium", "EUR", "+32", "+32-4##-######", "####", "Europe/Brussels",
                    List.of("BRU", "VAN", "VLG"), "BE", 16, "############", "fr-BE"),
            id("CH", "Switzerland", "CHF", "+41", "+41-7#-###-####", "####", "Europe/Zurich",
                    List.of("ZH", "GE", "BE", "VD"), "CH", 21, "#####************", "de-CH"),
            id("AT", "Austria", "EUR", "+43", "+43-66#-#######", "####", "Europe/Vienna",
                    List.of("W", "NOE", "ST", "T"), "AT", 20, "################", "de-AT"),
            id("SE", "Sweden", "SEK", "+46", "+46-7#-###-####", "### ##", "Europe/Stockholm",
                    List.of("AB", "O", "M"), "SE", 24, "####################", "sv-SE"),
            id("NO", "Norway", "NOK", "+47", "+47-4##-##-###", "####", "Europe/Oslo",
                    List.of("OS", "VL", "TR"), "NO", 15, "###########", "nb-NO"),
            id("DK", "Denmark", "DKK", "+45", "+45-2#-##-##-##", "####", "Europe/Copenhagen",
                    List.of("H", "M", "S"), "DK", 18, "##############", "da-DK"),
            id("FI", "Finland", "EUR", "+358", "+358-4#-#######", "#####", "Europe/Helsinki",
                    List.of("UU", "PI", "VS"), "FI", 18, "##############", "fi-FI"),
            id("IE", "Ireland", "EUR", "+353", "+353-8#-#######", "?## *#*#", "Europe/Dublin",
                    List.of("D", "C", "G", "L"), "IE", 22, "????##############", "en-IE"),
            id("PT", "Portugal", "EUR", "+351", "+351-9#-###-####", "####-###", "Europe/Lisbon",
                    List.of("LIS", "OPO", "FAO"), "PT", 25, "#####################", "pt-PT"),
            id("PL", "Poland", "PLN", "+48", "+48-5##-###-###", "##-###", "Europe/Warsaw",
                    List.of("MZ", "MA", "WP"), "PL", 28, "########################", "pl-PL"),
            id("CZ", "Czechia", "CZK", "+420", "+420-6##-###-###", "### ##", "Europe/Prague",
                    List.of("PR", "JM", "MS"), "CZ", 24, "####################", "cs-CZ"),
            id("HU", "Hungary", "HUF", "+36", "+36-20-###-####", "####", "Europe/Budapest",
                    List.of("BU", "PE", "GY"), "HU", 28, "########################", "hu-HU"),
            id("RO", "Romania", "RON", "+40", "+40-7##-###-###", "######", "Europe/Bucharest",
                    List.of("B", "CJ", "TM"), "RO", 24, "????****************", "ro-RO"),
            id("GR", "Greece", "EUR", "+30", "+30-69#-#######", "### ##", "Europe/Athens",
                    List.of("AT", "CM", "CR"), "GR", 27, "#######****************", "el-GR"),
            id("TR", "Turkey", "TRY", "+90", "+90-5##-###-####", "#####", "Europe/Istanbul",
                    List.of("IST", "ANK", "IZM"), "TR", 26, "#####*################", "tr-TR"),
            id("AE", "United Arab Emirates", "AED", "+971", "+971-5#-#######", "#####", "Asia/Dubai",
                    List.of("DU", "AZ", "SH"), "AE", 23, "###################", "ar-AE"),
            id("SA", "Saudi Arabia", "SAR", "+966", "+966-5#-#######", "#####", "Asia/Riyadh",
                    List.of("RI", "MK", "EP"), "SA", 24, "##******************", "ar-SA"),
            id("IL", "Israel", "ILS", "+972", "+972-5#-###-####", "#######", "Asia/Jerusalem",
                    List.of("TA", "JM", "HA"), "IL", 23, "###################", "he-IL"),
            id("IN", "India", "INR", "+91", "+91-9#########", "######", "Asia/Kolkata",
                    List.of("MH", "KA", "DL", "TN", "GJ"), null, 0, null, "en-IN"),
            id("JP", "Japan", "JPY", "+81", "+81-90-####-####", "###-####", "Asia/Tokyo",
                    List.of("13", "27", "23", "14"), null, 0, null, "ja-JP"),
            id("KR", "South Korea", "KRW", "+82", "+82-10-####-####", "#####", "Asia/Seoul",
                    List.of("11", "26", "41"), null, 0, null, "ko-KR"),
            id("CN", "China", "CNY", "+86", "+86-13#-####-####", "######", "Asia/Shanghai",
                    List.of("BJ", "SH", "GD", "ZJ"), null, 0, null, "zh-CN"),
            id("SG", "Singapore", "SGD", "+65", "+65-9###-####", "######", "Asia/Singapore",
                    List.of("SG"), null, 0, null, "en-SG"),
            id("HK", "Hong Kong", "HKD", "+852", "+852-9###-####", "000000", "Asia/Hong_Kong",
                    List.of("HK", "KLN", "NT"), null, 0, null, "en-HK"),
            id("AU", "Australia", "AUD", "+61", "+61-4##-###-###", "####", "Australia/Sydney",
                    List.of("NSW", "VIC", "QLD", "WA"), null, 0, null, "en-AU"),
            id("NZ", "New Zealand", "NZD", "+64", "+64-21-###-####", "####", "Pacific/Auckland",
                    List.of("AKL", "WGN", "CHC"), null, 0, null, "en-NZ"),
            id("BR", "Brazil", "BRL", "+55", "+55-11-9####-####", "#####-###", "America/Sao_Paulo",
                    List.of("SP", "RJ", "MG", "RS"), "BR", 29, "#######################??", "pt-BR"),
            id("MX", "Mexico", "MXN", "+52", "+52-55-####-####", "#####", "America/Mexico_City",
                    List.of("CMX", "JAL", "NLE"), null, 0, null, "es-MX"),
            id("AR", "Argentina", "ARS", "+54", "+54-9-11-####-####", "?####???", "America/Argentina/Buenos_Aires",
                    List.of("C", "B", "X"), null, 0, null, "es-AR"),
            id("CL", "Chile", "CLP", "+56", "+56-9-####-####", "#######", "America/Santiago",
                    List.of("RM", "VS", "BI"), null, 0, null, "es-CL"),
            id("CO", "Colombia", "COP", "+57", "+57-3##-#######", "######", "America/Bogota",
                    List.of("DC", "ANT", "VAC"), null, 0, null, "es-CO"),
            id("ZA", "South Africa", "ZAR", "+27", "+27-82-###-####", "####", "Africa/Johannesburg",
                    List.of("GP", "WC", "KZN"), null, 0, null, "en-ZA")
    );

    private static final Map<String, CountryIdentity> BY_CODE_OR_NAME;

    static {
        Map<String, CountryIdentity> map = new HashMap<>(COUNTRIES.size() * 3);
        for (CountryIdentity c : COUNTRIES) {
            map.put(c.countryCode().toUpperCase(Locale.ROOT), c);
            map.put(c.countryName().toUpperCase(Locale.ROOT), c);
        }
        BY_CODE_OR_NAME = Collections.unmodifiableMap(map);
    }

    private LocaleIdentityCatalog() {}

    public static List<CountryIdentity> allCountries() {
        return COUNTRIES;
    }

    public static Optional<CountryIdentity> findByCodeOrName(String value) {
        if (value == null || value.isBlank()) return Optional.empty();
        return Optional.ofNullable(BY_CODE_OR_NAME.get(value.trim().toUpperCase(Locale.ROOT)));
    }

    public static CountryIdentity pickRandom(RandomGenerator rng) {
        return COUNTRIES.get(rng.nextInt(COUNTRIES.size()));
    }

    public static String renderMask(String mask, RandomGenerator rng) {
        if (mask == null || mask.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(mask.length());
        for (int i = 0; i < mask.length(); i++) {
            char ch = mask.charAt(i);
            switch (ch) {
                case '#' -> sb.append((char) ('0' + rng.nextInt(10)));
                case '?' -> sb.append(UPPER.charAt(rng.nextInt(UPPER.length())));
                case '*' -> sb.append(ALPHANUM_UPPER.charAt(rng.nextInt(ALPHANUM_UPPER.length())));
                default -> sb.append(ch);
            }
        }
        return sb.toString();
    }

    public static String generateIban(CountryIdentity country, RandomGenerator rng) {
        if (country == null || !country.supportsIban()) return null;
        String bban = renderMask(country.ibanBbanMask(), rng);
        String rearranged = bban + country.ibanCountryCode() + "00";
        int mod = mod97(rearranged);
        int check = 98 - mod;
        String cd = (check < 10 ? "0" : "") + check;
        return country.ibanCountryCode() + cd + bban;
    }

    public static boolean isValidIban(String iban) {
        if (iban == null || iban.length() < 5) return false;
        String clean = iban.trim().toUpperCase(Locale.ROOT);
        if (!Character.isLetter(clean.charAt(0)) || !Character.isLetter(clean.charAt(1))
                || !Character.isDigit(clean.charAt(2)) || !Character.isDigit(clean.charAt(3))) {
            return false;
        }
        String rearranged = clean.substring(4) + clean.substring(0, 4);
        return mod97(rearranged) == 1;
    }

    private static int mod97(String s) {
        int rem = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') {
                rem = (rem * 10 + (c - '0')) % 97;
            } else if (c >= 'A' && c <= 'Z') {
                int val = c - 'A' + 10;
                rem = (rem * 100 + val) % 97;
            } else {
                return -1;
            }
        }
        return rem;
    }

    private static CountryIdentity id(
            String code, String name, String currency, String phonePrefix,
            String phoneMask, String postalMask, String timezone, List<String> states,
            String ibanCode, int ibanLen, String ibanBbanMask, String localeTag
    ) {
        return new CountryIdentity(
                code, name, currency, phonePrefix, phoneMask, postalMask, timezone,
                states, ibanCode, ibanLen, ibanBbanMask, localeTag);
    }
}
