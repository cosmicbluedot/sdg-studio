package dev.sdg.core.generator;

import dev.sdg.core.api.PublicApi;
import org.bouncycastle.crypto.fpe.FPEFF1Engine;
import org.bouncycastle.crypto.params.FPEParameters;
import org.bouncycastle.crypto.params.KeyParameter;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Objects;

/**
 * Thread-safe NIST SP 800-38G FF1 Format-Preserving Encryption engine backed by BouncyCastle
 * {@link FPEFF1Engine}.
 * <p>
 * Supports AES-128 (16-byte), AES-192 (24-byte), and AES-256 (32-byte) keys directly, as well as
 * deterministic AES-256 key derivation via RFC 5869 HKDF-SHA256 from {@code (seed, secretSalt)}.
 * <p>
 * Direct digit-level methods ({@link #encryptDigits(int, byte[], byte[])},
 * {@link #encryptDigits(int, short[], byte[])} and their inverses) execute standard NIST SP 800-38G
 * FF1 across radices {@code 2..65536} (enforcing the NIST SP 800-38G Rev. 1 minimum domain size
 * {@code radix^length >= 1,000,000} and {@code length >= 2}).
 * <p>
 * Arbitrary-domain index methods ({@link #encryptIndex(long, long, byte[])},
 * {@link #encryptBigIndex(BigInteger, BigInteger, byte[])} and their inverses) use NIST FF1 over
 * binary radix-2 digits with Black–Rogaway cycle walking (expected {@code < 2} iterations) whenever
 * {@code domainSize >= 1,000,000}, and fall back safely to an HKDF-derived 10-round HMAC-SHA256
 * Feistel cycle-walking permutation for small domains {@code 2 <= domainSize < 1,000,000}.
 */
@PublicApi
public final class NistFf1Cipher {

    /** Minimum domain size {@code radix^minlen} enforced by NIST SP 800-38G Rev. 1 / BouncyCastle FF1. */
    public static final long MIN_FF1_DOMAIN_SIZE = 1_000_000L;
    public static final int MIN_RADIX = 2;
    public static final int MAX_BYTE_RADIX = 256;
    public static final int MAX_RADIX = 65_536;

    private static final int SMALL_DOMAIN_ROUNDS = 10;
    private static final byte[] EMPTY_TWEAK = new byte[0];
    private static final byte[] HKDF_SALT = "sdg-fpe-ff1-v1-salt".getBytes(StandardCharsets.UTF_8);
    private static final byte[] HKDF_INFO_AES = "sdg-nist-sp800-38g-ff1-aes256".getBytes(StandardCharsets.UTF_8);
    private static final byte[] HKDF_INFO_SMALL = "sdg-small-domain-feistel-v1".getBytes(StandardCharsets.UTF_8);

    private final int keyBitLength;
    private final KeyParameter keyParam;
    private final ThreadLocal<FPEFF1Engine> threadLocalEngine;
    private final SecretKeySpec smallDomainKeySpec;
    private final ThreadLocal<Mac> threadLocalSmallDomainMac;

    /**
     * Constructs a NIST SP 800-38G FF1 cipher with a raw AES-128 (16-byte), AES-192 (24-byte), or
     * AES-256 (32-byte) key.
     */
    public NistFf1Cipher(byte[] aesKey) {
        Objects.requireNonNull(aesKey, "aesKey must not be null");
        if (aesKey.length != 16 && aesKey.length != 24 && aesKey.length != 32) {
            throw new IllegalArgumentException(
                    "AES key must be 16, 24, or 32 bytes (AES-128/192/256), got " + aesKey.length);
        }
        byte[] keyCopy = aesKey.clone();
        this.keyBitLength = keyCopy.length * 8;
        this.keyParam = new KeyParameter(keyCopy);
        this.threadLocalEngine = ThreadLocal.withInitial(FPEFF1Engine::new);
        byte[] smallKey = hkdfExpand(hkdfExtract(HKDF_SALT, keyCopy), HKDF_INFO_SMALL);
        this.smallDomainKeySpec = new SecretKeySpec(smallKey, "HmacSHA256");
        this.threadLocalSmallDomainMac = ThreadLocal.withInitial(this::initSmallDomainMac);
    }

