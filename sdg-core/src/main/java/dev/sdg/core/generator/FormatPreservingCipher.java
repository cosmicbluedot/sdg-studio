package dev.sdg.core.generator;

import dev.sdg.core.config.FpeColumnConfig;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Locale;

/**
 * Pure-Java, thread-safe, deterministic, bijective Format-Preserving Encryption (FPE) engine built
 * on a 10-round unbalanced Feistel permutation with an {@code HmacSHA256} PRF and Black–Rogaway
 * cycle walking.
 * <p>
 * Properties:
 * <ul>
 *   <li><b>Exact bijection</b>: 1-to-1 and onto the exact format domain {@code [0, M)}, guaranteeing
 *       zero collisions on {@code UNIQUE} / {@code PK} columns and exact reversibility via {@code decrypt*}.</li>
 *   <li><b>Mixed-radix format preservation</b>: encrypts {@code [0-9]}, {@code [A-Z]}, and {@code [a-z]}
 *       within their own character classes while keeping delimiters/punctuation in place, plus optional
 *       prefix/suffix preservation and Luhn / ISO 7064 mod-97 check-digit recomputation.</li>
 *   <li><b>Stateless &amp; fast</b>: uses a primitive {@code long} overflow-free fast path for domains
 *       {@code M <= 2^60} (SSNs, phones, PANs, 18-digit IDs, short alphanumeric codes) and counter-expanded
 *       {@link BigInteger} arithmetic (modular bias {@code < 2^-64}) for larger domains such as IBANs.</li>
 * </ul>
 * Note: This is an HMAC-SHA256 Feistel cycle-walking construction (not a NIST-certified AES-FF1
 * module). Very small domains (e.g. {@code M < 1,000}) inherently have small permutation spaces and
 * should not rely on FPE alone to resist brute-force guessing.
 */
public final class FormatPreservingCipher {

    private static final int ROUNDS = 10; // strictly even
    private static final long FAST_DOMAIN_LIMIT = 1L << 60;
    private static final BigInteger BIG_97 = BigInteger.valueOf(97);
    private static final BigInteger BIG_98 = BigInteger.valueOf(98);

    private static final long[] POW10 = {
            1L, 10L, 100L, 1_000L, 10_000L, 100_000L, 1_000_000L, 10_000_000L, 100_000_000L,
            1_000_000_000L, 10_000_000_000L, 100_000_000_000L, 1_000_000_000_000L,
            10_000_000_000_000L, 100_000_000_000_000L, 1_000_000_000_000_000L,
            10_000_000_000_000_000L, 100_000_000_000_000_000L, 1_000_000_000_000_000_000L
    };

    private final SecretKeySpec keySpec;
    private final ThreadLocal<Mac> threadLocalMac;

