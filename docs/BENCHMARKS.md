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

## 7. Enterprise Chaos Benchmark (3,000 Tables · 3,000 Active Rules · 700 Invariants · 5.63M Rows)

Reproducible via `sdg benchmark --profile enterprise` (see `benchmarks/run-enterprise-chaos-benchmark.sh`). Unlike simple 2-table micro-benchmarks, this workload stress-tests the full relational and business-rule engine simultaneously across **12 schemas** (`erp_core`, `erp_finance`, `erp_billing`, `erp_hr`, `erp_supply`, `erp_risk`, `erp_crm`, `erp_ledger`, `erp_claims`, `erp_ops`, `erp_audit`, `erp_analytics`), **200 15-table domain pods**, **200 broken 3-node FK cycles**, **100+ instances of all 20 business rule families** (3-tier cascading rollups, composite PK/FKs, diamond tenant-scoped FKs, filtered & polymorphic FKs, self-ref depth-bounded trees, SCD Type 2, ordered lifecycles, branching state machines, non-overlapping date intervals, exact sibling splits, exclusive XOR groups, correlated null groups, Gaussian copulas, AR(1) time-series drifts, chained CPTs, FPE, SpEL formulas, logical unique keys, row invariants, and QA scenarios), and **700 streaming invariants**.

### 7.1 Scale Engineering Impact (Before vs. After Algorithmic & Memory Optimizations)

Stress-testing at 3,000 tables × 5.63M rows exposed and led directly to eight architectural fixes: $O(1)$ `ProjectConfig`/`SchemaModel` table indexing, $O(1)$ per-table `InvariantEvaluator` dispatch & streaming monitor retirement, zero-allocation read-only `FastSpelCompiler` + 8,192-entry LRU cache, multi-SCC single-pass cycle breaking & component-grouped topological ordering in `DependencyPlanner`, streaming `QualityReport.Accumulator.sealColumns()` distinct-buffer release, incremental per-pod `RollupTracker` and deferred-cycle flushing, programmatic composite PK enforcement in `UniqueConstraintGuard`, and driving-parent-aligned `Scd2PlanManager` version chains.

| Workload (`seed=20260401`) | Metric | Unoptimized Baseline | Optimized Engine | Improvement |
|---|---|---:|---:|---|
| **3,000 tables · 3,000 rules · 700 invariants** | `validate` phase | 4,293 ms | **1,115–1,157 ms** | **3.7× faster** |
| **3,000 tables · 200 broken 3-node FK cycles** | `plan` phase | 2,124 ms | **319–531 ms** | **4.0–6.7× faster** |
| **300 tables · 600 rules · 140 invariants** (`-Xmx1g`) | `[IN_MEMORY]` / `[CSV]` throughput | 10,251 rows/s (318 GC) | **33,252–37,752 rows/s** (10–18 GC) | **3.7× faster · 30× fewer GCs** |
| **3,000 tables · 5.63M rows · 700 invariants** (`-Xmx1g`) | Full run completion | Timed out (> 272 s) / OOM | **138.1 s** (`40,752 rows/s`, **700/700** pass) | **Zero OOM · 100% legal** |
| **3,000 tables · 5.63M rows · 700 invariants** (`-Xmx512m`) | Strict half-GB heap cap | OOM | **80.1 s** (**70,281 rows/s**, `391/512 MB` peak, **700/700** pass) | **Runs in 512 MB RAM** |

### 7.2 Measured Multi-Tier Enterprise Results