    /**
     * Derives a deterministic 256-bit AES key via RFC 5869 HKDF-SHA256 from {@code seed} and
     * {@code secretSalt}.
     */
    public static NistFf1Cipher fromSeedAndSalt(long seed, String secretSalt) {
        String ikmText = "sdg-fpe-ff1-v1::" + seed + "::" + (secretSalt != null ? secretSalt : "");
        byte[] prk = hkdfExtract(HKDF_SALT, ikmText.getBytes(StandardCharsets.UTF_8));
        byte[] aes256Key = hkdfExpand(prk, HKDF_INFO_AES);
        return new NistFf1Cipher(aes256Key);
    }

    /** Returns the AES key size in bits ({@code 128}, {@code 192}, or {@code 256}). */
    public int keyBitLength() {
        return keyBitLength;
    }

    /**
     * Returns {@code true} if {@code (radix, length)} satisfies NIST SP 800-38G Rev. 1 bounds
     * ({@code 2 <= radix <= 65536}, {@code length >= 2}, and {@code radix^length >= 1,000,000}).
     */
    public static boolean meetsMinDomain(int radix, int length) {
        if (radix < MIN_RADIX || radix > MAX_RADIX || length < 2) {
            return false;
        }
        long prod = 1L;
        for (int i = 0; i < length; i++) {
            prod *= radix;
            if (prod >= MIN_FF1_DOMAIN_SIZE) {
                return true;
            }
        }
        return false;
    }

    /**
     * Encrypts radix-{@code radix} digits ({@code 2 <= radix <= 256}) using standard NIST SP 800-38G
     * FF1. Each unsigned byte in {@code plaintext} must be in {@code [0, radix)}.
     */
    public byte[] encryptDigits(int radix, byte[] plaintext, byte[] tweak) {
        return processByteDigits(radix, plaintext, tweak, true);
    }

    /** Exact inverse of {@link #encryptDigits(int, byte[], byte[])}. */
    public byte[] decryptDigits(int radix, byte[] ciphertext, byte[] tweak) {
        return processByteDigits(radix, ciphertext, tweak, false);
    }

    /**
     * Encrypts radix-{@code radix} digits ({@code 2 <= radix <= 65536}) using standard NIST SP 800-38G
     * FF1. Each unsigned 16-bit element ({@code v & 0xFFFF}) in {@code plaintext} must be in {@code [0, radix)}.
     */
    public short[] encryptDigits(int radix, short[] plaintext, byte[] tweak) {
        return processShortDigits(radix, plaintext, tweak, true);
    }

    /** Exact inverse of {@link #encryptDigits(int, short[], byte[])}. */
    public short[] decryptDigits(int radix, short[] ciphertext, byte[] tweak) {
        return processShortDigits(radix, ciphertext, tweak, false);
    }

    /**
     * Bijectively encrypts {@code x} in {@code [0, domainSize)}. Uses NIST SP 800-38G FF1 with
     * binary cycle walking when {@code domainSize >= 1,000,000}, and a keyed Feistel cycle-walking
     * fallback for smaller domains.
     */
    public long encryptIndex(long x, long domainSize, byte[] tweak) {
        return transformLongIndex(x, domainSize, tweak, true);
    }

    /** Exact inverse of {@link #encryptIndex(long, long, byte[])}. */
    public long decryptIndex(long y, long domainSize, byte[] tweak) {
        return transformLongIndex(y, domainSize, tweak, false);
    }

    /**
     * Bijectively encrypts arbitrary-precision {@code x} in {@code [0, domainSize)}. Uses NIST
     * SP 800-38G FF1 with binary cycle walking when {@code domainSize >= 1,000,000}, and delegates
     * smaller domains to the keyed small-domain Feistel fallback.
     */
    public BigInteger encryptBigIndex(BigInteger x, BigInteger domainSize, byte[] tweak) {
        return transformBigIndex(x, domainSize, tweak, true);
    }

    /** Exact inverse of {@link #encryptBigIndex(BigInteger, BigInteger, byte[])}. */
    public BigInteger decryptBigIndex(BigInteger y, BigInteger domainSize, byte[] tweak) {
        return transformBigIndex(y, domainSize, tweak, false);
    }

