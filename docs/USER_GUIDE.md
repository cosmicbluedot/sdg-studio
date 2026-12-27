<p align="center">
  <img src="images/sdg-logo.png" alt="SDG Studio Logo" width="112" />
</p>

# SDG Studio User Guide & Reference

> **Version:** 0.11.0 · **Applies to:** SDG Studio Web UI, Platform API v1 (`/api/v1/projects/**` & `/api/v1/runs/**`), `sdg` CLI (JVM & GraalVM 25 Native Image), TypeScript & Python SDKs, `sdg-junit5`, `@sdg-studio/test`, `pytest-sdg`, and Spring Boot 4 Starter.
>
> **Companion Guides:** For deployment, Kubernetes Helm Chart, OIDC SSO setup, S3/Vault/Redis/AES-GCM configuration, and DBA-governed database migrations, see [Setup & Operations Guide](SETUP_AND_OPERATIONS_GUIDE.md). For measured scale performance, see [Benchmarks](BENCHMARKS.md).

---

## How This Guide Is Organized

This guide covers each screen, setting, generator, business rule, masking strategy, API endpoint, and CLI command in SDG Studio.

- **New to SDG Studio?** Start with **Chapters 1, 2, 5, 6, 8, and 10** using the bundled `enterprise-invariants` sample project.
- **Masking and copying live data?** Go to **Chapters 3 and 11**.
- **Wiring up automated tests and CI/CD?** See **Chapters 12 and 14**.
- **Managing teams, SSO roles, and audit logs?** See **Chapter 13**.

```mermaid
flowchart LR
    Ingest["1. Schema & Profiling\nDDL · Live DB · Zero-PII Profile"]
    Model["2. Table & Column Rules\n15 Generators · Curves · Copulas"]
    Rules["3. Business Rules\n12 Cross-Table Invariants"]
    Gates["4. Templates & Quality Gates\nConflict Analyzer · Assertions"]
    Deliver["5. Generate / Copy & Mask / Vend\nSQL · CSV · Parquet · JDBC · API"]
    Verify["6. Audit & Rollback\nQuality Report · Attestation · PK Manifest"]

    Ingest --> Model --> Rules --> Gates --> Deliver --> Verify
```

### Table of Contents

