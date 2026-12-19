<p align="center">
  <img src="docs/images/sdg-logo.png" alt="SDG Studio Logo" width="220" />
</p>

# Synthetic Data Generator (SDG)

An open-source (Apache 2.0 licensed), container-first synthetic data generator and test-data platform for enterprise relational databases—built with **Java 25**, **Spring Boot 4**, **React 19 + Mantine 8 + CodeMirror 6 + React Flow**, and **Podman Compose**.

> **Documentation & Launch Resources:**
> - **[Complete Illustrated User Guide & Field Reference Textbook](docs/USER_GUIDE.md)** — 14-chapter field-by-field handbook with 37 fresh Retina screenshots covering every screen, all 15 value generators, statistical curves & copulas, all 12 cross-table business rules, Zero-PII profiling, FPE masking, Data Vending, Webhooks, RBAC, CLI, and SDKs.
> - **[Application Setup & Operations Guide](docs/SETUP_AND_OPERATIONS_GUIDE.md)** — architecture diagrams, all runtime/auth/storage modes, Microsoft Entra ID & Keycloak SSO setup, S3/MinIO artifact storage, server-side secret references (`env:`, `file:`, `vault:` incl. K8s JWT auth, `aws-sm:`), AES-256-GCM webhook encryption, Redis SSE relay, DBA-governed DB mode (`--export-meta-ddl`), Kubernetes Helm Chart ([charts/sdg-studio](charts/sdg-studio/)), and every `SDG_*` environment variable.
> - **[Reproducible Scale Benchmarks](docs/BENCHMARKS.md)** — measured multi-table throughput (up to **180K rows/s** relational generation, **110K–123K rows/s** Apache Parquet, **205K–397K ops/s** bijective FPE masking, **66K rows/s** end-to-end PostgreSQL 19 `COPY FROM STDIN`, and **16 ms** GraalVM 25 Native CLI cold start / **41 ms** full schema validation — **17× faster** than JVM).
> - **[GitHub Action](action.yml)** · **[Helm Chart](charts/sdg-studio/)** · **[Contributing](CONTRIBUTING.md)** · **[Changelog](CHANGELOG.md)** · **[Security Policy](SECURITY.md)**

## Key Features

- **Multi-Database Dialects**: First-class support for **IBM DB2 z/OS**, **DB2 LUW**, and **SQL Server**, plus **PostgreSQL**, **MySQL**, and **Oracle** via a pluggable Dialect SPI.
- **DDL & Live DB Introspection**: Upload DBeaver/SQL DDL exports (including DB2 z/OS tablespaces, `CCSID EBCDIC`, `GENERATED ALWAYS AS IDENTITY`, `SYSTEM_TIME` temporal columns, SQL Server `PERSISTED` computed columns) or introspect live databases via JDBC.
- **Cross-Table Business Invariants & Lifecycles Engine**: Go far beyond SQL DDL with domain-agnostic, `O(N)` / `O(N log k)` constructive rules that scale cleanly across 50–1,000+ tables (with selective parent-column projection & automatic pool eviction):
  - **Child Row Count (By Parent) & Subtype Routing** (`parentCardinalityRules`: e.g. `ENTERPRISE` → `3..6` seats, `SOLO` → `0`, `AUTO` → `auto_claims`).
  - **Step-by-Step History** (`lifecycleChain`: e.g. `CREATED → UPGRADED* → CLOSED?` with monotonic dates, or per-parent role slot caps like `1 OWNER + 0..1 BILLING_ADMIN + 1..4 MEMBER`).
  - **Workflow with Branches & Loops** (`stateMachine`: weighted Markov lifecycles with `#parent`/`#step` transition guards, retry loop caps via `maxVisitsPerState`, and Mon–Fri date snapping — e.g., `SUBMITTED → IN_REVIEW → APPROVED / REJECTED → APPEALED → IN_REVIEW`).
  - **Keep Within Same Owner / Tenant** (`scopedForeignKeys`: `O(1)` owner-partitioned foreign keys guaranteeing 0 cross-tenant leaks in diamond joins, with `NULL_IF_NULLABLE` / `ANY_PARENT` / `ERROR` fallback policies).
  - **No Double-Booking (Date Ranges)** (`nonOverlappingRanges`: `O(N log k)` min-heap scheduler for conflict-free bookings, shifts, contiguous gapless rate windows, capacity limits `maxConcurrent`, Mon–Fri snapping, and blackout dates).
  - **Cross-Table `#parent['col']` & Multi-Parent Diamond `#fk['fk_col']['attr']` Context** across `COMPUTED`, `CONDITIONAL`, `RELATIVE_DATE`, and `RANGE` temporal bounds.
  - **Add Up to an Exact Total & Double-Entry Balance** (`siblingSplits`: exact `100.00%` / `#parent['total']` partitioning with zero penny drift, and `SUM(DEBIT) == SUM(CREDIT)` journals).
  - **Fill Only One Column (Either / Or)** (`exclusiveGroups`), **No Duplicate Values** (`logicalUniqueKeys`), **Row Must Pass a Check** (`rowInvariants`, including Column-vs-Column comparisons), **Org Chart / Tree Depth Limit** (`selfRefHierarchy`), **Filtered `FIRST`/`LAST` & 3-Level Cascading Parent Rollups**, **Regulatory Check-Digit IDs** (IBAN mod-97, NPI, VIN, CUSIP, ISIN, Luhn, ABA, valid SSN), and **Declarative `invariants`** proving `0 violations (100% legal)` in `QualityReport` & CI/CD.
