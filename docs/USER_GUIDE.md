<p align="center">
  <img src="images/sdg-logo.png" alt="SDG Studio Logo" width="112" />
</p>

# SDG Studio — The Complete User Guide & Field Reference

> **Version:** 0.5.0 · **Applies to:** SDG Studio Web UI, Platform API v1 (`/api/v1/projects/**` & `/api/v1/runs/**`), `sdg` CLI (JVM & GraalVM 25 Native Image), TypeScript & Python SDKs, and Spring Boot 4 Starter.
>
> **Companion Guides:** For deployment, Kubernetes Helm Chart, OIDC SSO setup, S3/Vault/Redis/AES-GCM configuration, and DBA-governed database migrations, see [Setup & Operations Guide](SETUP_AND_OPERATIONS_GUIDE.md). For measured scale performance, see [Benchmarks](BENCHMARKS.md).

---

## How to Use This Textbook

This handbook is organized as a **complete, field-by-field textbook** covering every screen, button, toggle, statistical curve, business rule, PII masking strategy, API endpoint, and CLI command in SDG Studio.

- **New to SDG Studio?** Read **Chapters 1, 2, 5, 6, 8, and 10** straight through using the pre-loaded `enterprise-invariants` sample project.
- **Migrating & masking live data?** Go straight to **Chapters 3 and 11**.
- **Integrating automated tests & CI/CD?** See **Chapters 12 and 14**.
- **Managing teams, SSO roles, and compliance audits?** See **Chapter 13**.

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

