# Synthetic Data Generator (SDG)

An open-source (Apache 2.0 licensed), container-first synthetic data generator for enterprise relational databases—built with **Java 25**, **Spring Boot 4**, **React + Mantine + React Flow**, and **Podman Compose**.

> **Documentation:**
> - **[Complete Illustrated User Guide & Business Rules Playbook](docs/USER_GUIDE.md)** — step-by-step walkthrough of every screen and action using `live-pg-mysql-multi-db` and `enterprise-invariants`, with fresh screenshots and a multi-industry Business Rules creation playbook.
> - **[Application Setup & Operations Guide](docs/SETUP_AND_OPERATIONS_GUIDE.md)** — architecture diagrams, all runtime/auth/storage modes, Microsoft Entra ID & Keycloak SSO setup, DBA-governed DB mode (`--export-meta-ddl`), Kubernetes blueprint, and every `SDG_*` environment variable.

## Key Features

- **Multi-Database Dialects**: First-class support for **IBM DB2 z/OS**, **DB2 LUW**, and **SQL Server**, plus **PostgreSQL**, **MySQL**, and **Oracle** via a pluggable Dialect SPI.
- **DDL & Live DB Introspection**: Upload DBeaver/SQL DDL exports (including DB2 z/OS tablespaces, `CCSID EBCDIC`, `GENERATED ALWAYS AS IDENTITY`, `SYSTEM_TIME` temporal columns, SQL Server `PERSISTED` computed columns) or introspect live databases via JDBC.
- **Cross-Table Business Invariants & Lifecycles Engine**: Go far beyond SQL DDL with domain-agnostic, `O(N)` constructive rules that scale cleanly across 50–1,000+ tables (with selective parent-column projection & automatic pool eviction):
  - **Conditional Child Cardinality & Subtype Routing** (`parentCardinalityRules`: e.g. `ENTERPRISE` → `3..6` seats, `SOLO` → `0`, `AUTO` → `auto_claims`).
  - **Ordered Lifecycle Event Chains & Per-Parent Slot Caps** (`lifecycleChain`: e.g. `CREATED → UPGRADED* → CLOSED?` with monotonic dates, or `1 OWNER + 0..1 BILLING_ADMIN + 1..4 MEMBER`).
  - **Cross-Table `#parent['col']` & Multi-Parent Diamond `#fk['fk_col']['attr']` Context** across `COMPUTED`, `CONDITIONAL`, `RELATIVE_DATE`, and `RANGE` temporal bounds.
  - **Exact Sibling Splits & Double-Entry Balance** (`siblingSplits`: exact `100.00%` / `#parent['total']` partitioning with zero penny drift, and `SUM(DEBIT) == SUM(CREDIT)` journals).
  - **Exclusive-Arc Columns (`exclusiveGroups` XOR)**, **Filtered Logical Unique Keys (`logicalUniqueKeys`)**, **Self-Referencing Tree Depth Caps (`selfRefHierarchy`)**, **Filtered `FIRST`/`LAST` & 3-Level Cascading Parent Rollups**, **Regulatory Check-Digit IDs** (IBAN mod-97, NPI, VIN, CUSIP, ISIN, Luhn, ABA, valid SSN), and **Declarative `invariants`** proving `0 violations (100% legal)` in `QualityReport` & CI/CD.
- **3-Layer Column Rule Engine**:
  - Auto-inferred bounds & SQL `CHECK` constraints + automatic parent FK inheritance.
  - Typed rules in both the Web UI and `sdg-project.yaml`: `PATTERN` (`#########`, `ACC-####-??`), `REGEX`, `SEQUENCE` (`%09d`), `STRING`, `CODE_SET` (weighted enums), `RANGE`, `RELATIVE_DATE`, `LEGACY_DATE` (`yyyyMMdd` integers/strings), `PAYLOAD` (JSON/XML templates), `FAKER` (Datafaker 3), `CONDITIONAL`, `COMPUTED` (sandboxed SpEL), and `CONSTANT`.
  - Reusable **Column Templates**, **Correlated Column Groups** (`US_ADDRESS`, `PERSON_EMAIL`), **Named QA Scenarios/Personas**, and **Edge-Case / Boundary Injection**.
- **Modern Visual Web Studio**:
  - **Data Sources & Tables Hub** with Cards/List explorer, table scope filtering, and cross-DB logical key mappings.
  - **Business Rules & Lifecycles Hub** with 5 plain-English pattern wizards, inline Quality Check switches, a **Slide-Over Rule Editor Drawer**, and live **`Test & Preview Rows`** against unsaved drafts.
  - **Top-Level Table Tabs**, breadcrumb back navigation with instant table switcher, URL hash routing, sticky `⌘S` save bar, and 1-click Undo toasts.