- **3-Layer Column Rule Engine**:
  - Auto-inferred bounds & SQL `CHECK` constraints + automatic parent FK inheritance.
  - **15 Typed Column Generators** in both the Web UI and `sdg-project.yaml`: `AUTO`, `PATTERN` (`#########`, `ACC-####-??`), `REGEX`, `SEQUENCE` (`%09d`), `STRING`, `CODE_SET` (weighted enums), `RANGE`, `RELATIVE_DATE`, `LEGACY_DATE` (`yyyyMMdd` integers/strings with numeric leading-zero guidance), `PAYLOAD` (JSON/XML templates), `FAKER` (Datafaker 3), **Multi-Branch `CONDITIONAL` (`If / Else If / Else` via `cases[]`)**, **`WEIGHTED_MIX` (`variants[]`, e.g., 80% normal + 20% outliers)**, `COMPUTED` (sandboxed SpEL), and `CONSTANT`.
  - **Extra Checks & Linked Business Rules inside the Column Drawer** (add column-vs-value or column-vs-column checks right on a column, 100% synced with Business Rules & Quality Reports), Reusable **Column Templates**, **Correlated Column Groups** (`US_ADDRESS`, `PERSON_EMAIL`), **Named QA Scenarios/Personas**, and **Edge-Case / Boundary Injection**.
- **Modern Visual Web Studio**:
  - **`Schema` Hub** with Cards/List explorer, table scope filtering, plain-English rule pills, and cross-DB logical key mappings.
  - **`Rules` Hub** with **12 plain-English pattern cards**, click-to-open **`(i)` Scenario & Field-by-Field Example Popovers** on every rule, inline Quality Check switches, a **Slide-Over Rule Editor Drawer**, and live **`Test & Preview Rows`** against unsaved drafts.
  - **Top-Level Table Tabs**, breadcrumb back navigation with instant table switcher, clean **History API routing** (`/projects/<name>/...`, `/admin`, with automatic upgrade from legacy `#/p/...` bookmarks), **CodeMirror 6 YAML editor**, 25-step draft undo (`⌘Z` / `Ctrl+Z`), pre-save diff review, and a sticky `⌘S` save bar.
  - **Monochrome Slate/Ink + Indigo Design System** with light/dark mode, Inter & JetBrains Mono variable fonts, hover-only destructive actions, and sticky first-column sample previews.
