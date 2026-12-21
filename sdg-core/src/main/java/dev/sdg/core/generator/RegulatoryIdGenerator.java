package dev.sdg.core.generator;

import java.math.BigInteger;
import java.util.Locale;
import java.util.random.RandomGenerator;

/**
 * Deterministic generator and mathematical validator for regulatory / check-digit identifiers
 * commonly rejected by enterprise validation layers when faked via naive regexes:
 * <ul>
 *   <li>Luhn test payment card ({@code finance.luhnCard})</li>
 *   <li>US ABA routing transit number ({@code finance.routingNumber})</li>
 *   <li>ISO 13616 IBAN with mod-97 check digits ({@code finance.validIban})</li>
 *   <li>US Healthcare NPI with Luhn {@code 80840} prefix ({@code healthcare.npi})</li>
 *   <li>ISO 3779 17-character VIN with position-9 check digit ({@code auto.vin})</li>
 *   <li>9-character CUSIP with mod-10 check digit ({@code finance.cusip})</li>
 *   <li>ISO 6166 12-character ISIN with Luhn check digit ({@code finance.isin})</li>
 *   <li>Valid non-reserved US SSN format ({@code id.validSsn})</li>
 * </ul>
 */
public final class RegulatoryIdGenerator {

    private static final String VIN_CHARS = "0123456789ABCDEFGHJKLMNPRSTUVWXYZ";
    private static final String ALPHANUM_UPPER = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ";
    private static final int[] VIN_WEIGHTS = {8, 7, 6, 5, 4, 3, 2, 10, 0, 9, 8, 7, 6, 5, 4, 3, 2};
    private static final BigInteger NINETY_SEVEN = BigInteger.valueOf(97);
    private static final BigInteger NINETY_EIGHT = BigInteger.valueOf(98);

    private static final String[][] IBAN_SPECS = {
            {"DE", "18"}, // DEkk + 18 digits = 22
            {"GB", "18"}, // GBkk + 4 letters + 14 digits = 22
            {"FR", "23"}, // FRkk + 23 alphanum = 27
            {"NL", "14"}  // NLkk + 4 letters + 10 digits = 18
    };

    private RegulatoryIdGenerator() {}

    public static String generateLuhnTestCard(RandomGenerator rng) {
        int[] digits = new int[16];
        digits[0] = 4; digits[1] = 2; digits[2] = 4; digits[3] = 2;
        for (int i = 4; i < 15; i++) digits[i] = rng.nextInt(10);
        digits[15] = computeLuhnCheckDigit(digits, 15);
        StringBuilder sb = new StringBuilder(16);
        for (int d : digits) sb.append(d);
        return sb.toString();
    }

    public static boolean isValidLuhn(String number) {
        if (number == null || number.length() < 2) return false;
        int sum = 0;
        boolean dbl = false;
        for (int i = number.length() - 1; i >= 0; i--) {
            char c = number.charAt(i);
            if (c < '0' || c > '9') return false;
            int d = c - '0';
            if (dbl) {
                d *= 2;
                if (d > 9) d -= 9;
            }
            sum += d;
            dbl = !dbl;
        }
        return sum % 10 == 0;
    }

    public static String generateAbaRoutingNumber(RandomGenerator rng) {
        int[] d = new int[9];
        int prefix = rng.nextInt(1, 13);
        d[0] = prefix / 10;
        d[1] = prefix % 10;
        for (int i = 2; i < 8; i++) d[i] = rng.nextInt(10);
        int weighted = 3 * (d[0] + d[3] + d[6]) + 7 * (d[1] + d[4] + d[7]) + (d[2] + d[5]);
        d[8] = (10 - (weighted % 10)) % 10;
        StringBuilder sb = new StringBuilder(9);
        for (int x : d) sb.append(x);
        return sb.toString();
    }

    public static boolean isValidAbaRouting(String aba) {
        if (aba == null || aba.length() != 9) return false;
        int[] d = new int[9];
        for (int i = 0; i < 9; i++) {
            char c = aba.charAt(i);
            if (c < '0' || c > '9') return false;
            d[i] = c - '0';
        }
        int sum = 3 * (d[0] + d[3] + d[6]) + 7 * (d[1] + d[4] + d[7]) + (d[2] + d[5] + d[8]);
        return sum % 10 == 0;
    }