    public FormatPreservingCipher(long seed, String secretSalt) {
        String material = "sdg-fpe-v1::" + seed + "::" + (secretSalt != null ? secretSalt : "");
        this.keySpec = new SecretKeySpec(material.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
        this.threadLocalMac = ThreadLocal.withInitial(() -> {
            try {
                Mac mac = Mac.getInstance("HmacSHA256");
                mac.init(this.keySpec);
                return mac;
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException("HmacSHA256 unavailable in JVM", e);
            }
        });
    }

    /** Bijectively encrypts {@code x} in {@code [0, domainSize)} under {@code tweak}. */
    public long encryptIndex(long x, long domainSize, String tweak) {
        if (domainSize <= 1L) return x;
        if (x < 0L || x >= domainSize) {
            throw new IllegalArgumentException("Index " + x + " out of range [0, " + domainSize + ")");
        }
        if (domainSize > FAST_DOMAIN_LIMIT) {
            return encryptBigIndex(BigInteger.valueOf(x), BigInteger.valueOf(domainSize), tweak).longValueExact();
        }
        byte[] tweakBytes = tweakBytes(tweak);
        long a = Math.max(2L, ceilSqrt(domainSize));
        long b = Math.max(2L, (domainSize + a - 1L) / a);
        long cur = x;
        do {
            cur = feistelEncryptLong(cur, a, b, tweakBytes);
        } while (cur >= domainSize);
        return cur;
    }

    /** Exact inverse of {@link #encryptIndex(long, long, String)}. */
    public long decryptIndex(long y, long domainSize, String tweak) {
        if (domainSize <= 1L) return y;
        if (y < 0L || y >= domainSize) {
            throw new IllegalArgumentException("Index " + y + " out of range [0, " + domainSize + ")");
        }
        if (domainSize > FAST_DOMAIN_LIMIT) {
            return decryptBigIndex(BigInteger.valueOf(y), BigInteger.valueOf(domainSize), tweak).longValueExact();
        }
        byte[] tweakBytes = tweakBytes(tweak);
        long a = Math.max(2L, ceilSqrt(domainSize));
        long b = Math.max(2L, (domainSize + a - 1L) / a);
        long cur = y;
        do {
            cur = feistelDecryptLong(cur, a, b, tweakBytes);
        } while (cur >= domainSize);
        return cur;
    }

    /** Bijectively encrypts arbitrary-precision {@code x} in {@code [0, domainSize)}. */
    public BigInteger encryptBigIndex(BigInteger x, BigInteger domainSize, String tweak) {
        if (domainSize.compareTo(BigInteger.ONE) <= 0) return x;
        if (x.signum() < 0 || x.compareTo(domainSize) >= 0) {
            throw new IllegalArgumentException("BigInteger index out of range");
        }
        if (domainSize.compareTo(BigInteger.valueOf(FAST_DOMAIN_LIMIT)) <= 0) {
            return BigInteger.valueOf(encryptIndex(x.longValueExact(), domainSize.longValueExact(), tweak));
        }
        byte[] tweakBytes = tweakBytes(tweak);
        BigInteger[] sr = domainSize.sqrtAndRemainder();
        BigInteger a = sr[1].signum() == 0 ? sr[0] : sr[0].add(BigInteger.ONE);
        if (a.compareTo(BigInteger.TWO) < 0) a = BigInteger.TWO;
        BigInteger b = domainSize.add(a).subtract(BigInteger.ONE).divide(a);
        if (b.compareTo(BigInteger.TWO) < 0) b = BigInteger.TWO;

        BigInteger cur = x;
        do {
            cur = feistelEncryptBig(cur, a, b, tweakBytes);
        } while (cur.compareTo(domainSize) >= 0);
        return cur;
    }

    /** Exact inverse of {@link #encryptBigIndex(BigInteger, BigInteger, String)}. */
    public BigInteger decryptBigIndex(BigInteger y, BigInteger domainSize, String tweak) {
        if (domainSize.compareTo(BigInteger.ONE) <= 0) return y;
        if (y.signum() < 0 || y.compareTo(domainSize) >= 0) {
            throw new IllegalArgumentException("BigInteger index out of range");
        }
        if (domainSize.compareTo(BigInteger.valueOf(FAST_DOMAIN_LIMIT)) <= 0) {
            return BigInteger.valueOf(decryptIndex(y.longValueExact(), domainSize.longValueExact(), tweak));
        }
        byte[] tweakBytes = tweakBytes(tweak);
        BigInteger[] sr = domainSize.sqrtAndRemainder();
        BigInteger a = sr[1].signum() == 0 ? sr[0] : sr[0].add(BigInteger.ONE);
        if (a.compareTo(BigInteger.TWO) < 0) a = BigInteger.TWO;
        BigInteger b = domainSize.add(a).subtract(BigInteger.ONE).divide(a);
        if (b.compareTo(BigInteger.TWO) < 0) b = BigInteger.TWO;

        BigInteger cur = y;
        do {
            cur = feistelDecryptBig(cur, a, b, tweakBytes);
        } while (cur.compareTo(domainSize) >= 0);
        return cur;
    }

    /** Bijectively encrypts {@code value} within inclusive {@code [minInclusive, maxInclusive]}. */
    public long encryptRange(long value, long minInclusive, long maxInclusive, String tweak) {
        if (maxInclusive < minInclusive) {
            throw new IllegalArgumentException("maxInclusive must be >= minInclusive");
        }
        if (value < minInclusive || value > maxInclusive) {
            return value; // leave out-of-range sentinel intact rather than corrupting range
        }
        BigInteger min = BigInteger.valueOf(minInclusive);
        BigInteger size = BigInteger.valueOf(maxInclusive).subtract(min).add(BigInteger.ONE);
        BigInteger enc = encryptBigIndex(BigInteger.valueOf(value).subtract(min), size, tweak);
        return min.add(enc).longValueExact();
    }

    /** Exact inverse of {@link #encryptRange(long, long, long, String)}. */
    public long decryptRange(long value, long minInclusive, long maxInclusive, String tweak) {
        if (maxInclusive < minInclusive) {
            throw new IllegalArgumentException("maxInclusive must be >= minInclusive");
        }
        if (value < minInclusive || value > maxInclusive) {
            return value;
        }
        BigInteger min = BigInteger.valueOf(minInclusive);
        BigInteger size = BigInteger.valueOf(maxInclusive).subtract(min).add(BigInteger.ONE);
        BigInteger dec = decryptBigIndex(BigInteger.valueOf(value).subtract(min), size, tweak);
        return min.add(dec).longValueExact();
    }

    /** Bijectively encrypts a signed {@code long} while preserving sign and exact decimal digit count. */
    public long encryptDigitPreservingLong(long value, String tweak) {
        return transformDigitPreservingLong(value, tweak, true);
    }

    /** Exact inverse of {@link #encryptDigitPreservingLong(long, String)}. */
    public long decryptDigitPreservingLong(long value, String tweak) {
        return transformDigitPreservingLong(value, tweak, false);
    }

    private long transformDigitPreservingLong(long value, String tweak, boolean encrypt) {
        if (value == 0L || value == Long.MIN_VALUE) return value;
        boolean neg = value < 0L;
        long abs = neg ? -value : value;
        int digits = decimalDigits(abs);
        long lo = POW10[digits - 1];
        long hi = (digits == 19) ? Long.MAX_VALUE : POW10[digits] - 1L;
        String tag = (digits <= 9) ? "#D" + digits : "#L" + digits;
        String effTweak = (tweak != null ? tweak : "") + tag;
        long out = encrypt ? encryptRange(abs, lo, hi, effTweak) : decryptRange(abs, lo, hi, effTweak);
        return neg ? -out : out;
    }

    /** Bijectively encrypts a signed {@code int} while preserving sign, digit count, and 32-bit bounds. */
    public int encryptDigitPreservingInt(int value, String tweak) {
        return transformDigitPreservingInt(value, tweak, true);
    }

    /** Exact inverse of {@link #encryptDigitPreservingInt(int, String)}. */
    public int decryptDigitPreservingInt(int value, String tweak) {
        return transformDigitPreservingInt(value, tweak, false);
    }

    private int transformDigitPreservingInt(int value, String tweak, boolean encrypt) {
        if (value == 0 || value == Integer.MIN_VALUE) return value;
        boolean neg = value < 0;
        long abs = neg ? -(long) value : value;
        int digits = decimalDigits(abs);
        long lo = POW10[digits - 1];
        long hi = (digits == 10) ? Integer.MAX_VALUE : POW10[digits] - 1L;
        String tag = (digits <= 9) ? "#D" + digits : "#I10";
        String effTweak = (tweak != null ? tweak : "") + tag;
        long out = encrypt ? encryptRange(abs, lo, hi, effTweak) : decryptRange(abs, lo, hi, effTweak);
        return (int) (neg ? -out : out);
    }

    /**
     * Encrypts active ASCII characters ({@code 0-9}, {@code A-Z}, {@code a-z}) within their own class
     * while leaving all delimiters/symbols and optional leading/trailing active characters untouched.
     */
    public String encryptFormat(String input, String tweak, int preservePrefix, int preserveSuffix) {
        return transformFormat(input, tweak, preservePrefix, preserveSuffix, true);
    }

    /** Exact inverse of {@link #encryptFormat(String, String, int, int)}. */
    public String decryptFormat(String input, String tweak, int preservePrefix, int preserveSuffix) {
        return transformFormat(input, tweak, preservePrefix, preserveSuffix, false);
    }

    private String transformFormat(String input, String tweak, int preservePrefix, int preserveSuffix, boolean encrypt) {
        if (input == null || input.isEmpty()) return input;
        int pre = Math.max(0, preservePrefix);
        int suf = Math.max(0, preserveSuffix);

        int[] positions = new int[input.length()];
        int[] radices = new int[input.length()];
        char[] bases = new char[input.length()];
        int activeCount = 0;

        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (c >= '0' && c <= '9') {
                positions[activeCount] = i; radices[activeCount] = 10; bases[activeCount] = '0'; activeCount++;
            } else if (c >= 'A' && c <= 'Z') {
                positions[activeCount] = i; radices[activeCount] = 26; bases[activeCount] = 'A'; activeCount++;
            } else if (c >= 'a' && c <= 'z') {
                positions[activeCount] = i; radices[activeCount] = 26; bases[activeCount] = 'a'; activeCount++;
            }
        }
        int start = pre;
        int end = activeCount - suf;
        if (end <= start) return input;

        BigInteger domain = BigInteger.ONE;
        BigInteger value = BigInteger.ZERO;
        StringBuilder shapeTag = new StringBuilder(end - start);
        for (int i = start; i < end; i++) {
            int r = radices[i];
            int d = input.charAt(positions[i]) - bases[i];
            domain = domain.multiply(BigInteger.valueOf(r));
            value = value.multiply(BigInteger.valueOf(r)).add(BigInteger.valueOf(d));
            shapeTag.append(r == 10 ? '9' : (bases[i] == 'A' ? 'A' : 'a'));
        }

        String effTweak = (tweak != null ? tweak : "") + "#" + shapeTag;
        BigInteger outVal = encrypt
                ? encryptBigIndex(value, domain, effTweak)
                : decryptBigIndex(value, domain, effTweak);

        char[] chars = input.toCharArray();
        BigInteger rem = outVal;
        for (int i = end - 1; i >= start; i--) {
            BigInteger[] qr = rem.divideAndRemainder(BigInteger.valueOf(radices[i]));
            chars[positions[i]] = (char) (bases[i] + qr[1].intValue());
            rem = qr[0];
        }
        return new String(chars);
    }