- **Statistical Modeling, Zero-PII Profiling & Smart Subsetting**:
  - Single-column and multivariate **Gaussian / Student-*t* copulas**, zero-inflated curves, empirical quantiles, seasonal date weights, what-if sliders, lag-1 time-series drift, conditional categorical dependencies, and live **Statistical Fidelity** telemetry.
  - **Zero-PII Profiler** (live DB or CSV → air-gapped `profile.json`) with optional **differential privacy (ε)**, ***k*-anonymity** bucket suppression, and **Format-Preserving Encryption (FPE)** (`FPE_FORMAT`, `FPE_CREDIT_CARD`, `FPE_SSN`, `FPE_IBAN`, `FPE_INTEGER`).
  - **Smart Relational Subsetting** (anchor-table percentage / row-count / sanitized `WHERE` with upward/downward zero-orphan closure) and **Native Bulk Loaders** (`PostgreSQL COPY FROM STDIN`, tuned JDBC batch, gated MySQL `LOAD DATA LOCAL INFILE`, and offline bulk-loader scripts).
- **Platform API v1, Data Vending, Webhooks & SDKs**:
  - Unified **`/api/v1/projects/**`** and **`/api/v1/runs/**`** REST API with Jakarta Validation (`422` RFC 9457 `ProblemDetail` + `fieldErrors`), semantic status codes (`201`/`202`/`204` + `Location` / `Retry-After`), cursor pagination, persistent `Idempotency-Key`, per-caller rate limiting, cross-replica SSE (**PostgreSQL `LISTEN/NOTIFY`** or zero-dependency **Redis RESP2 Pub/Sub** via `SDG_REDIS_URL`), and cooperative run cancellation.
  - **Test Data Vending API & TTL-Leased Pools** (stateless JSON/SQL/CSV vending + atomic `FOR UPDATE SKIP LOCKED` checkout/renew/release with optional surgical rollback).
  - **Signed HMAC-SHA256 Outbound Webhooks** (`run.completed`, `run.failed`, `schema.drift_detected`, `lease.expired_pending_rollback`) with exponential-backoff retries, SSRF host validation, and optional **AES-256-GCM envelope encryption at rest** (`SDG_ENCRYPTION_KEY`).
  - **Unified OpenAPI 3.1** (`/api/v1/openapi.json` & zero-JS `/api/v1/docs`), **PII Compliance Attestations** (`/api/v1/runs/{runId}/attestation?format=json|markdown|html`), zero-dependency **TypeScript** ([sdg-sdk-ts](sdg-sdk-ts/)) and **Python** ([sdg-sdk-python](sdg-sdk-python/)) SDKs, **`@SdgSeed`** / **`@SdgVend`** JUnit 5 Spring Boot 4 starter extensions, and IDE YAML autocomplete via [sdg-project.schema.json](sdg-project.schema.json).
- **Enterprise Cloud Storage, Secrets & Dev/QA Safety**:
  - **Pluggable Artifact Storage (`ArtifactStore` SPI)**: Local filesystem (`SDG_OUTPUT_DIR`) or stateless **S3-compatible object storage** (AWS S3, MinIO, Cloudflare R2, GCS S3-interop via zero-dependency AWS SigV4) with streaming ZIP downloads and readiness health checks.
  - **Server-Side Named Secret References**: Use `env:SDG_DB_*` (prefix-allowlisted), `file:` (Kubernetes CSI confined under `/run/secrets`), `vault:` (HashiCorp Vault KV v2 with static token or **Kubernetes ServiceAccount JWT auth** via `SDG_VAULT_K8S_ROLE`), or `aws-sm:` (AWS Secrets Manager via SigV4) anywhere DB credentials, encryption keys, or masking secrets are accepted (`GET /api/v1/secrets/providers`).
  - **Table Modes**: `GENERATE`, `SKIP` (trigger-populated audit tables), `EXISTING_DB` (read real lookup keys without inserting), and `SEED_FILE` (load CSV reference tables).
  - **Chunked DB commits** (avoids DB2 `SQLCODE -964` / SQL Server transaction log full errors), **Append mode** with live `IDENTITY`/`BIGSERIAL` key capture, **Surgical Run Rollback**, **Production Host Guard**, **Schema Drift Diffing**, **Columnar Parent-Row Pools & Parallel DAG Waves**, and **Generation Quality & Compliance Attestation Reports**.
