package dev.sdg.core.config;

import dev.sdg.core.api.PublicApi;

/**
 * Format-Preserving Encryption (FPE) algorithm selector for {@link FpeColumnConfig} and
 * {@link dev.sdg.core.generator.FormatPreservingCipher}.
 */
@PublicApi
public enum FpeAlgorithm {
    /**
     * Standard NIST SP 800-38G AES-FF1 cipher backed by BouncyCastle {@code FPEFF1Engine}
     * (default for all new configurations). Uses AES-256 derived via HKDF-SHA256 when keyed from
     * {@code (seed, secretSalt)}, or direct AES-128 / AES-192 / AES-256 keys.
     */
    FF1,

    /**
     * Legacy pure-Java 10-round HMAC-SHA256 unbalanced Feistel permutation with Black–Rogaway
     * cycle walking. Retained for deterministic backward compatibility with existing masked
     * datasets generated prior to the NIST SP 800-38G FF1 upgrade.
     */
    LEGACY_FEISTEL
}
