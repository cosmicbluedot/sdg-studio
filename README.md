<p align="center">
  <img src="docs/images/sdg-logo.png" alt="SDG Studio Logo" width="112" />
</p>

# SDG Studio

[![CI](https://github.com/cosmicbluedot/sdg-studio/actions/workflows/ci.yml/badge.svg)](https://github.com/cosmicbluedot/sdg-studio/actions/workflows/ci.yml)
[![Security](https://github.com/cosmicbluedot/sdg-studio/actions/workflows/security.yml/badge.svg)](https://github.com/cosmicbluedot/sdg-studio/actions/workflows/security.yml)
[![Docs](https://github.com/cosmicbluedot/sdg-studio/actions/workflows/docs.yml/badge.svg)](https://github.com/cosmicbluedot/sdg-studio/actions/workflows/docs.yml)
[![OpenSSF Scorecard](https://api.scorecard.dev/projects/github.com/cosmicbluedot/sdg-studio/badge)](https://scorecard.dev/viewer/?uri=github.com/cosmicbluedot/sdg-studio)
[![OpenSSF Best Practices](https://www.bestpractices.dev/projects/18615/badge)](https://www.bestpractices.dev/projects/18615)
[![License: Apache 2.0](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](LICENSE)

An open-source (Apache 2.0), container-first synthetic data generator, Copy & Mask tool, and test-data vending platform for relational databases—built on **Java 25**, **Spring Boot 4**, **React 19 / TypeScript**, and **Podman / Docker Compose**.

- **[Documentation Home](docs/index.md)** · **[User Guide](docs/USER_GUIDE.md)** — Field-by-field walkthrough of the Web UI, 17 generator types, 12 cross-table rules, Tier-A dialects, `dbt`/Flyway/Liquibase parsers, Delta Lake / CDC / Document exports, zero-PII profiler, NIST FF1 masking, data vending, webhooks, and CLI.
- **[Tutorials](docs/tutorials/)** — End-to-end guides: [Mask Postgres → Staging](docs/tutorials/mask-postgres-to-staging.md), [Generate 10M Rows (512 MB Heap)](docs/tutorials/generate-10m-rows-load-test.md), and [CI Schema Gate](docs/tutorials/ci-schema-gate-github-action.md).
- **[Setup & Operations Guide](docs/SETUP_AND_OPERATIONS_GUIDE.md)** — Runtime modes, Two-Tier SPI `PluginRegistry`, OIDC SSO (Keycloak / Entra ID), S3 artifact storage, secret references (`env:`, `file:`, `vault:`, `aws-sm:`), OpenTelemetry tracing, 18-panel Grafana dashboard, Helm chart, and Cosign verification.
- **[Benchmarks](docs/BENCHMARKS.md)** — Reproducible throughput harness (`sdg benchmark`), 10K-table / 100M-row `-Xmx512m` bounded-heap proofs, horizontal sharding numbers, and JMH hot-path micro-benchmarks.
- **[Accessibility (WCAG 2.2 AA VPAT)](docs/accessibility-vpat.md)** · **[GitHub Action](action.yml)** · **[Helm Chart](charts/sdg-studio/)** · **[Contributing](CONTRIBUTING.md)** · **[Changelog](CHANGELOG.md)** · **[Security](SECURITY.md)** · **[Threat Model](docs/THREAT_MODEL.md)** · **[ADRs](docs/adr/)**

---

## Quick Start

### Run the Web Studio + Demo Databases (Podman or Docker Compose)

```bash
# Default local mode (Dev Role Switcher, no login required) -> http://localhost:8080
podman compose up -d --build

# Optional: Keycloak OIDC SSO mode (IdP console on http://localhost:8180)
SDG_AUTH_MODE=oidc podman compose --profile auth up -d --build

# Optional: local enterprise database containers (SQL Server 2025 & IBM DB2 LUW CE)
podman compose --profile mssql up -d      # SQL Server 2025 Developer (:1433)
podman compose --profile db2 up -d        # IBM DB2 LUW Community Edition (:50000)
podman compose --profile all-dbs up -d    # Start both SQL Server + DB2
```

Open **http://localhost:8080**. Six sample projects (`enterprise-invariants`, `live-pg-mysql-multi-db`, `ecommerce-postgres`, `banking-db2-zos`, `orders-sqlserver`, `enterprise-multi-db`) are seeded automatically.

#### Demo Login Accounts (`SDG_AUTH_MODE=oidc`, Keycloak `sdg-dev` Realm)

| Email / Username | Password | Role | Access |
|---|---|---|---|
| `admin@sdg.local` | `sdg123` | `APP_ADMIN` | Global Platform Admin Portal + all projects |
| `lead@sdg.local` | `sdg123` | `PROJECT_ADMIN` | Project admin on seeded sample projects |
| `dev@sdg.local` | `sdg123` | `EDITOR` | Edit schemas, rules, YAML, and PII policies |
| `qa@sdg.local` | `sdg123` | `RUNNER` | Run generate & Copy/Mask (PII masks locked) |
| `auditor@sdg.local` | `sdg123` | `VIEWER` | Read-only inspection |

*(Keycloak Admin Console: http://localhost:8180 with `admin` / `admin`. In default `SDG_AUTH_MODE=dev`, switch between these same 5 personas from the top-right user menu without signing in.)*

#### Demo & Optional Container Databases (JDBC Connection Strings)

| Database | Compose Profile | Username / Password | JDBC URL (inside SDG Studio UI) |
|---|---|---|---|
| **PostgreSQL 19** | Default | `sdg` / `sdg_dev_password` | `jdbc:postgresql://sdg-postgres:5432/sdg_demo` *(also `sdg_core`, `sdg_billing`, `sdg_meta`)* |
| **MySQL 8.4** | Default | `sdg` / `sdg_dev_password` *(root: `root` / `sdg_root_password`)* | `jdbc:mysql://sdg-mysql:3306/sdg_analytics?allowPublicKeyRetrieval=true&useSSL=false` |
| **SQL Server 2025** | `--profile mssql` | `sa` / `SdgDevPassword!2026` | `jdbc:sqlserver://sdg-mssql:1433;databaseName=master;encrypt=true;trustServerCertificate=true` |
| **IBM DB2 LUW** | `--profile db2` | `db2inst1` / `SdgDevPassword!2026` | `jdbc:db2://sdg-db2:50000/SDGDEMO` |

*(From your host machine—`psql`, `mysql`, DBeaver, or host CLI—replace the container hostname `sdg-postgres` / `sdg-mysql` / `sdg-mssql` / `sdg-db2` with `localhost`. PostgreSQL and MySQL drivers are bundled; for SQL Server and DB2, mount `./ext-drivers:/app/ext-drivers:ro` or opt in via `SDG_ALLOW_DRIVER_UPLOAD=true` for UI upload.)*

### Run the CLI (Container or Native Binary)

Download Cosign-signed `sdg-linux-amd64`, `sdg-cli.jar`, or `sdg-server.jar` from [GitHub Releases](https://github.com/cosmicbluedot/sdg-studio/releases) (latest: **`v0.11.0`**), or build locally:

```bash
podman build --target cli -t sdg-cli -f Containerfile .

# Validate rules & invariants against DDL
podman run --rm -v ./examples:/app/examples sdg-cli \
  validate -p /app/examples/enterprise-invariants/sdg-project.yaml --json

# Generate deterministic SQL, CSV, NDJSON, and Parquet + quality report
podman run --rm -v ./examples:/app/examples -v ./output:/app/output sdg-cli \
  generate -p /app/examples/enterprise-invariants/sdg-project.yaml \
  -f SQL,CSV,NDJSON,PARQUET -o /app/output --seed 2026 \
  --report-json /app/output/quality-report.json
```

---

## What SDG Studio Is — and What It Isn't

**What it is:**
- A **deterministic, rule- and statistics-driven relational test-data engine** designed for enterprise SQL schemas (PostgreSQL, MySQL, MariaDB, CockroachDB, DuckDB, ClickHouse, SQL Server, Oracle, IBM DB2 LUW, and DB2 z/OS), continuously integration-tested against real PostgreSQL, MySQL, SQL Server, Oracle, and Keycloak containers.
- A single self-contained platform covering schema introspection, cross-table invariants (FK DAGs, lifecycles, state machines, non-overlapping windows, exact sibling splits, parent rollups), statistical distributions & copulas, Zero-PII profiling, relational subsetting + Copy & Mask with **NIST SP 800-38G FF1**, and TTL-leased test-data vending.
- Deployable as a standalone JVM/GraalVM CLI, a single Spring Boot server JAR with an embedded React UI, multi-arch Cosign-signed GHCR containers, or a hardened Kubernetes Helm chart.

**What it isn't:**
- **Not a deep-learning / LLM generative model:** It uses explicit rules, parametric/empirical distributions, Gaussian/Student-*t* copulas, and deterministic PRNGs—not GANs, diffusion models, or foundation models.
- **Not a FIPS 140-3 validated hardware cryptographic module:** Built-in Format-Preserving Encryption (`FPE_*`) defaults to standard **NIST SP 800-38G AES-FF1** via BouncyCastle (`bcprov-jdk18on`, verified against all 9 official NIST CAVP test vectors), retains `LEGACY_FEISTEL` for backward compatibility, and falls back to keyed Feistel cycle walking on small domains (`< 1,000,000`) per NIST SP 800-38G Rev. 1 (see [ADR-0001](docs/adr/0001-format-preserving-cipher.md)).
- **Early release maturity (`v0.11.0` pre-GA):** SDG Studio is an active pre-GA open-source project still accumulating real-world production mileage. Test carefully against staging schemas before pointing it at sensitive environments, keep `SDG_AUTH_MODE=oidc` enabled on any networked deployment, and keep the production-host guard enabled.
- **SDKs & test packages (`0.11.0` packaging ready):** `@sdg-studio/sdk`, `@sdg-studio/test`, `sdg-studio-client`, `pytest-sdg`, `sdg-spring-boot-starter`, and `sdg-junit5` are built, tested, and wired with OIDC Trusted Publishing workflows (`.github/workflows/publish-packages.yml`).

---

## Core Capabilities

- **Open Dialect/Plugin SPI & Tier-A Dialects:** String-backed `DialectId` and capability-driven `DatabaseDialect` SPI supporting IBM DB2 z/OS, DB2 LUW, SQL Server, PostgreSQL, MySQL, Oracle, plus Tier-A verified **MariaDB**, **CockroachDB**, **DuckDB**, and **ClickHouse**; Two-Tier `PluginRegistry` (`ServiceLoader` AOT + isolated `URLClassLoader` via `--plugins-dir` with native-image guard across `RowSinkProvider`, `BulkWriterProvider`, `PayloadRenderer`, `CustomRuleProvider`, and `DatabaseDialect`); complex types (`ARRAY`, `STRUCT`, `JSONB`, `VECTOR`); `dbt manifest.json`, Flyway, and Liquibase XML/YAML schema parsers; and precision `maven-enforcer` bans (zero Jackson 2, Hadoop runtime, Guava, or Netty in compile/runtime).
- **Generators & Cross-Table Rules:** 17 column generator types (`PATTERN`, `REGEX`, `SEQUENCE`, `STRING`, `CODE_SET`, `RANGE`, `RELATIVE_DATE`, `LEGACY_DATE`, `PAYLOAD`, `FAKER`, `CONDITIONAL`, `WEIGHTED_MIX`, sandboxed SpEL `COMPUTED`, `TIERED_BRACKET`, SPI `CUSTOM`, `CONSTANT`, `AUTO`) plus 12 constructive cross-table rules (cardinality routing, lifecycles, weighted state machines, tenant-scoped FKs, non-overlapping date ranges, exact sibling splits, exclusive groups, logical unique keys, row invariants, tree depth limits, cascading rollups, and declarative quality assertions including `maxSlicedWasserstein`).
- **Bounded-Heap Scale-Up, Parallelism, Sharding & `sdg reduce-shards`:** Zero-allocation indexed row pipeline with compiled column plans, O(1)-memory `VirtualSequencePool`, multi-core `--workers` component parallelism (bit-exact SHA-256 parity), stateless horizontal sharding (`COMPONENT`, `FACT_RANGE`, `ROOT_RANGE` + Kubernetes `batch/v1` `Indexed` Job Helm chart), and `sdg reduce-shards` merging `QualityReport`s + `KllSketch` quantile sketches with signed RFC 8785 JCS SHA-256 `MerkleTreeDigest` attestations and Delta consolidation — verified at **10,000 tables / 10.71M rows in `8.83 s` (`1.21M rows/s`)** and **100M relational rows in `72.87 s` (`1.37M rows/s`) within `-Xmx512m`**, alongside parametric/empirical distributions, Gaussian/Student-*t* copulas, Sliced Wasserstein ($SW_2$) multivariate gates, cross-table join-sketches, and an air-gapped Zero-PII profiler with zCDP budget partitioning and *k*-anonymity suppression.
- **Copy & Mask + 50 TB Subsetting + Resumable Delta:** Dual-mode out-of-core subsetting (`TEMP_TABLE` and read-only standby `OUT_OF_CORE` `Roaring64Bitmap`/`SpillableKeySet` with catalog row estimates), checkpointed `--resume` and incremental watermark delta migrations (`JdbcUpsertSupport`), chunked `CLEAN_AND_LOAD` deletes, HMAC-SHA256 & NIST SP 800-38G FF1 (`FPE_*`) masking (with 1:1 FPE parity across JDBC, files, Delta Lake, Debezium CDC, and Document/`_bulk` projections), pre-flight schema checks, and surgical PK-manifest rollback.
- **KMS/Vault, Dynamic DB Creds & Day-2 Enterprise Ops:** `VaultTransitKeyProvider`, `AwsKmsKeyProvider`, multi-key `SecretCipher` keyring rotation, `rds-iam:` / `vault-db:` dynamic credentials, four-eyes `APPROVAL_PENDING` run gate, fail-closed hash-chained OCSF/CEF SIEM audit logs, artifact retention GC, per-project/cluster concurrency quotas, and `sdg support-bundle` scrubbed diagnostic archives.
- **Output Formats, Delta Lake, Warehouses & Zero-Driver Projectors:** Direct JDBC (`APPEND` and `CLEAN_AND_LOAD` with chunked commits, `DeferredUpdateBatcher`, `--no-manifest`, and live identity key remapping), PostgreSQL `COPY FROM STDIN`, tuned JDBC batch, gated MySQL `LOAD DATA LOCAL INFILE`, offline bulk-loader scripts, atomic dialect-wrapped SQL scripts, RFC-4180 streaming CSV (FastCSV), JSON, streaming NDJSON, zero-Avro pure Java NIO **Apache Parquet** (`parquet.field.id` `1..N`, `UNCOMPRESSED`/`SNAPPY`/`GZIP`/`ZSTD`, `--parquet-logical-types`), pure-Jackson-3 **Delta Lake** (`_delta_log`), deterministic `--warehouse-ddl` scripts (**Snowflake**, **BigQuery**, **Databricks**, **Redshift**), and zero-driver **Debezium CDC** (`debezium-cdc`), **Document NDJSON**, and **Elasticsearch `_bulk`** projectors.
- **UI, Browser DuckDB-WASM, Correlation Heatmap & WCAG 2.2 AA VPAT:** Air-gapped `duckdb-eh.wasm` browser Worker (`0`-byte-upload CSV/Parquet CKS20 Profiler and CodeMirror **Ad-Hoc SQL Workbench** over RBAC HTTP `Range` requests with *"Promote Metric to Quality Gate"*), `⌘K /rule` deterministic NL-to-YAML compiler with Visual + YAML diff review, `<canvas>` **Correlation Heatmap** with keyboard/pointer `aria-live` readouts and **"Show Accessible Matrix Table"** toggle, in-memory **Live Preview Drawer** (`Tabs` and `Parent → Child Flow`), paginated Schema Explorer with **Project Scope** and dual-pane **Bulk Scope** drawer, compound ER-DAG graph layout (`Graph | Table` accessible switcher), full-width 2-tab **Copy & Mask** page, SQL View synthesis, target schema DDL provisioning, and formal [WCAG 2.2 AA VPAT 2.5](docs/accessibility-vpat.md) (`0` ratcheted code-hygiene files remaining).
- **Serverless Vending, `sdg mcp`, Drift Auto-Fix & Test Packages:** Sub-50 ms offline `LocalSliceVendor` (`sdg vend` without a running server), `stdio`-jailed `sdg mcp` JSON-RPC 2.0 server, `sdg diff --fix` (`action.yml` `auto-pr`), unified dual-mode test packages (`sdg-junit5`, `@sdg-studio/test`, `pytest-sdg`, and `sdg-spring-boot-starter`), OpenAPI 3.1 contract (`/api/v1/openapi.json` & `/api/v1/docs`), cursor pagination, `Idempotency-Key`, rate limiting, SSE run streaming, TTL-leased vending pools, durable Liquibase-backed webhook outbox, OIDC BFF SSO + RBAC, server-side secret references, OpenTelemetry tracing, and a Grafana dashboard.

---

## Deployment & CI/CD

### Kubernetes / OpenShift (Helm)

```bash
helm upgrade --install sdg-studio oci://ghcr.io/cosmicbluedot/charts/sdg-studio \
  --version 0.11.0 \
  --namespace sdg-studio --create-namespace \
  -f values-prod.yaml
```

### Reusable GitHub Action (`action.yml`)

```yaml
- name: SDG Schema Drift & Quality Gate
  uses: cosmicbluedot/sdg-studio@v0.11.0
  with:
    project: examples/enterprise-invariants/sdg-project.yaml
    command: validate-and-generate
    baseline-ddl: db/baseline.sql
    current-ddl: db/current.sql
    formats: SQL,PARQUET
    seed: "2026"
```

### Verifying Signed Releases (Cosign & SLSA Provenance)

Every `v*` release publishes keyless Cosign signatures (`.sigstore.json` + OCI image signatures) and SLSA provenance (`.intoto.jsonl`):

```bash
# Verify multi-arch container image signature
cosign verify ghcr.io/cosmicbluedot/sdg-server:v0.11.0 \
  --certificate-identity-regexp "^https://github\.com/cosmicbluedot/sdg-studio/" \
  --certificate-oidc-issuer "https://token.actions.githubusercontent.com"

# Verify downloaded release archive/JAR with GitHub CLI
gh attestation verify sdg-cli.jar --repo cosmicbluedot/sdg-studio
```

---

## Running Tests Locally (Containerized, Zero Host SDKs)

```bash
# Full Java 25 verify suite (Enforcer, SpotBugs Medium + find-sec-bugs, ArchUnit, OpenAPI sync,
# jqwik properties, Jazzer fuzz tests, golden determinism & per-module JaCoCo Line+Branch gates)
podman compose --profile dev run --rm maven-dev mvn -B verify

# Real-database & Keycloak OIDC Testcontainers suite (PG 17, MySQL 8.4, Multi-Replica Outbox, Liquibase)
./mvnw -B -Pit -pl sdg-it verify

# Optional PITest mutation testing (core security, FF1/FPE, planner & config)
podman compose --profile dev run --rm maven-dev mvn -B -Pmutation -pl sdg-core test-compile org.pitest:pitest-maven:mutationCoverage

# Optional JMH hot-path micro-benchmarks
podman compose --profile dev run --rm maven-dev mvn -B -Pjmh -pl sdg-core test-compile exec:exec

# Frontend OpenAPI sync, Biome strict lint + format check, full-UI Vitest coverage, TypeScript & bundle budget
podman run --rm -v ./sdg-ui:/ui -w /ui node:26-alpine sh -c \
  "npm ci --no-audit --no-fund && npm run check:api-types && npm run lint && npm run format:check && npm run test:coverage && npm run build && npm run check:budget"

# 26-test Playwright E2E + Light/Dark WCAG 2.2 AA audit against http://localhost:8080
podman run --rm --network=host -v ./sdg-e2e:/e2e -w /e2e \
  -e SDG_BASE_URL=http://localhost:8080 \
  mcr.microsoft.com/playwright:v1.66.1-noble \
  sh -c "npm ci --no-audit --no-fund && npx playwright test"
```

## License

[Apache License 2.0](LICENSE) · [NOTICE](NOTICE)