- **All Delivery Formats**: Direct JDBC batch insert, SQL scripts, CSV (FastCSV), JSON, NDJSON, and pure Java 25 NIO Apache Parquet.

---

## Quickstart (Podman / Docker Compose)

Start **SDG Studio** (`http://localhost:8080`) + native **PostgreSQL 19** and **MySQL 8.4 LTS** demo databases:

```bash
# Default: Dev Role Switcher mode
podman compose up -d --build

# Or with live Keycloak 26.8.2 OIDC SSO (http://localhost:8180, demo password: sdg123)
# macOS / Linux:
SDG_AUTH_MODE=oidc podman compose --profile auth up -d --build

# Windows PowerShell (Podman Desktop / WSL2):
$env:SDG_AUTH_MODE="oidc"; podman compose --profile auth up -d --build
```

Open **http://localhost:8080** — six ready-to-explore sample projects (`enterprise-invariants`, `live-pg-mysql-multi-db`, `ecommerce-postgres`, `banking-db2-zos`, `orders-sqlserver`, `enterprise-multi-db`) and 4 starter DB teams are seeded automatically, and `sdg_demo` pre-loads both `ecommerce-postgres` and `enterprise-invariants` tables for immediate Direct JDBC runs.

### Kubernetes / OpenShift (Production Helm Chart)

Deploy multi-replica SDG Studio with DBA-governed `validate` mode, OIDC SSO, S3 artifacts, Vault K8s JWT auth, Redis SSE relay, HPA, PDB, and Prometheus `ServiceMonitor` using [charts/sdg-studio/](charts/sdg-studio/):

```bash
helm upgrade --install sdg-studio ./charts/sdg-studio \
  --namespace sdg-studio --create-namespace \
  -f values-prod.yaml
```