1. [Getting Started, Sign-In, Navigation & Draft Controls](#1-getting-started-sign-in-navigation--draft-controls)
2. [Data Sources, Schema Ingestion & Logical Mappings (`Schema`)](#2-data-sources-schema-ingestion--logical-mappings-schema)
3. [Zero-PII Statistical Profiling, Auto-PII Discovery & Schema Drift](#3-zero-pii-statistical-profiling-auto-pii-discovery--schema-drift)
4. [Interactive Schema Map (`Graph`)](#4-interactive-schema-map-graph)
5. [Table Studio: Modes, Row Counts, Skew & Presets](#5-table-studio-modes-row-counts-skew--presets)
6. [Column Studio & All 15 Value Generators (Field-by-Field Reference)](#6-column-studio--all-15-value-generators-field-by-field-reference)
7. [Statistical Modeling, Distribution Curves, Copulas & Fidelity](#7-statistical-modeling-distribution-curves-copulas--fidelity)
8. [Cross-Table Rules & Conflict Analyzer (`Rules & Gates`)](#8-cross-table-rules--conflict-analyzer-rules--gates)
9. [Column Templates & Quality Gates (`Rules & Gates`)](#9-column-templates--quality-gates-rules--gates)
10. [Running Generation, Bulk Loaders, Quality Reports & Rollback (`Generate`)](#10-running-generation-bulk-loaders-quality-reports--rollback-generate)
11. [Copy & Mask Migration, Subsetting & FPE (`Copy & Mask`)](#11-copy--mask-migration-subsetting--fpe-copy--mask)
12. [Data Vending, YAML/CI/CD, Webhooks & Platform API v1 (`Vending` & `Integrate`)](#12-data-vending-yamlcicd-webhooks--platform-api-v1-vending--integrate)
13. [Project Settings, Revisions, JDBC Drivers & RBAC (`Settings` & `Admin Portal`)](#13-project-settings-revisions-jdbc-drivers--rbac-settings--admin-portal)
14. [CLI, GraalVM Native Binary, GitHub Action & Official SDKs](#14-cli-graalvm-native-binary-github-action--official-sdks)
15. [Live Preview, SQL View Synthesis & Target DDL Provisioning](#15-live-preview-sql-view-synthesis--target-ddl-provisioning)
16. [Appendix A: SpEL Expressions & Dynamic Date Token Reference](#appendix-a-spel-expressions--dynamic-date-token-reference)
17. [Appendix B: Keyboard Shortcuts & Quick Troubleshooting](#appendix-b-keyboard-shortcuts--quick-troubleshooting)

---

## 1. Getting Started, Sign-In, Navigation & Draft Controls

### 1.1 Authentication Modes & the Sign-In Gate

Depending on `SDG_AUTH_MODE`, SDG Studio opens in one of three modes:

| Auth Mode | Experience | Typical Environment |
|---|---|---|
| `oidc` | Displays the **OIDC Sign-In Gate** with server-side `HttpOnly` session cookies (`JSESSIONID`) and zero browser-stored JWTs. | Shared QA, UAT, Production, or local Keycloak (`--profile auth`) |
| `dev` | Opens immediately with a top-right **Role Switcher** (`Alex Admin`, `Priya Lead`, `Sam Developer`, `Jordan QA`, `Morgan Auditor`). | Local development & RBAC demos |
| `none` | Open single-user local workspace with no login wall. | Solo local workstation |

![OIDC Sign-In Gate showing the SDG Studio hero logo and organization identity provider button](images/16-sso-signin-gate.png)

When running locally with Keycloak (`SDG_AUTH_MODE=oidc podman compose --profile auth up -d`), five demo accounts are pre-seeded in the `sdg-dev` realm (password **`sdg123`** for all five; Keycloak Admin Console at http://localhost:8180 uses `admin` / `admin`):

| Email / Username | Display Name | Password | Effective Role |
|---|---|---|---|
| `admin@sdg.local` | Alex Admin | `sdg123` | `APP_ADMIN` (Platform Admin Portal + all projects) |
| `lead@sdg.local` | Priya Lead | `sdg123` | `PROJECT_ADMIN` (seeded projects) |
| `dev@sdg.local` | Sam Developer | `sdg123` | `EDITOR` (schemas, rules, PII policies) |
| `qa@sdg.local` | Jordan QA | `sdg123` | `RUNNER` (runs & Copy/Mask; PII masks locked) |
| `auditor@sdg.local` | Morgan Auditor | `sdg123` | `VIEWER` (strictly read-only) |

Six sample projects are seeded automatically on first boot:
- **`enterprise-invariants`** *(PostgreSQL, 9 tables)*: Includes examples of cross-table invariants, lifecycles, sibling splits, XOR settlement rails, partial unique keys, and tree depth limits.
- **`live-pg-mysql-multi-db`** *(PostgreSQL + MySQL, 3 data sources)*: Multi-database schema with cross-DB logical key mappings (`sdg_core`, `sdg_billing`, `sdg_analytics`).
- **`ecommerce-postgres`** *(PostgreSQL, 4 tables)*: Small schema pre-loaded in `sdg_demo` for testing `Direct DB (JDBC)` and `Copy & Mask`.
- **`banking-db2-zos`** *(IBM DB2 z/OS, 4 tables)*: Covers mainframe DDL features (`CHAR`, `DECIMAL`, `GENERATED ALWAYS AS IDENTITY`, `SKIP` audit tables, self-referencing branch hierarchy).
- **`orders-sqlserver`** *(SQL Server)*: Covers `PERSISTED` computed columns, composite keys, and SQL Server identity capture.
- **`enterprise-multi-db`** *(DB2 + SQL Server + PostgreSQL)*: Larger multi-dialect example project.

### 1.2 Header, Sidebar & URL Routing

Each view has its own browser History API URL (`/projects/<project>/<section>`, `/projects/<project>/tables/<tableId>`, `/admin`), so Back/Forward navigation and bookmarked links land on the same screen.

| Header Control | Purpose |
|---|---|
| **SDG Logo + Brand Name** | Returns to the active project's `Schema` page. Brand name can be overridden with `SDG_APP_NAME`. |
| **Active Project Selector** | Switches projects. Sample projects show a `Sample` label in the project menu. |
| **`v<N>` Project Options Menu** | Opens **Revision History**, **Connected Databases** (on multi-DB projects), **New Project**, and **Import .zip**. |
| **Search bar (`⌘K` / `Ctrl+K`)** | Label: `Search tables, columns, rules, or actions...`. Opens the **Command Palette** to jump to a table, project, view, or action. |
| **`Live Preview`** | Generates up to 50 sample rows in memory from the current draft without saving first (Section 15.1). |
| **Account & Appearance Menu** | Shows your active user and role, **Toggle theme** (Light / Dark), **Platform Admin Portal** (`APP_ADMIN` / `PROJECT_ADMIN`), the dev persona switcher (`dev` mode), and **Sign Out**. |

The left sidebar groups routes into three sections:
- **`MODEL`**: **Schema** (data sources, table explorer, logical mappings), **Graph** (ER diagram), and **Rules & Gates** (cross-table rules, column templates, quality gates).
- **`DELIVER`**: **Generate** (batch runs, JDBC loads, reports, rollback), **Copy & Mask** (live DB migration and PII masking), and **Vending** (stateless vend and TTL-leased scenario pools).
- **`PLATFORM`**: **Integrate** (`sdg-project.yaml`, version history, CI/CD snippets, webhooks) and **Settings** (defaults, access control, JDBC drivers, audit log).

![Dark Mode Command Palette (⌘K) hovering over the Schema Hub](images/47-command-palette-dark.png)

### 1.3 Draft Safety, 25-Step Undo & Optimistic Concurrency

Editing a table, column, or business rule keeps changes in a local draft until you explicitly save:
1. **Unsaved Changes Bar**: Shows the count of unsaved edits with **Undo** (`⌘Z` / `Ctrl+Z`, up to 25 steps), **Review diff**, **Discard Changes**, and **Save Changes** (`⌘S` / `Ctrl+S`).
2. **Pre-Save Diff Review**: Click **Review diff** to inspect the line-by-line YAML diff before writing a new revision.
3. **Optimistic Concurrency (`If-Match` / `409 Conflict`)**: Saves send the current `ETag` (`"vN"`). If another user saved a newer revision while you were editing, the save is rejected with options to **Reload Latest** or **Overwrite Anyway**.

---

## 2. Data Sources, Schema Ingestion & Logical Mappings (`Schema`)

The **Schema** view lists connected data sources, project tables with their active rule counts and chips, and cross-database logical mappings.

![Schema view on enterprise-invariants showing the Primary Database bar, Accelerate menu, and Tables ledger](images/01-datasources.png)

### 2.1 Header Actions & Table Explorer Controls

| Control | What It Does |
|---|---|
| **`Accelerate` Menu** | Groups **Auto-Configure Rules**, **Zero-PII Profile** (Chapter 3), **Auto-PII Scan** (Chapter 3), **From SQL View** (Section 15.2), and **Bulk Scope** (when there are multiple tables). |
| **`+ Add Data Source`** | Adds another logical database (for example PostgreSQL, MySQL, and DB2 z/OS) to the same project. |
| **`Upload DDL`** | Uploads `.sql` / `.ddl` files, **`dbt manifest.json`**, **Flyway** `V<version>__<desc>.sql` migrations, or **Liquibase** XML/YAML changelogs (`SchemaInputDetector`, preserving path-jailed relative `include` subdirectories) via drag-and-drop or pasted text. |
| **`Live DB`** | Opens the JDBC introspection modal (Section 2.3). |
| **Tabs (`Tables` / `Logical Mappings`)** | Two underline tabs: **`Tables`** holds the searchable table explorer; **`Logical Mappings`** lists virtual foreign keys across schemas or databases. |
| **`Scoped (N)` / `All (M)` Toggle** | Inline filter inside **`Tables`**. When a project scope is defined, `Scoped` focuses on your chosen tables (and pulled-in FK parents) while `All` shows the full catalog (`15 / 25 / 50 / 100` rows per page; switches to `List` view automatically above 24 tables). |
| **`Filter` Menu** | Filters by schema, data source, and table role (`With Rules`, `Root Tables`, `Child Tables`). |
| **`Bulk Scope`** | Opens the dual-pane scope manager for 1,000–3,000+ table catalogs (wildcard filters like `BILLING.*`, bulk paste, and automatic FK parent resolution). |
| **`List` / `Cards` Toggle** | Switches between the compact table ledger (with bulk selection checkboxes) and a card grid. |
| **Row Actions (`Columns`, `Rules`)** | Clicking a table name or **`Columns`** opens Table Studio for that table. Clicking **`Rules`** or any inline active-rule chip opens the **`Table Business Rules`** drawer in place (with an `Active on Table` summary, a grouped searchable table dropdown, `↑ / ↓` and `Alt+↑ / Alt+↓` table stepping, and `Open Full Table`). |

### 2.2 Multi-Database Projects & Cross-DB Logical Key Mappings

When tables live in separate databases that cannot share physical SQL `FOREIGN KEY` constraints (for example, a PostgreSQL core database feeding a PostgreSQL billing database and a MySQL analytics database), open the **`Logical Mappings`** tab or drag between node handles in **`Graph`** to define virtual foreign keys:

![Multi-database Schema view on live-pg-mysql-multi-db showing the Logical Mappings tab](images/01b-datasources-mappings.png)

| Logical Mapping Field | Description | Example |
|---|---|---|
| **Mapping Name** | Unique identifier for the virtual relationship. | `fk_analytics_orders_to_core_customer` |
| **Child Table (Receives Keys)** | Fully qualified `[dataSource:]schema.table` that will draw matching key values. | `mysql_analytics:sdg_analytics.order_events` |
| **Child Columns** | One or more columns on the child table (composite keys supported). | `customer_id` |
| **Parent Table (Source of Truth)** | Fully qualified parent table whose generated keys are inherited. | `pg_core:public.customers` |
| **Parent Columns** | Matching primary/unique columns on the parent table. | `customer_id` |

SDG's topological DAG planner orders generation across all data sources using both physical SQL FKs and logical mappings, so child rows in MySQL draw from the parent keys generated in PostgreSQL.

### 2.3 Live Database Introspection & Server-Side Secret References

Click **Live DB** on any data source card to inspect a live PostgreSQL, MySQL, SQL Server, IBM DB2 LUW/z/OS, or Oracle database over JDBC:

![Live DB Connect modal showing JDBC URL, Username, Password or Secret Ref input, and clickable env:/file: server secret badges](images/44-live-db-secret-refs.png)

| Field / Action | Valid Values & Behavior |
|---|---|
| **Dialect** | String-backed `DialectId` supporting the 7 core dialects (`POSTGRESQL`, `MYSQL`, `SQL_SERVER`, `DB2_LUW`, `DB2_ZOS`, `ORACLE`, `GENERIC`), the 4 Tier-A dialects (**`MARIADB`**, **`COCKROACHDB`**, **`DUCKDB`**, **`CLICKHOUSE`**), and custom `DatabaseDialect` SPI plugins. Controls identifier quoting, `DialectCapabilities`, complex types (`ARRAY`, `STRUCT`, `JSONB`, `VECTOR`), and catalog queries. |
| **JDBC URL** | Validated by `JdbcSecurityValidator` (blocks 39 dangerous driver/JNDI/RCE tokens, denied prefixes such as `jdbc:h2:`/`jdbc:sqlite:`/`jdbc:derby:`/`jdbc:jndi:`/`file:`, and all cloud metadata IPs; dynamically validates `DatabaseDialect` plugin prefixes matching `^jdbc:[a-z0-9][a-z0-9_-]{1,30}:$`). In server mode, file-backed `jdbc:duckdb:<path>` URLs are blocked while `jdbc:duckdb:` / `jdbc:duckdb::memory:` are permitted. Example: `jdbc:postgresql://sdg-postgres:5432/sdg_demo`. |
| **Username** | Database login with read-only metadata privilege (`SELECT` on catalog views). |
| **Password or Secret Ref** | Enter a temporary session password (held in browser memory only, never persisted to YAML or DB) **or click a server-side secret ref pill** such as `env:SDG_DB_QA_PASSWORD`, `file:qa_db_password`, `vault:secret/data/sdg/qa#db_pass`, or `aws-sm:prod/sdg/db#password`. Server-resolved pointers mean raw passwords never enter browser JS. |
| **Test Connection** | Verifies network reachability, driver availability, and DB product version. |
| **Discover Schemas / Tables** | Lists accessible schemas and tables so you can pick exact tables without importing thousands of unrelated catalog tables. |
| **Include FK Dependencies** | Automatically resolves and selects upstream FK parent tables (and optional downstream children to configurable depth) so your introspected graph is referentially complete. |
| **Introspect Tables** | Extracts tables, columns, exact SQL types/precisions, `NOT NULL`, `PK`, `FK`, `UNIQUE`, `CHECK`, and `IDENTITY` metadata into the project schema. |

#### Bundled & Optional Compose Database Credentials

| Database | Profile | Username / Password | JDBC URL (inside SDG Studio UI) |
|---|---|---|---|
| **PostgreSQL 19** | Default | `sdg` / `sdg_dev_password` | `jdbc:postgresql://sdg-postgres:5432/sdg_demo` *(also `sdg_core`, `sdg_billing`, `sdg_meta`)* |
| **MySQL 8.4** | Default | `sdg` / `sdg_dev_password` *(root: `root` / `sdg_root_password`)* | `jdbc:mysql://sdg-mysql:3306/sdg_analytics?allowPublicKeyRetrieval=true&useSSL=false` |
| **SQL Server 2025** | `--profile mssql` | `sa` / `SdgDevPassword!2026` | `jdbc:sqlserver://sdg-mssql:1433;databaseName=master;encrypt=true;trustServerCertificate=true` |
| **IBM DB2 LUW** | `--profile db2` | `db2inst1` / `SdgDevPassword!2026` | `jdbc:db2://sdg-db2:50000/SDGDEMO` |

*(From host tools outside Compose, replace `sdg-postgres` / `sdg-mysql` / `sdg-mssql` / `sdg-db2` with `localhost`. SQL Server and DB2 require uploading `mssql-jdbc` or IBM `jcc` via **Settings → JDBC Drivers**.)*

---

## 3. Zero-PII Statistical Profiling, Auto-PII Discovery & Schema Drift

### 3.1 Zero-PII Statistical Profiler (`Schema → Accelerate → Zero-PII Profile`)

To match real production shapes (skewed order totals, null rates, seasonal spikes, correlated columns) without copying raw production rows into SDG Studio, open **Zero-PII Profile** from the **Accelerate** menu on **Schema**.

![Zero-PII Statistical Profiler modal showing Live DB, CSV Upload, and Air-Gapped profile.json Import tabs plus Privacy & Apply settings](images/36-zero-pii-profiler.png)

#### Three Profiling Sources

| Tab | How It Works | Best For |
|---|---|---|
| **Live DB (Read-Only)** | Streams bounded sample aggregates in read-only mode (`JdbcSecurityValidator` enforced) and immediately discards raw values in memory, keeping only statistical summaries (`min`, `max`, quantiles, histogram, Spearman ρ, null/zero rates, top-K categories). | Non-prod / replica DBs reachable from SDG Studio |
| **Upload CSV / Parquet (In-Browser DuckDB-WASM)** | When WebAssembly is available, local `.csv` and `.parquet` files are profiled inside an air-gapped `duckdb-eh.wasm` Worker with WebCrypto CKS20 Discrete Gaussian DP (`0` raw bytes uploaded; files above 250 MB use `USING SAMPLE`). When WebAssembly is unavailable, falls back to streaming in-memory CSV profiling on the server (`No Raw Storage`). | Quick local exports or analyst extracts with zero raw-data upload |
| **Import `profile.json` (Air-Gapped)** | Imports a pure statistical JSON file exported inside a locked-down production enclave (zero PII leaves production). You can also download a signed **Profile Compliance Attestation** proving zero raw rows were transferred. | Strictly air-gapped regulated banking/healthcare environments |

#### Privacy & Apply Options Reference

| Setting | Default | What It Controls |
|---|---|---|
| **Differential Privacy (ε — Epsilon)** | Optional (`off` or ε in `0.1–10.0`) | Adds calibrated Laplace noise to bucket counts, histograms, and quantiles for formal ε-differential privacy. Lower ε = stronger privacy; higher ε = tighter statistical fidelity. |
| ***k*-Anonymity Min Bucket Count** | `5` (configurable) | Suppresses rare categorical buckets or tail groups occurring fewer than *k* times so unique outliers (e.g., a single billionaire customer or rare diagnosis code) can never leak into `profile.json`. |
| **Max Sample Rows per Table** | `50,000` | Caps streaming read volume so profiling finishes in seconds without stressing source databases. |
| **Fit Univariate Curves** | `On` | Auto-fits `NORMAL`, `LOG_NORMAL`, `BETA`, `GAMMA`, `EXPONENTIAL`, `PARETO`, or `EMPIRICAL_QUANTILES` plus `zeroRate` and `nullRate` onto numeric columns. |
| **Detect Linked-Column Copulas** | `On` | Computes pairwise Spearman rank correlations (ρ) and configures Gaussian / Student-*t* `linkedColumns` rules when `abs(ρ)` exceeds threshold. |
| **Cross-Table Join-Sketches** | Automatic on live DB FKs | Captures pure-aggregate foreign-key health metrics (`JoinSketchEstimate`: distinct child FK values, distinct parent PK values, null FK count, matched child row ratio, and fanout `P50`/`P95`/`max`) without exporting raw keys. Under differential privacy (`dp`), zCDP budget is partitioned cleanly (`5%` join-sketch, `12%` cardinality, `83%` column accumulators) on tables with non-self FKs. |
| **Extract Seasonal Date Weights** | `On` | Learns month-of-year and day-of-week histograms on `DATE`/`TIMESTAMP` columns. |
| **Overwrite Existing Custom Rules** | `Off` | When off, preserves hand-crafted column rules and only populates unconfigured columns. Always outputs a **draft** until you click **Save Changes (`⌘S`)**. |

### 3.2 Hybrid Auto-PII Discovery (`Schema → Accelerate → Auto-PII Scan`)

Run **Auto-PII Scan** from **Schema → Accelerate** (or **Auto-Detect PII Columns** inside **Copy & Mask → PII Policy**) to classify sensitive columns using name heuristics, SQL types, and optional sample value patterns. Both entry points open the same review dialog so you can inspect detected columns before applying them to your draft.

![Auto-PII Discovery modal listing detected PII columns, confidence levels, and recommended generation & masking strategies](images/37-auto-pii-modal.png)

| Field / Control | What It Does |
|---|---|
| **Detected PII Table** | Lists every column flagged with PII category (`EMAIL`, `PHONE`, `SSN`, `CREDIT_CARD`, `IBAN`, `PERSON_NAME`, `STREET_ADDRESS`, `DOB`, `IP_ADDRESS`, etc.), confidence badge (`HIGH` / `MEDIUM`), and rationale. |
| **Apply Realistic Synthetic Generators** | Configures appropriate non-real generators (`FAKER`, valid check-digit `REGEX`/regulatory IDs) for **Generate** runs. |
| **Apply Copy & Mask Policy** | Populates `masking.tables` with deterministic HMAC-SHA256 or **Format-Preserving Encryption (`FPE_*`)** strategies for **Migrate** runs. |
| **Overwrite Existing Rules** | Leave off to protect manually curated rules; enable to replace all matched columns in one click. |

### 3.3 Schema Drift Detection & Draft-Only Auto-Healing

When upstream DDLs evolve (columns renamed, narrowed, made `NOT NULL`, or dropped), SDG compares your baseline DDL against the updated DDL or live DB:
- **In the UI**: Re-uploading a DDL or introspecting a changed DB displays an **Impacted Rules** breakdown (`BREAKING`, `WARNING`, `INFO`) and offers **Auto-Heal Draft**, which removes references to dropped columns, narrows out-of-bounds ranges, and updates renamed references in your unsaved draft so you can inspect the diff before saving.
- **In CI/CD**: Run `sdg diff --baseline v1.sql --current v2.sql --dialect POSTGRESQL --fail-on-breaking` (add `--fix --write` to auto-heal project YAML locally, or set `auto-pr: "true"` in `action.yml` to open or update a remediation PR).

---

## 4. Interactive Schema Map (`Graph`)

Click **Graph** in the sidebar to view tables and foreign keys as an ER diagram. For large schemas (500–3,000+ tables), the layout switches to a compound ER-DAG that groups tables by schema, separates high-fan-in hub tables, and renders edges on a `<canvas>` layer so panning and zooming stay responsive.

![Interactive ER Schema Map on enterprise-invariants showing tables, cardinality labels, and toolbar](images/02-er-schema-map.png)

### 4.1 Toolbar, Navigation & Large-Schema Controls

| Control / Gesture | Behavior |
|---|---|
| **`FK Labels`** | Switches edge labels between cardinality ratios (`1 : N`, `1 : 1–3`, `self-ref`) and column mappings (`org_id → org_id`). |
| **`Rules`** | Shows active business-rule chips (`Lifecycle`, `Exact Total`, `Either/Or`, `No Duplicates`, `Tree ≤ 4`) on table nodes. |
| **`Collapse Schemas` / `Expand Schemas`** | Shown when a project spans multiple schemas. Collapses schema group frames into compact summary cards with aggregated cross-group `[N FKs]` meta-edges and a `Fit` button. |
| **`Global Star Hubs` & `← hub.col` Pills** | Parent tables with 12 or more incoming FKs are placed in a separate hub lane instead of drawing lines across the whole graph. Child columns show clickable `← hub.col` portal pills that jump to the hub, with a `Back to ...` return action. |
| **Zoom Detail Levels** | Automatically adjusts node detail by zoom level (full columns when zoomed in, key/FK columns at mid zoom, and compact table headers when zoomed out). Larger graphs also draw a corner minimap and batched `<canvas>` edges. |
| **`Focus table...`** | Pans, zooms, and highlights a selected table and its immediate neighborhood. |
| **`Horizontal` / `Vertical`** | Recomputes the DAG layout left-to-right or top-to-bottom. |
| **`SVG`** | Downloads a vector `.svg` diagram of the visible tables and relationships. |
| **`Reset`** | Clears manual node drags, zoom level, and active focus filters. |
| **Click Any Column** | Opens that table in Table Studio with the Column Inspector focused on that column. |
| **Click Any Edge or Table** | Opens the non-modal **Table / Relationship Inspector** drawer. From the table inspector you can click **Edit Business Rules** to open the shared rules drawer in place, or isolate a **±1 Hop / ±2 Hops** lineage cone (with **Pin Cone**). |
| **Drag Between Node Dots** | Opens the modal to create a logical or cross-DB foreign key mapping. |
| **Keyboard Shortcuts** | Press **`/`** or **`⌘F` / `Ctrl+F`** to focus table search, **`F`** to fit the selected table or group, and **`0`** to fit all visible tables. |

![ER Graph Inspector Drawer showing table/relationship metadata, lineage cone controls, and rule links](images/49-er-relationship-drawer.png)

### 4.2 Dark Mode & Rules Overlay

![Dark Mode ER Schema Map with active Rules overlay badges](images/15-dark-mode-er-map.png)

---

## 5. Table Studio: Modes, Row Counts, Skew & Presets

Clicking a table name or **`Columns`** in **Schema** (or a column in **Graph**) opens **Table Studio**.

![Table Studio for public.entitlements showing Table Mode, Row-Count Strategy, Parent Distribution, and Columns table](images/03-table-rules-editor.png)

### 5.1 Breadcrumb Navigation & Header Band

- **`← Back to Schema`** returns to the project table list. The **Table Switcher dropdown** (`public.entitlements`) lets you move to another table without losing draft edits.
- **`Preview Sample Rows`** runs the Java 25 generation engine against your current unsaved draft and opens sample rows plus any invariant warnings.
- **`Revert` / `Save Changes`** manages the draft alongside the sticky unsaved-changes bar (`⌘S` / `⌘Z`).
- **Active Business Rules banner** summarizes rules attached to this table with a shortcut to the **Rules** tab.

### 5.2 Table Population Modes (`How should SDG populate this table?`)

| Mode (`table.mode`) | Behavior | When to Use |
|---|---|---|
| **`GENERATE`** *(Default)* | Generates synthetic rows using column rules, FK inheritance, and business rules. | Standard transactional & master tables |
| **`SKIP`** | Emits **zero** rows and skips SQL `INSERT` / JDBC load for this table. | Trigger-populated audit tables (e.g., `BILLING.ACCOUNT_AUDIT`), materialized views, or external read-only tables |
| **`EXISTING_DB`** | Queries real primary/unique keys from an existing target database without inserting any rows into this table. | Shared reference/lookup tables (e.g., ISO country codes, live chart of accounts) that child synthetic tables must reference |
| **`SEED_FILE`** | Streams exact reference rows from an uploaded `.csv` file (`Upload Seed CSV`) via RFC-4180 **FastCSV** (preserving exact whitespace and multi-line values with bounded memory) and exposes their keys to downstream FK child tables. | Deterministic catalog/lookup tables shipped inside Git alongside `sdg-project.yaml` |

### 5.3 Row-Count Strategy & 80/20 Zipf Skew

| Control | Options & Exact Semantics |
|---|---|
| **Row Count Strategy** | • **Fixed row count**: Generates an exact integer `rowCount` (e.g., `100` organizations). Good for root tables.<br>• **Per parent record**: Generates `min..max` child rows per row in a chosen parent table (e.g., `1` to `4` entitlements per `public.organizations`). Scales automatically when the parent table's row count changes. |
| **Count Distribution Curve** *(Per-Parent mode)* | Controls how child counts vary between `min` and `max`: **Flat count** (Uniform), **Bell curve (Normal)**, **Poisson (event counts)**, **Right-skewed (Log-Normal)**, or **Heavy-tail (Pareto)**. |
| **Parent Distribution (`Uniform` vs `80/20 Skew (Zipf)`)** | • **`Uniform`**: Every parent row receives roughly equal child rows.<br>• **`80/20 Skew (Zipf)`**: Follows a power-law Zipf distribution where ~20% of parent records receive ~80% of child rows, which helps surface hot-partition issues, N+1 queries, and skewed index plans in QA. |

### 5.4 Table Studio Sub-Tabs

| Tab | What You Configure Here |
|---|---|
| **`Columns (N)`** | Inspect and edit each column's generator, distribution, and inline column checks (Chapter 6). Filter by `All`, `Custom Rules`, `PK / FK`, or `CHECK / ENUM`. Navigate rows with `↑` / `↓` and press `Enter` to open the inspector. |
| **`Rules (N)`** | Shows only the active rules configured on this table as a compact ledger. Click **`+ Add Rule`** to open the 2-pane rule editor drawer and pick a rule type, or click a row to edit it (Chapter 8). |
| **`Presets (N)`** | **Correlated Column Groups** (`US_ADDRESS`: city + state + ZIP; `PERSON_EMAIL`: `firstName.lastName@domain`) and **Edge-Case / Boundary Injection** (`edgeCaseRate` for min/max bounds, empty strings, Unicode, leap-day dates, and SQL-safe punctuation). |
| **`Lookups (N)`** | Reusable per-table lookup lists or seed CSV value mappings. |
| **`SCD Type 2`** | Effective-dated history configuration (`businessKeyColumns`, `effectiveFromColumn`, `effectiveToColumn`, `isCurrentColumn`, open-ended sentinel `9999-12-31`, gapless contiguous ranges per business key). |
| **`Rollups (N)`** | Parent summary rollups (`SUM`, `COUNT`, `MIN`, `MAX`, `FIRST`, `LAST`) back-computed from child rows after child waves finish. |
| **`Scenarios (N)`** | Named test slices (for example `vip-overdue-account`, `zero-balance-sandbox`) with fixed row counts and column overrides included alongside your baseline dataset. |

![Table Studio Presets and QA Scenarios tab](images/07-qa-scenarios.png)

---

## 6. Column Studio & All 15 Value Generators (Field-by-Field Reference)

Clicking any column row (or pressing `Enter` while navigating the column table) opens the **Viewport-Docked Column Inspector** on the right side of the screen.

![Viewport-Docked Column Inspector on public.entitlements.status showing Live Sample Values, Value Generator, Weighted Code Set, Extra Checks, and pinned footer](images/32-column-drawer-weighted-checks.png)

### 6.1 Inspector Anatomy & 3-Layer Precedence

- **Header**: Displays column name, SQL type & precision (`DECIMAL(10, 2)`, `VARCHAR(16)`), and close button.
- **Live Sample Values**: Shows 5 live preview values generated directly from your current unsaved column rule, with a **Refresh** button to draw a fresh sample.
- **Independent Body Scroll + Pinned Footer**: Scrolls cleanly inside the viewport height below the header while **Reset to Auto** (clears custom overrides without closing) and **Done** stay pinned at the bottom.
- **3-Layer Rule Precedence**:
  1. **Layer 1 — Schema Inference (`AUTO`)**: Primary key sequences, foreign-key parent lookup, `NOT NULL`, `VARCHAR(N)` truncation, `DECIMAL(p, s)` precision, and SQL `CHECK` constraint bounds.
  2. **Layer 2 — Column Value Generator**: Your explicit generator rule (any of the 15 types below) + `nullRate` + statistical curve.
  3. **Layer 3 — Business Rules & Invariants**: Cross-column / cross-table rules (`lifecycleChain`, `stateMachine`, `siblingSplits`, `exclusiveGroups`, `nonOverlappingRanges`, `rowInvariants`) automatically govern owned columns and display a linked badge right inside the Column Inspector.

### 6.2 Complete Field Reference for All 15 Value Generators

| # | Generator Type | Key Fields | Syntax / Valid Values | Example & Notes |
|---|---|---|---|---|
| 1 | **`AUTO`** | *(none — schema driven)* | Inherits PK sequence, FK parent pool, SQL `CHECK`, `ENUM`, or column-name smart defaults (`email`, `first_name`, `created_at`). | Default for every column until customized. |
| 2 | **`SEQUENCE`** | `format`, `start`, `step` | `format`: Java printf string (`%d`, `%09d`, `ORD-%06d`). `start`: initial integer (`1`, `100001`). `step`: increment (`1`, `10`). | `format: "INV-%06d"`, `start: 1000` → `INV-001000`, `INV-001001`. Guarantees uniqueness without collisions. |
| 3 | **`PATTERN`** | `pattern` | `#` = digit `0–9`; `?` = uppercase `A–Z`; `a` = lowercase `a–z`; `@` = alphanumeric; `*` = literal escape. | `ACC-####-??` → `ACC-4821-KQ`. Fast, deterministic, length-exact. |
| 4 | **`REGEX`** | `pattern` | Standard regular expression subset (`[A-Z]{2}[0-9]{6}`, `(US|CA|UK)-[0-9]{4}`). Also pairs with built-in **Regulatory Check-Digit Presets**: `LUHN_CARD`, `IBAN_MOD97`, `US_NPI`, `VIN`, `CUSIP`, `ISIN`, `ABA_ROUTING`, `VALID_SSN`. | Produces mathematically valid check digits (passes Luhn, mod-97, VIN check-digit validators). |
| 5 | **`STRING`** | `prefix`, `suffix`, `minLength`, `maxLength`, `charset` | `charset`: `ALPHANUMERIC`, `ALPHA`, `NUMERIC`, `HEX`, `WORDS`. Clamped automatically to DDL `VARCHAR(N)`. | `prefix: "USR_"`, `minLength: 8`, `maxLength: 12`. |
| 6 | **`CODE_SET`** | `values` (`value`, `weight`) | Map or weighted list of allowed enum values. Weights normalize automatically (do not need to sum to 100). | `ACTIVE: 65`, `TRIAL: 20`, `EXPIRED: 15`. Ideal for status codes, tiers, regions. |
| 7 | **`RANGE`** | `min`, `max`, `scale`/`decimals`, `distribution`, `businessDaysOnly`, `seasonalWeights` | **Numeric**: decimal/integer bounds + curve (Chapter 7).<br>**Date/Timestamp**: ISO `YYYY-MM-DD`, dynamic offsets (`TODAY-30d`, `START_OF_YEAR`), or cross-table expressions (`#fk['plan_id']['eff_date']`, `#parent['created_on']`). | See Dark Mode example below (`activated_on` dynamically bounded by `#fk['plan_id']['eff_date']` .. `#fk['plan_id']['exp_date']`). |
| 8 | **`RELATIVE_DATE`** | `baseColumn`, `minDays`, `maxDays`, `businessDaysOnly`, `dayGapDistribution` | Offsets a date/timestamp relative to another column on the same row or `#parent['col']`. Supports negative (earlier) or positive (later) day lags + statistical lag curves. | `shipped_at` = `ordered_at` + `1..5` business days (Log-Normal lag). |
| 9 | **`LEGACY_DATE`** | `format`, `min`, `max`, `baseColumn` | Generates mainframe/legacy numeric or string dates (`yyyyMMdd`, `yyyyMM`, `yyMMdd`, `CYYMMDD` DB2/AS400). Automatically warns if numeric column strips leading zeros. | `20260415` stored in `INTEGER` / `DECIMAL(8,0)` DB2 z/OS column. |
| 10 | **`FAKER`** | `provider` | Datafaker 3 dot-path expression: `name.firstName`, `name.lastName`, `name.fullName`, `internet.emailAddress`, `company.name`, `address.city`, `address.stateAbbr`, `address.zipCode`, `phone.phoneNumber`, `finance.iban`, `lorem.sentence`. | Seeded deterministically from project seed + row index. |
| 11 | **`PAYLOAD`** | `template`, `format` (`JSON` / `XML` / custom `PayloadRenderer` SPI ID) | Template string interpolating row/parent tokens (`{{row.id}}`, `{{row.status}}`, `{{faker.company.name}}`, `{{#repeat split=...}}`). | Resolves registered `PayloadRenderer` SPI plugins before falling back to built-in JSON/XML templates. |
| 12 | **`CONDITIONAL`** | `cases[]` (`when`, `thenRule`), `otherwiseRule` | Ordered `If / Else If / Else` branches where each `when` is a sandboxed SpEL boolean expression (`#parent['tier'] == 'ENTERPRISE'`, `#row['amount'] > 1000`) and each `thenRule` is any full nested column generator. | Tiered pricing, country-specific postal formats, status-dependent nullability. |
| 13 | **`WEIGHTED_MIX`** | `variants[]` (`weight`, `rule`) | Mixture model selecting one nested generator per row by probability weight. | 85% normal orders (`$10–$250` Log-Normal) + 12% bulk orders (`$500–$5,000`) + 3% edge-case `$0.01` test rows. |
| 14 | **`COMPUTED`** | `expression` | Sandboxed read-only SpEL formula (`SimpleEvaluationContext.forReadOnlyDataBinding()`). Can reference `#row['col']`, `#parent['col']`, `#fk['fk_col']['attr']`, `#seq`. | `#row['qty'] * #row['unit_price']`, `#parent['currency']`, `#row['subtotal'] * 0.0825`. Automatically topologically ordered after referenced columns. |
| 15 | **`TIERED_BRACKET`** | `inputColumn`, `brackets[]` (`upTo`, `rate`, `base`) | Progressive marginal tax, fee, or commission schedule over a numeric input column. | Computes exact marginal bracket amounts from `#row['taxable_income']` without hand-written nested SpEL. |
| 16 | **`CUSTOM`** | `customRuleType`, `customRuleParams` | Delegates deterministic value generation to a `CustomRuleProvider` SPI plugin loaded via classpath `ServiceLoader` or `--plugins-dir`. | Custom domain tokenizers or industry-specific synthetic codes seeded deterministically from `lineageUid`. |
| 17 | **`CONSTANT`** | `value` | Fixed scalar literal (`"USD"`, `0`, `true`, `null`). | Tenant flags, schema version markers, constant currency codes. |

Columns declared with complex SQL types (`ARRAY`, `STRUCT`, `JSONB`, `VECTOR`) synthesize typed values automatically when `AUTO` is selected (`List<Object>` of 1–4 elements for `ARRAY`, keyed maps for `STRUCT`, compact JSON strings for `JSONB`, and fixed-dimension `float[]` / `List<Float>` embeddings for `VECTOR`).

![Dark Mode Viewport-Docked Column Inspector on public.entitlements.activated_on showing #fk dynamic date bounds, quick date presets, Business Days toggle, and Extra Column Checks](images/34-dark-dynamic-date-drawer.png)

### 6.3 Extra Checks & Business Rules Inside the Column Inspector

At the bottom of every Column Inspector, the **Extra Checks & Business Rules on `<column>`** panel lets you attach **multiple non-conflicting checks** directly onto that column (e.g., `ENROLL_DATE_NUM < SYS_START`, `amount > 0`, `discount_pct <= 50`) using the visual condition builder:
- **Value mode**: Compare column against a constant (`=`, `!=`, `>`, `>=`, `<`, `<=`, `IS NOT NULL`).
- **Another Column mode**: Pick any sibling column in the table (`activated_on >= created_on`) without writing SpEL.
- **Custom expression mode**: Enter any sandboxed SpEL predicate (`#row['net_amt'] <= #row['gross_amt']`).
- Every check added here is stored in the table's `rowInvariants` list—100% synced with the **Rules** hub, **Conflict Analyzer**, and post-run **Quality Report** assertions.

---

## 7. Statistical Modeling, Distribution Curves, Copulas & Fidelity

Real production data is rarely flat/uniform. SDG Studio includes a native Java 25 statistical modeling engine (`dev.sdg.core.stats`) shared identically by both live UI previews and data generation so previews never drift from generated output.

![Viewport-Docked Column Inspector on settlements.amount showing live Statistical Shape Preview, P10/Median/P90 percentiles, Fit from Pasted Numbers, and What-If Overlay](images/38-statistical-curve-drawer.png)

### 7.1 Single-Column Distribution Curves (`Value Shape`)

| Distribution | Shape | Typical Domain Examples | Key Parameters |
|---|---|---|---|
| **Uniform (`UNIFORM`)** | Flat across `[min, max]` | Random IDs, uniform test sweeps | `min`, `max` |
| **Normal (`NORMAL`)** | Symmetric bell curve | Heights, lab measurements, SLA durations | `mean`, `stdDev` (truncated cleanly to `[min, max]`) |
| **Log-Normal (`LOG_NORMAL`)** | Right-skewed positive tail | Order totals, salaries, claim payouts, invoice amounts | `median` (or `mean`), `skew` / `sigma` |
| **Exponential (`EXPONENTIAL`)** | Rapid decay from minimum | Inter-arrival times, support ticket gaps | `lambda` / `mean` |
| **Beta (`BETA`)** | Flexible bounded `[0, 1]` shape (U-shaped, J-shaped, unimodal) | Conversion rates, completion percentages, risk scores | `alpha`, `beta` |
| **Gamma (`GAMMA`)** | Flexible skewed positive waiting times | Multi-stage fulfillment durations, aggregate loss | `shape (k)`, `scale (θ)` |
| **Pareto (`PARETO`)** | Heavy power-law tail | Whale customer spend, top-heavy enterprise usage | `alpha` (tail index), `scale` |
| **Empirical Quantiles (`EMPIRICAL_QUANTILES`)** | Non-parametric exact curve learned from production | Complex multi-modal distributions imported via Zero-PII Profiler | Quantile knots (`p01..p99`) |

#### Additional Single-Column Statistical Controls
- **Zero-Inflation (`zeroRate`)**: Injects an exact fraction of zeros (`0.00`) alongside a continuous positive curve (e.g., 68% of accounts carry `$0` overdue balance, while the remaining 32% follow a Log-Normal distribution).
- **Null Rate (`nullRate`)**: Controls exact nullable sparsity (`0%–100%`; automatically disabled on `NOT NULL` columns).
- **Seasonal Date Weights**: On `DATE`/`TIMESTAMP` columns, apply 12-month weights (e.g., Q4 retail spike) and 7-day-of-week weights (e.g., weekday B2B volume vs quiet weekends), plus **Business days only (Mon–Fri)**.
- **Fit from Pasted Numbers**: Paste 5–500 sample numbers (from a spreadsheet or SQL query); SDG runs a Kolmogorov-Smirnov goodness-of-fit comparison across candidate distributions, reports the fit score %, and auto-fills the best-matching curve parameters in 1 click.
- **What-If / Stress Test Overlay**: Multiply mean/median or spread (`stdDev` / `skew`) by a stress factor (e.g., `1.5×` Black Friday surge or `2×` volatility) without losing your baseline profiled curve.

### 7.2 Multivariate & Cross-Column Statistical Rules

| Rule | Mathematical Engine | What It Captures |
|---|---|---|
| **Linked Columns (Copula)** | **Gaussian Copula** or heavy-tail **Student-*t* Copula** (ν degrees of freedom) using Cholesky decomposition | Preserves exact rank correlations (ρ) between multiple columns *while keeping each column's own marginal curve* (e.g., `credit_score` negatively correlated with `apr_rate` at ρ = -0.72, with extreme tail co-movement under Student-*t*!). Includes **1-Click Nearest-PSD Matrix Repair** (Higham projection) whenever user-entered pairwise correlations aren't positive semi-definite. |
| **Blank Together (Null Groups)** | Joint Bernoulli null coupling | Columns that are null or populated as an atomic unit (e.g., `cancelled_at`, `cancel_reason`, and `refund_amount` are all `NULL` together on active orders and all populated together on cancelled orders). |
| **Time-Series Drift (AR(1))** | First-order autoregressive process per parent entity | Smooth sequential trajectories across a parent's chronological child rows (`autocorrelation`, `driftPerStep`, `driftPctPerStep`, `shockStdDev`, `anchor` mean-reversion — e.g., monthly account balances or sensor readings). |
| **Conditional Categories (CPT)** | Directed Acyclic Conditional Probability Table | Categorical probabilities conditioned on parent/sibling values (e.g., `tier = ENTERPRISE` → 70% `ANNUAL` billing, while `tier = STARTER` → 85% `MONTHLY`). Cycle-checked automatically by `RuleConflictAnalyzer`. |

### 7.3 Live Statistical Fidelity Telemetry

Every completed run measures observed vs. configured statistics in `StatisticalFidelityMonitor` and reports them inside the **Quality Report**:
- **Numeric Columns**: Target vs. observed `mean`, `median`, `stdDev`, `zeroRate`, and Kolmogorov-Smirnov (`KS`) distance, plus 32-bin target-vs-observed histograms (`FidelityHistogramPanel`) with a `View Data Table` toggle.
- **Copula Pairs & Correlation Heatmap**: Target Spearman ρ vs. observed ρ and absolute drift, visualized in Studio's `<canvas>` **Correlation Heatmap** (`CorrelationHeatmapCanvas`) using a colorblind-safe Okabe-Ito diverging scale (`#0072B2` Blue for `-1`, `#D55E00` Vermilion for `+1`), keyboard/pointer `aria-live="polite"` cell readout, and a **Show Accessible Matrix Table** toggle.
- **Multivariate Sliced Wasserstein ($SW_2$)**: `SlicedWassersteinMetric` projects standardized multivariate numeric reservoirs (`RESERVOIR_CAP = 2048`) onto `L = 64` deterministic unit-sphere directions and computes exact 1D quantile $W_2$ distance (`SlicedWassersteinFidelity`), optionally enforced as a quality gate via `AssertionConfig.maxSlicedWasserstein`.
- **Categorical & Seasonal**: Total Variation Distance (`TVD`) between configured weights and realized frequencies.
- **Rule Fidelity**: Realized null-group coupling rate, AR(1) lag-1 autocorrelation, and count/day-gap accuracy.

---
## 8. Cross-Table Rules & Conflict Analyzer (`Rules & Gates`)

SQL DDL covers column types and foreign keys, not multi-row or cross-table invariants (for example: Enterprise orgs get 3–6 seats while Solo orgs get 0; cost allocations sum to 100.00; settlements populate bank account or card, not both; room bookings do not overlap).

SDG generates these rules constructively in `O(N)` / `O(N log k)` time rather than using rejection sampling.

The **`Rules & Gates`** sidebar item groups three tabs: **`Cross-Table Rules`**, **`Column Templates`**, and **`Quality Gates`**.

![Rules & Gates view on the Cross-Table Rules tab showing search, category filters, and configured rules ledger](images/22-business-rules-overview.png)

### 8.1 Finding, Creating & Editing Rules

- **Search & Category Filter**: Filter configured rules by table name, text, or category (`All`, `Relational`, `Workflows`, `Constraints`, `Statistical`). Toggle the inline **Quality Check** switch to attach or detach automatic post-run verification.
- **`New Business Rule` Drawer**: Click **`New Business Rule`** to open the 2-pane composer drawer. Pick a pattern on the left (grouped into Relational, Workflows, Constraints, and Statistical) and fill in the fields on the right.

![New Business Rule 2-pane composer drawer](images/24-business-rules-wizard.png)

- **`(i)` Example Popovers**: Each pattern includes an `(i)` button that opens a short example with sample rows before you configure anything:

![Click-to-open Rule Example Popover showing sample rows for a business rule pattern](images/30-business-rules-info-popover.png)

- **In-Place Table Rules Drawer**: Click **`Edit Rule`** on any ledger row to open the shared **`Table Business Rules`** drawer without leaving `Rules & Gates`. From there you can see all active rules on that table, switch tables via the dropdown or `Alt+↑` / `Alt+↓`, or click **Open Full Table** to jump into Table Studio:

![Table Business Rules drawer open over the Cross-Table Rules ledger](images/23-business-rules-drawer.png)

### 8.2 Complete Field Reference for All 12 Business Rule Patterns

| # | Pattern Name (`YAML` Key) | Key Fields | Exact Behavior & Multi-Industry Example |
|---|---|---|---|
| 1 | **Child Row Count (By Parent)** (`parentCardinalityRules`) | `parentTable`, `parentCondition` (SpEL), `minRows`, `maxRows`, `countDistribution`, `childOverrides` | Controls how many child rows each matching parent gets, including `0` for subtype routing.<br>• **SaaS**: `#parent['plan_tier'] == 'ENTERPRISE'` → `3..6` `workspace_seats`; `SOLO` → `0`.<br>• **Insurance**: `#parent['policy_type'] == 'AUTO'` → `1..3` `auto_claims`; `HOME` → `0`. |
| 2 | **Step-by-Step History** (`lifecycleChain`) | `parentTable`, `sequenceColumn`, `timestampColumn`, `statusColumn`, `steps[]` (`status`, `minCount`, `maxCount`, `probability`, `minDaysAfterPrev`, `maxDaysAfterPrev`, `columnOverrides`) | Emits strictly ordered monotonic histories per parent.<br>• **Subscriptions**: `CREATED (1) → UPGRADED (0..2) → CLOSED (0..1)` with strictly increasing `event_ts`.<br>• **Role Slots**: `1 OWNER + 0..1 BILLING_ADMIN + 1..4 MEMBER` per organization. |
| 3 | **Workflow with Branches & Loops** (`stateMachine`) | `parentTable`, `stateColumn`, `timestampColumn`, `initialState`, `transitions[]` (`from`, `to`, `weight`, `guard` SpEL, `minDays`, `maxDays`, `businessDaysOnly`, `overrides`), `maxSteps`, `maxVisitsPerState` | Weighted Markov state machine with parent/step guards and bounded retry loops.<br>• **Claims / Approvals**: `SUBMITTED → IN_REVIEW → APPROVED / REJECTED → APPEALED → IN_REVIEW` (`maxVisitsPerState: 2`, Mon–Fri date snapping). |
| 4 | **Keep Within Same Owner / Tenant** (`scopedForeignKeys`) | `fkName` / `childColumns`, `ownerColumn`, `parentOwnerColumn`, `fallbackPolicy` (`NULL_IF_NULLABLE`, `ANY_PARENT`, `ERROR`) | `O(1)` owner-partitioned FK sampler eliminating cross-tenant leaks in diamond joins.<br>• **Multi-Tenant SaaS**: `entitlements.plan_id` only references `service_plans` belonging to the same `org_id` / region. |
| 5 | **No Double-Booking (Date Ranges)** (`nonOverlappingRanges`) | `groupByColumns`, `startColumn`, `endColumn`, `minDurationDays`, `maxDurationDays`, `minGapDays`, `maxGapDays`, `contiguous` (gapless), `maxConcurrent`, `businessDaysOnly`, `blackoutDates` | `O(N log k)` min-heap interval scheduler.<br>• **Hospitality / Healthcare**: Room or operating-theater schedules with `maxConcurrent: 1` and holiday blackouts.<br>• **Rate Cards**: `contiguous: true` ensures `next.eff_date = prev.exp_date + 1 day` with zero gaps or overlaps. |
| 6 | **Add Up to an Exact Total** (`siblingSplits`) | `parentTable`, `amountColumn`, `targetTotal` (`100.00` or `#parent['total_amount']`), `scale`, `minShare`, `doubleEntrySideColumn`, `debitValue`, `creditValue` | Partition-with-exact-remainder arithmetic guaranteeing zero penny drift.<br>• **Cost Allocation**: `cost_allocations.allocation_pct` sums to exact `100.00` per org.<br>• **Banking Ledger**: Double-entry `SUM(DEBIT) == SUM(CREDIT)` per journal batch. |
| 7 | **Fill Only One Column (Either / Or)** (`exclusiveGroups`) | `columns[]`, `requireOne` (`true` = exact XOR; `false` = at most one) | Populates exactly one column in the group and sets the rest to `NULL`.<br>• **Payments**: `settlements` populates either `bank_account_id` OR `card_id`, never both and never neither. |
| 8 | **No Duplicate Values** (`logicalUniqueKeys`) | `name`, `columns[]`, `whereCondition` (optional partial unique filter) | Enforces composite uniqueness (even without a physical SQL `UNIQUE` index) and conditional partial uniqueness.<br>• **SaaS**: At most one `ACTIVE` entitlement per `(org_id, feature_module)`. |
| 9 | **Row Must Pass a Check** (`rowInvariants`) | `name`, `expression` (SpEL or visual builder), `maxRetries` | Validates cross-column predicates on every row with targeted regeneration on failure.<br>• **Banking / Enrollment**: `#row['enroll_date_num'] < #row['sys_start']`, `#row['amount'] > 0`. Syncs bidirectionally with Column Inspector's **Extra Checks**. |
| 10 | **Org Chart / Tree Depth Limit** (`selfRefHierarchy`) | `parentFkColumn`, `maxDepth`, `rootFraction`, `depthColumn` (optional) | Guarantees acyclic self-referencing trees bounded to `maxDepth` (e.g., `organizations.parent_org_id` depth ≤ 4, `CORE.BRANCH.PARENT_BRANCH`). |
| 11 | **Parent Summary Rollups** (`parentRollups`) | `childTable`, `aggregate` (`SUM`, `COUNT`, `MIN`, `MAX`, `FIRST`, `LAST`), `childColumn`, `parentColumn`, `filterCondition`, `orderByColumn` | Back-computes exact parent aggregates after child waves complete—supports filtered rollups and up to 3-level cascading rollups (`line_items → orders → customers`). |
| 12 | **Statistical Cross-Column Rules** | `linkedColumns` (copula), `nullGroups` (Blank Together), `timeSeriesRules` (AR(1) drift), `categoricalDependencies` (CPT) | Captures joint correlations, coupled nulls, sequential trajectories, and conditional category probabilities (Chapter 7). |

### 8.3 Conflict Analyzer & 1-Click Quick-Fixes

Before you run generation, SDG's `RuleConflictAnalyzer` inspects every table, column, curve, and business rule continuously against your unsaved draft:
- **Detects**: Impossible `RANGE` vs. SQL `CHECK` bounds, `nullRate > 0` on `NOT NULL` columns, hard-rule column ownership collisions, cyclic categorical CPTs, non-PSD correlation matrices, and incompatible date bounds.
- **1-Click Quick-Fixes**: Every blocking `ERROR` or `WARNING` with a deterministic repair exposes a **Fix** button (and `sdg validate --fix` in CLI) that patches the draft cleanly in one click.

---

## 9. Column Templates & Quality Gates (`Rules & Gates`)

The **`Column Templates`** and **`Quality Gates`** tabs live alongside **`Cross-Table Rules`** under **`Rules & Gates`**:

![Rules & Gates view on the Quality Gates tab](images/08-templates-quality-gates.png)

### 9.1 Reusable Column Templates

Define standard column generator recipes once (e.g., `US_PHONE_E164`, `ISO_CURRENCY`, `VALID_IBAN`, `ENTERPRISE_EMAIL`) using the **`Column Template`** drawer, then attach them by name (`templateRef`) or use **`Bind`** to apply a template across matching columns by name pattern. Updating a template updates every referencing column.

### 9.2 Declarative Quality-Gate Assertions (`invariants`)

Quality Gates are **independent post-generation proof checks** evaluated over the final generated dataset (both in the UI Quality Report and in CI/CD via `sdg generate --report-json`). If any assertion has > 0 violations, the report flags `FAILED` and CI exits non-zero.

| Assertion Type | Required Fields | What It Verifies |
|---|---|---|
| **`ROW_CHECK`** | `table`, `expression` (SpEL) | Every row in `table` satisfies `expression` (`0 violations (100% legal)`). |
| **`CARDINALITY`** | `parentTable`, `childTable`, `parentCondition`, `min`, `max` | Every parent matching `parentCondition` owns between `min` and `max` child rows. |
| **`SIBLING_SUM`** | `table`, `groupBy`, `column`, `expectedTotal` (or `#parent['col']`), `tolerance` | Every sibling group sums to the exact expected total within tolerance (`0.00`). |
| **`UNIQUE`** | `table`, `columns[]`, `where` (optional) | Zero duplicate tuples across the table (or matching subset). |
| **`EXCLUSIVE_OR`** | `table`, `columns[]`, `requireOne` | Exactly one (or at most one) column populated per row. |
| **`LIFECYCLE_ORDER`** | `table`, `groupBy`, `timestampColumn`, `statusColumn`, `startStatus` | Every entity's history starts with `startStatus` and advances monotonically. |
| **`NO_OVERLAP`** | `table`, `groupBy`, `startColumn`, `endColumn`, `maxConcurrent` | Zero overlapping intervals exceeding `maxConcurrent`. |
| **`TREE_DEPTH`** | `table`, `idColumn`, `parentColumn`, `maxDepth` | Zero cycles and maximum tree depth ≤ `maxDepth`. |
| **`maxSlicedWasserstein`** *(Table Assertion)* | `table`, `maxSlicedWasserstein` | Verifies multivariate numeric Sliced Wasserstein ($SW_2$) distance `<= threshold` (passes with a diagnostic note if the table has fewer than 2 numeric columns; fails CLI with exit code `2` on breach). |

---

## 10. Running Generation, Bulk Loaders, Quality Reports & Rollback (`Generate`)

Click **Generate** in the sidebar to run multi-format data generation, load directly into Dev/QA databases, review quality and statistical fidelity reports, download artifacts, export compliance attestations, or roll back inserted rows.

![Generate view showing output format toggles, Direct DB (JDBC) target card, seed, slice options, and run history](images/11-generate-runs.png)

### 10.1 Run Launcher Fields Reference

| Field / Toggle | Options & Behavior |
|---|---|
| **Output Formats** | Select one or more simultaneously: **`SQL Script`** (atomic dialect-wrapped transactions), **`CSV`** (FastCSV RFC 4180), **`JSON`**, **`NDJSON`**, **`Parquet`** (pure Java 25 NIO Apache Parquet with monotonic 1-based `parquet.field.id` `1..N` and native `LIST`/`STRUCT`/`VECTOR`/`JSONB` mapping), **`DELTA`** (pure-Jackson-3 Delta Lake `_delta_log/00000000000000000000.json` without Hadoop runtime), **`CDC_DEBEZIUM`** (zero-driver Debezium NDJSON envelopes under `debezium-cdc/<topic>.ndjson`), **`DOCUMENT_NDJSON`** (bounded-memory hierarchical parent-child documents under `documents/<root_table>.ndjson`), **`ELASTICSEARCH_BULK`** (`elasticsearch/<index>.bulk.ndjson` + `<index>.mapping.json` with `dense_vector` and `nested` types), custom **`RowSinkProvider`** plugins (`--plugin-format`), and **`Direct DB (JDBC)`**. |
| **Seed** | Any 64-bit integer (`2026`). Same schema + same config + same seed = **100% bit-for-bit reproducible dataset** across laptops, servers, and CI. |
| **All Tables (`N`) / Custom Slice** | Run the full project or pick specific anchor tables (+ optional child tables; SDG automatically includes required FK parents). |
| **Live Preview (Top Bar)** | The single **Live Preview** button in the top header automatically inherits the Runs card's active **Seed** and table selection (`All Tables`, `Project Scope`, or **`Custom Slice`** + child tables) — supporting unsaved draft edits, **`Tabs`** and **`Parent → Child Flow`** layouts, PK/FK/MASKED highlights, invariant checks, and JSON/CSV copy (Section 15.1). |
| **Direct DB (JDBC) Target Card** | One card per Data Source (`POSTGRESQL`, `MYSQL`, etc.). Accepts `JDBC URL`, `Username`, `Password (memory only)` or server secret ref (`env:`/`file:`/`vault:`/`aws-sm:`), and **Test Connection**. |
| **Write Mode** | • **`APPEND`**: Appends synthetic rows cleanly alongside existing QA data, capturing live `IDENTITY`/`BIGSERIAL` keys and recording a gzipped PK rollback manifest.<br>• **`CLEAN_AND_LOAD`**: Deletes existing rows in reverse FK order before loading a fresh slate. |
| **Load Engine** | • **`Auto (Fastest Native Bulk)`** (`AUTO`): Uses **PostgreSQL `COPY FROM STDIN`** (~66K rows/s), tuned JDBC batching (`rewriteBatchedStatements`, `reWriteBatchedInserts`), or gated MySQL `LOAD DATA LOCAL INFILE` with automatic fallback.<br>• **`Native Bulk Only`** (`NATIVE_ONLY`): Fails fast if native bulk path is unavailable.<br>• **`JDBC Batch (Standard)`** (`JDBC_BATCH`): Portable chunked JDBC commits (avoids DB2 `SQLCODE -964` / SQL Server log-full errors).<br>• Optional **Generate Offline Bulk Scripts**: Emits ready-to-run `psql \copy`, `bcp`, DB2 `LOAD`, or Oracle `sqlldr` control files alongside CSVs. |
| **Allow protected production host patterns** | Disabled by default. `ProductionGuard` blocks JDBC URLs containing `prod`, `prd`, `live`, `production`, or `master` unless explicitly overridden. |

![Connected-Graph Preview modal showing referentially linked sample rows across multiple tables](images/12-connected-graph-preview.png)

### 10.2 Live Run Stream, Quality Report, Downloads, Attestation & Rollback

When you click **Run Generator**, SDG launches the job asynchronously (`202 Accepted`) on a Java 25 Virtual Thread and streams live progress over **Server-Sent Events** (`/api/v1/runs/{runId}/events` — cross-replica via PostgreSQL `LISTEN/NOTIFY` or Redis Pub/Sub). You can click **Cancel** at any time to cooperatively halt execution.

![Completed Run Quality Report showing 1,338 rows in 0.15s, 100% FK Integrity, ALL PASS Quality-Gate Assertions, Attestation, and Download All (.zip)](images/48-runs-quality-report.png)

| Run Inspector Element | What It Shows / Does |
|---|---|
| **Summary KPIs** | Total Rows generated, Duration (seconds & ms), Throughput (`rows/s`), and **FK Integrity** (`100% Pass`). |
| **Quality-Gate Assertions** | Every declarative invariant evaluated with exact violation counts (`0 violations across 43 matching parents (100% legal)`) and an overall **`ALL PASS` / `FAILED`** badge. |
| **Statistical Fidelity Summary** | Realized vs. configured mean/median/KS/Spearman ρ/TVD metrics across modeled columns and rules. |
| **Per-Table Row Distribution** | Table-by-table row counts, relative share bars, and bulk-loader telemetry (`PostgreSQL COPY`, rows/sec, chunk count). |
| **Downloads (`N`) & Download All (`.zip`)** | Stream individual `.sql`/`.csv`/`.json`/`.ndjson`/`.parquet` artifacts (with inline file preview modal), open `.csv`/`.parquet` artifacts in the **Ad-Hoc SQL Workbench** (`Query in SQL Workbench` backed by air-gapped DuckDB-WASM over HTTP `Range` requests with *"Promote Metric to Quality Gate"*), or download a single streaming `.zip` bundle (works identically on local filesystem and stateless S3/MinIO storage). |
| **Attestation** | Downloads a cryptographically signed **Compliance Attestation Certificate** (HTML print-ready, JSON, or Markdown — upgraded to HMAC-SHA256 when `SDG_MASK_SECRET` is configured). |
| **Surgical Rollback** *(JDBC runs)* | Deletes only the primary keys inserted by this run in reverse topological order using its gzipped manifest (`*.manifest.jsonl.gz`), leaving pre-existing QA rows untouched. |

![Compliance Attestation Certificate showing authenticated Triggered By actor and cryptographic SHA-256 / HMAC-SHA256 integrity digest](images/35-compliance-attestation.png)

---

## 11. Copy & Mask Migration, Subsetting & FPE (`Copy & Mask`)

Use **`Copy & Mask`** when you want rows from a real source database with PII columns masked deterministically in flight.

The page uses a **full-width 2-tab layout** (**`Connections & Scope`** and **`PII Policy`**) with a horizontal **Pre-Flight & Launch Bar** pinned above both tabs. You can switch between the two tabs freely, for instance to author and save PII masking policies offline before DB credentials are entered.

### 11.1 Pre-Flight & Launch Bar

![Copy & Mask Pre-Flight & Launch Bar with the CLI command popover open](images/46-migrate-step4-preflight.png)

- **Readiness Pills**: Show live status for **Source**, **Target** (or `Files only`), **PII Policy** (masked count or unmasked blocker count), **Dry-Run** (`Not run` / `0 Leaks` / `Warnings`), and scoped table count. Clicking an incomplete pill jumps to the relevant tab and opens its drawer or blocker filter.
- **`Recent (N)`**: Opens a popover listing recent Copy & Mask runs with **View Audit** and attestation links.
- **`CLI`**: Shows a ready-to-paste `sdg copy-mask` command using environment variables for passwords rather than plaintext secrets.
- **`Dry-Run Preview`**: Opens the slide-over preview drawer (enabled once a Source JDBC URL is entered).
- **`Start Migration` / `Save & Run Migration`**: Disabled while Source is missing, Target JDBC is required but missing, or unmasked PII blockers remain. When a migration starts, an active-run banner appears directly beneath the bar with live progress, **Attestation**, and **Rollback Target DB**.

### 11.2 Tab 1: `Connections & Scope`

![Copy & Mask Connections & Scope tab showing compact Source and Target rows, FK handling, and table scope](images/13-copy-mask-step1.png)

The top strip shows compact two-row summaries for **Source** (`READ-ONLY`) and **Target**. Click **Configure** on either row to open its connection drawer:

| Field | Options & Guidance |
|---|---|
| **Source Database** | Read-only JDBC connection (`Source JDBC URL`, `Read-Only Username`, `Password or Secret Ref` supporting `env:` / `file:` / `vault:` / `aws-sm:`). Passwords stay in browser session memory only (`Zero Saved Passwords`). |
| **Target Database** | Destination Dev/QA DB and output formats (`JDBC`, `SQL`, `CSV`, `JSON`, `NDJSON`, `PARQUET`, `DELTA`, `CDC_DEBEZIUM`, `DOCUMENT_NDJSON`, `ELASTICSEARCH_BULK`, plus `--plugin-format`). `DeltaLakeExporter`, `DebeziumCdcRowSink`, and `RelationalToDocumentProjector` consume the exact FPE-masked row stream for 1:1 deterministic pseudonymization parity. `ProductionGuard` blocks protected prod host patterns unless overridden. When a Target URL is configured, **`Provision Schema`** appears in the Target row/drawer. |
| **Foreign Key Handling Strategy** | • **`FK-Coherent Subset`** *(Recommended)*: Pulls required FK parent rows so copied child rows do not leave orphans.<br>• **`Suspend Target FKs`**: Generates and runs dialect-specific FK suspend/re-enable DDL around bulk copy (previewed in Dry-Run before running).<br>• **`Ignore FKs`**: Copies selected tables independently without traversing parent FKs. |
| **Table Scope & Row Caps** | Choose **Project Tables**, **All Tables**, or **Custom Selection**, plus the default row cap. Click **`+ Add Table Override`** to add per-table SQL `WHERE` filters (`SqlSafetyGuard`) or custom row limits only on tables that need them. |
| **Engine, Crypto, Resume & Safety Overrides** | Collapsible band for JDBC batch commit size, parallel worker count, bulk load mode (`AUTO` / `NATIVE_ONLY` / `JDBC_BATCH`), checkpointed `--resume` / `--resume-run-id`, incremental watermark delta (`--incremental-column`, `--since`), query timeout, optional offline bulk scripts, deterministic seed, masking salt/secret ref, and safety guard overrides. |

#### Smart Relational Subsetting

Expand or toggle **Smart Relational Subsetting (Anchor Slice)** under `Connections & Scope` to pull a referentially intact slice of a large database (for example, 5% of `public.organizations` where `plan_tier = 'ENTERPRISE'`):

![Smart Relational Subsetting panel showing anchor table, sample mode, WHERE predicate, and closure preview](images/41-migrate-smart-subset.png)

- **Anchor Table**: Starting table for the slice (for example `organizations` or `customers`).
- **Slice Mode**: Fixed row count (e.g., `500`), hash percentage (e.g., `5%`), or sanitized `WHERE` predicate.
- **Execution Mode (`AUTO`, `TEMP_TABLE`, `OUT_OF_CORE`)**: Uses dialect-native session temporary tables for semi-join closure on writable connections and automatically falls back to keyset-cursor `OUT_OF_CORE` resolution (`Roaring64Bitmap` + `SpillableKeySet`) on read-only standbys or restricted privileges, using catalog row-count estimates before falling back to `SELECT COUNT(*)`.
- **Closure Direction**: Follows **downward** to child tables and **upward** to required parent/lookup keys. Click **Preview Graph Plan** (or **Estimate**) to inspect the plan and read-only row counts before running.

### 11.3 Tab 2: `PII Policy` & Format-Preserving Encryption (FPE)

![Copy & Mask PII Policy tab showing the PII Coverage Matrix, Auto-Detect PII Columns, Test FPE, and column masking dropdowns](images/14-copy-mask-step2.png)

Click **Auto-Detect PII Columns** to open the scan-and-review drawer and pre-populate sensitive columns, or toggle masking per column manually. Because masking is keyed and deterministic, the same source email or SSN maps to the same masked value across tables, keeping join keys aligned.

#### Complete Masking Strategy Reference

| Category | Strategy | Behavior & Guarantees |
|---|---|---|
| **Format-Preserving Encryption (NIST SP 800-38G AES-FF1 default + `LEGACY_FEISTEL` — Zero Collisions, PK/FK/UNIQUE Safe)** | **`FPE_FORMAT`** | Preserves exact character class & casing (`A–Z` → `A–Z`, `a–z` → `a–z`, `0–9` → `0–9`, punctuation/delimiters untouched). Configurable `algorithm` (`FF1` default via BouncyCastle, or `LEGACY_FEISTEL`), `tweak`, `preservePrefixLength`, `preserveSuffixLength`. |
| | **`FPE_CREDIT_CARD`** | Preserves issuer BIN prefix (default first 6 digits) and recalculates a **valid Luhn check digit** while bijectively permuting the account payload. |
| | **`FPE_SSN`** | Preserves `-` delimiters (`###-##-####`) and maps strictly to valid non-reserved SSN digit ranges. |
| | **`FPE_IBAN`** | Preserves the 2-letter ISO country prefix and recalculates valid **ISO 7064 mod-97** check digits. |
| | **`FPE_INTEGER`** | Bijective integer permutation over `[minValue, maxValue]` — preserves integer type, range, and strict 1-to-1 uniqueness for numeric PKs & FKs. |
| **Keyed HMAC-SHA256 Realistic Anonymizers** | **`HASH_EMAIL`** | Deterministic realistic fake email (`first.last.<hash>@example.test`), preserving domain format. |
| | **`NAME_MASK`** | Deterministic realistic first/last/full name from curated pools. |
| | **`PHONE_MASK`** | Deterministic format-matching phone number (`+1-555-...`). |
| | **`ADDRESS_MASK`** | Deterministic street/city/postal anonymization. |
| | **`DATE_SHIFT`** | Deterministic bounded date perturbation (`±N` days) preserving chronological ordering and age brackets. |
| | **`HASH_STRING` / `REDACT` / `NULLIFY`** | Fixed-length hex digest, constant redaction (`***REDACTED***`), or `NULL`. |

Click **Test FPE** (or the gear icon on an FPE column) to open the FPE sandbox and check masked outputs, round-trip decryption, collision checks, and Luhn / mod-97 validity in memory:

![FPE sandbox modal showing sample inputs, masked outputs, round-trip verification, and Luhn/IBAN checks](images/42-fpe-tester-modal.png)

> **PII Separation of Duties:** Only `EDITOR` or `PROJECT_ADMIN` can save changes to a project's PII masking policy (`Save Policy`). At run time, a `RUNNER` can execute the migration and add extra masking, but the backend rejects (`403 Forbidden`, logged to `sdg_audit_log`) any attempt by a `RUNNER` to omit or weaken a saved masked column.

### 11.4 Dry-Run Masked Preview Drawer

![Dry-Run Masked Preview drawer showing read-only masked sample rows and Target compatibility check](images/45-migrate-step3-dry-run.png)

Click **Dry-Run Preview** in the Pre-Flight & Launch Bar to read up to 5 real rows per table in read-only mode, apply your HMAC/FPE policy in memory, check **Zero PII Leak Verified** (confirming raw masked values are not echoed unchanged), verify Target table/column compatibility, and inspect planned FK suspend statements without writing to the target database. If tables are missing on Target, click **Provision Target Schema** right from the drawer footer.

---

## 12. Data Vending, YAML/CI/CD, Webhooks & Platform API v1 (`Vending` & `Integrate`)

Data Vending sits at the top level under **`DELIVER → Vending`**. The **`Integrate`** page under **`PLATFORM`** holds four tabs: **`sdg-project.yaml`**, **`Version History`**, **`CI/CD & Spring Boot`**, and **`Webhooks`** (plus the **`OpenAPI 3.1`** link).

### 12.1 YAML & CI/CD Editor Tab

![Integrate YAML & CI/CD tab showing CodeMirror 6 YAML editor, live validation, and CI/CD CLI commands](images/09-yaml-cicd.png)

- **CodeMirror 6 YAML Editor**: Syntax highlighting, line numbers, search, undo/redo, and schema autocomplete backed by [sdg-project.schema.json](https://github.com/cosmicbluedot/sdg-studio/blob/main/sdg-project.schema.json) (JSON Schema draft 2020-12).
- **Pre-Save Diff & Optimistic Locking**: Saves use `PUT /api/v1/projects/{project}/config/yaml` with `If-Match` version checks and revision snapshots.
- **CI/CD Snippets**: The **`CI/CD & Spring Boot`** tab includes `sdg validate`, `sdg diff --fail-on-breaking`, `sdg generate`, GitHub Actions, GitLab CI, and `@SdgSeed` snippets pre-filled with your active project name.

### 12.2 Data Vending (`DELIVER → Vending`)

![Data Vending view showing Stateless Vend and pre-warmed TTL-leased scenario pools](images/39-integrate-vending-api.png)

Instead of seeding an entire database before every Playwright, JUnit, or pytest test, test suites can request small slices from the **Data Vending API**:

| Mode | Canonical Endpoint | How It Works |
|---|---|---|
| **Stateless Vend** | `POST /api/v1/projects/{project}/vend` | Generates a self-contained mini-graph (`JSON`, `SQL`, or `CSV`) in milliseconds using a fresh or fixed seed, supporting `Idempotency-Key` safe retries. |
| **Scenario Pool CRUD** | `GET/POST/PUT/DELETE /api/v1/projects/{project}/scenarios[/{slug}]` | Define named scenarios (e.g., `active-enterprise-buyer`) with `subsetTables`, `rowsPerTable`, `outputFormat`, `defaultTtlSeconds`, `burnAfterUse`, `poolTargetSize`, and `autoReplenish`. |
| **Pre-Warm / Refill** | `POST /api/v1/projects/{project}/scenarios/{slug}/refill` | Pre-generates ready-to-serve slices (coordinated across replicas via `sdg_dist_locks`). |
| **Atomic Checkout** | `POST /api/v1/projects/{project}/scenarios/{slug}/checkout` | Atomically leases an exclusive slice (`SELECT ... FOR UPDATE SKIP LOCKED` on PostgreSQL/MySQL; optimistic CAS on DB2/SQL Server/Oracle) so parallel CI workers do not collide on the same test record. |
| **Renew / Release** | `POST /api/v1/projects/{project}/leases/{leaseId}/{renew,release}` | Extends TTL or releases the lease cleanly (optionally triggering surgical DB rollback when the slice was loaded via JDBC). |

### 12.3 Outbound HMAC-SHA256 Signed Webhooks Tab

![Integrate Webhooks tab showing webhook registration, subscribed events, masked signing secret, and synchronous test ping](images/33-integrate-webhooks.png)

| Webhook Field / Behavior | Details |
|---|---|
| **Target URL** | HTTPS/HTTP receiver URL validated by `JdbcSecurityValidator` against SSRF & cloud metadata hosts. Up to 25 webhooks per project. |
| **Subscribed Events** | `run.completed`, `run.failed`, `schema.drift_detected`, `lease.expired_pending_rollback` (plus synchronous `webhook.test` ping via **Test** button). |
| **Signing Secret (`whsec_*`)** | Revealed once on creation, masked on subsequent reads, and **AES-256-GCM envelope-encrypted at rest** when `SDG_ENCRYPTION_KEY` is configured. |
| **Delivery & Retries** | Persisted in a durable multi-replica outbox (`sdg_webhook_deliveries`) with CAS visibility leases; dispatched on Virtual Threads (`5s` connect, `10s` read, redirects disabled) with 3 restart-safe exponential-backoff retries (`1s`, `4s`, `16s`) and delivery audit log (`GET .../webhooks/{webhookId}/deliveries`). |
| **Signature Verification** | Compute `HMAC-SHA256(signingSecret, X-SDG-Timestamp + "." + rawBody)` with constant-time equality against `X-SDG-Signature: sha256=<hex>` (helpers built into both TS & Python SDKs: `verifyWebhookSignature`). |

### 12.4 Unified OpenAPI 3.1 Contract (`/api/v1/docs` & `/api/v1/openapi.json`)

Every `/api/v1/projects/**`, `/api/v1/runs/**`, `/api/v1/secrets/providers`, workspace, profiler, stats, subset/FPE, and auth/admin endpoint is documented in SDG Studio's OpenAPI 3.1.0 specification (**98 paths**, **110 operations**, **75 named DTO schemas**) with a built-in zero-JS viewer at `/api/v1/docs`:

![Zero-JS Interactive OpenAPI 3.1 API Documentation page at /api/v1/docs](images/40-openapi-docs.png)

---

## 13. Project Settings, Revisions, JDBC Drivers & Enterprise RBAC (`Settings` & `Admin Portal`)

### 13.1 Project Settings, Revision History & Access Control

![Project Settings view showing Project Access Control, Rename/Clone/Export/Delete lifecycle actions, Revisions, and Audit Log](images/20-project-settings-access.png)

| Settings Capability | What It Does |
|---|---|
| **Lifecycle Actions** | **Rename Project** (`PATCH /api/v1/projects/{project}`), **Clone Project**, **Export Project `.zip`**, and **Delete Project** (can be disabled globally via `SDG_ALLOW_PROJECT_DELETE=false`). |
| **Revision History & Restore** | Every config/YAML save creates an immutable versioned snapshot (`v1`, `v2`, `v3`...) with author, timestamp, summary, and 1-click **Restore** (creating a new forward revision without losing history). |
| **Project Memberships** | Grant `VIEWER`, `RUNNER`, `EDITOR`, or `PROJECT_ADMIN` to individual users or Teams/IdP Groups. A **Last-`PROJECT_ADMIN` Guard** prevents accidentally locking out all admins on a project. |
| **Project Audit Log** | Searchable, category-filtered, paginated trail (`10 / 15 / 25 / 50` per page, up to 500 recent events) of saves, runs, rollbacks, membership changes, and blocked RBAC/PII separation-of-duties attempts; click any row to inspect full formatted JSON metadata. |

### 13.2 Runtime JDBC Drivers (`Settings → JDBC Drivers`)

![Settings JDBC Drivers tab showing bundled PostgreSQL and MySQL drivers, bulk loader support badges, and runtime JAR upload](images/20b-settings-drivers.png)

- **Bundled out of the box**: PostgreSQL (`42.7.15` with native `COPY` bulk support) and MySQL Connector/J.
- **Enterprise proprietary drivers (IBM DB2 `jcc-*.jar` + license JAR, Microsoft SQL Server `mssql-jdbc-*.jar`, Oracle `ojdbc11.jar`)**:
  - **Hardened default (all auth modes):** Runtime uploads default **off** (`SDG_ALLOW_DRIVER_UPLOAD=false` in `none`, `dev`, and `oidc`); mount vetted JARs read-only into `/app/ext-drivers:ro`.
  - **Opt-in Dev/QA hot-upload (`SDG_ALLOW_DRIVER_UPLOAD=true`):** `APP_ADMIN` can upload `.jar` files directly in the UI (verified for PKZip magic bytes `50 4B 03 04`, hot-loaded with zero restart).

### 13.3 Platform Admin Portal (`APP_ADMIN` / `PROJECT_ADMIN`)

Open **Platform Admin Portal** from the top-right user menu to manage the entire deployment across five tabs:

![Platform Admin Portal showing All Projects, Teams & Groups, Users & App Admins, Global Audit Log, and CI/CD API Tokens](images/17-admin-portal-projects.png)

| Admin Tab | Capabilities |
|---|---|
| **All Projects** | Server-side paginated overview of every project, dialect, revision count, and member count; click any row to jump directly to it. |
| **Teams & Groups** | Create/delete internal teams and add/remove user emails (unioned automatically with OIDC IdP `groups` claims). |
| **Users & App Admins** | Inspect any user's effective project roles, team memberships, and grant/revoke global `APP_ADMIN`. |
| **Global Audit Log** | Searchable, category-filtered, fixed-height paginated audit trail (`15 / 25 / 50` per page with anchored pagination footer) across every project, user, and API token; click any row to open the full **Audit Event Details** modal. |
| **CI/CD API Tokens** | Mint scoped **`sdg_pat_...`** personal/service tokens (SHA-256 hashed at rest, revealed once, optional project scope and expiration) and revoke compromised tokens immediately. |
| **Operations & Security** | Inspect active KMS/keyring posture (`local`, `jdbc`, `vault-transit`, `aws-kms`), verify the SHA-256 hash-chained audit log and download OCSF v1.1 / ArcSight CEF exports, trigger artifact retention GC (`dryRun` or live), inspect per-project/cluster concurrency quotas, and download scrubbed diagnostic support bundles. |
| **Role Guide** | Opens the interactive RBAC capability drawer summarizing all 5 roles. |

### 13.4 Complete 5-Role RBAC Matrix & Separation of Duties

| Capability | `VIEWER` | `RUNNER` | `EDITOR` | `PROJECT_ADMIN` | `APP_ADMIN` |
|---|:---:|:---:|:---:|:---:|:---:|
| Read schema, ER graph, rules, run history & reports | ✓ | ✓ | ✓ | ✓ | ✓ |
| Execute `Generate`, `Copy & Mask`, `Vend`, `Checkout`, `Rollback` | ✗ (`403`) | ✓ | ✓ | ✓ | ✓ |
| Edit DDLs, column/business rules, YAML & save PII masking policies | ✗ (`403`) | ✗ (`403`) | ✓ | ✓ | ✓ |
| Override/weaken a saved PII masking column at run time | ✗ (`403`) | ✗ (`403` audited) | ✓ | ✓ | ✓ |
| Manage project memberships, webhooks, rename/clone/delete project | ✗ (`403`) | ✗ (`403`) | ✗ (`403`) | ✓ | ✓ |
| Manage teams, global users, `APP_ADMIN`, JDBC drivers, Prometheus metrics | ✗ (`403`) | ✗ (`403`) | ✗ (`403`) | ✗ (`403`) | ✓ |

When a `VIEWER` (such as `auditor@sdg.local` in the demo realm) signs in, the UI switches cleanly to Read-Only mode while the backend enforces every permission independently at the API Policy Enforcement Point (`403 Forbidden`):

![VIEWER persona (auditor@sdg.local) showing Read-Only lockout banner and disabled mutation controls](images/21-viewer-readonly-pii.png)

---

## 14. CLI, GraalVM Native Binary, GitHub Action & Official SDKs

### 14.1 `sdg` CLI Complete Command Reference

Available as a standard JVM container (`sdg-cli`) or an instant-start **GraalVM 25 Native Image** (`sdg-cli-native` — **16 ms** `--version`, **41 ms** 9-table `validate`). All commands support global `--json` (verified in CI against 6 Draft-07 JSON Schemas), `--quiet`, `--verbose`, and `--no-color` (plus `NO_COLOR`).

| Command | Example | Purpose |
|---|---|---|
| `sdg init` | `sdg init ./my-proj --dialect POSTGRESQL` | Scaffolds a ready-to-run `sdg-project.yaml` and starter DDL. |
| `sdg doctor` | `sdg doctor --json` | Audits local JVM/native runtime, bundled/external JDBC drivers, and `SDG_URL` server readiness. |
| `sdg validate` | `sdg validate -p sdg-project.yaml --fix --json` | Runs full DDL parsing + `RuleConflictAnalyzer`; `--fix` applies deterministic quick-fixes. |
| `sdg diff` | `sdg diff --baseline v1.sql --current v2.sql -p sdg-project.yaml --fix --write --fail-on-breaking` | Detects schema drift, exits non-zero on breaking changes, and optionally heals project YAML (`--fix`, `--write`, `--patch-out`). |
| `sdg generate` | `sdg generate -p sdg-project.yaml -f SQL,PARQUET,DELTA --parquet-logical-types --warehouse-ddl SNOWFLAKE --warehouse-stage @SDG_STAGE --workers 0 -o ./out --seed 2026 --report-md ./out/report.md` | Generates deterministic synthetic data + Quality & Statistical Fidelity reports. Supports multi-core `--workers`, zero-Avro Parquet (`--parquet-compression`, `--parquet-logical-types` with `parquet.field.id`), pure-Jackson-3 Delta Lake (`DELTA`), zero-driver `CDC_DEBEZIUM` / `DOCUMENT_NDJSON` / `ELASTICSEARCH_BULK`, custom `--plugin-format`, deterministic `--warehouse-ddl` (`SNOWFLAKE`, `BIGQUERY`, `DATABRICKS`, `REDSHIFT` with `--warehouse-stage`, `--warehouse-uri-prefix`, `--warehouse-iam-role`), `--no-manifest`, horizontal sharding (`--shard-count`, `--shard-index`, `--shard-mode`, `--shard-root`, `--shard-phase`), and `--plugins-dir`. |
| `sdg reduce-shards` | `sdg reduce-shards -i ./shards -o ./reduced --expected-shards 4 --delta --key-dir ./keys` | Consolidates contiguous `shard-0000..shard-N` runs: merges `QualityReport`s and `KllSketch` quantile sketches, optionally unifies per-shard Delta tables into a consolidated `_delta_log/00000000000000000000.json`, computes a SHA-256 `MerkleTreeDigest` root, and writes a signed RFC 8785 JCS `merkle-attestation.json`. |
| `sdg copy-mask` | `sdg copy-mask -p sdg-project.yaml --source-url ... --target-url ... --fk-mode FK_COHERENT --resume` | Executes Copy & Mask migration with HMAC-SHA256 / FPE masking (across JDBC, files, Delta, CDC, and Document projections), dual-mode Smart Subsetting, checkpointed `--resume`, watermark delta (`--incremental-column`, `--since`), and `--plugin-format`. |
| `sdg rollback` | `sdg rollback --manifest ./runs/<id>.manifest.jsonl.gz --jdbc-url ... --user sdg --password-env DB_PASS` | Surgically deletes only the exact PKs inserted by a prior JDBC run. |
| `sdg support-bundle` | `sdg support-bundle -p sdg-project.yaml -o support-bundle.zip` | Packages sanitized project configs, environment diagnostics, and logs into a scrubbed ZIP archive. |
| `sdg vend` / `checkout` / `release` | `sdg vend -p sdg-project.yaml -s active-customer --json` | Vends deterministic test data slices offline in `<50 ms` via `LocalSliceVendor` when `SDG_URL` is unset, or calls a running server (`SDG_URL` + `SDG_API_KEY`). |
| `sdg mcp` | `sdg mcp --workspace-root .` | Runs a `stdio`-jailed MCP JSON-RPC 2.0 server exposing `inspect_schema`, `compile_rule`, `validate`, and `vend_slice` with zero JDBC or secret access. |
| `sdg benchmark` | `sdg benchmark --rows 100000 --formats IN_MEMORY,PARQUET --fpe-ops 100000 --json` | Runs reproducible multi-table throughput, FPE, and Parquet benchmarks on your hardware. |
| `sdg generate-completion` | `source <(sdg generate-completion)` | Installs interactive Bash/Zsh tab completion. |

### 14.2 Reusable GitHub Action (`action.yml`)

Drop SDG Studio's root [action.yml](https://github.com/cosmicbluedot/sdg-studio/blob/main/action.yml) directly into any repository's pull-request workflow to gate breaking schema drift and business-rule invariants with an automatic GitHub Step Summary:

```yaml
name: Synthetic Data Quality & Schema Drift Gate
on: [pull_request]

jobs:
  sdg-gate:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v4
      - uses: ./ # or cosmicbluedot/sdg-studio@v0.11.0
        with:
          project: examples/enterprise-invariants/sdg-project.yaml
          command: validate-and-generate
          baseline-ddl: db/baseline.sql
          current-ddl: db/current.sql
          dialect: POSTGRESQL
          fail-on-breaking: "true"
          formats: SQL,CSV
          seed: "2026"
```

### 14.3 Official SDKs & Unified Test Packages (`sdg-junit5`, `@sdg-studio/test`, `pytest-sdg`, Spring Boot 4 Starter)

- **TypeScript SDK (`sdg-sdk-ts`, `@sdg-studio/sdk`) & `@sdg-studio/test` (`sdg-test-ts`)**: Zero-dependency typed client (`SdgClient`) with `Retry-After` backoff retries, typed errors, and dual-mode `@sdg-studio/test` Playwright/Node helpers (`vendSlice`, `createPlaywrightSdgFixture`, `useSdgSlice`, `expectSdgSliceValid`) that run offline via `sdg vend` by default or delegate to `SDG_URL` when configured.
- **Python SDK (`sdg-sdk-python`, `sdg-studio-client`) & `pytest-sdg` (`pytest-sdg`)**: Zero-dependency Python 3.10+ client (`SdgClient`, `with client.lease(...):`, `verify_webhook_signature`) plus the `pytest-sdg` plugin (`sdg` / `sdg_slice` fixtures, `@pytest.mark.sdg(...)`, `assert_sdg_slice`) defaulting to offline local vending and switching transparently when `SDG_URL` is set.
- **Zero-Spring JUnit 5 Extension (`sdg-junit5`) & Spring Boot 4 Starter (`sdg-spring-boot-starter`)**: `@SdgSlice` / `SdgSliceExtension` / `SdgAssertions` provide `<50 ms` in-process `LocalSliceVendor` vending (or HTTP checkout/release when `SDG_URL` / `-Dsdg.server.url` is set) without Spring dependencies; `sdg-spring-boot-starter` provides `@SdgSeed` and `@SdgVend` (with optional `projectFile` local fallback).

---

## 15. Live 25-Row Preview, SQL View Synthesis & Target DDL Provisioning

### 15.1 Unified Live Data Preview Drawer (`Tabs` & `Parent → Child Flow`)
Click the single **Live Preview** button in the top header bar (or press `⌘K` → *Live Data Preview*) from any screen to synthesize up to 50 deterministic rows purely in memory via `POST /api/v1/projects/{project}/preview/live` (bounded by a 5-second cooperative timeout):
- **Unsaved Draft Support:** Previews your in-progress draft edits immediately before hitting Save, with an optional debounced **Auto-refresh** toggle.
- **Two Integrated Layouts (`Tabs` & `Parent → Child Flow`):** Opens consistently in **Tabs** by default and remembers your chosen layout across the session. Switch anytime between per-table **Tabs** (ideal for deep column/rule inspection) and **Parent → Child Flow** (stacks tables vertically in topological `#1 → #2 → #3` insert order so you can trace parent PKs matching child FKs side by side).
- **Context-Aware Scope (`Focused Table`, `Run Custom Slice`, or `All Project Tables`):** Opening **Live Preview** from **Column Rules** automatically focuses on the active table + FK parents; opening it while on **Runs** automatically inherits the Runs card's active **Seed** and `Custom Slice` (`subsetTables` + `includeChildTables`). Switch to **All Project Tables** in 1 click inside the drawer. Both layouts include seed shuffling, Copy JSON/CSV, active rule highlights (`PK`, `FK`, generator type, `MASKED`), invariant counts, and assertions.
- **Safe `EXISTING_DB` Handling:** Never connects to external databases during preview; synthesizes placeholder keys in memory with a visible notice.

### 15.2 Populate Base Tables from a SQL `CREATE VIEW`
Click **From SQL View** on the **Schema** toolbar (or `⌘K` → *Populate Tables from SQL View*) and choose between **Paste SQL Definition** or **Import View from Live DB**:
- **Paste SQL Definition:** Parse any `CREATE [OR REPLACE] [MATERIALIZED] VIEW ... AS SELECT ...` (or bare `SELECT` / non-recursive `WITH` CTE) via `POST /api/v1/projects/{project}/views/analyze`, or click **Load Sample View** to generate a tailored starter query for your project's schema.
- **Import View from Live DB:** Select a connected Data Source preset (or enter a custom JDBC URL), click **Fetch Views** (`POST /api/v1/projects/{project}/views/introspect-live` — read-only `INFORMATION_SCHEMA.VIEWS`, zero table data read), search/filter discovered views, click **Use View** to inspect the loaded SQL preview (with an optional **Edit SQL manually** switch), and analyze immediately.
- **Transparent Classification:** Every extracted join, anti-join (`LEFT JOIN ... WHERE child.col IS NULL`), `WHERE` filter, and `GROUP BY`/`HAVING` clause is labeled **`ENFORCED`** (deterministic SDG rule), **`APPROXIMATED`** (cardinality/range floor), or **`UNSUPPORTED_MANUAL`** (exact SQL snippet surfaced for manual authoring).
- **Projected View Simulation & Non-Destructive Apply Modes:** Preview simulated view output rows (with match rate) and underlying base tables before choosing **Apply to Project Rules** or **Save as Named Scenario** (adds a named `ScenarioConfig` on each affected table while preserving baseline rules).

### 15.3 Target Schema DDL Provisioning (`CREATE_MISSING` & Guarded `CLEAN_RECREATE`)
When targeting a fresh local or staging database in **Generate → Direct DB (JDBC)**, **Copy & Mask → Connections & Scope (`Target → Provision Schema`)**, or the **Dry-Run Preview** drawer, click **Provision Schema** (or enable **Auto-create missing target tables before load** on a Direct JDBC target):
- **Plan First (Read-Only):** `POST /api/v1/projects/{project}/target-schema/plan` inspects live target metadata across PostgreSQL, MySQL, SQL Server, Oracle, DB2 LUW, and DB2 z/OS, classifying every scoped table as `MISSING`, `EXISTS_COMPATIBLE`, `EXISTS_WITH_DRIFT`, or `WILL_RECREATE` and showing the exact dialect-quoted SQL preview.
- **Safe Additive Default (`CREATE_MISSING`):** Creates only missing schemas/tables (with optional deferred `ALTER TABLE ... ADD CONSTRAINT ... FOREIGN KEY` applied post-load), warns on column drift, and never drops or alters existing tables (`RUNNER+`).
- **Guarded Destructive Mode (`CLEAN_RECREATE`):** Drops and recreates only the scoped tables in reverse FK order. Restricted to **`EDITOR+`**, blocked on protected production host patterns unless explicitly overridden, and requires both an explicit confirmation checkbox and typing the exact target database token before `POST /api/v1/projects/{project}/target-schema/apply` runs (audited as `SCHEMA_PROVISIONED`).

---

## Appendix A: SpEL Expressions & Dynamic Date Token Reference

All SpEL expressions run strictly inside Spring's sandboxed `SimpleEvaluationContext.forReadOnlyDataBinding()` (zero reflective method invocation or RCE surface).

### Context Variables

| Variable | Available In | Description & Example |
|---|---|---|
| `#row['col']` | `COMPUTED`, `CONDITIONAL`, `rowInvariants`, `logicalUniqueKeys` | Value of another column on the current row (e.g., `#row['net_amt'] <= #row['gross_amt']`). |
| `#parent['col']` | Child `COMPUTED`, `CONDITIONAL`, `RANGE`, `RELATIVE_DATE`, `parentCardinalityRules`, `stateMachine` | Value of a column on the primary parent row (e.g., `#parent['currency']`, `#parent['plan_tier'] == 'ENTERPRISE'`). |
| `#fk['fk_col']['attr']` | Multi-parent diamond tables (`COMPUTED`, `CONDITIONAL`, `RANGE`) | Value of an attribute on **any** specific parent referenced by `fk_col` (e.g., `#fk['plan_id']['eff_date']`). |
| `#seq` | `COMPUTED` | 1-based generation row sequence index within the current table. |
| `#step` | `lifecycleChain`, `stateMachine` | 0-based step index within the current parent's lifecycle chain. |

### Dynamic Date & Timestamp Tokens

| Token | Resolves To |
|---|---|
| `TODAY` / `NOW` | Current UTC date (`YYYY-MM-DD`) or timestamp. |
| `TODAY-30d` / `TODAY+90d` | Offset by days (`d`), weeks (`w`), months (`m`), years (`y`), hours (`h`), or minutes (`min`). |
| `START_OF_MONTH` / `END_OF_MONTH` | First or last day of the current month (supports offsets like `START_OF_MONTH-3m`). |
| `START_OF_YEAR` / `END_OF_YEAR` | January 1 or December 31 of the current year. |
| `#fk['plan_id']['eff_date']` | Dynamic parent date bound evaluated per row (collapses gracefully in Curve Preview until clicked). |

---

## Appendix B: Keyboard Shortcuts & Quick Troubleshooting

### Keyboard Shortcuts

| Shortcut | Action |
|---|---|
| **`⌘K`** / **`Ctrl+K`** | Open global Command Palette (jump to any table, project, view, action, or run `/rule <prompt>` for Visual + YAML diff rule compilation) |
| **`⌘S`** / **`Ctrl+S`** | Save unsaved draft changes (sends optimistic `If-Match` version header) |
| **`⌘Z`** / **`Ctrl+Z`** | Undo last draft edit (up to 25 steps) |
| **`↑`** / **`↓`** + **`Enter`** | Navigate columns in Table Studio and open the docked Column Inspector |
| **`Alt+↑`** / **`Alt+↓`** | Step to the previous or next table inside the **Table Business Rules** drawer |
| **`/`** or **`⌘F`** / **`Ctrl+F`** | Focus the table search box in **Graph** |
| **`F`** / **`0`** | Fit the selected table/group (`F`) or fit all visible tables (`0`) in **Graph** |
| **`Esc`** | Close active modal, drawer, popover, or Command Palette |

### Quick Troubleshooting

| Symptom | Cause | Fix |
|---|---|---|
| `Direct DB (JDBC)` fails with `relation "..." does not exist` | Target DB doesn't have the project's DDL tables created yet | Click **Provision Schema** on the JDBC target card (or check **Auto-create missing target tables before load**) to preview & create missing tables automatically with deferred FKs, or run the project's `schema.sql` against the target DB first. |
| `409 Conflict` on save | Another user or tab saved a newer revision | Click **Reload Latest** to merge cleanly, or **Overwrite Anyway** to force a new revision. |
| `403 Forbidden (PII Separation of Duties)` | A `RUNNER` tried to omit or weaken a saved masked column | Expected guardrail; ask an `EDITOR` or `PROJECT_ADMIN` to update the saved PII policy. |
| `Start Migration` disabled in Copy & Mask | Missing Source JDBC URL, `JDBC` output checked with blank Target URL, or unmasked PII blockers | Click the orange or red readiness pill in the **Pre-Flight & Launch Bar** to jump straight to that drawer or filter. |
| `403` on private JDBC host or webhook | `SDG_ALLOW_PRIVATE_JDBC_HOSTS=false` or cloud metadata IP | Use an allowed host, or enable `SDG_ALLOW_PRIVATE_JDBC_HOSTS=true` strictly on trusted internal networks. |