    private byte[] processByteDigits(int radix, byte[] input, byte[] tweak, boolean encrypt) {
        Objects.requireNonNull(input, "input digits must not be null");
        if (radix < MIN_RADIX || radix > MAX_BYTE_RADIX) {
            throw new IllegalArgumentException("Byte digit radix must be in [2, 256], got " + radix);
        }
        if (!meetsMinDomain(radix, input.length)) {
            throw new IllegalArgumentException(
                    "NIST SP 800-38G FF1 requires length >= 2 and radix^length >= " + MIN_FF1_DOMAIN_SIZE
                            + " (got radix=" + radix + ", length=" + input.length + ")");
        }
        for (int i = 0; i < input.length; i++) {
            int digit = input[i] & 0xFF;
            if (digit >= radix) {
                throw new IllegalArgumentException(
                        "Digit at index " + i + " (" + digit + ") out of range for radix " + radix);
            }
        }
        byte[] safeTweak = tweak != null ? tweak : EMPTY_TWEAK;
        FPEFF1Engine engine = threadLocalEngine.get();
        engine.init(encrypt, new FPEParameters(keyParam, radix, safeTweak));
        byte[] out = new byte[input.length];
        engine.processBlock(input, 0, input.length, out, 0);
        return out;
    }

    private short[] processShortDigits(int radix, short[] input, byte[] tweak, boolean encrypt) {
        Objects.requireNonNull(input, "input digits must not be null");
        if (radix < MIN_RADIX || radix > MAX_RADIX) {
            throw new IllegalArgumentException("Short digit radix must be in [2, 65536], got " + radix);
        }
        if (!meetsMinDomain(radix, input.length)) {
            throw new IllegalArgumentException(
                    "NIST SP 800-38G FF1 requires length >= 2 and radix^length >= " + MIN_FF1_DOMAIN_SIZE
                            + " (got radix=" + radix + ", length=" + input.length + ")");
        }
        if (radix <= MAX_BYTE_RADIX) {
            byte[] narrow = new byte[input.length];
            for (int i = 0; i < input.length; i++) {
                int digit = input[i] & 0xFFFF;
                if (digit >= radix) {
                    throw new IllegalArgumentException(
                            "Digit at index " + i + " (" + digit + ") out of range for radix " + radix);
                }
                narrow[i] = (byte) digit;
            }
            byte[] processed = processByteDigits(radix, narrow, tweak, encrypt);
            short[] out = new short[processed.length];
            for (int i = 0; i < processed.length; i++) {
                out[i] = (short) (processed[i] & 0xFF);
            }
            return out;
        }

        byte[] wideIn = new byte[input.length * 2];
        for (int i = 0; i < input.length; i++) {
            int digit = input[i] & 0xFFFF;
            if (digit >= radix) {
                throw new IllegalArgumentException(
                        "Digit at index " + i + " (" + digit + ") out of range for radix " + radix);
            }
            wideIn[i * 2] = (byte) (digit >>> 8);
            wideIn[i * 2 + 1] = (byte) digit;
        }
        byte[] safeTweak = tweak != null ? tweak : EMPTY_TWEAK;
        FPEFF1Engine engine = threadLocalEngine.get();
        engine.init(encrypt, new FPEParameters(keyParam, radix, safeTweak));
        byte[] wideOut = new byte[wideIn.length];
        engine.processBlock(wideIn, 0, wideIn.length, wideOut, 0);
        short[] out = new short[input.length];
        for (int i = 0; i < input.length; i++) {
            out[i] = (short) (((wideOut[i * 2] & 0xFF) << 8) | (wideOut[i * 2 + 1] & 0xFF));
        }
        return out;
    }

    private long transformLongIndex(long value, long domainSize, byte[] tweak, boolean encrypt) {
        if (domainSize <= 1L) {
            return value;
        }
        if (value < 0L || value >= domainSize) {
            throw new IllegalArgumentException("Index " + value + " out of range [0, " + domainSize + ")");
        }
        byte[] safeTweak = tweak != null ? tweak : EMPTY_TWEAK;
        if (domainSize < MIN_FF1_DOMAIN_SIZE) {
            return smallDomainFeistel(value, domainSize, safeTweak, encrypt);
        }

        int bits = 64 - Long.numberOfLeadingZeros(domainSize - 1L);
        FPEFF1Engine engine = threadLocalEngine.get();
        engine.init(encrypt, new FPEParameters(keyParam, 2, safeTweak));
        byte[] inBits = new byte[bits];
        byte[] outBits = new byte[bits];
        long cur = value;
        do {
            for (int i = 0; i < bits; i++) {
                inBits[i] = (byte) ((cur >>> (bits - 1 - i)) & 1L);
            }
            engine.processBlock(inBits, 0, bits, outBits, 0);
            long next = 0L;
            for (int i = 0; i < bits; i++) {
                next = (next << 1) | (outBits[i] & 1L);
            }
            cur = next;
        } while (cur >= domainSize);
        return cur;
    }