    /**
     * Generates a mathematically valid ISO 13616 IBAN passing mod-97 verification.
     */
    public static String generateValidIban(RandomGenerator rng) {
        String[] spec = IBAN_SPECS[rng.nextInt(IBAN_SPECS.length)];
        String country = spec[0];
        int bbanLen = Integer.parseInt(spec[1]);
        StringBuilder bban = new StringBuilder(bbanLen);
        if ("GB".equals(country) || "NL".equals(country)) {
            for (int i = 0; i < 4; i++) bban.append((char) ('A' + rng.nextInt(26)));
            for (int i = 4; i < bbanLen; i++) bban.append((char) ('0' + rng.nextInt(10)));
        } else {
            for (int i = 0; i < bbanLen; i++) bban.append((char) ('0' + rng.nextInt(10)));
        }
        String rearranged = bban + country + "00";
        BigInteger numeric = new BigInteger(ibanToDigits(rearranged));
        int check = NINETY_EIGHT.subtract(numeric.mod(NINETY_SEVEN)).intValue();
        return country + String.format(Locale.ROOT, "%02d", check) + bban;
    }

    public static boolean isValidIban(String iban) {
        if (iban == null) return false;
        String clean = iban.replaceAll("\\s+", "").toUpperCase(Locale.ROOT);
        if (clean.length() < 15 || clean.length() > 34) return false;
        String rearranged = clean.substring(4) + clean.substring(0, 4);
        String digits = ibanToDigits(rearranged);
        if (digits == null) return false;
        return new BigInteger(digits).mod(NINETY_SEVEN).intValue() == 1;
    }

    /**
     * Generates a valid 10-digit US Healthcare NPI passing Luhn verification with the {@code 80840} prefix.
     */
    public static String generateNpi(RandomGenerator rng) {
        int[] full = new int[14]; // 8,0,8,4,0 + 9 NPI body digits
        full[0] = 8; full[1] = 0; full[2] = 8; full[3] = 4; full[4] = 0;
        full[5] = rng.nextBoolean() ? 1 : 2; // NPI starts with 1 or 2
        for (int i = 6; i < 14; i++) full[i] = rng.nextInt(10);
        int check = computeLuhnCheckDigit(full, 14);
        StringBuilder sb = new StringBuilder(10);
        for (int i = 5; i < 14; i++) sb.append(full[i]);
        sb.append(check);
        return sb.toString();
    }

    public static boolean isValidNpi(String npi) {
        if (npi == null || npi.length() != 10) return false;
        if (npi.charAt(0) != '1' && npi.charAt(0) != '2') return false;
        return isValidLuhn("80840" + npi);
    }

    /**
     * Generates a valid 17-character ISO 3779 Vehicle Identification Number (VIN) with check digit at index 8.
     */
    public static String generateVin(RandomGenerator rng) {
        char[] vin = new char[17];
        // WMI + VDS + VIS excluding I, O, Q
        for (int i = 0; i < 17; i++) {
            if (i == 8) continue;
            if (i >= 11) {
                vin[i] = (char) ('0' + rng.nextInt(10));
            } else {
                vin[i] = VIN_CHARS.charAt(rng.nextInt(VIN_CHARS.length()));
            }
        }
        vin[8] = computeVinCheckDigit(vin);
        return new String(vin);
    }

    public static boolean isValidVin(String vin) {
        if (vin == null || vin.length() != 17) return false;
        String upper = vin.toUpperCase(Locale.ROOT);
        for (int i = 0; i < 17; i++) {
            char c = upper.charAt(i);
            if (c == 'I' || c == 'O' || c == 'Q') return false;
            if (vinTransliterate(c) < 0) return false;
        }
        return upper.charAt(8) == computeVinCheckDigit(upper.toCharArray());
    }

    /**
     * Generates a valid 9-character CUSIP with exact mod-10 check digit.
     */
    public static String generateCusip(RandomGenerator rng) {
        char[] body = new char[8];
        for (int i = 0; i < 6; i++) body[i] = ALPHANUM_UPPER.charAt(rng.nextInt(ALPHANUM_UPPER.length()));
        body[6] = (char) ('0' + rng.nextInt(10));
        body[7] = (char) ('0' + rng.nextInt(10));
        String prefix = new String(body);
        return prefix + computeCusipCheckDigit(prefix);
    }

    public static boolean isValidCusip(String cusip) {
        if (cusip == null || cusip.length() != 9) return false;
        String upper = cusip.toUpperCase(Locale.ROOT);
        char expected = computeCusipCheckDigit(upper.substring(0, 8));
        return upper.charAt(8) == expected;
    }

