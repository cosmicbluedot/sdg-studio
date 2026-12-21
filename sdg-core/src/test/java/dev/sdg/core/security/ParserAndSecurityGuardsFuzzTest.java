package dev.sdg.core.security;

import com.code_intelligence.jazzer.api.FuzzedDataProvider;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.SplittableRandom;

import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * Deterministic JUnit harness executing {@link SecurityGuardsFuzzer#fuzzerTestOneInput(FuzzedDataProvider)}
 * across seeded fuzz corpora on every architecture (including Linux ARM64 &amp; Apple Silicon)
 * during standard {@code mvn verify}.
 */
class ParserAndSecurityGuardsFuzzTest {

    @Test
    void exercisesAllJazzerFuzzTargetsAcrossSeededCorpusWithoutUnexpectedFailures() {
        SplittableRandom rng = new SplittableRandom(0x5D6F022L);

        // 1. Deterministic hostile seed inputs across every security guard
        List<String> hostileSeeds = List.of(
                "jdbc:postgresql://169.254.169.254:5432/db",
                "jdbc:mysql://[::ffff:169.254.169.254]:3306/db?allowLoadLocalInfile=true",
                "jdbc:oracle:thin:@(DESCRIPTION=(ADDRESS=(HOST=169.254.169.254)(PORT=1521)))",
                "status = 'ACTIVE'; DROP TABLE users; --",
                "status = 'x\\'; DELETE FROM t; --'",
                "T(java.lang.Runtime).getRuntime().exec('id')",
                "new java.lang.ProcessBuilder('sh').start()",
                "CREATE TABLE t (id INT PRIMARY KEY, body VARCHAR(100) CHECK (id > 0));",
                "CREATE TABLE broken (((((("
        );

        for (String seed : hostileSeeds) {
            assertThatCode(() -> {
                SecurityGuardsFuzzer.fuzzJdbcSecurityValidator(new SeededFuzzedDataProvider(rng, seed));
                SecurityGuardsFuzzer.fuzzSqlSafetyGuard(new SeededFuzzedDataProvider(rng, seed));
                SecurityGuardsFuzzer.fuzzSpelExpressionEvaluator(new SeededFuzzedDataProvider(rng, seed));
                SecurityGuardsFuzzer.fuzzDdlSchemaParser(new SeededFuzzedDataProvider(rng, seed));
            }).doesNotThrowAnyException();
        }

        // 2. 600 randomized Jazzer FuzzedDataProvider iterations through fuzzerTestOneInput
        for (int i = 0; i < 600; i++) {
            int iter = i;
            assertThatCode(() -> SecurityGuardsFuzzer.fuzzerTestOneInput(new SeededFuzzedDataProvider(rng, null)))
                    .as("Fuzz iteration %d must not throw unhandled Error or AssertionError", iter)
                    .doesNotThrowAnyException();
        }
    }

    /** Lightweight pure-Java {@link FuzzedDataProvider} for cross-platform regression fuzzing. */
    private static final class SeededFuzzedDataProvider implements FuzzedDataProvider {
        private final SplittableRandom rng;
        private String nextStringOverride;
        private int remaining = 2048;

        SeededFuzzedDataProvider(SplittableRandom rng, String seedString) {
            this.rng = rng;
            this.nextStringOverride = seedString;
        }

        @Override public boolean consumeBoolean() { remaining = Math.max(0, remaining - 1); return rng.nextBoolean(); }
        @Override public boolean[] consumeBooleans(int maxLength) {
            boolean[] out = new boolean[rng.nextInt(0, Math.max(1, maxLength))];
            for (int i = 0; i < out.length; i++) out[i] = consumeBoolean();
            return out;
        }
        @Override public byte consumeByte() { remaining = Math.max(0, remaining - 1); return (byte) rng.nextInt(256); }
        @Override public byte consumeByte(byte min, byte max) { return (byte) consumeInt(min, max); }
        @Override public short consumeShort() { remaining = Math.max(0, remaining - 2); return (short) rng.nextInt(65536); }
        @Override public short consumeShort(short min, short max) { return (short) consumeInt(min, max); }
        @Override public short[] consumeShorts(int maxLength) {
            short[] out = new short[rng.nextInt(0, Math.max(1, maxLength))];
            for (int i = 0; i < out.length; i++) out[i] = consumeShort();
            return out;
        }
        @Override public int consumeInt() { remaining = Math.max(0, remaining - 4); return rng.nextInt(); }
        @Override public int consumeInt(int min, int max) {
            remaining = Math.max(0, remaining - 4);
            return min >= max ? min : rng.nextInt(min, max + 1);
        }
        @Override public int[] consumeInts(int maxLength) {
            int[] out = new int[rng.nextInt(0, Math.max(1, maxLength))];
            for (int i = 0; i < out.length; i++) out[i] = consumeInt();
            return out;
        }
        @Override public long consumeLong() { remaining = Math.max(0, remaining - 8); return rng.nextLong(); }
        @Override public long consumeLong(long min, long max) {
            remaining = Math.max(0, remaining - 8);
            return min >= max ? min : rng.nextLong(min, max == Long.MAX_VALUE ? Long.MAX_VALUE : max + 1);
        }
        @Override public long[] consumeLongs(int maxLength) {
            long[] out = new long[rng.nextInt(0, Math.max(1, maxLength))];
            for (int i = 0; i < out.length; i++) out[i] = consumeLong();
            return out;
        }
        @Override public float consumeFloat() { return rng.nextFloat(); }
        @Override public float consumeRegularFloat() { return rng.nextFloat(); }
        @Override public float consumeRegularFloat(float min, float max) { return min + rng.nextFloat() * (max - min); }
        @Override public float consumeProbabilityFloat() { return rng.nextFloat(); }
        @Override public double consumeDouble() { return rng.nextDouble(); }
        @Override public double consumeRegularDouble() { return rng.nextDouble(); }
        @Override public double consumeRegularDouble(double min, double max) { return min + rng.nextDouble() * (max - min); }
        @Override public double consumeProbabilityDouble() { return rng.nextDouble(); }
        @Override public char consumeChar() { return (char) rng.nextInt(32, 127); }
        @Override public char consumeChar(char min, char max) { return (char) consumeInt(min, max); }
        @Override public char consumeCharNoSurrogates() { return consumeChar(); }

        @Override
        public String consumeString(int maxLength) {
            if (nextStringOverride != null) {
                String out = nextStringOverride;
                nextStringOverride = null;
                return out;
            }
            int len = rng.nextInt(0, Math.min(maxLength, 128) + 1);
            StringBuilder sb = new StringBuilder(len);
            String alphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789:;.,/'\"\\`$%?=()[]{}-_@# \t\n";
            for (int i = 0; i < len; i++) {
                sb.append(alphabet.charAt(rng.nextInt(alphabet.length())));
            }
            remaining = Math.max(0, remaining - len);
            return sb.toString();
        }

        @Override public String consumeAsciiString(int maxLength) { return consumeString(maxLength); }
        @Override public String consumeRemainingAsString() { return consumeString(Math.max(1, remaining)); }
        @Override public String consumeRemainingAsAsciiString() { return consumeRemainingAsString(); }
        @Override public byte[] consumeBytes(int maxLength) {
            byte[] buf = new byte[rng.nextInt(0, Math.max(1, maxLength))];
            rng.nextBytes(buf);
            remaining = Math.max(0, remaining - buf.length);
            return buf;
        }
        @Override public byte[] consumeRemainingAsBytes() { return consumeRemainingAsString().getBytes(StandardCharsets.UTF_8); }
        @Override public int remainingBytes() { return remaining; }
    }
}