| Tier & Heap Cap | Sink | Rows Generated | Duration | Throughput | Peak Heap | Invariants Passed |
|---|---|---:|---:|---:|---:|---:|
| **3,000 tables · 3,000 rules** (`-Xmx512m`) | `IN_MEMORY` | **5,629,477** | 80,099 ms | **70,281 rows/s** | 391 / 512 MB | **700 / 700** |
| **3,000 tables · 3,000 rules** (`-Xmx1g`) | `CSV` (3,000 files) | **5,629,477** | 172,119 ms | **32,707 rows/s** | 946 / 1024 MB | **700 / 700** |
| **300 tables · 600 rules** (`-Xmx1g`) | `IN_MEMORY` | 360,951 | 10,855 ms | **33,252 rows/s** | 363 / 1024 MB | **140 / 140** |
| **300 tables · 600 rules** (`-Xmx1g`) | `CSV` | 360,951 | 9,561 ms | **37,752 rows/s** | 521 / 1024 MB | **140 / 140** |
| **300 tables · 600 rules** (`-Xmx1g`) | `SQL` | 360,951 | 12,910 ms | **27,959 rows/s** | 482 / 1024 MB | **140 / 140** |
| **300 tables · 600 rules** (`-Xmx1g`) | `NDJSON` | 360,951 | 15,290 ms | **23,607 rows/s** | 603 / 1024 MB | **140 / 140** |
| **300 tables · 600 rules** (`-Xmx1g`) | `PARQUET` | 360,951 | 14,638 ms | **24,658 rows/s** | 537 / 1024 MB | **140 / 140** |
| **150 tables · 300 rules** (Live PG 19) | `LIVE JDBC` (`PG_COPY`) | **180,685** | 34,089 ms | **5,300 rows/s** | 186 / 512 MB | **70 / 70** (150 tables + 150 FKs provisioned, 0 DB errors) |

## 8. Zero-Alloc Engine, Multi-Core Component Parallelism, 10,000-Table & 100M-Row Scale-Up (`-Xmx512m`)

Following JFR profiling on OpenJDK 25, four architectural upgrades (zero new third-party dependencies, 100% SHA-256 golden determinism preserved) delivered **7.7×–9.9× higher enterprise throughput**, **10,000-table** and **100M-row** single-JVM generation inside a strict **`-Xmx512m`** heap, and stateless horizontal sharding:

- **Exporter Fast Paths & Supply-Chain Diet:** Direct zero-Avro Parquet `RecordConsumer` writer with pure-Java `UNCOMPRESSED`/`SNAPPY`/`GZIP`/`ZSTD` compression and `--parquet-logical-types` (`DECIMAL(p,s)`/`DATE`/`TIME`/`TIMESTAMP` in UTC), reused Jackson 3 NDJSON `JsonGenerator`, reused CSV row buffers, and `DeferredUpdateBatcher` batching deferred JDBC updates by canonical SQL shape. Runtime CLI uber-JAR carries **0 Avro**, **0 Jackson 2**, and **0 `commons-compress`** classes.
- **Core Zero-Alloc & HotSpot C2 Sympathy:** Cached `TableId`, O(1) `IntervalSchedulePlanner` slot arrays, `TableColumnLayout` + `IndexedRow`/`FrozenIndexedRow` zero-copy row snapshots with `UNSET` sentinel, precompiled `CompiledColumnPlan` (`CODE_SET` prefix-sum binary search, cached univariate/seasonal distributions, pre-resolved `AUTO` heuristics), native case-insensitive `ColumnarRowPool.RowView`, direct columnar FK reads, table-scoped ordinal `FastSpelCompiler`, lazy `Faker`, and ordinal `QualityReport.Accumulator`.
- **Multi-Core Streaming & 10k/100M Scale:** Dynamic-spill O(1)-memory `VirtualSequencePool`, lazy streaming `RowAssignmentStream`, SCD2 entity eviction, complete connectivity graph (FKs + deferred cycles + polymorphic FKs + rollups + cross-table invariants), deterministic per-tracker `StatisticalFidelityMonitor`, and bounded platform-thread `ComponentParallelExecutor` (`--workers`).
- **Stateless Horizontal Sharding:** `--shard-index` / `--shard-count` / `--shard-mode=COMPONENT|FACT_RANGE|ROOT_RANGE` (Modular-Stride-Interleaved) with fail-fast pre-flight validation, deterministic `ORDER BY` in `JdbcExistingKeyProvider`, shard-namespaced outputs, and opt-in Kubernetes `batch/v1` `Indexed` `Job` Helm chart support.