1. [Getting Started, Sign-In, Navigation & Workspace Ergonomics](#1-getting-started-sign-in-navigation--workspace-ergonomics)
2. [Data Sources, Schema Ingestion & Cross-Database Mappings (`Schema`)](#2-data-sources-schema-ingestion--cross-database-mappings-schema)
3. [Zero-PII Statistical Profiling, Auto-PII Discovery & Schema Drift](#3-zero-pii-statistical-profiling-auto-pii-discovery--schema-drift)
4. [Interactive Schema Map (`Graph`)](#4-interactive-schema-map-graph)
5. [Table Studio — Table Modes, Row Counts, Skew & Presets](#5-table-studio--table-modes-row-counts-skew--presets)
6. [Column Studio & All 15 Value Generators (Field-by-Field Reference)](#6-column-studio--all-15-value-generators-field-by-field-reference)
7. [Statistical Modeling, Distribution Curves, Copulas & Fidelity](#7-statistical-modeling-distribution-curves-copulas--fidelity)
8. [Business Rules, Cross-Table Lifecycles & Conflict Analyzer (`Rules`)](#8-business-rules-cross-table-lifecycles--conflict-analyzer-rules)
9. [Reusable Column Templates & Declarative Quality Gates (`Templates`)](#9-reusable-column-templates--declarative-quality-gates-templates)
10. [Running Generation, Bulk Loaders, Quality Reports & Rollback (`Runs`)](#10-running-generation-bulk-loaders-quality-reports--rollback-runs)
11. [Copy & Mask Migration, Smart Subsetting & Format-Preserving Encryption (`Migrate`)](#11-copy--mask-migration-smart-subsetting--format-preserving-encryption-migrate)
12. [YAML & CI/CD, Data Vending API, Webhooks & Platform API v1 (`Integrate`)](#12-yaml--cicd-data-vending-api-webhooks--platform-api-v1-integrate)
13. [Project Settings, Revisions, JDBC Drivers & Enterprise RBAC (`Settings` & `Admin Portal`)](#13-project-settings-revisions-jdbc-drivers--enterprise-rbac-settings--admin-portal)
14. [CLI, GraalVM Native Binary, GitHub Action & Official SDKs](#14-cli-graalvm-native-binary-github-action--official-sdks)
15. [Live 25-Row Preview, SQL View Synthesis & Target DDL Provisioning](#15-live-25-row-preview-sql-view-synthesis--target-ddl-provisioning)
16. [Appendix A: SpEL Expressions & Dynamic Date Token Reference](#appendix-a-spel-expressions--dynamic-date-token-reference)
17. [Appendix B: Keyboard Shortcuts & Quick Troubleshooting](#appendix-b-keyboard-shortcuts--quick-troubleshooting)

---

## 1. Getting Started, Sign-In, Navigation & Workspace Ergonomics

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

Six sample projects are seeded automatically on first boot so you can explore every dialect and rule immediately:
- **`enterprise-invariants`** *(PostgreSQL, 9 tables)* — Flagship showcase of cross-table invariants, lifecycles, sibling splits, XOR settlement rails, unique partial keys, and tree depth limits.
- **`live-pg-mysql-multi-db`** *(PostgreSQL + MySQL, 3 data sources)* — Multi-database schema with cross-DB logical key mappings (`sdg_core`, `sdg_billing`, `sdg_analytics`).
- **`ecommerce-postgres`** *(PostgreSQL, 4 tables)* — Clean starter schema pre-loaded in `sdg_demo` for instant `Direct DB (JDBC)` and Copy & Mask tests.
- **`banking-db2-zos`** *(IBM DB2 z/OS, 4 tables)* — Mainframe DDL features (`CHAR`, `DECIMAL`, `GENERATED ALWAYS AS IDENTITY`, `SKIP` audit tables, self-referencing branch hierarchy).
- **`orders-sqlserver`** *(SQL Server)* — `PERSISTED` computed columns, composite keys, and SQL Server identity capture.
- **`enterprise-multi-db`** *(DB2 + SQL Server + PostgreSQL)* — Large multi-dialect reference architecture.

### 1.2 Global Header, Sidebar & Clean URL Routing

Every page uses clean browser History API routes (`/projects/<project>/<section>`, `/projects/<project>/tables/<tableId>`, `/admin`), so browser Back/Forward buttons and direct team links always land on the exact screen.

| Header Control | Purpose |
|---|---|
| **SDG Logo + Brand Name** | Click anytime to return to the active project's `Schema` home page. Brand name is customizable via `SDG_APP_NAME`. |
| **Active Project Selector** | Switches projects immediately. Shows a `Sample` badge for bundled demos and a `v<N>` revision pill. |
| **Search or jump... (`⌘K` / `Ctrl+K`)** | Opens the **Command Palette** to jump to any table, project, rule view, or quick action without touching the mouse. |
| **Auto-Configure** | Runs SDG's deterministic **Smart Rule Suggester** across all columns and tables (previewing proposed rules before applying). |
| **+ New Project** | Creates an empty project (choose name, primary SQL dialect, deterministic seed, and default row count) or imports a `.zip` project archive. |
| **User Menu** | Shows your active persona/email, effective role, **Platform Admin Portal** link (`APP_ADMIN` / `PROJECT_ADMIN`), **CI/CD API Tokens**, and **Sign Out**. |
| **Theme Toggle (Sun / Moon)** | Switches between **Light Mode** and **Dark Mode** (`#111318` Obsidian Slate), both verified to **WCAG 2.2 AA** contrast (`>= 4.5:1`) and touch-target standards. |

![Dark Mode Command Palette (⌘K) hovering over the Schema Hub](images/47-command-palette-dark.png)

### 1.3 Draft Safety, 25-Step Undo & Optimistic Concurrency

SDG Studio never silently overwrites saved project configuration while you experiment:
1. **Live Draft Banner & `⌘S` / `Ctrl+S`**: Editing any table, column, or business rule enters draft mode and surfaces a sticky save bar showing your unsaved change count, **Undo (`⌘Z`)** (up to 25 steps), **Review Diff**, **Revert**, and **Save (`⌘S`)**.
2. **Pre-Save Diff Review**: Click **Review Diff** before saving to inspect a line-by-line unified diff of the exact YAML changes that will be persisted.
3. **Optimistic Concurrency (`If-Match` / `409 Conflict`)**: Every save sends the `ETag` version (`"vN"`). If a teammate saved a newer revision while you were editing, SDG blocks the overwrite and offers **Reload Latest** or **Overwrite Anyway**.

---

## 2. Data Sources, Schema Ingestion & Cross-Database Mappings (`Schema`)

The **Schema** hub is your project home screen. It displays every connected database source, every parsed table with live rule pills, and all cross-database logical relationships.

![Schema Hub on enterprise-invariants showing Primary Database, action toolbar, and 9 table cards with plain-English rule pills](images/01-datasources.png)

### 2.1 Top Action Toolbar & Table Explorer Controls

| Control | What It Does |
|---|---|
| **Zero-PII Profile** | Opens the privacy-preserving statistical profiler (Live DB, CSV, or air-gapped `profile.json` — see Chapter 3). |
| **Auto-PII Scan** | Scans schema metadata (and optional live samples) to detect PII columns and propose generation + masking rules (Chapter 3). |
| **From SQL View** | Opens the 2-mode **SQL View Synthesis** modal (**Paste SQL Definition** or **Import View from Live DB** via read-only `INFORMATION_SCHEMA.VIEWS`) to compile view joins and filters into deterministic base-table rules or a named scenario (Section 15.2). |
| **Bulk Scope** | Opens the scalable **Dual-Pane & Bulk Paste Scope Manager** built for 1,000–3,000+ table catalogs (wildcard filtering such as `BILLING.*`, schema/data-source filters, bulk paste from spreadsheets/tickets, and live **Auto FK Parent** resolution). |
| **+ Add Data Source** | Adds an additional logical database (e.g., PostgreSQL + MySQL + DB2 z/OS) inside the same project. |
| **Upload DDL** | Uploads `.sql` / `.ddl` files (multipart drag-and-drop or pasted SQL text) into that data source. |
| **Live DB** | Opens the live JDBC introspection & discovery modal (Section 2.3). |
| **Explorer Tabs (`Project Scope` / `All Tables` / `Logical & Cross-DB Mappings`)** | **`Project Scope (0)`** shows an empty-state callout while no shortlist filter is set (meaning all tables are included by default). Once you add 1+ tables via **`+ Scope`**, bulk row checkboxes, or **Bulk Scope**, **`Project Scope (N + K FK)`** focuses daily work on your shortlisted core tables (+ optional **Show FK Parents** toggle and 1-click **Clear Scope**), while **`All Tables`** stays paginated (`15 / 25 / 50 / 100` per page, auto-switching to `List` view above 24 tables) with `In Scope`, `Auto FK`, and `Not in scope` badges. |
| **View Toggle (`Cards` / `List`)** | Switches between scannable table cards and a paginated fixed-layout tabular list with bulk selection checkboxes. |
| **Filter Controls** | Combine **Schema** and **Data Source** dropdowns, wildcard search (`Search tables, wildcards (ORD_*), or rules...`), and role pills (`All`, `In Scope`, `With Rules`, `Root Tables`, `Child Tables`). |
| **Row / Card Actions (`+ Scope` / `✓ In Scope`, `Columns`, `Business Rules`)** | Toggle individual tables into/out of Project Scope inline without leaving the list, or jump directly to that table's Column Studio or Business Rules tab. |

### 2.2 Multi-Database Projects & Cross-DB Logical Key Mappings

Real enterprise workflows span multiple databases that cannot share physical SQL `FOREIGN KEY` constraints (for example, a PostgreSQL core OLTP database feeding a PostgreSQL billing database and a MySQL analytics database).

Switch to the **Logical & Cross-DB Mappings** tab (or drag between table ports in the **Graph** view) to define virtual foreign keys:

![Multi-Database Schema Hub on live-pg-mysql-multi-db showing PostgreSQL and MySQL data sources](images/01b-datasources-mappings.png)

| Logical Mapping Field | Description | Example |
|---|---|---|
| **Mapping Name** | Unique identifier for the virtual relationship. | `fk_analytics_orders_to_core_customer` |
| **Child Table (Receives Keys)** | Fully qualified `[dataSource:]schema.table` that will draw matching key values. | `mysql_analytics:sdg_analytics.order_events` |
| **Child Columns** | One or more columns on the child table (composite keys supported). | `customer_id` |
| **Parent Table (Source of Truth)** | Fully qualified parent table whose generated keys are inherited. | `pg_core:public.customers` |
| **Parent Columns** | Matching primary/unique columns on the parent table. | `customer_id` |

SDG's topological DAG planner orders generation across all data sources using both physical SQL FKs and logical mappings—so child rows in MySQL receive 100% matching parent keys generated in PostgreSQL.

### 2.3 Live Database Introspection & Server-Side Secret References

Click **Live DB** on any data source card to inspect a live PostgreSQL, MySQL, SQL Server, IBM DB2 LUW/z/OS, or Oracle database over JDBC:

![Live DB Connect modal showing JDBC URL, Username, Password or Secret Ref input, and clickable env:/file: server secret badges](images/44-live-db-secret-refs.png)

| Field / Action | Valid Values & Behavior |
|---|---|
| **Dialect** | `POSTGRESQL`, `MYSQL`, `SQLSERVER`, `DB2_LUW`, `DB2_ZOS`, `ORACLE`. Controls identifier quoting and JDBC metadata queries. |
| **JDBC URL** | Validated by `JdbcSecurityValidator` (blocks 35 dangerous driver/JNDI/RCE tokens and all cloud metadata IPs). Example: `jdbc:postgresql://sdg-postgres:5432/sdg_demo`. |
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

### 3.1 Zero-PII Statistical Profiler (`Zero-PII Profile`)

When you want synthetic data to mirror real production shapes—skewed order totals, realistic null rates, seasonal booking spikes, correlated columns—**without ever copying a single raw production row into SDG Studio**, use the **Zero-PII Statistical Profiler**:

![Zero-PII Statistical Profiler modal showing Live DB, CSV Upload, and Air-Gapped profile.json Import tabs plus Privacy & Apply settings](images/36-zero-pii-profiler.png)

#### Three Profiling Sources

| Tab | How It Works | Best For |
|---|---|---|
| **Live DB (Read-Only)** | Streams bounded sample aggregates in read-only mode (`JdbcSecurityValidator` enforced) and immediately discards raw values in memory, keeping only statistical summaries (`min`, `max`, quantiles, histogram, Spearman ρ, null/zero rates, top-K categories). | Non-prod / replica DBs reachable from SDG Studio |
| **Upload CSV** | Streams uploaded `.csv` exports through `CsvProfileExtractor` strictly in memory (files are never saved to disk) to fit curves and distributions. | Quick local exports or analyst extracts |
| **Import `profile.json` (Air-Gapped)** | Imports a pure statistical JSON file exported inside a locked-down production enclave (zero PII leaves production). You can also download a signed **Profile Compliance Attestation** proving zero raw rows were transferred. | Strictly air-gapped regulated banking/healthcare environments |

#### Privacy & Apply Options Reference

| Setting | Default | What It Controls |
|---|---|---|
| **Differential Privacy (ε — Epsilon)** | Optional (`off` or ε in `0.1–10.0`) | Adds calibrated Laplace noise to bucket counts, histograms, and quantiles for formal ε-differential privacy. Lower ε = stronger privacy; higher ε = tighter statistical fidelity. |
| ***k*-Anonymity Min Bucket Count** | `5` (configurable) | Suppresses rare categorical buckets or tail groups occurring fewer than *k* times so unique outliers (e.g., a single billionaire customer or rare diagnosis code) can never leak into `profile.json`. |
| **Max Sample Rows per Table** | `50,000` | Caps streaming read volume so profiling finishes in seconds without stressing source databases. |
| **Fit Univariate Curves** | `On` | Auto-fits `NORMAL`, `LOG_NORMAL`, `BETA`, `GAMMA`, `EXPONENTIAL`, `PARETO`, or `EMPIRICAL_QUANTILES` plus `zeroRate` and `nullRate` onto numeric columns. |
| **Detect Linked-Column Copulas** | `On` | Computes pairwise Spearman rank correlations (ρ) and configures Gaussian / Student-*t* `linkedColumns` rules when `abs(ρ)` exceeds threshold. |
| **Extract Seasonal Date Weights** | `On` | Learns month-of-year and day-of-week histograms on `DATE`/`TIMESTAMP` columns. |
| **Overwrite Existing Custom Rules** | `Off` | When off, preserves hand-crafted column rules and only populates unconfigured columns. Always outputs a **draft** until you click **Save (`⌘S`)**. |

### 3.2 Hybrid Auto-PII Discovery (`Auto-PII Scan`)

Click **Auto-PII Scan** to classify sensitive columns automatically using hybrid schema-name heuristics, SQL type signals, and optional statistical value patterns:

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
- **In CI/CD**: Run `sdg diff --baseline v1.sql --current v2.sql --dialect POSTGRESQL --fail-on-breaking` (or use SDG's reusable GitHub Action — Chapter 14) to fail pull requests before breaking schema changes hit QA.

---

## 4. Interactive Schema Map (`Graph`)

Click **Graph** in the left sidebar to explore your entire relational architecture as an interactive Entity-Relationship diagram powered by React Flow.

![Interactive ER Schema Map on enterprise-invariants showing 9 tables, cardinality pills, and layout toolbar](images/02-er-schema-map.png)

### 4.1 Toolbar & Canvas Interactions

| Control / Gesture | Behavior |
|---|---|
| **FK Labels** | Toggles edge labels between cardinality ratios (`1 : N`, `1 : 1–3`, `self-ref`) and exact column-pair mappings (`org_id → org_id`). |
| **Rules Overlay** | Displays active business-rule badges (`Lifecycle`, `Exact Total`, `Either/Or`, `No Duplicates`, `Tree ≤ 4`) directly on every table node. |
| **Focus table...** | Smoothly pans, zooms, and highlights a specific table plus its immediate parent and child neighborhood while dimming unrelated tables. |
| **Horizontal / Vertical** | Re-computes the hierarchical DAG layout left-to-right (ideal for wide screens) or top-to-bottom. |
| **SVG Export** | Downloads a crisp vector `.svg` diagram of your entire schema for architecture docs and design reviews. |
| **Reset** | Resets manual node drags, zoom level, and active focus filter. |
| **Click Any Column** | Jumps straight into that table's Column Studio with that column's Inspector already open. |
| **Click Any Edge / Label** | Opens the **Relationship Inspector Drawer** (below). |
| **Drag Between Node Dots** | Creates a new **Cross-DB or Logical Foreign Key Mapping** interactively via modal. |

![ER Graph Relationship Inspector Drawer showing Physical SQL Foreign Key metadata, Parent/Child columns, and Parent sampling skew](images/49-er-relationship-drawer.png)

### 4.2 Dark Mode & Rules Overlay

![Dark Mode ER Schema Map with active Rules overlay badges](images/15-dark-mode-er-map.png)

---

## 5. Table Studio — Table Modes, Row Counts, Skew & Presets

Clicking any table card in **Schema** (or a table node in **Graph**) opens **Table Studio** — your single workspace for everything governing that table.

![Table Studio for public.entitlements showing Table Mode, Row-Count Strategy, Parent Distribution (Uniform vs 80/20 Skew), and Columns table](images/03-table-rules-editor.png)

### 5.1 Breadcrumb Navigation & Header Controls

- **`← Back to Schema`** returns to the project hub; the inline **Table Switcher dropdown** (`public.entitlements`) lets you hop between any table in one click without losing your draft.
- **`Preview Sample Rows`** runs the real Java 25 generation engine against your **unsaved draft** and renders a sticky-first-column live preview table (plus any invariant warnings).
- **`Revert` / `Save Table Rules`** manages draft state cleanly alongside global `⌘S` / `⌘Z`.
- **Active Business Rules banner** summarizes every table-level rule currently attached to this table with a 1-click **Open Business Rules Tab** shortcut.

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
| **Row Count Strategy** | • **Fixed row count**: Generates an exact integer `rowCount` (e.g., `100` organizations). Ideal for root tables.<br>• **Per parent record**: Generates `min..max` child rows per row in a chosen parent table (e.g., `1` to `4` entitlements per `public.organizations`). Automatically adapts when parent size scales! |
| **Count Distribution Curve** *(Per-Parent mode)* | Controls how child counts vary between `min` and `max`: **Flat count** (Uniform), **Bell curve (Normal)**, **Poisson (event counts)**, **Right-skewed (Log-Normal)**, or **Heavy-tail (Pareto)**. |
| **Parent Distribution (`Uniform` vs `80/20 Skew (Zipf)`)** | • **`Uniform`**: Every parent row receives roughly equal child rows.<br>• **`80/20 Skew (Zipf)`**: Follows a power-law Zipf distribution where ~20% of parent records ("whale accounts" / hot tenants) receive ~80% of child rows—critical for catching database hot-partition bugs, N+1 queries, and skewed index plans in QA! |

### 5.4 Table Studio Sub-Tabs

| Tab | What You Configure Here |
|---|---|
| **Columns (`N`)** | Inspect & edit every column's generator, statistical shape, and inline column checks (Chapter 6). Filter by `All`, `Custom Rules`, `PK / FK`, or `CHECK / ENUM`. Navigate rows with `↑` / `↓` and press `Enter` to inspect. |
| **Rules (`N`)** | Configure all table-scoped Business Rules & Lifecycles in collapsible accordions (Chapter 8). |
| **Presets (`N`)** | **Correlated Column Groups** (`US_ADDRESS`: coherent City + State + ZIP; `PERSON_EMAIL`: `firstName.lastName@domain` derived from sibling name columns) and **Edge-Case / Boundary Injection** (`edgeCaseRate` injecting valid min/max extremes, empty strings, Unicode/accents, leap-day dates, and SQL-safe punctuation). |
| **Lookups (`N`)** | Define reusable per-table custom lookup lists or seed CSV value mappings. |
| **SCD Type 2** | Configure Slowly Changing Dimension Type 2 effective-dating (`businessKeyColumns`, `effectiveFromColumn`, `effectiveToColumn`, `isCurrentColumn`, open-ended sentinel date `9999-12-31`, gapless contiguous history per business key). |
| **QA Scenarios** | Create named test personas/slices (e.g., `vip-overdue-account`, `zero-balance-sandbox`) with deterministic row counts and column overrides injected right alongside your normal dataset. |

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
| 11 | **`PAYLOAD`** | `template`, `format` (`JSON` / `XML`) | Template string interpolating row/parent tokens (`{{row.id}}`, `{{row.status}}`, `{{faker.company.name}}`). | Generates valid structured JSON/JSONB or XML payloads referencing live sibling columns. |
| 12 | **`CONDITIONAL`** | `cases[]` (`when`, `thenRule`), `otherwiseRule` | Ordered `If / Else If / Else` branches where each `when` is a sandboxed SpEL boolean expression (`#parent['tier'] == 'ENTERPRISE'`, `#row['amount'] > 1000`) and each `thenRule` is any full nested column generator. | Tiered pricing, country-specific postal formats, status-dependent nullability. |
| 13 | **`WEIGHTED_MIX`** | `variants[]` (`weight`, `rule`) | Mixture model selecting one nested generator per row by probability weight. | 85% normal orders (`$10–$250` Log-Normal) + 12% bulk orders (`$500–$5,000`) + 3% edge-case `$0.01` test rows. |
| 14 | **`COMPUTED`** | `expression` | Sandboxed read-only SpEL formula (`SimpleEvaluationContext.forReadOnlyDataBinding()`). Can reference `#row['col']`, `#parent['col']`, `#fk['fk_col']['attr']`, `#seq`. | `#row['qty'] * #row['unit_price']`, `#parent['currency']`, `#row['subtotal'] * 0.0825`. Automatically topologically ordered after referenced columns! |
| 15 | **`CONSTANT`** | `value` | Fixed scalar literal (`"USD"`, `0`, `true`, `null`). | Tenant flags, schema version markers, constant currency codes. |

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
- **Numeric Columns**: Target vs. observed `mean`, `median`, `stdDev`, `zeroRate`, and Kolmogorov-Smirnov (`KS`) distance.
- **Copula Pairs**: Target Spearman ρ vs. observed ρ and absolute drift.
- **Categorical & Seasonal**: Total Variation Distance (`TVD`) between configured weights and realized frequencies.
- **Rule Fidelity**: Realized null-group coupling rate, AR(1) lag-1 autocorrelation, and count/day-gap accuracy.

---
## 8. Business Rules, Cross-Table Lifecycles & Conflict Analyzer (`Rules`)

SQL DDL captures column types and foreign keys, but real applications enforce rich **cross-table business invariants** (e.g., *"Enterprise orgs have 3–6 seats while Solo orgs have 0"*, *"Cost allocations per org sum to exactly 100.00%"*, *"Settlements use a bank account OR a card, never both"*, *"Bookings on the same room never overlap"*).

SDG Studio generates data **constructively** in `O(N)` / `O(N log k)` time so every invariant passes by construction rather than brute-force rejection sampling.

![Project-wide Business Rules Hub showing all 12 plain-English Pattern Cards and the Active Rules summary table](images/22-business-rules-overview.png)

### 8.1 Exploring, Learning & Creating Rules

- **12 Plain-English Pattern Cards**: Each card includes a clickable **`(i)` Example Popover** showing a real-world scenario, before/after table rows, and field-by-field guidance before you configure anything:

![Click-to-open Rule Example Popover explaining a business rule pattern with sample input/output rows](images/30-business-rules-info-popover.png)

- **Guided Rule Creation Wizard**: Click any pattern card to launch the step-by-step **Rule Wizard** (pick target table, configure fields, and optionally toggle a matching Quality-Gate assertion):

![Guided Business Rule Creation Wizard modal](images/24-business-rules-wizard.png)

- **Slide-Over Rule Editor Drawer**: Click **Edit Rule** on any active rule in the project table to tweak fields immediately without leaving the **Rules** hub (or click **Open Full Table** to jump straight into Table Studio):

![Slide-Over Rule Editor Drawer open directly on top of the Business Rules Hub](images/23-business-rules-drawer.png)

### 8.2 Complete Field Reference for All 12 Business Rule Patterns

| # | Pattern Name (`YAML` Key) | Key Fields | Exact Behavior & Multi-Industry Example |
|---|---|---|---|
| 1 | **Child Row Count (By Parent)** (`parentCardinalityRules`) | `parentTable`, `parentCondition` (SpEL), `minRows`, `maxRows`, `countDistribution`, `childOverrides` | Controls how many child rows each matching parent gets—including `0` for subtype routing!<br>• **SaaS**: `#parent['plan_tier'] == 'ENTERPRISE'` → `3..6` `workspace_seats`; `SOLO` → `0`.<br>• **Insurance**: `#parent['policy_type'] == 'AUTO'` → `1..3` `auto_claims`; `HOME` → `0`. |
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

## 9. Reusable Column Templates & Declarative Quality Gates (`Templates`)

The **Templates** view houses two project-wide governance tools:

![Templates and Quality Gates view showing reusable column templates and declarative Quality-Gate Assertions](images/08-templates-quality-gates.png)

### 9.1 Reusable Column Templates

Define standard column generator recipes once (e.g., `US_PHONE_E164`, `ISO_CURRENCY`, `VALID_IBAN`, `ENTERPRISE_EMAIL`) and attach them across dozens of tables by name (`templateRef`). Updating the template updates every referencing column consistently.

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

---

## 10. Running Generation, Bulk Loaders, Quality Reports & Rollback (`Runs`)

Click **Runs** to preview connected graphs, generate multi-format datasets, bulk-load directly into Dev/QA databases, inspect Quality & Statistical Fidelity reports, download artifacts, generate PII Compliance Attestations, or surgically roll back loaded rows.

![Runs view showing Output Format toggles, Direct DB (JDBC) target card with Load Engine, Seed, Custom Slice, and Project Runs history](images/11-generate-runs.png)

### 10.1 Run Launcher Fields Reference

| Field / Toggle | Options & Behavior |
|---|---|
| **Output Formats** | Select one or more simultaneously: **`SQL Script`** (atomic dialect-wrapped transactions with MySQL `SET NAMES utf8mb4;` + backslash escaping, SQL Server `N'...'` Unicode literals, and Oracle ANSI `DATE`/`TIMESTAMP` literals), **`CSV`** (FastCSV RFC 4180), **`JSON`**, **`NDJSON`** (streaming newline-delimited JSON), **`Parquet`** (pure Java 25 NIO Apache Parquet — zero Hadoop dependency), and **`Direct DB (JDBC)`**. |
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
| **Downloads (`N`) & Download All (`.zip`)** | Stream individual `.sql`/`.csv`/`.json`/`.ndjson`/`.parquet` artifacts (with inline file preview modal) or download a single streaming `.zip` bundle (works identically on local filesystem and stateless S3/MinIO storage). |
| **Attestation** | Downloads a cryptographically signed **Compliance Attestation Certificate** (HTML print-ready, JSON, or Markdown — upgraded to HMAC-SHA256 when `SDG_MASK_SECRET` is configured). |
| **Surgical Rollback** *(JDBC runs)* | Deletes **only** the exact primary keys inserted by this run in reverse topological order using its gzipped manifest (`*.manifest.jsonl.gz`) — leaving all pre-existing QA data untouched! |

![Compliance Attestation Certificate showing authenticated Triggered By actor and cryptographic SHA-256 / HMAC-SHA256 integrity digest](images/35-compliance-attestation.png)

---

## 11. Copy & Mask Migration, Smart Subsetting & Format-Preserving Encryption (`Migrate`)

When QA or performance testing requires realistic structure from a real Source database **with every PII column cryptographically anonymized in flight**, use the 4-step **Copy & Mask (Migrate)** studio.

> **Free Step Navigation + Action Guardrails:** You can click freely between all 4 steps at any time—for example, Security/Data Governance `EDITOR`s can author and save Step 2 PII masking policies offline without DB credentials, and DevOps engineers can jump to Step 4 to copy the CI/CD CLI command. Destructive/live execution actions on Steps 3 and 4 remain safely guarded until required connections are valid.

### 11.1 Step 1 — Connections, Scope, FK Mode & Smart Relational Subsetting

![Copy & Mask Step 1 showing Source and Target JDBC connections, Password/Secret Ref inputs, FK Mode, and table scope](images/13-copy-mask-step1.png)

| Field | Options & Guidance |
|---|---|
| **Source Database** | Read-only JDBC connection (`JDBC URL`, `Username`, `Password` or server secret ref like `vault:`/`file:`/`env:`). Passwords stay in browser session memory only (`Zero Saved Passwords`). |
| **Target Database** | Destination Dev/QA DB (`ProductionGuard` blocks prod hosts; distinct Source/Target guard prevents accidental self-overwrite unless explicitly overridden). |
| **Output Formats** | Choose `JDBC` (Direct DB) and/or `SQL`, `CSV`, `JSON`, `NDJSON`, `Parquet`. |
| **FK Handling Mode** | • **`FK_COHERENT`** *(Recommended)*: Automatically resolves FK-parent closure so every copied child row brings along its exact parent keys with zero orphans.<br>• **`SUSPEND_TARGET_FKS`**: Generates & runs dialect-specific FK suspend/re-enable DDL around bulk copy (previewed in Step 3 before execution).<br>• **`SELF_CONTAINED`**: Copies selected tables independently without traversing parent FKs. |
| **Table Scope & `WHERE` Filters** | Copy **All Tables**, **Project Scope**, or **Custom Table Selection**, with per-table row caps (`defaultMaxRowsPerTable`, `0` = unlimited), `batchCommitSize`, `parallelism`, and SQL-injection-guarded per-table `WHERE` clauses (`SqlSafetyGuard`). |
| **Masking Salt / Secret** | Optional session secret or server secret ref (`env:`/`file:`/`vault:`/`aws-sm:`) mixed into HMAC-SHA256 and FPE keys so masked tokens are deterministic across runs yet impossible to reverse without the key. |

#### Smart Relational Subsetting

Toggle **Smart Relational Subsetting** on Step 1 to slice a massive multi-terabyte database down to a compact, 100% referentially intact QA slice (e.g., *"5% of `public.organizations` where `plan_tier = 'ENTERPRISE'`"*):

![Smart Relational Subsetting panel showing anchor table, percentage/row cap, sanitized WHERE predicate, and upward/downward closure preview](images/41-migrate-smart-subset.png)

- **Anchor Table**: Starting table for the slice (e.g., `organizations` or `customers`).
- **Slice Mode**: Exact row count (`e.g., 500 rows`), deterministic hash percentage (`e.g., 5%`), or sanitized `WHERE` predicate.
- **Closure Direction**: Automatically traverses **downward** to child transactional tables and **upward** to every required parent/lookup key (`0` orphans guaranteed). Click **Plan / Estimate** to preview the graph plan and live read-only row counts without returning any raw PKs.

### 11.2 Step 2 — Per-Table PII Policy & Format-Preserving Encryption (FPE)

![Copy & Mask Step 2 showing Per-Table PII Policy editor, Auto-Detect PII, Test FPE button, and column masking dropdowns](images/14-copy-mask-step2.png)

Click **Auto-Detect PII** to pre-select sensitive columns automatically, or toggle any column manually and pick its deterministic masking strategy. Because every strategy is keyed and deterministic, the same source email or SSN masks to the **exact same anonymized token across every table** (preserving join keys!).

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

Click **Test FPE** (or the gear icon on any FPE column) to open the **Deterministic FPE & Masking Sandbox**, where you can paste sample inputs and inspect masked outputs, decrypted round-trip verification, collision freedom, and Luhn / mod-97 validity live in memory:

![Deterministic FPE & Masking Sandbox modal showing sample inputs, masked outputs, round-trip verification, and Luhn/IBAN validation](images/42-fpe-tester-modal.png)

> **PII Separation of Duties:** Only `EDITOR` or `PROJECT_ADMIN` can save changes to a project's PII masking policy (`Save Policy`). At run time, a `RUNNER` can execute the migration—and can add *extra* masking—but the backend rejects (`403 Forbidden`, logged to `sdg_audit_log`) any attempt by a `RUNNER` to omit or weaken a saved masked column!

### 11.3 Step 3 — Dry-Run Masked Preview & Target Pre-Flight Check

![Copy & Mask Step 3 Dry-Run Masked Preview showing read-only pre-flight check](images/45-migrate-step3-dry-run.png)

Click **Run Dry-Run Preview** to read up to 5 real rows per table in read-only mode, apply your HMAC/FPE policy in memory, verify **Zero PII Leak Verified** (no raw masked value echoed verbatim), inspect Target DB table/column compatibility, and review any planned FK suspend statements—without writing a single row.

### 11.4 Step 4 — Pre-Flight Readiness Strip, Execution, Rollback & CI/CD CLI

![Copy & Mask Step 4 showing the clickable Pre-Flight Readiness Strip, Start Migration button, and ready-to-paste CI/CD CLI command](images/46-migrate-step4-preflight.png)

- **Pre-Flight Readiness Strip**: Displays live status badges for **Source DB**, **Target DB** (or `File export only`), **PII Policy count**, and **Dry-Run status**. Clicking any incomplete badge jumps straight back to that exact step; **Start Migration** automatically disables if a required Source or Target JDBC URL is missing.
- **Live Execution & Verification**: Streams Virtual-Thread progress, executes post-load `SELECT COUNT(*)` verification on the target DB, records a surgical PK rollback manifest, and offers a 1-click **Compliance Attestation** certificate.
- **CI/CD & Scheduled Refresh CLI Command**: Copy the exact `sdg copy-mask ...` command (using `$SDG_SRC_PASS` / `$SDG_TGT_PASS` env variables — never plaintext passwords) straight into your nightly pipeline.

---

## 12. YAML & CI/CD, Data Vending API, Webhooks & Platform API v1 (`Integrate`)

The **Integrate** hub bridges visual design with GitOps, automated testing, and platform automation across three tabs.

### 12.1 YAML & CI/CD Editor Tab

![Integrate YAML & CI/CD tab showing CodeMirror 6 YAML editor, live validation, and CI/CD CLI commands](images/09-yaml-cicd.png)

- **CodeMirror 6 YAML Editor**: Full syntax highlighting, line numbers, search, undo/redo, and IDE autocomplete backed by [sdg-project.schema.json](https://github.com/cosmicbluedot/sdg-studio/blob/main/sdg-project.schema.json) (JSON Schema draft 2020-12).
- **Pre-Save Diff & Optimistic Locking**: Saves use `PUT /api/v1/projects/{project}/config/yaml` with `If-Match` version protection and automatic Revision snapshots.
- **Ready-to-Copy CI/CD Snippets**: Copy `sdg validate`, `sdg diff --fail-on-breaking`, and `sdg generate` commands pre-populated with your active project name.

### 12.2 Test Data Vending API & TTL-Leased Scenario Pools Tab

![Integrate Data Vending API tab showing Stateless Vend and Pre-Warmed TTL-Leased Scenario Pools](images/39-integrate-vending-api.png)

Instead of running heavy full-database seed scripts before every Playwright/JUnit/pytest test, tests call SDG Studio's **Data Vending API** on demand:

| Mode | Canonical Endpoint | How It Works |
|---|---|---|
| **Stateless Vend** | `POST /api/v1/projects/{project}/vend` | Generates a self-contained mini-graph (`JSON`, `SQL`, or `CSV`) in milliseconds using a fresh or fixed seed, supporting `Idempotency-Key` safe retries. |
| **Scenario Pool CRUD** | `GET/POST/PUT/DELETE /api/v1/projects/{project}/scenarios[/{slug}]` | Define named scenarios (e.g., `active-enterprise-buyer`) with `subsetTables`, `rowsPerTable`, `outputFormat`, `defaultTtlSeconds`, `burnAfterUse`, `poolTargetSize`, and `autoReplenish`. |
| **Pre-Warm / Refill** | `POST /api/v1/projects/{project}/scenarios/{slug}/refill` | Pre-generates ready-to-serve slices (coordinated across replicas via `sdg_dist_locks`). |
| **Atomic Checkout** | `POST /api/v1/projects/{project}/scenarios/{slug}/checkout` | Atomically leases an exclusive slice (`SELECT ... FOR UPDATE SKIP LOCKED` on PostgreSQL/MySQL; optimistic CAS on DB2/SQL Server/Oracle) so parallel CI workers **never collide on the same test record**. |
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

Every `/api/v1/projects/**`, `/api/v1/runs/**`, `/api/v1/secrets/providers`, workspace, profiler, stats, subset/FPE, and auth/admin endpoint is documented in SDG Studio's unified OpenAPI 3.1.0 specification (**74 paths**, **85 operations**, **37 named DTO schemas**) with a built-in zero-JS interactive viewer at `/api/v1/docs`:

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
| `sdg diff` | `sdg diff --baseline v1.sql --current v2.sql --dialect DB2_ZOS --fail-on-breaking` | Detects schema drift and exits non-zero on breaking changes in PR CI. |
| `sdg generate` | `sdg generate -p sdg-project.yaml -f SQL,CSV,PARQUET --parquet-compression SNAPPY --parquet-logical-types --workers 0 -o ./out --seed 2026 --report-md ./out/report.md` | Generates deterministic synthetic data + Quality & Statistical Fidelity reports. Supports multi-core `--workers` (`0` = auto), zero-Avro Parquet (`--parquet-compression UNCOMPRESSED\|SNAPPY\|GZIP\|ZSTD`, `--parquet-logical-types`), high-volume `--no-manifest`, and stateless horizontal sharding (`--shard-count`, `--shard-index`, `--shard-mode COMPONENT\|FACT_RANGE\|ROOT_RANGE`, `--shard-root`, `--shard-phase ALL\|REPLICATED\|SHARDED`), or Direct DB loading via `-f JDBC` using `--password-env` / `--password-stdin` / `env:VAR`. |
| `sdg copy-mask` | `sdg copy-mask -p sdg-project.yaml --source-url ... --target-url ... --fk-mode FK_COHERENT` | Executes Copy & Mask migration with HMAC-SHA256 / FPE masking and Smart Subsetting. |
| `sdg rollback` | `sdg rollback --manifest ./runs/<id>.manifest.jsonl.gz --jdbc-url ... --user sdg --password-env DB_PASS` | Surgically deletes only the exact PKs inserted by a prior JDBC run. |
| `sdg vend` / `checkout` / `release` | `sdg checkout -p ecommerce-postgres -s active-customer --holder ci-1` | Calls a running SDG Studio server (`SDG_URL` + `SDG_API_KEY`) to vend or lease test data slices. |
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
      - uses: ./ # or cosmicbluedot/sdg-studio@v0.5.0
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

### 14.3 Official SDKs & Spring Boot 4 Test Starter

- **TypeScript SDK (`sdg-sdk-ts`, `@sdg-studio/sdk`)**: Zero-dependency typed client (`SdgClient` with `projects`, `runs`, `vending`, `webhooks`, `verifyWebhookSignature`), configurable timeouts, automatic `Retry-After` exponential-backoff retries on `429/502/503/504`, typed error hierarchy (`SdgAuthenticationError`, `SdgNotFoundError`, `SdgValidationError`, `SdgRateLimitError`, `SdgServerError`, `SdgTimeoutError`), and 21-endpoint OpenAPI parity verification.
- **Python SDK (`sdg-sdk-python`, `sdg-studio-client`)**: Zero-dependency Python 3.10+ client (`SdgClient`, `with client.lease(...):` context manager, `wait_for_run`, `verify_webhook_signature`) with matching timeouts, `Retry-After` backoff retries, typed error hierarchy, and OpenAPI parity tests.
- **Spring Boot 4 Starter (`sdg-spring-boot-starter`)**: JUnit 5 `@SdgSeed(project = "enterprise-invariants", bulkLoadMode = BulkLoadMode.AUTO, rollbackAfter = true)` for embedded transactional test seeding and `@SdgVend(project = "ecommerce-postgres", scenario = "active-customer")` injecting a live `VendingLease` parameter that auto-releases after the test.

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
When targeting a fresh local or staging database in **Runs → Direct DB (JDBC)** or **Migrate → Copy & Mask Step 3 Dry-Run**, click **Provision Schema** (or enable **Auto-create missing target tables before load** on a Direct JDBC target):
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
| **`⌘K`** / **`Ctrl+K`** | Open global Command Palette (jump to any table, project, view, or action) |
| **`⌘S`** / **`Ctrl+S`** | Save unsaved draft changes (sends optimistic `If-Match` version header) |
| **`⌘Z`** / **`Ctrl+Z`** | Undo last draft edit (up to 25 steps) |
| **`↑`** / **`↓`** + **`Enter`** | Navigate columns in Table Studio and open the docked Column Inspector |
| **`Esc`** | Close active modal, drawer, popover, or Command Palette |

### Quick Troubleshooting

| Symptom | Cause | Fix |
|---|---|---|
| `Direct DB (JDBC)` fails with `relation "..." does not exist` | Target DB doesn't have the project's DDL tables created yet | Click **Provision Schema** on the JDBC target card (or check **Auto-create missing target tables before load**) to preview & create missing tables automatically with deferred FKs, or run the project's `schema.sql` against the target DB first. |
| `409 Conflict` on save | Another user or tab saved a newer revision | Click **Reload Latest** to merge cleanly, or **Overwrite Anyway** to force a new revision. |
| `403 Forbidden (PII Separation of Duties)` | A `RUNNER` tried to omit or weaken a saved masked column | Expected guardrail; ask an `EDITOR` or `PROJECT_ADMIN` to update the saved PII policy. |
| `Start Migration` disabled on Copy & Mask Step 4 | Missing Source JDBC URL, or `JDBC` output checked with blank Target URL | Click the orange pill in the **Pre-Flight Readiness Strip** to jump straight to Step 1. |
| `403` on private JDBC host or webhook | `SDG_ALLOW_PRIVATE_JDBC_HOSTS=false` or cloud metadata IP | Use an allowed host, or enable `SDG_ALLOW_PRIVATE_JDBC_HOSTS=true` strictly on trusted internal networks. |
