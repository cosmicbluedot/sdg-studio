# ADR-0001: Built-In Format-Preserving Cipher Design

- **Status:** Accepted (future NIST SP 800-38G FF1 option planned)
- **Date:** 2026-12-20

## Context
Copy & Mask migrations must pseudonymize structured keys and sensitive identifiers (SSNs, account numbers, credit-card-like tokens, alphanumeric codes) while preserving exact column formats, lengths, character sets, and cross-table referential joins—without adding heavy native crypto dependencies or breaking GraalVM native-image builds.

## Decision
Implement `FormatPreservingCipher` in `sdg-core` as a pure-Java, zero-dependency **10-round HMAC-SHA256 Feistel network with Black–Rogaway cycle walking** supporting arbitrary radices, format-preserving masks (fixed punctuation/separators), tweaks, and invertible bijection (`decrypt(encrypt(x)) == x`).

## Consequences
- **Pros:** Zero external dependencies, GraalVM native-image friendly, overflow-free `BigInteger` domain sizing, strictly bijective and deterministic across tables and runs.
- **Cons / Trade-offs:** Not a NIST SP 800-38G (AES-FF1) or FIPS 140-3 certified cryptographic module. Documented explicitly in Javadoc, `README.md`, and `SECURITY.md`. When compliance requires NIST FF1, a vetted FF1 implementation can be added alongside this cipher (preserving the existing cipher as `LEGACY_FEISTEL` for backwards compatibility).