| Workload & Heap Cap | Sink / Mode | Rows Generated | Duration | Throughput | Peak Heap | Invariants / Notes |
|---|---|---:|---:|---:|---:|---|
| **3,000 tables · 3,000 rules** (`-Xmx512m`, 1 core) | `IN_MEMORY` | **5,629,477** | **10,395 ms** | **541,556 rows/s** | 229 / 512 MB | **700 / 700** (**7.7×** vs 80.1 s baseline) |
| **3,000 tables · 3,000 rules** (`-Xmx512m`, 6 cores) | `IN_MEMORY` | **5,629,477** | **8,070 ms** | **697,581 rows/s** | 292 / 512 MB | **700 / 700** (**9.9×** vs baseline, 1-vs-N SHA-256 bit-exact) |
| **10,000 tables · 666 cycles · 3,000 rules** (`-Xmx512m`, 6 cores) | `IN_MEMORY` | **10,713,336** | **8,830 ms** | **1,213,288 rows/s** | 356 / 512 MB | **700 / 700** (`build+validate+plan` = 718 ms total) |
| **100,000,000 relational rows** (`-Xmx512m`, 1 core) | `IN_MEMORY` | **100,000,000** | **72,874 ms** | **1,372,232 rows/s** | ≤ 512 MB | Zero OOM via `VirtualSequencePool` + `RowAssignmentStream` |
| **300 tables · 300 rules** (`-Xmx512m`) | `NDJSON` | 112,582 | **645 ms** | **174,546 rows/s** | 100 / 512 MB | **7.4×** faster vs 23,607 rows/s baseline |
| **300 tables · 300 rules** (`-Xmx512m`) | `PARQUET` | 112,582 | **1,860 ms** | **60,528 rows/s** | 186 / 512 MB | **2.45×** faster (zero-Avro direct `RecordConsumer`) |
| **150 tables · 150 FKs** (Live PG 19) | `PG_COPY` + batched updates | **112,649** | **4,476 ms** | **25,167 rows/s** | ≤ 512 MB | **4.75×** faster vs 5,300 rows/s baseline; 0 FK errors |

## Reproduce Locally

```bash
# Re-run multi-scale generation, FPE, and live PostgreSQL 19 COPY vs JDBC_BATCH benchmarks
./benchmarks/run-scale-benchmark.sh --with-postgres

# Re-run the 3,000-table / 3,000-rule / 700-invariant / 5M+ row Enterprise Chaos Benchmark under -Xmx512m
./benchmarks/run-enterprise-chaos-benchmark.sh --tables 3000 --rules-per-type 100 --rows 5000000 --formats IN_MEMORY --heap 512m

# Re-run live PostgreSQL 19 auto-provision + PG_COPY enterprise chaos ingestion (150 tables, 10 broken FK cycles)
./benchmarks/run-enterprise-chaos-benchmark.sh --tables 150 --rules-per-type 10 --rows 150000 --formats IN_MEMORY --with-postgres

# Or invoke sdg-cli directly against any dialect (POSTGRESQL, MYSQL, SQL_SERVER, ORACLE, DB2_LUW)
java -Xmx512m -jar sdg-cli/target/sdg-cli.jar benchmark \
  --profile enterprise --tables 3000 --rules-per-type 100 --rows 5000000 \
  --formats IN_MEMORY,CSV --dialect POSTGRESQL

# Run the bounded-heap 10M-row streaming scale proof under -Xmx512m
MAVEN_OPTS="-Xmx512m" ./mvnw -B -pl sdg-core test \
  -Dtest=StreamingScaleAndMemoryTest -Dsdg.scale.rows=10000000

# Run JMH hot-path micro-benchmarks
./mvnw -B -pl sdg-core -Pjmh test-compile exec:exec

# Build the standalone GraalVM 25 native CLI container image
podman build --memory=4200m --target cli-native -t sdg-cli-native -f Containerfile .
```