    private BigInteger transformBigIndex(BigInteger value, BigInteger domainSize, byte[] tweak, boolean encrypt) {
        Objects.requireNonNull(value, "value must not be null");
        Objects.requireNonNull(domainSize, "domainSize must not be null");
        if (domainSize.compareTo(BigInteger.ONE) <= 0) {
            return value;
        }
        if (value.signum() < 0 || value.compareTo(domainSize) >= 0) {
            throw new IllegalArgumentException("BigInteger index out of range");
        }
        if (domainSize.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) <= 0) {
            return BigInteger.valueOf(
                    transformLongIndex(value.longValueExact(), domainSize.longValueExact(), tweak, encrypt));
        }

        int bits = domainSize.subtract(BigInteger.ONE).bitLength();
        byte[] safeTweak = tweak != null ? tweak : EMPTY_TWEAK;
        FPEFF1Engine engine = threadLocalEngine.get();
        engine.init(encrypt, new FPEParameters(keyParam, 2, safeTweak));
        byte[] inBits = new byte[bits];
        byte[] outBits = new byte[bits];
        byte[] packed = new byte[(bits + 7) / 8];
        BigInteger cur = value;
        do {
            for (int i = 0; i < bits; i++) {
                inBits[i] = cur.testBit(bits - 1 - i) ? (byte) 1 : (byte) 0;
            }
            engine.processBlock(inBits, 0, bits, outBits, 0);
            java.util.Arrays.fill(packed, (byte) 0);
            for (int i = 0; i < bits; i++) {
                if (outBits[i] != 0) {
                    int bitFromLsb = bits - 1 - i;
                    int byteIdx = packed.length - 1 - (bitFromLsb >>> 3);
                    packed[byteIdx] |= (byte) (1 << (bitFromLsb & 7));
                }
            }
            cur = new BigInteger(1, packed);
        } while (cur.compareTo(domainSize) >= 0);
        return cur;
    }

    private long smallDomainFeistel(long x, long domainSize, byte[] tweak, boolean encrypt) {
        long a = Math.max(2L, ceilSqrt(domainSize));
        long b = Math.max(2L, (domainSize + a - 1L) / a);
        long cur = x;
        do {
            long l = cur % a;
            long r = cur / a;
            if (encrypt) {
                for (int round = 0; round < SMALL_DOMAIN_ROUNDS; round++) {
                    if ((round & 1) == 0) {
                        long f = smallPrf(round, r, a, tweak);
                        l = (l >= a - f) ? (l - (a - f)) : (l + f);
                    } else {
                        long f = smallPrf(round, l, b, tweak);
                        r = (r >= b - f) ? (r - (b - f)) : (r + f);
                    }
                }
            } else {
                for (int round = SMALL_DOMAIN_ROUNDS - 1; round >= 0; round--) {
                    if ((round & 1) == 1) {
                        long f = smallPrf(round, l, b, tweak);
                        r = (r >= f) ? (r - f) : (r + (b - f));
                    } else {
                        long f = smallPrf(round, r, a, tweak);
                        l = (l >= f) ? (l - f) : (l + (a - f));
                    }
                }
            }
            cur = r * a + l;
        } while (cur >= domainSize);
        return cur;
    }

    private long smallPrf(int round, long half, long mod, byte[] tweak) {
        Mac mac = threadLocalSmallDomainMac.get();
        mac.reset();
        ByteBuffer hdr = ByteBuffer.allocate(4 + tweak.length + 1 + 8 + 8);
        hdr.putInt(tweak.length).put(tweak).put((byte) round).putLong(mod).putLong(half);
        byte[] digest = mac.doFinal(hdr.array());
        long raw = ByteBuffer.wrap(digest, 0, 8).getLong();
        return Long.remainderUnsigned(raw, mod);
    }

    private Mac initSmallDomainMac() {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(smallDomainKeySpec);
            return mac;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable in JVM", e);
        }
    }

    private static byte[] hkdfExtract(byte[] salt, byte[] ikm) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(salt, "HmacSHA256"));
            return mac.doFinal(ikm);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable in JVM", e);
        }
    }

    private static byte[] hkdfExpand(byte[] prk, byte[] info) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(prk, "HmacSHA256"));
            mac.update(info);
            mac.update((byte) 1);
            return mac.doFinal();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable in JVM", e);
        }
    }

    private static long ceilSqrt(long n) {
        long r = (long) Math.sqrt(n);
        while (r * r < n) {
            r++;
        }
        while ((r - 1) * (r - 1) >= n) {
            r--;
        }
        return r;
    }
}