    /** Bijectively encrypts a payment card string, preserving delimiters, optional BIN prefix, and Luhn check digit. */
    public String encryptCreditCard(String input, FpeColumnConfig cfg, String defaultTweak) {
        return transformCreditCard(input, cfg, defaultTweak, true);
    }

    /** Exact inverse of {@link #encryptCreditCard(String, FpeColumnConfig, String)} for any Luhn-valid card. */
    public String decryptCreditCard(String input, FpeColumnConfig cfg, String defaultTweak) {
        return transformCreditCard(input, cfg, defaultTweak, false);
    }

    private String transformCreditCard(String input, FpeColumnConfig cfg, String defaultTweak, boolean encrypt) {
        if (input == null || input.isEmpty()) return input;
        FpeColumnConfig c = cfg != null ? cfg : FpeColumnConfig.EMPTY;
        int[] digitPos = new int[input.length()];
        int count = 0;
        for (int i = 0; i < input.length(); i++) {
            char ch = input.charAt(i);
            if (ch >= '0' && ch <= '9') digitPos[count++] = i;
        }
        if (count < 2) return input;

        boolean keepCheck = c.isPreserveCheckDigitEffective();
        int pre = c.getPreservePrefix() != null ? c.getPreservePrefix() : (count >= 12 ? 6 : 0);
        int suf = c.getPreserveSuffix() != null ? c.getPreserveSuffix() : 0;
        String tweak = effectiveTweak(c, defaultTweak);

        if (!keepCheck) {
            return transformFormat(input, tweak, pre, suf, encrypt);
        }
        // Build payload digits excluding final Luhn check digit
        int payloadLen = count - 1;
        StringBuilder payload = new StringBuilder(payloadLen);
        for (int i = 0; i < payloadLen; i++) payload.append(input.charAt(digitPos[i]));
        String transformed = transformFormat(payload.toString(), tweak + "#PAN", pre, suf, encrypt);

        char[] chars = input.toCharArray();
        int sum = 0;
        for (int i = 0; i < payloadLen; i++) {
            char dc = transformed.charAt(i);
            chars[digitPos[i]] = dc;
        }
        for (int i = 0; i < payloadLen; i++) {
            int d = transformed.charAt(payloadLen - 1 - i) - '0';
            if (i % 2 == 0) {
                d *= 2;
                if (d > 9) d -= 9;
            }
            sum += d;
        }
        int checkDigit = (10 - (sum % 10)) % 10;
        chars[digitPos[count - 1]] = (char) ('0' + checkDigit);
        return new String(chars);
    }

