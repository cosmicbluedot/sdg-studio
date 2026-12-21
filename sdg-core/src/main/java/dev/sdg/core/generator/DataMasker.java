package dev.sdg.core.generator;

import dev.sdg.core.api.PublicApi;
import dev.sdg.core.config.FpeAlgorithm;
import dev.sdg.core.config.FpeColumnConfig;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;
import net.datafaker.Faker;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * High-throughput, cryptographically keyed, cross-table consistent PII masker for Copy-and-Mask workflows.
 * <p>
 * Uses a per-thread {@link ThreadLocal} {@link javax.crypto.Mac} ({@code HmacSHA256} Message Authentication Code)
 * paired with locale-aware pre-generated dictionary pools so parallel worker threads can mask
 * hundreds of thousands of PII values per second with zero lock contention, zero repeated JCE/Faker
 * instantiation overhead, and 100% deterministic cross-table token consistency.
 */
@PublicApi
public final class DataMasker {

    public enum MaskStrategy {
        FIRST_NAME,
        LAST_NAME,
        FULL_NAME,
        EMAIL,
        EMAIL_PRESERVE_DOMAIN,
        PHONE,
        SSN,
        ADDRESS,
        CITY,
        ZIP,
        COMPANY,
        ACCOUNT_CODE,
        CREDIT_CARD,
        DATE_SHIFT,
        NUMERIC_NOISE,
        NULLIFY,
        CONSTANT,
        TEXT_REDACT,
        HASH_PRESERVE_FORMAT,
        FPE_FORMAT,
        FPE_CREDIT_CARD,
        FPE_SSN,
        FPE_IBAN,
        FPE_INTEGER
    }

    public static boolean isFpe(MaskStrategy strategy) {
        return strategy == MaskStrategy.FPE_FORMAT
                || strategy == MaskStrategy.FPE_CREDIT_CARD
                || strategy == MaskStrategy.FPE_SSN
                || strategy == MaskStrategy.FPE_IBAN
                || strategy == MaskStrategy.FPE_INTEGER;
    }

    public record DetectedPiiColumn(
            String table,
            String column,
            MaskStrategy strategy
    ) {}

    private static final int POOL_SIZE = 256;
    private static final int MAX_TOKEN_CACHE_ENTRIES = 100_000;

    private final SecretKeySpec hmacKeySpec;
    private final ThreadLocal<Mac> threadLocalMac;
    private final FormatPreservingCipher fpeCipher;
    private final FormatPreservingCipher legacyFpeCipher;
    private final String[] firstNames;
    private final String[] lastNames;
    private final String[] cities;
    private final String[] streets;
    private final String[] companies;
    private final Map<String, Object> tokenCache = new ConcurrentHashMap<>();

    public DataMasker(long seed, Locale locale) {
        this(seed, locale, System.getenv("SDG_MASK_SECRET"));
    }