    /**
     * Generates a valid 12-character ISO 6166 ISIN (US + 9-char CUSIP + Luhn check digit).
     */
    public static String generateIsin(RandomGenerator rng) {
        String base = "US" + generateCusip(rng);
        String expanded = isinToDigits(base);
        int[] digits = new int[expanded.length()];
        for (int i = 0; i < expanded.length(); i++) digits[i] = expanded.charAt(i) - '0';
        int check = computeLuhnCheckDigit(digits, digits.length);
        return base + check;
    }

    public static boolean isValidIsin(String isin) {
        if (isin == null || isin.length() != 12) return false;
        String upper = isin.toUpperCase(Locale.ROOT);
        if (!Character.isLetter(upper.charAt(0)) || !Character.isLetter(upper.charAt(1))) return false;
        String expanded = isinToDigits(upper);
        return expanded != null && isValidLuhn(expanded);
    }

    /**
     * Generates a syntactically valid, non-reserved US SSN (area 001–665 or 667–899,
     * group 01–99, serial 0001–9999; excludes SSA-invalid 000, 666, and 900–999).
     */
    public static String generateValidSsn(RandomGenerator rng) {
        int area = rng.nextInt(1, 899);
        if (area >= 666) area++; // skip 666, range 001..665, 667..899
        int group = rng.nextInt(1, 100);
        int serial = rng.nextInt(1, 10_000);
        return String.format(Locale.ROOT, "%03d-%02d-%04d", area, group, serial);
    }

    public static boolean isValidSsn(String ssn) {
        if (ssn == null || !ssn.matches("\\d{3}-\\d{2}-\\d{4}")) return false;
        int area = Integer.parseInt(ssn.substring(0, 3));
        int group = Integer.parseInt(ssn.substring(4, 6));
        int serial = Integer.parseInt(ssn.substring(7, 11));
        return area >= 1 && area <= 899 && area != 666 && group >= 1 && serial >= 1;
    }

    private static int computeLuhnCheckDigit(int[] payloadDigits, int len) {
        int sum = 0;
        for (int i = 0; i < len; i++) {
            int d = payloadDigits[len - 1 - i];
            if (i % 2 == 0) {
                d *= 2;
                if (d > 9) d -= 9;
            }
            sum += d;
        }
        return (10 - (sum % 10)) % 10;
    }

    private static String ibanToDigits(String s) {
        StringBuilder out = new StringBuilder(s.length() * 2);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') {
                out.append(c);
            } else if (c >= 'A' && c <= 'Z') {
                out.append(c - 'A' + 10);
            } else {
                return null;
            }
        }
        return out.toString();
    }

    private static String isinToDigits(String s) {
        return ibanToDigits(s);
    }

    private static char computeVinCheckDigit(char[] vin) {
        int sum = 0;
        for (int i = 0; i < 17; i++) {
            if (i == 8) continue;
            sum += vinTransliterate(vin[i]) * VIN_WEIGHTS[i];
        }
        int rem = sum % 11;
        return rem == 10 ? 'X' : (char) ('0' + rem);
    }

    private static int vinTransliterate(char c) {
        if (c >= '0' && c <= '9') return c - '0';
        return switch (c) {
            case 'A', 'J' -> 1;
            case 'B', 'K', 'S' -> 2;
            case 'C', 'L', 'T' -> 3;
            case 'D', 'M', 'U' -> 4;
            case 'E', 'N', 'V' -> 5;
            case 'F', 'W' -> 6;
            case 'G', 'P', 'X' -> 7;
            case 'H', 'Y' -> 8;
            case 'R', 'Z' -> 9;
            default -> -1;
        };
    }

    private static char computeCusipCheckDigit(String body8) {
        int sum = 0;
        for (int i = 0; i < 8; i++) {
            char c = body8.charAt(i);
            int v;
            if (c >= '0' && c <= '9') v = c - '0';
            else if (c >= 'A' && c <= 'Z') v = c - 'A' + 10;
            else if (c == '*') v = 36;
            else if (c == '@') v = 37;
            else if (c == '#') v = 38;
            else v = 0;
            if ((i & 1) != 0) v *= 2;
            sum += (v / 10) + (v % 10);
        }
        return (char) ('0' + ((10 - (sum % 10)) % 10));
    }
}