    /** Bijectively encrypts an ISO 13616 IBAN, preserving country code, spacing, and mod-97 check digits. */
    public String encryptIban(String input, FpeColumnConfig cfg, String defaultTweak) {
        return transformIban(input, cfg, defaultTweak, true);
    }

    /** Exact inverse of {@link #encryptIban(String, FpeColumnConfig, String)} for any mod-97-valid IBAN. */
    public String decryptIban(String input, FpeColumnConfig cfg, String defaultTweak) {
        return transformIban(input, cfg, defaultTweak, false);
    }

    private String transformIban(String input, FpeColumnConfig cfg, String defaultTweak, boolean encrypt) {
        if (input == null || input.isEmpty()) return input;
        FpeColumnConfig c = cfg != null ? cfg : FpeColumnConfig.EMPTY;
        String tweak = effectiveTweak(c, defaultTweak);

        int[] alnumPos = new int[input.length()];
        int count = 0;
        for (int i = 0; i < input.length(); i++) {
            char ch = input.charAt(i);
            if ((ch >= '0' && ch <= '9') || (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z')) {
                alnumPos[count++] = i;
            }
        }
        if (count < 6
                || !Character.isLetter(input.charAt(alnumPos[0]))
                || !Character.isLetter(input.charAt(alnumPos[1]))
                || !Character.isDigit(input.charAt(alnumPos[2]))
                || !Character.isDigit(input.charAt(alnumPos[3]))) {
            return transformFormat(input, tweak, c.getPreservePrefix() != null ? c.getPreservePrefix() : 0,
                    c.getPreserveSuffix() != null ? c.getPreserveSuffix() : 0, encrypt);
        }

        int bbanPre = c.getPreservePrefix() != null ? Math.max(0, c.getPreservePrefix() - 4) : 0;
        int bbanSuf = c.getPreserveSuffix() != null ? c.getPreserveSuffix() : 0;
        StringBuilder bban = new StringBuilder(count - 4);
        for (int i = 4; i < count; i++) bban.append(input.charAt(alnumPos[i]));
        String country = ("" + input.charAt(alnumPos[0]) + input.charAt(alnumPos[1])).toUpperCase(Locale.ROOT);
        String newBban = transformFormat(bban.toString(), tweak + "#IBAN#" + country, bbanPre, bbanSuf, encrypt);

        char[] chars = input.toCharArray();
        for (int i = 4; i < count; i++) {
            chars[alnumPos[i]] = newBban.charAt(i - 4);
        }
        if (c.isPreserveCheckDigitEffective()) {
            String rearranged = newBban.toUpperCase(Locale.ROOT) + country + "00";
            StringBuilder digits = new StringBuilder(rearranged.length() * 2);
            for (int i = 0; i < rearranged.length(); i++) {
                char ch = rearranged.charAt(i);
                if (ch >= '0' && ch <= '9') digits.append(ch);
                else digits.append(ch - 'A' + 10);
            }
            int check = BIG_98.subtract(new BigInteger(digits.toString()).mod(BIG_97)).intValue();
            chars[alnumPos[2]] = (char) ('0' + (check / 10));
            chars[alnumPos[3]] = (char) ('0' + (check % 10));
        }
        return new String(chars);
    }

    public static String effectiveTweak(FpeColumnConfig cfg, String fallback) {
        if (cfg != null && cfg.getTweak() != null && !cfg.getTweak().isBlank()) {
            return cfg.getTweak().trim();
        }
        return fallback != null ? fallback : "FPE";
    }

    private long feistelEncryptLong(long x, long a, long b, byte[] tweak) {
        long l = x % a;
        long r = x / a;
        for (int round = 0; round < ROUNDS; round++) {
            if ((round & 1) == 0) {
                long f = prfLong(round, r, a, tweak);
                l = (l >= a - f) ? (l - (a - f)) : (l + f);
            } else {
                long f = prfLong(round, l, b, tweak);
                r = (r >= b - f) ? (r - (b - f)) : (r + f);
            }
        }
        return r * a + l;
    }

    private long feistelDecryptLong(long y, long a, long b, byte[] tweak) {
        long l = y % a;
        long r = y / a;
        for (int round = ROUNDS - 1; round >= 0; round--) {
            if ((round & 1) == 1) {
                long f = prfLong(round, l, b, tweak);
                r = (r >= f) ? (r - f) : (r + (b - f));
            } else {
                long f = prfLong(round, r, a, tweak);
                l = (l >= f) ? (l - f) : (l + (a - f));
            }
        }
        return r * a + l;
    }

    private BigInteger feistelEncryptBig(BigInteger x, BigInteger a, BigInteger b, byte[] tweak) {
        BigInteger[] qr = x.divideAndRemainder(a);
        BigInteger r = qr[0];
        BigInteger l = qr[1];
        for (int round = 0; round < ROUNDS; round++) {
            if ((round & 1) == 0) {
                l = l.add(prfBig(round, r, a, tweak)).mod(a);
            } else {
                r = r.add(prfBig(round, l, b, tweak)).mod(b);
            }
        }
        return r.multiply(a).add(l);
    }

    private BigInteger feistelDecryptBig(BigInteger y, BigInteger a, BigInteger b, byte[] tweak) {
        BigInteger[] qr = y.divideAndRemainder(a);
        BigInteger r = qr[0];
        BigInteger l = qr[1];
        for (int round = ROUNDS - 1; round >= 0; round--) {
            if ((round & 1) == 1) {
                r = r.subtract(prfBig(round, l, b, tweak)).mod(b);
            } else {
                l = l.subtract(prfBig(round, r, a, tweak)).mod(a);
            }
        }
        return r.multiply(a).add(l);
    }

    private long prfLong(int round, long half, long mod, byte[] tweak) {
        Mac mac = threadLocalMac.get();
        mac.reset();
        ByteBuffer hdr = ByteBuffer.allocate(4 + tweak.length + 1 + 8 + 8);
        hdr.putInt(tweak.length).put(tweak).put((byte) round).putLong(mod).putLong(half);
        byte[] digest = mac.doFinal(hdr.array());
        // Use 128-bit slice when mod is large to keep modular reduction bias negligible (< 2^-68)
        if (mod > (1L << 24)) {
            byte[] hi16 = new byte[16];
            System.arraycopy(digest, 0, hi16, 0, 16);
            return new BigInteger(1, hi16).mod(BigInteger.valueOf(mod)).longValue();
        }
        long raw = ByteBuffer.wrap(digest, 0, 8).getLong();
        return Long.remainderUnsigned(raw, mod);
    }

    private BigInteger prfBig(int round, BigInteger half, BigInteger mod, byte[] tweak) {
        // Request at least mod.bitLength() + 64 random bits to keep modular bias < 2^-64
        int neededBytes = Math.max(32, (mod.bitLength() + 64 + 7) / 8);
        int blocks = (neededBytes + 31) / 32;
        byte[] out = new byte[blocks * 32];
        byte[] halfBytes = half.toByteArray();
        byte[] modBytes = mod.toByteArray();
        Mac mac = threadLocalMac.get();
        ByteBuffer meta = ByteBuffer.allocate(4 + tweak.length + 1 + 4 + modBytes.length + 4 + halfBytes.length + 4);
        meta.putInt(tweak.length).put(tweak).put((byte) round)
                .putInt(modBytes.length).put(modBytes)
                .putInt(halfBytes.length).put(halfBytes);
        int counterPos = meta.position();
        byte[] arr = meta.array();
        for (int ctr = 0; ctr < blocks; ctr++) {
            arr[counterPos] = (byte) (ctr >>> 24);
            arr[counterPos + 1] = (byte) (ctr >>> 16);
            arr[counterPos + 2] = (byte) (ctr >>> 8);
            arr[counterPos + 3] = (byte) ctr;
            mac.reset();
            byte[] digest = mac.doFinal(arr);
            System.arraycopy(digest, 0, out, ctr * 32, 32);
        }
        return new BigInteger(1, out).mod(mod);
    }

    private static byte[] tweakBytes(String tweak) {
        return (tweak == null || tweak.isEmpty()) ? new byte[0] : tweak.getBytes(StandardCharsets.UTF_8);
    }

    private static long ceilSqrt(long n) {
        long r = (long) Math.sqrt(n);
        while (r * r < n) r++;
        while ((r - 1) * (r - 1) >= n) r--;
        return r;
    }

    private static int decimalDigits(long positive) {
        int d = 1;
        while (d < 19 && positive >= POW10[d]) d++;
        return d;
    }
}