*(Once a `v*` release tag is published, you can also install directly from `oci://ghcr.io/cosmicbluedot/charts/sdg-studio` — see [Section 11 of the Setup & Operations Guide](docs/SETUP_AND_OPERATIONS_GUIDE.md#11-kubernetes--openshift-deployment-helm-chart--raw-manifest).)*

### Optional Enterprise Database Profiles

```bash
# Add SQL Server 2025 GA Developer Edition
podman compose --profile mssql up -d

# Add IBM DB2 LUW Community Edition (persistent volume speeds up restarts after first init)
podman compose --profile db2 up -d
```

---

## CLI & CI/CD Usage

Build the standalone JVM CLI image or the **GraalVM 25 Native Image CLI** binary:

```bash
# Standard JVM CLI container
podman build --target cli -t sdg-cli -f Containerfile .

# Optional GraalVM 25 Native Image CLI binary (instant cold start)
podman build --target cli-native -t sdg-cli-native -f Containerfile .

# Run reproducible multi-scale benchmarks on your hardware
./benchmarks/run-scale-benchmark.sh --with-postgres
```

Run validations, drift checks, generation, and rollback locally or in CI/CD:

```bash
# 0. Scaffold a new project & check local runtime / JDBC drivers / server readiness
sdg init ./my-project --dialect POSTGRESQL
sdg doctor --json

# 1. Validate business rules & invariants against DDLs (apply deterministic quick-fixes with --fix)
podman run --rm -v ./examples:/app/examples sdg-cli \
  validate -p /app/examples/enterprise-invariants/sdg-project.yaml --json

# 2. Detect breaking schema drift in CI/CD
podman run --rm -v ./ddls:/app/ddls sdg-cli \
  diff --baseline /app/ddls/v1.sql --current /app/ddls/v2.sql --dialect DB2_ZOS --fail-on-breaking

# 3. Generate deterministic synthetic data + Quality Report proving 0 invariant violations
podman run --rm -v ./examples:/app/examples -v ./output:/app/output sdg-cli \
  generate -p /app/examples/enterprise-invariants/sdg-project.yaml \
  -f SQL,CSV,NDJSON,PARQUET -o /app/output --seed 2026 \
  --report-json /app/output/quality-report.json \
  --report-md /app/output/quality-report.md

# 4. Load directly into a Dev/QA DB (pass secrets via --password-env, --password-stdin, or env:VAR) and rollback
podman run --rm -e DB_PASS -v ./examples:/app/examples -v ./runs:/app/runs -v ./drivers:/app/drivers sdg-cli \
  generate -p /app/examples/ecommerce-postgres/sdg-project.yaml \
  -f JDBC --jdbc-url jdbc:postgresql://host:5432/sdg_demo --user sdg --password-env DB_PASS \
  --load-mode APPEND --manifest-dir /app/runs --drivers-dir /app/drivers

podman run --rm -e DB_PASS -v ./runs:/app/runs sdg-cli \
  rollback --manifest /app/runs/<run-id>.manifest.jsonl.gz \
  --jdbc-url jdbc:postgresql://host:5432/sdg_demo --user sdg --password-env DB_PASS

# 5. Vend / checkout / release slices from a running SDG Studio server (global --json, --quiet, --verbose, --no-color)
sdg vend -p ecommerce-postgres --rows 2 --format SQL --server-url http://localhost:8080
sdg checkout -p ecommerce-postgres -s active-customer --holder ci-1 --server-url http://localhost:8080
sdg release -p ecommerce-postgres -l <lease-id> --server-url http://localhost:8080

# 6. Install Bash/Zsh tab completion
source <(sdg generate-completion)
```

### Reusable GitHub Action (`action.yml`)

Gate pull requests on business-rule validation, breaking DDL schema drift, and deterministic quality-gate assertions (automatically posting findings to `$GITHUB_STEP_SUMMARY`):

```yaml
- name: SDG Schema Drift & Quality Gate
  uses: cosmicbluedot/sdg-studio@v1
  with:
    project: examples/enterprise-invariants/sdg-project.yaml
    command: validate-and-generate
    baseline-ddl: db/baseline.sql
    current-ddl: db/current.sql
    formats: SQL,PARQUET
    seed: "2026"
```

---

## Enterprise JDBC Drivers (DB2 z/OS, SQL Server, Oracle)

PostgreSQL and MySQL drivers are bundled out of the box. For internal or licensed JDBC driver JARs (e.g., IBM DB2 `jcc-*.jar` and `db2jcc_license_cisuz.jar`, Microsoft `mssql-jdbc-*.jar`, Oracle `ojdbc11.jar`), upload them in the Web UI under **Settings → JDBC Drivers** (persisted in the `sdg-drivers` named volume, or `SDG_DRIVERS_DIR` when running bare-metal; mount vetted JARs read-only into `/app/ext-drivers:ro` in hardened production). SDG loads them dynamically at runtime via `DriverLoader` without rebuilding any container image.

---

## Running Tests in Containers (Zero Host SDK Setup)

```bash
# Full Java 25 Maven build & test suite (including ArchUnit & OpenAPI spec sync)
podman compose --profile dev run --rm maven-dev mvn -B test

# Frontend OpenAPI codegen sync, Biome lint, Vitest, TypeScript & Vite build + bundle budget (Node 26 Active LTS)
podman run --rm -v ./sdg-ui:/ui -w /ui node:26-alpine sh -c "npm ci --no-audit --no-fund && npm run check:api-types && npm run lint && npm test && npm run build && npm run check:budget"

# Automated Playwright E2E suite (smoke, WCAG 2.1 AA axe-core Light+Dark audit, Copy & Mask, negative RBAC lockouts)
podman run --rm --network=host -v ./sdg-e2e:/e2e -w /e2e -e SDG_BASE_URL=http://localhost:8080 mcr.microsoft.com/playwright:v1.52.0-noble sh -c "npm ci --no-audit --no-fund && npx playwright test"
```

## License

[Apache License 2.0](LICENSE)