- **Enterprise Dev/QA Safety**:
  - **Table Modes**: `GENERATE`, `SKIP` (trigger-populated audit tables), `EXISTING_DB` (read real lookup keys without inserting), and `SEED_FILE` (load CSV reference tables).
  - **Chunked DB commits** (avoids DB2 `SQLCODE -964` / SQL Server transaction log full errors).
  - **Append mode** with live `IDENTITY`/`BIGSERIAL` key capture & automatic child FK remapping.
  - **Surgical Run Rollback**: gzipped PK Run Manifests undo only your run's synthetic rows in reverse FK order.
  - **Production Host Guard**, **Schema Drift Diffing**, **Privacy-Safe Aggregate Auto-Profiler** (zero PII rows copied), and **Generation Quality & Audit Reports**.
- **All Delivery Formats**: Direct JDBC batch insert, SQL scripts, CSV (FastCSV), JSON, NDJSON, and pure Java 25 NIO Apache Parquet.

---

## Quickstart (Podman / Docker Compose)

Start **SDG Studio** (`http://localhost:8080`) + native **PostgreSQL 19** and **MySQL 8.4 LTS** demo databases:

```bash
# Default: Dev Role Switcher mode
podman compose up -d --build

# Or with live Keycloak 26.8.2 OIDC SSO (http://localhost:8180, demo password: sdg123)
SDG_AUTH_MODE=oidc podman compose --profile auth up -d
```

Open **http://localhost:8080** — six ready-to-explore sample projects (`enterprise-invariants`, `live-pg-mysql-multi-db`, `ecommerce-postgres`, `banking-db2-zos`, `orders-sqlserver`, `enterprise-multi-db`) and 4 starter DB teams are seeded automatically.

### Optional Enterprise Database Profiles

```bash
# Add SQL Server 2025 GA Developer Edition
podman compose --profile mssql up -d

# Add IBM DB2 LUW Community Edition (persistent volume speeds up restarts after first init)
podman compose --profile db2 up -d
```

---

## CLI & CI/CD Usage

Build the standalone CLI image:

```bash
podman build --target cli -t sdg-cli -f Containerfile .
```

Run validations, drift checks, generation, and rollback locally or in CI/CD:

```bash
# 1. Validate business rules & invariants against DDLs (non-zero exit on errors)
podman run --rm -v ./examples:/app/examples sdg-cli \
  validate -p /app/examples/enterprise-invariants/sdg-project.yaml

# 2. Detect breaking schema drift in CI/CD
podman run --rm -v ./ddls:/app/ddls sdg-cli \
  diff --baseline /app/ddls/v1.sql --current /app/ddls/v2.sql --dialect DB2_ZOS --fail-on-breaking

# 3. Generate deterministic synthetic data + Quality Report proving 0 invariant violations
podman run --rm -v ./examples:/app/examples -v ./output:/app/output sdg-cli \
  generate -p /app/examples/enterprise-invariants/sdg-project.yaml \
  -f SQL,CSV,NDJSON,PARQUET -o /app/output --seed 2026 \
  --report-json /app/output/quality-report.json \
  --report-md /app/output/quality-report.md

# 4. Load directly into a Dev/QA DB and surgically rollback afterwards
podman run --rm -v ./examples:/app/examples -v ./runs:/app/runs -v ./drivers:/app/drivers sdg-cli \
  generate -p /app/examples/ecommerce-postgres/sdg-project.yaml \
  -f JDBC --jdbc-url jdbc:postgresql://host:5432/sdg_demo --user sdg --password "$DB_PASS" \
  --load-mode APPEND --manifest-dir /app/runs --drivers-dir /app/drivers

podman run --rm -v ./runs:/app/runs sdg-cli \
  rollback --manifest /app/runs/<run-id>.manifest.jsonl.gz \
  --jdbc-url jdbc:postgresql://host:5432/sdg_demo --user sdg --password "$DB_PASS"
```

---

## Enterprise JDBC Drivers (DB2 z/OS, SQL Server, Oracle)

Drop internal or licensed JDBC driver JARs (e.g., IBM DB2 `jcc-*.jar` and `db2jcc_license_cisuz.jar`, Microsoft `mssql-jdbc-*.jar`, Oracle `ojdbc11.jar`) into `./drivers/`. SDG loads them dynamically at startup via `DriverLoader` without rebuilding any container image.

---

## Running Tests in Containers (Zero Host SDK Setup)

```bash
# Full Java 25 Maven build & test suite
podman compose --profile dev run --rm maven-dev mvn -B test

# Frontend TypeScript & Vite production build
podman run --rm -v ./sdg-ui:/ui -w /ui node:26-alpine sh -c "npm install && npm run build"
```

## License

[Apache License 2.0](LICENSE)
