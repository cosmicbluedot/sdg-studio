# SDG Studio — Reproducible Scale Benchmarks

Measured directly by `sdg benchmark` (see `benchmarks/run-scale-benchmark.sh`), `StreamingScaleAndMemoryTest` (`-Xmx512m`), and JMH (`-Pjmh`) so every figure can be reproduced on your own hardware.

## Test Environment

| Property | Value |
|---|---|
| **OS / Architecture** | `Linux aarch64` (Temurin JDK 25 LTS container) |
| **Runtime** | `OpenJDK 64-Bit Server VM 25` (`-XX:+UseCompactObjectHeaders`) |
| **CPU Cores** | `6` |
| **Seed / Warmup / Iterations** | `20260401` / `1` / `3` |

## 1. Multi-Table Relational Generation (FKs + Log-Normal/Normal Curves + CHECK Constraints)

| Export Sink | Rows Generated | Median Duration | Median Throughput | Peak Throughput | Output Size |
|---|---:|---:|---:|---:|---:|
| `IN_MEMORY` | 100,000 | 759 ms | **131,752 rows/s** | 193,050 rows/s | 0.00 MB |
| `CSV` | 100,000 | 572 ms | **174,825 rows/s** | 177,620 rows/s | 4.90 MB |
| `SQL` | 100,000 | 583 ms | **171,527 rows/s** | 174,825 rows/s | 19.15 MB |
| `NDJSON` | 100,000 | 771 ms | **129,702 rows/s** | 130,039 rows/s | 13.11 MB |
| `PARQUET` | 100,000 | 1,153 ms | **86,730 rows/s** | 90,992 rows/s | 3.16 MB |
| `IN_MEMORY` | 500,000 | 2,776 ms | **180,115 rows/s** | 189,251 rows/s | 0.00 MB |
| `CSV` | 500,000 | 3,488 ms | **143,349 rows/s** | 157,828 rows/s | 24.92 MB |
| `SQL` | 500,000 | 3,255 ms | **153,610 rows/s** | 165,618 rows/s | 96.16 MB |
| `NDJSON` | 500,000 | 4,077 ms | **122,639 rows/s** | 125,251 rows/s | 65.98 MB |
| `PARQUET` | 500,000 | 4,516 ms | **110,717 rows/s** | 123,457 rows/s | 17.05 MB |

## 2. Format-Preserving Encryption (`LEGACY_FEISTEL` Throughput via `sdg benchmark`)

*(Default `FpeAlgorithm.FF1` uses standard NIST SP 800-38G AES-FF1 via BouncyCastle; see Section 6 JMH for a direct per-operation comparison of NIST FF1 vs. `LEGACY_FEISTEL`.)*

| Cipher Mode | Operations | Duration | Throughput |
|---|---:|---:|---:|
| FPE_CREDIT_CARD (Luhn, BIN-6) | 200,000 | 654 ms | **305,810 ops/s** |
| FPE_SSN (9-digit) | 200,000 | 556 ms | **359,712 ops/s** |
| FPE_IBAN (ISO 7064 mod-97) | 200,000 | 972 ms | **205,761 ops/s** |
| FPE_FORMAT (Alphanumeric SKU) | 200,000 | 503 ms | **397,614 ops/s** |

## 3. Live Database Ingestion (Native Bulk Loader vs. JDBC Batch)

| Mode | Dialect | Active Loader | Rows Loaded | Duration | Throughput |
|---|---|---|---:|---:|---:|
| `JDBC_BATCH` | `POSTGRESQL` | `JDBC_BATCH_TUNED` | 100,000 | 2,410 ms | **41,494 rows/s** |
| `AUTO` | `POSTGRESQL` | `PG_COPY` | 100,000 | 1,513 ms | **66,094 rows/s** |

*End-to-end ingestion time includes full synthetic parent/child row generation, FK integrity tracking, database ingestion, and gzipped PK rollback manifest creation (`PG_COPY` delivers a **1.59×** end-to-end speedup over tuned JDBC batching).*

## 4. GraalVM 25 Native CLI vs. HotSpot JVM 25 Startup Latency

Measured in-container (excluding container runtime overhead, median of 3 invocations) on `aarch64` (`sdg-cli-native` built with GraalVM CE 25 `-Ob` vs. `sdg-cli` on Temurin JDK 25 with `-XX:+UseCompactObjectHeaders`):

| Command | HotSpot JVM 25 (Median) | GraalVM 25 Native Binary (Median) | Speedup |
|---|---:|---:|---:|
| `sdg --version` | 280 ms | **16 ms** | **17.5× faster** |
| `sdg validate` (9-table `enterprise-invariants` YAML + DDL + conflict checks) | 691 ms | **41 ms** | **16.9× faster** |
| `sdg generate` (`enterprise-invariants`, 1,338 rows + SQL/CSV/NDJSON + 6 Quality Gates) | — | **525 ms** (`allAssertionsPassed: true`) | Self-contained (`99.8 MB` ELF, zero JVM) |

## 5. Bounded-Heap 10M-Row Relational Scale Proof (`-Xmx512m`)

Verified via `StreamingScaleAndMemoryTest` (`-Dsdg.scale.rows=10000000` under a strict **`-Xmx512m`** heap cap) exercising DAG wave planning, selective parent-column projection, O(1) sequence uniqueness tracking, and automatic `ColumnarRowPool` eviction:

| Metric | Observed Result |
|---|---:|
| **Total Rows Generated** | **10,000,000** across **13 relational tables** |
| **Wall-Clock Duration** | **116.2 s** (**86,073 rows/s** sustained) |
| **Foreign-Key Integrity Checks** | **22,544,030 checks · 0 violations** |
| **Peak Settled Heap (`-Xmx512m`)** | **46.2 MiB** (bounded streaming; zero OOM) |

## 6. JMH Hot-Path Micro-Benchmarks (`-Pjmh`)

Measured with `CoreJmhBenchmarks` (`-wi 2 -i 3 -w 500ms -r 500ms -f 1`, OpenJDK 25, `aarch64`):

| Hot-Path Operation | Latency (Mean) | Notes |
|---|---:|---|
| `ColumnarRowPool` FK key lookup | **16.96 ns/op** | Columnar array index lookup without row-map boxing |
| `DistributionSampler` (Normal / Log-Normal / Zipf / Empirical) | **180–468 ns/op** | Deterministic PRNG univariate curve sampling |
| `FormatPreservingCipher` (`LEGACY_FEISTEL`) | **3.69 µs/op** | 10-round HMAC-SHA256 Feistel cycle-walking |
| `SpelExpressionEvaluator` (cached expression) | **3.94 µs/op** | Bounded-cache read-only `SimpleEvaluationContext` |
| `FormatPreservingCipher` (**NIST SP 800-38G FF1**) | **14.83 µs/op** | BouncyCastle `FPEFF1Engine` (AES-256, CAVP-verified) |

## Reproduce Locally

```bash
# Re-run multi-scale generation, FPE, and live PostgreSQL 19 COPY vs JDBC_BATCH benchmarks
./benchmarks/run-scale-benchmark.sh --with-postgres

# Run the bounded-heap 10M-row streaming scale proof under -Xmx512m
MAVEN_OPTS="-Xmx512m" ./mvnw -B -pl sdg-core test \
  -Dtest=StreamingScaleAndMemoryTest -Dsdg.scale.rows=10000000

# Run JMH hot-path micro-benchmarks
./mvnw -B -pl sdg-core -Pjmh test-compile exec:exec

# Build the standalone GraalVM 25 native CLI container image
podman build --memory=4200m --target cli-native -t sdg-cli-native -f Containerfile .
```
