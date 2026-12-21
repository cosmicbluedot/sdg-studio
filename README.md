<p align="center">
  <img src="docs/images/sdg-logo.png" alt="SDG Studio Logo" width="112" />
</p>

# SDG Studio

[![CI](https://github.com/cosmicbluedot/sdg-studio/actions/workflows/ci.yml/badge.svg)](https://github.com/cosmicbluedot/sdg-studio/actions/workflows/ci.yml)
[![Security](https://github.com/cosmicbluedot/sdg-studio/actions/workflows/security.yml/badge.svg)](https://github.com/cosmicbluedot/sdg-studio/actions/workflows/security.yml)
[![OpenSSF Scorecard](https://api.scorecard.dev/projects/github.com/cosmicbluedot/sdg-studio/badge)](https://scorecard.dev/viewer/?uri=github.com/cosmicbluedot/sdg-studio)
[![License: Apache 2.0](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](LICENSE)

An open-source (Apache 2.0), container-first synthetic data generator, Copy & Mask tool, and test-data vending platform for relational databases—built on **Java 25**, **Spring Boot 4**, **React 19 / TypeScript**, and **Podman / Docker Compose**.

- **[User Guide](docs/USER_GUIDE.md)** — Walkthrough of the Web UI, generators, cross-table rules, profiler, masking, vending, webhooks, and CLI.
- **[Tutorials](docs/tutorials/)** — End-to-end guides: [Mask Postgres → Staging](docs/tutorials/mask-postgres-to-staging.md), [Generate 10M Rows (512 MB Heap)](docs/tutorials/generate-10m-rows-load-test.md), and [CI Schema Gate](docs/tutorials/ci-schema-gate-github-action.md).
- **[Setup & Operations Guide](docs/SETUP_AND_OPERATIONS_GUIDE.md)** — Runtime modes, OIDC SSO (Keycloak / Entra ID), S3 artifact storage, secret references (`env:`, `file:`, `vault:`, `aws-sm:`), Helm chart, OpenTelemetry tracing, and environment variables.
- **[Benchmarks](docs/BENCHMARKS.md)** — Reproducible throughput harness (`sdg benchmark`) and hardware results.
- **[GitHub Action](action.yml)** · **[Helm Chart](charts/sdg-studio/)** · **[Contributing](CONTRIBUTING.md)** · **[Changelog](CHANGELOG.md)** · **[Security](SECURITY.md)** · **[Threat Model](docs/THREAT_MODEL.md)** · **[ADRs](docs/adr/)**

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

*(From your host machine—`psql`, `mysql`, DBeaver, or host CLI—replace the container hostname `sdg-postgres` / `sdg-mysql` / `sdg-mssql` / `sdg-db2` with `localhost`. PostgreSQL and MySQL drivers are bundled; for SQL Server and DB2, upload `mssql-jdbc` or IBM `jcc` via `Settings → JDBC Drivers` or mount `./ext-drivers:/app/ext-drivers:ro`.)*

### Run the CLI (Container or Native Binary)

Download `sdg-linux-amd64`, `sdg-darwin-arm64`, or `sdg-cli.jar` from [GitHub Releases](https://github.com/cosmicbluedot/sdg-studio/releases), or build locally:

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
- A **deterministic, rule- and statistics-driven relational test-data engine** designed for enterprise SQL schemas (PostgreSQL, MySQL, SQL Server, Oracle, IBM DB2 LUW, and DB2 z/OS).
- A single self-contained platform covering schema introspection, cross-table invariants (FK DAGs, lifecycles, state machines, non-overlapping windows, exact sibling splits, parent rollups), statistical distributions & copulas, Zero-PII profiling, relational subsetting + Copy & Mask, and TTL-leased test-data vending.
- Deployable as a standalone JVM/GraalVM CLI, a single Spring Boot server JAR with an embedded React UI, multi-arch GHCR containers, or a hardened Kubernetes Helm chart.

**What it isn't:**
- **Not a deep-learning / LLM generative model:** It uses explicit rules, parametric/empirical distributions, Gaussian/Student-*t* copulas, and deterministic PRNGs—not GANs, diffusion models, or foundation models.
- **Not a NIST-certified cryptographic module:** Built-in Format-Preserving Encryption (`FPE_*`) uses a deterministic 10-round Feistel + cycle-walking bijection intended for test-data masking and referential key preservation, not FIPS 140-3 / NIST AES-FF1 certification.
- **Early release maturity (`v0.1`):** SDG Studio is a young open-source project still accumulating real-world production mileage. Expect careful schema testing before pointing it at sensitive environments, keep `SDG_AUTH_MODE=oidc` enabled on any networked deployment, and keep the production-host guard enabled.
- **SDKs & Spring starter are source-distributed today:** `@sdg-studio/sdk`, `sdg-studio-client`, and `sdg-spring-boot-starter` are built and tested in this repository but are not yet published to npm, PyPI, or Maven Central.

---

## Core Capabilities

- **Multi-Database Dialects:** IBM DB2 z/OS, DB2 LUW, SQL Server, PostgreSQL, MySQL, and Oracle via a pluggable Dialect SPI, plus runtime JDBC driver loading (`Settings → JDBC Drivers` or read-only `/app/ext-drivers`) for licensed drivers (`jcc`, `mssql-jdbc`, `ojdbc11`).
- **Generators & Cross-Table Rules:** 15 column generators (`PATTERN`, `REGEX`, `SEQUENCE`, `STRING`, `CODE_SET`, `RANGE`, `RELATIVE_DATE`, `LEGACY_DATE`, `PAYLOAD`, `FAKER`, `CONDITIONAL`, `WEIGHTED_MIX`, sandboxed SpEL `COMPUTED`, `CONSTANT`, `AUTO`) plus 12 constructive cross-table rules (cardinality routing, lifecycles, weighted state machines, tenant-scoped FKs, non-overlapping date ranges, exact sibling splits, exclusive groups, logical unique keys, row invariants, tree depth limits, cascading rollups, and declarative quality assertions).
- **Statistical Modeling & Zero-PII Profiling:** Parametric & empirical distributions, Gaussian/Student-*t* copulas, zero-inflation, seasonal weights, lag-1 time-series drift, and an air-gapped Zero-PII profiler with optional differential privacy (ε) and *k*-anonymity suppression.
- **Copy & Mask + Smart Subsetting:** Anchor-based relational subsetting (`PERCENT`, `ROW_COUNT`, or sanitized `WHERE` with upward/downward referential closure), HMAC & FPE masking, pre-flight schema checks, and surgical PK-manifest rollback.
- **Output Formats & Bulk Loaders:** Direct JDBC (`APPEND` and `CLEAN_AND_LOAD` with chunked commits and live identity key remapping), PostgreSQL `COPY FROM STDIN`, tuned JDBC batch, gated MySQL `LOAD DATA LOCAL INFILE`, offline bulk-loader scripts, SQL scripts, CSV, JSON, NDJSON, and pure Java NIO Apache Parquet.
- **Platform API v1, Vending & Webhooks:** OpenAPI 3.1 (`/api/v1/openapi.json` & `/api/v1/docs`), cursor pagination, `Idempotency-Key`, per-caller rate limiting, SSE run streaming (local, PostgreSQL `LISTEN/NOTIFY`, or Redis Pub/Sub), TTL-leased vending pools, durable Liquibase-backed HMAC-SHA256 webhooks, OIDC BFF SSO + RBAC, and server-side secret references (`env:`, `file:`, `vault:`, `aws-sm:`).

---

## Deployment & CI/CD

### Kubernetes / OpenShift (Helm)

```bash
helm upgrade --install sdg-studio oci://ghcr.io/cosmicbluedot/charts/sdg-studio \
  --version 0.1.0 \
  --namespace sdg-studio --create-namespace \
  -f values-prod.yaml
```

### Reusable GitHub Action (`action.yml`)

```yaml
- name: SDG Schema Drift & Quality Gate
  uses: cosmicbluedot/sdg-studio@v0.1.0
  with:
    project: examples/enterprise-invariants/sdg-project.yaml
    command: validate-and-generate
    baseline-ddl: db/baseline.sql
    current-ddl: db/current.sql
    formats: SQL,PARQUET
    seed: "2026"
```

---

## Running Tests Locally (Containerized, Zero Host SDKs)

```bash
# Full Java 25 verify suite (Enforcer, SpotBugs, ArchUnit, OpenAPI sync, and per-module JaCoCo Line+Branch gates)
podman compose --profile dev run --rm maven-dev mvn -B verify

# Optional PITest mutation testing on core security & FPE
podman compose --profile dev run --rm maven-dev mvn -B -Pmutation -pl sdg-core test-compile org.pitest:pitest-maven:mutationCoverage

# Frontend OpenAPI sync, Biome strict lint, full-UI Vitest coverage, TypeScript & bundle budget
podman run --rm -v ./sdg-ui:/ui -w /ui node:26-alpine sh -c \
  "npm ci --no-audit --no-fund && npm run check:api-types && npm run lint && npm run test:coverage && npm run build && npm run check:budget"

# Playwright E2E + Light/Dark WCAG 2.1 AA audit against http://localhost:8080
podman run --rm --network=host -v ./sdg-e2e:/e2e -w /e2e \
  -e SDG_BASE_URL=http://localhost:8080 \
  mcr.microsoft.com/playwright:v1.66.1-noble \
  sh -c "npm ci --no-audit --no-fund && npx playwright test"
```

## License

[Apache License 2.0](LICENSE)