    public DataMasker(long seed, Locale locale, String secretSalt) {
        String keyMaterial = "sdg-hmac-v2::" + seed + "::" + (secretSalt != null ? secretSalt : "");
        this.hmacKeySpec = new SecretKeySpec(keyMaterial.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
        this.fpeCipher = new FormatPreservingCipher(seed, secretSalt, FpeAlgorithm.FF1);
        this.legacyFpeCipher = new FormatPreservingCipher(seed, secretSalt, FpeAlgorithm.LEGACY_FEISTEL);
        this.threadLocalMac = ThreadLocal.withInitial(() -> {
            try {
                Mac mac = Mac.getInstance("HmacSHA256");
                mac.init(this.hmacKeySpec);
                return mac;
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException("HmacSHA256 unavailable in JVM", e);
            }
        });

        Locale effectiveLocale = locale != null ? locale : Locale.US;
        // Pre-build deterministic locale-aware lookup pools once so hot-path masking does zero Faker allocations!
        Faker poolFaker = new Faker(effectiveLocale, new Random(seed ^ 0x5DEECE66DL));
        this.firstNames = new String[POOL_SIZE];
        this.lastNames = new String[POOL_SIZE];
        this.cities = new String[POOL_SIZE];
        this.streets = new String[POOL_SIZE];
        this.companies = new String[POOL_SIZE];
        for (int i = 0; i < POOL_SIZE; i++) {
            this.firstNames[i] = poolFaker.name().firstName();
            this.lastNames[i] = poolFaker.name().lastName();
            this.cities[i] = poolFaker.address().city();
            this.streets[i] = poolFaker.address().streetName();
            this.companies[i] = poolFaker.company().name();
        }
    }

    public static Optional<MaskStrategy> detectPiiStrategy(ColumnDef col) {
        if (col == null || col.identity() || col.isSystemManaged()) return Optional.empty();
        String norm = col.name().replace("_", "").toLowerCase(Locale.ROOT);

        if ((col.logicalType() == LogicalType.DATE || col.logicalType() == LogicalType.TIMESTAMP)
                && (norm.equals("dob") || norm.contains("birthdate") || norm.contains("dateofbirth"))) {
            return Optional.of(MaskStrategy.DATE_SHIFT);
        }

        if ((col.logicalType() == LogicalType.DECIMAL || col.logicalType() == LogicalType.DOUBLE
                || col.logicalType() == LogicalType.INTEGER || col.logicalType() == LogicalType.BIGINT)
                && (norm.equals("salary") || norm.equals("basesalary") || norm.equals("annualincome"))) {
            return Optional.of(MaskStrategy.NUMERIC_NOISE);
        }

        if (col.logicalType() != LogicalType.STRING
                && col.logicalType() != LogicalType.CHAR
                && col.logicalType() != LogicalType.CLOB) {
            return Optional.empty();
        }
        if (norm.equals("firstname") || norm.equals("fname") || norm.equals("givenname")) return Optional.of(MaskStrategy.FIRST_NAME);
        if (norm.equals("lastname") || norm.equals("lname") || norm.equals("surname") || norm.equals("familyname")) return Optional.of(MaskStrategy.LAST_NAME);
        if (norm.equals("fullname") || norm.equals("contactname") || norm.equals("customername") || norm.equals("employeename")) return Optional.of(MaskStrategy.FULL_NAME);
        if (norm.contains("email")) return Optional.of(MaskStrategy.EMAIL);
        if (norm.contains("phone") || norm.contains("mobile") || norm.contains("fax")) return Optional.of(MaskStrategy.PHONE);
        if (norm.contains("ssn") || norm.contains("taxid") || norm.contains("nationalid")) return Optional.of(MaskStrategy.SSN);
        if (norm.contains("street") || norm.contains("addressline") || norm.equals("address")) return Optional.of(MaskStrategy.ADDRESS);
        if (norm.equals("city") || norm.equals("cityname")) return Optional.of(MaskStrategy.CITY);
        if (norm.equals("zip") || norm.equals("zipcode") || norm.equals("postalcode")) return Optional.of(MaskStrategy.ZIP);
        if (norm.contains("company") || norm.contains("vendorname")) return Optional.of(MaskStrategy.COMPANY);
        if (norm.contains("cardnum") || norm.contains("creditcard") || norm.contains("pan")) return Optional.of(MaskStrategy.CREDIT_CARD);
        if (norm.equals("bio") || norm.equals("notes") || norm.contains("comment")) return Optional.of(MaskStrategy.TEXT_REDACT);
        return Optional.empty();
    }

    public static List<DetectedPiiColumn> detectPiiColumns(Collection<TableDef> tables) {
        List<DetectedPiiColumn> detected = new ArrayList<>();
        for (TableDef t : tables) {
            for (ColumnDef c : t.generatableColumns()) {
                detectPiiStrategy(c).ifPresent(st ->
                        detected.add(new DetectedPiiColumn(t.id().qualifiedName(), c.name(), st)));
            }
        }
        return detected;
    }

    public Object maskValue(Object original, ColumnDef col, MaskStrategy strategy) {
        return maskValue(original, col, strategy, null);
    }

    public Object maskValue(Object original, ColumnDef col, MaskStrategy strategy, FpeColumnConfig fpeConfig) {
        if (original == null || strategy == null) return original;
        if (isFpe(strategy)) {
            return transformFpe(original, strategy, fpeConfig, true);
        }
        if (strategy == MaskStrategy.NULLIFY) {
            return (col != null && !col.nullable()) ? constantForColumn(original, col) : null;
        }
        if (strategy == MaskStrategy.CONSTANT) {
            return constantForColumn(original, col);
        }
        if (strategy == MaskStrategy.DATE_SHIFT) {
            return shiftDate(original);
        }
        if (strategy == MaskStrategy.NUMERIC_NOISE) {
            return perturbNumeric(original, col);
        }

        String origStr = original.toString();
        if (origStr.isBlank()) return original;

        String cacheKey = strategy.name() + "::" + origStr.trim().toLowerCase(Locale.ROOT);
        Object cached = tokenCache.get(cacheKey);
        if (cached == null) {
            cached = synthesizeReplacement(origStr, strategy);
            // Bounded cache prevents OOM on multi-million-row migrations while still accelerating repeated tokens
            if (tokenCache.size() < MAX_TOKEN_CACHE_ENTRIES) {
                tokenCache.putIfAbsent(cacheKey, cached);
            }
        }
        if (cached instanceof String s && col != null && col.length() != null && col.length() > 0 && s.length() > col.length()) {
            return s.substring(0, col.length());
        }
        return cached;
    }

    /**
     * Exact inverse of {@link #maskValue(Object, ColumnDef, MaskStrategy, FpeColumnConfig)} for
     * reversible {@code FPE_*} strategies under the same seed, secret salt, and tweak.
     */
    public Object unmaskValue(Object masked, MaskStrategy strategy, FpeColumnConfig fpeConfig) {
        if (masked == null || strategy == null) return masked;
        if (!isFpe(strategy)) {
            throw new UnsupportedOperationException("Strategy " + strategy + " is one-way and cannot be unmasked");
        }
        return transformFpe(masked, strategy, fpeConfig, false);
    }

    public FormatPreservingCipher fpeCipher() {
        return fpeCipher;
    }

    private FormatPreservingCipher cipherFor(FpeColumnConfig cfg) {
        return cfg.effectiveAlgorithm() == FpeAlgorithm.LEGACY_FEISTEL ? legacyFpeCipher : fpeCipher;
    }

    private Object transformFpe(Object input, MaskStrategy strategy, FpeColumnConfig fpeConfig, boolean encrypt) {
        FpeColumnConfig cfg = fpeConfig != null ? fpeConfig : FpeColumnConfig.EMPTY;
        FormatPreservingCipher cipher = cipherFor(cfg);
        String tweak = FormatPreservingCipher.effectiveTweak(cfg, strategy.name());
        return switch (strategy) {
            case FPE_FORMAT -> {
                String s = input.toString();
                int pre = cfg.getPreservePrefix() != null ? cfg.getPreservePrefix() : 0;
                int suf = cfg.getPreserveSuffix() != null ? cfg.getPreserveSuffix() : 0;
                yield encrypt ? cipher.encryptFormat(s, tweak, pre, suf) : cipher.decryptFormat(s, tweak, pre, suf);
            }
            case FPE_SSN -> {
                String s = input.toString();
                int pre = cfg.getPreservePrefix() != null ? cfg.getPreservePrefix() : 0;
                int suf = cfg.getPreserveSuffix() != null ? cfg.getPreserveSuffix() : 0;
                yield encrypt ? cipher.encryptFormat(s, tweak + "#SSN", pre, suf) : cipher.decryptFormat(s, tweak + "#SSN", pre, suf);
            }
            case FPE_CREDIT_CARD -> {
                String s = input.toString();
                yield encrypt ? cipher.encryptCreditCard(s, cfg, tweak) : cipher.decryptCreditCard(s, cfg, tweak);
            }
            case FPE_IBAN -> {
                String s = input.toString();
                yield encrypt ? cipher.encryptIban(s, cfg, tweak) : cipher.decryptIban(s, cfg, tweak);
            }
            case FPE_INTEGER -> transformFpeInteger(input, cfg, cipher, tweak, encrypt);
            default -> input;
        };
    }

    private Object transformFpeInteger(
            Object input, FpeColumnConfig cfg, FormatPreservingCipher cipher, String tweak, boolean encrypt
    ) {
        boolean hasExplicitRange = cfg.getMinValue() != null && cfg.getMaxValue() != null
                && cfg.getMaxValue() >= cfg.getMinValue();
        if (input instanceof Integer i) {
            if (hasExplicitRange) {
                long lo = Math.max(Integer.MIN_VALUE, cfg.getMinValue());
                long hi = Math.min(Integer.MAX_VALUE, cfg.getMaxValue());
                return (int) (encrypt ? cipher.encryptRange(i, lo, hi, tweak) : cipher.decryptRange(i, lo, hi, tweak));
            }
            return encrypt ? cipher.encryptDigitPreservingInt(i, tweak) : cipher.decryptDigitPreservingInt(i, tweak);
        }
        if (input instanceof Long l) {
            if (hasExplicitRange) {
                return encrypt
                        ? cipher.encryptRange(l, cfg.getMinValue(), cfg.getMaxValue(), tweak)
                        : cipher.decryptRange(l, cfg.getMinValue(), cfg.getMaxValue(), tweak);
            }
            return encrypt ? cipher.encryptDigitPreservingLong(l, tweak) : cipher.decryptDigitPreservingLong(l, tweak);
        }
        if (input instanceof Short s) {
            short sv = s;
            if (sv == 0 || sv == Short.MIN_VALUE) return sv;
            boolean neg = sv < 0;
            int abs = neg ? -sv : sv;
            if (hasExplicitRange) {
                long lo = Math.max(Short.MIN_VALUE, cfg.getMinValue());
                long hi = Math.min(Short.MAX_VALUE, cfg.getMaxValue());
                return (short) (encrypt ? cipher.encryptRange(sv, lo, hi, tweak) : cipher.decryptRange(sv, lo, hi, tweak));
            }
            if (abs >= 10_000) {
                long out = encrypt
                        ? cipher.encryptRange(abs, 10_000, Short.MAX_VALUE, tweak + "#S5")
                        : cipher.decryptRange(abs, 10_000, Short.MAX_VALUE, tweak + "#S5");
                return (short) (neg ? -out : out);
            }
            int out = encrypt ? cipher.encryptDigitPreservingInt(abs, tweak) : cipher.decryptDigitPreservingInt(abs, tweak);
            return (short) (neg ? -out : out);
        }
        if (input instanceof BigDecimal bd) {
            if (bd.stripTrailingZeros().scale() <= 0) {
                try {
                    long lv = bd.longValueExact();
                    long out = hasExplicitRange
                            ? (encrypt ? cipher.encryptRange(lv, cfg.getMinValue(), cfg.getMaxValue(), tweak)
                            : cipher.decryptRange(lv, cfg.getMinValue(), cfg.getMaxValue(), tweak))
                            : (encrypt ? cipher.encryptDigitPreservingLong(lv, tweak)
                            : cipher.decryptDigitPreservingLong(lv, tweak));
                    return BigDecimal.valueOf(out).setScale(Math.max(0, bd.scale()), RoundingMode.UNNECESSARY);
                } catch (ArithmeticException ignored) {
                    // Exceeds long range; fall through to digit-wise FPE
                }
            } else {
                try {
                    long unscaled = bd.unscaledValue().longValueExact();
                    long out = encrypt
                            ? cipher.encryptDigitPreservingLong(unscaled, tweak + "#SC" + bd.scale())
                            : cipher.decryptDigitPreservingLong(unscaled, tweak + "#SC" + bd.scale());
                    return BigDecimal.valueOf(out, bd.scale());
                } catch (ArithmeticException ignored) {
                    // Exceeds long range; fall through
                }
            }
            String s = bd.toPlainString();
            return new BigDecimal(encrypt ? cipher.encryptFormat(s, tweak, 0, 0) : cipher.decryptFormat(s, tweak, 0, 0));
        }
        String raw = input.toString().trim();
        boolean plainInt = raw.matches("-?[1-9]\\d{0,17}") || "0".equals(raw);
        if (plainInt) {
            try {
                long lv = Long.parseLong(raw);
                long out = hasExplicitRange
                        ? (encrypt ? cipher.encryptRange(lv, cfg.getMinValue(), cfg.getMaxValue(), tweak)
                        : cipher.decryptRange(lv, cfg.getMinValue(), cfg.getMaxValue(), tweak))
                        : (encrypt ? cipher.encryptDigitPreservingLong(lv, tweak)
                        : cipher.decryptDigitPreservingLong(lv, tweak));
                return Long.toString(out);
            } catch (NumberFormatException ignored) {}
        }
        return encrypt ? cipher.encryptFormat(raw, tweak, 0, 0) : cipher.decryptFormat(raw, tweak, 0, 0);
    }

    private Object shiftDate(Object original) {
        long h = hmac64("DATE_SHIFT::" + original);
        int deltaDays = (int) (Math.floorMod(h, 61) - 30);
        if (deltaDays == 0) deltaDays = 7;
        if (original instanceof LocalDate d) return d.plusDays(deltaDays);
        if (original instanceof LocalDateTime dt) return dt.plusDays(deltaDays);
        try {
            LocalDate parsed = LocalDate.parse(original.toString().substring(0, 10));
            return parsed.plusDays(deltaDays).toString();
        } catch (Exception e) {
            return original;
        }
    }

    private Object perturbNumeric(Object original, ColumnDef col) {
        long h = hmac64("NUMERIC_NOISE::" + original);
        double rawFactor = 0.85 + (Math.floorMod(h, 3001) / 10_000.0);
        if (Math.abs(rawFactor - 1.0) < 0.015) rawFactor = 1.07;

        int scale = (col != null && col.scale() != null && col.scale() >= 0) ? col.scale() : 2;
        if (original instanceof BigDecimal bd) {
            return bd.multiply(BigDecimal.valueOf(rawFactor)).setScale(scale, RoundingMode.HALF_UP);
        }
        if (original instanceof Integer i) {
            int next = (int) Math.round(i * rawFactor);
            return next == i ? i + 1 : next;
        }
        if (original instanceof Long l) {
            long next = Math.round(l * rawFactor);
            return next == l ? l + 1L : next;
        }
        if (original instanceof Number n) {
            return BigDecimal.valueOf(n.doubleValue() * rawFactor).setScale(scale, RoundingMode.HALF_UP).doubleValue();
        }
        return original;
    }

    private Object constantForColumn(Object original, ColumnDef col) {
        if (original instanceof Number) return 0;
        if (original instanceof LocalDate) return LocalDate.of(2000, 1, 1);
        if (original instanceof LocalDateTime) return LocalDateTime.of(2000, 1, 1, 0, 0);
        String val = "REDACTED";
        if (col != null && col.length() != null && col.length() > 0 && val.length() > col.length()) {
            return val.substring(0, col.length());
        }
        return val;
    }

    private String synthesizeReplacement(String original, MaskStrategy strategy) {
        byte[] digest = hmacBytes(strategy.name() + "::" + original.trim().toLowerCase(Locale.ROOT));
        long h1 = ByteBuffer.wrap(digest, 0, 8).getLong();
        long h2 = ByteBuffer.wrap(digest, 8, 8).getLong();
        int idx1 = (int) Math.floorMod(h1, POOL_SIZE);
        int idx2 = (int) Math.floorMod(h2, POOL_SIZE);

        return switch (strategy) {
            case FIRST_NAME -> firstNames[idx1];
            case LAST_NAME -> lastNames[idx2];
            case FULL_NAME -> firstNames[idx1] + " " + lastNames[idx2];
            case EMAIL -> {
                String fn = asciiLetters(firstNames[idx1], "user");
                String ln = asciiLetters(lastNames[idx2], "masked");
                yield fn + "." + ln + (Math.floorMod(h1 ^ h2, 900) + 100) + "@example.test";
            }
            case EMAIL_PRESERVE_DOMAIN -> {
                int at = original.indexOf('@');
                String domain = (at > 0 && at < original.length() - 1) ? original.substring(at + 1).trim() : "example.test";
                String fn = asciiLetters(firstNames[idx1], "user");
                String ln = asciiLetters(lastNames[idx2], "masked");
                yield fn + "." + ln + (Math.floorMod(h1 ^ h2, 900) + 100) + "@" + domain;
            }
            case PHONE -> String.format("%03d-%03d-%04d",
                    200 + (int) Math.floorMod(h1, 799),
                    200 + (int) Math.floorMod(h2, 799),
                    (int) Math.floorMod(h1 >>> 16, 10000));
            case SSN -> String.format("9%02d-%02d-%04d",
                    (int) Math.floorMod(h1, 100),
                    1 + (int) Math.floorMod(h2, 98),
                    1 + (int) Math.floorMod(h1 >>> 20, 9998));
            case ADDRESS -> (100 + (int) Math.floorMod(h1, 9899)) + " " + streets[idx2];
            case CITY -> cities[idx1];
            case ZIP -> String.format("%05d", 10000 + (int) Math.floorMod(h1, 89999));
            case COMPANY -> companies[idx1];
            case ACCOUNT_CODE, HASH_PRESERVE_FORMAT -> formatPreservingMask(original, new Random(h1));
            case CREDIT_CARD -> String.format("4242-%04d-%04d-%04d",
                    (int) Math.floorMod(h1, 10000),
                    (int) Math.floorMod(h2, 10000),
                    (int) Math.floorMod(h1 ^ h2, 10000));
            case TEXT_REDACT -> "[REDACTED-" + Long.toHexString(Math.floorMod(h1, 0xFFFFFFL)) + "]";
            case DATE_SHIFT, NUMERIC_NOISE, NULLIFY, CONSTANT,
                 FPE_FORMAT, FPE_CREDIT_CARD, FPE_SSN, FPE_IBAN, FPE_INTEGER -> "[MASKED]";
        };
    }

    private static String asciiLetters(String s, String fallback) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = Character.toLowerCase(s.charAt(i));
            if (c >= 'a' && c <= 'z') sb.append(c);
        }
        return sb.isEmpty() ? fallback : sb.toString();
    }

    private static String formatPreservingMask(String original, Random rng) {
        StringBuilder sb = new StringBuilder(original.length());
        for (int i = 0; i < original.length(); i++) {
            char c = original.charAt(i);
            if (c >= '0' && c <= '9') sb.append((char) ('0' + rng.nextInt(10)));
            else if (c >= 'A' && c <= 'Z') sb.append((char) ('A' + rng.nextInt(26)));
            else if (c >= 'a' && c <= 'z') sb.append((char) ('a' + rng.nextInt(26)));
            else sb.append(c);
        }
        return sb.toString();
    }

    private byte[] hmacBytes(String input) {
        Mac mac = threadLocalMac.get();
        mac.reset();
        return mac.doFinal(input.getBytes(StandardCharsets.UTF_8));
    }

    private long hmac64(String input) {
        return ByteBuffer.wrap(hmacBytes(input), 0, 8).getLong();
    }
}
