# ADR-0001: Format-Preserving Cipher Design (NIST SP 800-38G FF1 + Legacy Feistel)

- **Status:** Accepted (Upgraded to NIST SP 800-38G FF1 default on 2026-12-21)
- **Date:** 2026-12-20 (updated 2026-12-21)

## Context
Copy & Mask migrations must pseudonymize structured keys and sensitive identifiers (SSNs, account numbers, payment card PANs, IBANs, alphanumeric codes, and surrogate integer IDs) while preserving exact column formats, lengths, character classes, check digits, and cross-table referential joins.

The initial implementation introduced a pure-Java 10-round HMAC-SHA256 Feistel cycle-walking cipher (`FormatPreservingCipher`) with zero external dependencies. For enterprise compliance programs (PCI-DSS, GDPR, HIPAA, and cryptographic audits), teams require standard **NIST SP 800-38G FF1** backed by a vetted cryptographic library and verified against official NIST CAVP test vectors, without breaking determinism for existing datasets already masked under the original Feistel construction.

## Decision
1. **Default to standard NIST SP 800-38G AES-FF1 (`FpeAlgorithm.FF1`)** via `dev.sdg.core.generator.NistFf1Cipher`, backed by BouncyCastle's `org.bouncycastle.crypto.fpe.FPEFF1Engine` (`bcprov-jdk18on`):
   - Supports raw AES-128 (16-byte), AES-192 (24-byte), and AES-256 (32-byte) keys directly (`FormatPreservingCipher.ff1(byte[])` and `new NistFf1Cipher(byte[])`), as well as deterministic AES-256 key derivation via RFC 5869 HKDF-SHA256 when constructed from `(seed, secretSalt)`.
   - Supports arbitrary NIST FF1 radices `2..65536` on direct digit encryption/decryption (`encryptDigits` / `decryptDigits`) and uses native radix-`r` FF1 directly for uniform-radix strings (e.g., decimal SSNs, PAN payloads, numeric BBANs) whenever `radix^length >= 1,000,000` (NIST SP 800-38G Rev. 1 minimum domain bound).
   - For arbitrary mixed-radix or range domains `[0, M)` with `M >= 1,000,000`, uses binary radix-2 NIST FF1 with Black–Rogaway cycle walking (expected `< 2` iterations).
   - For small domains `2 <= M < 1,000,000` (below NIST SP 800-38G Rev. 1's minimum domain threshold), falls back safely to a domain-separated HKDF-keyed 10-round HMAC-SHA256 Feistel cycle-walking permutation so bijection and invertibility remain exact without runtime rejections.
2. **Retain the original cipher as `FpeAlgorithm.LEGACY_FEISTEL`**:
   - Selectable per column via `FpeColumnConfig.algorithm: LEGACY_FEISTEL` or programmatically via `new FormatPreservingCipher(seed, secretSalt, FpeAlgorithm.LEGACY_FEISTEL)`.
   - Preserves bit-for-bit identical ciphertext and unmasking compatibility for datasets masked prior to the FF1 upgrade.

## Consequences
- **Pros:** Standard NIST SP 800-38G FF1 verified bit-for-bit against official NIST AES-128, AES-192, and AES-256 test vectors (radices 10 and 36, with and without tweaks); thread-safe via `ThreadLocal<FPEFF1Engine>`; zero-collision strict bijection; full backward compatibility via `LEGACY_FEISTEL`; pure-Java BouncyCastle lightweight API remains GraalVM native-image compatible.
- **Cons / Trade-offs:** Adds `org.bouncycastle:bcprov-jdk18on` as a compile dependency of `sdg-core`. Very small domains (`M < 1,000,000`) inherently have small permutation spaces and fall back to keyed Feistel cycle walking rather than native FF1 (per NIST SP 800-38G Rev. 1); callers requiring cryptographic indistinguishability should ensure active FPE domains are at least `10^6`.
