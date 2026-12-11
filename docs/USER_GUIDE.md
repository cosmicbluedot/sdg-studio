# Synthetic Data Generator (SDG Studio) — Complete User Guide

Welcome to **SDG Studio**, an open-source (**Apache License 2.0**) enterprise synthetic test data generation and PII anonymization platform for relational databases (**IBM DB2 LUW / z/OS**, **Microsoft SQL Server 2025/2022**, **PostgreSQL 19+**, **MySQL 8.4 LTS**, and **Oracle**).

> Looking for installation, environment variables, Microsoft Entra ID / Keycloak SSO setup, DBA-governed database mode, or production deployment architecture? See the companion **[Application Setup & Operations Guide](SETUP_AND_OPERATIONS_GUIDE.md)**.

Most data-modeling walkthroughs below use the bundled **`live-pg-mysql-multi-db`** sample project spanning 3 live databases:
* **`pg-core`** (PostgreSQL DB 1) → `core.members`
* **`pg-billing`** (PostgreSQL DB 2) → `billing.invoices`, `billing.invoice_items`
* **`mysql-analytics`** (MySQL 8.4) → `sdg_analytics.member_events`, `sdg_analytics.event_tags`

---

## Table of Contents

1. [Signing In, SSO Modes & Role-Based Access Control (RBAC)](#1-signing-in-sso-modes--role-based-access-control-rbac)
2. [Workspace Layout, Resizable Sidebar & Navigation](#2-workspace-layout-resizable-sidebar--navigation)
3. [Data Sources & Cross-Database / Logical Key Mappings](#3-data-sources--cross-database--logical-key-mappings)
4. [Interactive Schema Map (ER Graph — Light & Dark Mode)](#4-interactive-schema-map-er-graph--light--dark-mode)
5. [Editing Table Settings, Column Rules & Generated Values](#5-editing-table-settings-column-rules--generated-values)
6. [Dynamic Dates, Distributions, Business Days & Conditional Rules](#6-dynamic-dates-distributions-business-days--conditional-rules)
7. [Built-in Presets vs. Custom Lookup CSVs (Including Mismatched Column Names)](#7-built-in-presets-vs-custom-lookup-csvs-including-mismatched-column-names)
8. [Parent Rollups (Cross-Table Totals)](#8-parent-rollups-cross-table-totals)
9. [SCD Type 2 (Effective-Dated History Chains)](#9-scd-type-2-effective-dated-history-chains)
10. [QA Scenarios (Guaranteed Test Personas)](#10-qa-scenarios-guaranteed-test-personas)
11. [Templates & Quality Gates](#11-templates--quality-gates)
12. [YAML & Ready-to-Copy CLI, CI/CD & Spring Boot 4 Snippets](#12-yaml--ready-to-copy-cli-cicd--spring-boot-4-snippets)
13. [Generate & Runs: Custom Slice, Connected Preview, Runs & Rollback](#13-generate--runs-custom-slice-connected-preview-runs--rollback)
14. [Copy & Mask (Migrate): 4-Step PII Anonymization & Separation of Duties](#14-copy--mask-migrate-4-step-pii-anonymization--separation-of-duties)
15. [Project Settings & Access, Version History & Concurrent Edit Guard](#15-project-settings--access-version-history--concurrent-edit-guard)
16. [Enterprise Admin Portal (Projects, DB Teams, Users, Audit & CI/CD Tokens)](#16-enterprise-admin-portal-projects-db-teams-users-audit--cicd-tokens)
17. [Quick-Start Commands & Standalone CLI Reference](#17-quick-start-commands--standalone-cli-reference)

---

## 1. Signing In, SSO Modes & Role-Based Access Control (RBAC)

SDG Studio supports three authentication modes configured by your administrator (`SDG_AUTH_MODE`):
* **`oidc` (Enterprise SSO — Production Recommended):** Server-side **Backend-for-Frontend (BFF)** OIDC login with **Microsoft Entra ID**, **Keycloak**, **Okta**, or **Google Workspace**. Sessions use `HttpOnly; SameSite=Lax` cookies with zero tokens stored in browser JavaScript, and Sign Out performs full **OIDC RP-Initiated Logout** (`end_session_endpoint`).
* **`dev` (Local Dev Role Switcher):** Switch between 5 demo personas (`APP_ADMIN`, `PROJECT_ADMIN`, `EDITOR`, `RUNNER`, `VIEWER`) right from the user menu—no external IdP needed.
* **`none` (Open Local Quickstart):** Immediate local single-user access with no sign-in gate.

![SDG Studio Enterprise OIDC Sign-In Gate](images/16-sso-signin-gate.png)

> **Where are passwords managed?** SDG Studio **never stores or creates passwords**. Authentication (passwords & MFA) always stays in your organization's Identity Provider (Entra ID / Keycloak / Okta), while project & team roles live in SDG's metadata database.

### Hierarchical Roles & Capability Matrix

Authorization is strictly **Capability-Based (PBAC)**: the server evaluates every request against fine-grained permissions (`Permission` enum) and sends your active capabilities (`myPermissions[]` + `globalPermissions[]`) to the UI.

| Role | Scope | What You Can Do | What Is Blocked |
|---|---|---|---|
| **`VIEWER`** | Per-project | Read schemas, ER graph, column rules, YAML, saved PII masking policies (read-only), previews, and run history. | Cannot edit rules/YAML/schemas, run Generate or Copy/Mask jobs, create projects, mint API tokens, or upload JDBC drivers. |
| **`RUNNER`** | Per-project | Everything in `VIEWER` + execute **Generate** and **Copy & Mask** runs, roll back runs, and mint `RUNNER` CI/CD API tokens. | Cannot edit schemas/rules/YAML, and **PII Separation of Duties** blocks disabling or weakening any saved PII mask (violations are rejected with `403` and logged to the Audit Trail). |
| **`EDITOR`** | Per-project | Everything in `RUNNER` + edit schemas, data sources, column rules, templates, YAML, PII masking policies, and restore revisions. | Cannot manage project members, rename/delete projects, or open the Admin Portal. |
| **`PROJECT_ADMIN`** | Per-project | Full ownership of assigned projects: add/remove Users & Teams (including appointing co-`PROJECT_ADMIN`s), rename/delete project, view Project Audit Log, and open the **Scoped Project Admin Portal**. | Cannot access other teams' projects, manage global Users / DB Teams, or upload server-wide JDBC drivers. |
| **`APP_ADMIN`** | Global platform | Full **Platform Admin Portal**: govern all projects, manage DB Teams (`sdg_teams`), promote/demote `APP_ADMIN` users, inspect Global Audit Log, upload JDBC drivers, and download DBA DDL scripts. | Last remaining `APP_ADMIN` cannot self-demote (lockout protection). |

### Read-Only `VIEWER` Experience
When signed in as a `VIEWER` (for example `auditor@sdg.local` in local Keycloak), SDG Studio displays a read-only banner, shows **only** projects explicitly granted in `sdg_project_memberships`, hides write/admin actions, and renders a dedicated **`Saved PII Masking Policy (Read-Only)`** summary on the Copy & Mask tab—with zero editable connection fields or execution buttons:

![Read-Only VIEWER PII Masking Policy View](images/21-viewer-readonly-pii.png)

---

## 2. Workspace Layout, Resizable Sidebar & Navigation

Open **SDG Studio** at `http://localhost:8080`. Switching the active project immediately scopes all data sources, ER diagrams, tables, templates, YAML, settings, and run history to that project.

### Top Navigation Bar
| Control | What It Does |
|---|---|
| **Project Dropdown** | Lists **only** the projects granted to you, grouped into **My Projects** and **Sample Projects**, with an inline role pill (`PROJECT_ADMIN`, `EDITOR`, `RUNNER`, `VIEWER`) beside each project so your exact access level is always clear. |
| **Version Pill (`v3`)** | Shows the current optimistic-locking revision number; click to open **Version History & Audit**. |
| **`⋯` Project Actions Menu** | Quick shortcuts for **Version History & Audit**, **Project Settings & Access**, **Export Project (`.zip`)**, **Import Project (`.zip`)**, and **Delete Project** (when permitted). |
| **Jump (`⌘K` / `Ctrl+K`)** | Command palette to jump instantly to any table, project, or section. |
| **Auto-Configure** | Analyzes column names, SQL types, `CHECK` constraints, and foreign keys to propose realistic rules without overwriting existing rules (requires `PROJECT_EDIT`). |
| **Drivers** | Shows bundled drivers (PostgreSQL, MySQL) and lets `APP_ADMIN` upload enterprise JDBC JARs (`jcc-*.jar` for DB2, `mssql-jdbc-*.jar` for SQL Server, `ojdbc*.jar` for Oracle) at runtime. |
| **+ New Project** | Create a new private project (you are automatically granted `PROJECT_ADMIN`). |
| **Admin** | Opens the **Platform Admin Portal** (`APP_ADMIN`) or **Scoped Project Admin Portal** (`PROJECT_ADMIN`). Hidden for `EDITOR`, `RUNNER`, and `VIEWER`. |
| **User Menu** | Shows your identity, active role badge, Dev Persona Switcher (in `dev` mode), Admin Portal / CI/CD API Tokens shortcuts, and **Sign Out**. |
| **Theme Toggle** | Switch between Light Mode and Dark Mode. |

### Resizable & Collapsible Left Sidebar
* **Drag to Resize:** Drag the vertical right edge of the sidebar (`220px`–`480px`)—saved automatically in `localStorage`.
* **Collapsible `PROJECT WORKSPACE`:** Click the header chevron to collapse the 7 workspace links into a compact active-view pill.
* **Collapsible `TABLES (N)` & Data Source Tree:** Click **`TABLES (N)`** to collapse the entire table list, or expand/collapse each data source (`PG-CORE`, `PG-BILLING`, `MYSQL-ANALYTICS`). Click **Scope** (visible to `EDITOR`+) on large 100–1,000+ table schemas to pick your team's core tables (`Proj` / `+FK` / `All`).

> **Manual Save & Revert Safety:** Rule edits stay staged in memory until you click **Save Table Rules** / **Save Policy**. Click **Revert** anytime to discard unsaved edits.

---

## 3. Data Sources & Cross-Database / Logical Key Mappings

A single project can model **one database** or **multiple heterogeneous databases** generated together with 100% matching cross-database keys.

![Data Sources and Cross-Database Logical Key Mappings](images/01-datasources.png)

### Connecting Schemas (Two Ways)
1. **Upload / Paste DDL:** Drop or paste `.sql` DDL files exported from DBeaver, DataGrip, Flyway, or Liquibase (supports DB2 z/OS & LUW, SQL Server, PostgreSQL, MySQL, Oracle).
2. **Connect Live DB / Auto-Profile:**
   * Enter a JDBC URL + credentials and click **Test Connection**.
   * Click **Discover Schemas**, then **Browse & Pick Specific Tables** for large schemas—click **Auto-Resolve Dependencies** to pull in required FK parents (and optionally child tables) automatically.
   * Click **Privacy-Safe Auto-Profile** to sample aggregate-only stats (min/max, null rates, distinct weights) without copying raw rows.

### Cross-DataSource & Logical Key Mappings (Example: `live-pg-mysql-multi-db`)
SQL databases cannot enforce `FOREIGN KEY` constraints across separate database servers—and many legacy DB2/SQL Server tables omit physical FKs. **Cross-DataSource & Logical Key Mappings** tell SDG how those tables relate so keys match 100%:

In `live-pg-mysql-multi-db`, three cross-DB mappings link all 3 databases:
1. `pg-billing::billing.invoices.member_no` → `pg-core::core.members.member_no`
2. `mysql-analytics::sdg_analytics.member_events.member_no` → `pg-core::core.members.member_no`
3. `mysql-analytics::sdg_analytics.member_events.invoice_no` → `pg-billing::billing.invoices.invoice_no`

**How to add one:** Click **+ Add Mapping**, pick the **Child Table & Column(s)** and **Parent Table & Column(s)**, and click Save (or drag a column handle in the **Schema Map**). SDG automatically generates parent tables first so every child key matches a real parent row.

---

## 4. Interactive Schema Map (ER Graph — Light & Dark Mode)

Click **Schema Map (ER Graph)** to visualize physical foreign keys (solid lines) alongside cross-database/logical mappings (dashed green lines).

![Interactive Multi-DB ER Schema Map (Light Mode)](images/02-er-schema-map.png)

* **Drag-to-Link Any Column (`SCHEMA_EDIT`):** Hover any column row and drag its left/right handle to another table's column handle to create a Logical / Cross-DB Mapping visually (with a **Swap Parent ↔ Child** toggle). Disabled automatically for read-only users.
* **Lineage Hover & Inspector:** Hover a table to highlight its upstream/downstream lineage; click a table card to inspect columns or jump straight to its rule editor.
* **Toolbar Controls:** Filter with **Focus table...**, switch **Horizontal / Vertical** layout, **Export SVG**, or **Reset Layout**.

Dark Mode styles the entire ER canvas, controls, and MiniMap natively:

![Interactive Multi-DB ER Schema Map (Dark Mode)](images/15-dark-mode-er-map.png)

---

## 5. Editing Table Settings, Column Rules & Generated Values

Click any table in the left sidebar—for example **`members`** under `PG-CORE`—to configure row counts, table population mode, and per-column rules.

![Table and Column Rules Editor for pg-core.members](images/03-table-rules-editor.png)

### Table Population Settings
* **How should SDG populate this table?**
  * `Generate synthetic rows` (`GENERATE`) — generate fresh synthetic rows using your rules.
  * `Skip table` (`SKIP`) — omit from inserts (e.g., trigger-populated audit tables).
  * `Use existing rows from live DB` (`EXISTING_DB`) — read existing keys from a live reference table so child FKs match live codes without inserting duplicates.
  * `Load static rows from CSV file` (`SEED_FILE`) — insert fixed reference rows from a CSV (e.g., `categories`).
* **Row Count Strategy:** Choose a **Fixed row count** (e.g., `100000` rows on `core.members`) or **Per parent record** (e.g., `1` to `3` `billing.invoices` per `core.members` row, with `Uniform` or `80/20 Skew (Zipf)` distribution).
* **Preview Sample Rows:** Click **Preview Sample Rows** (top-right of any table) at any time to see real generated output before saving or running a full job.

### Column Rule Types & Example Generated Values
Click **Edit Rule** on any column to choose from 13 built-in generators:

| Generator Type | When to Use It | Example Configuration | Example Output |
|---|---|---|---|
| **Auto (`AUTO`)** | Default smart inference from SQL type, length, `CHECK` constraints, and column name | `status CHECK (status IN ('ACTIVE','PENDING'))` | `ACTIVE`, `PENDING` |
| **Sequence (`SEQUENCE`)** | Deterministic counters or zero-padded numeric strings | Format `%09d`, Start `200000001` | `200000001`, `200000002` |
| **Pattern Mask (`PATTERN`)** | Fixed-format IDs (`#` digit, `?` upper, `a` lower, `*` alnum) | `INV-####-????` | `INV-4821-KQZR` |
| **Regex (`REGEX`)** | Custom structured codes | `[A-Z]{3}-[0-9]{6}` | `TXN-849201` |
| **Weighted Code Set (`CODE_SET`)** | Static business codes with realistic frequencies | `ACTIVE (75)`, `PENDING (15)`, `SUSPENDED (10)` | 75% `ACTIVE`, 15% `PENDING` |
| **Number / Date Range (`RANGE`)** | Bounded numbers or dates with distributions & Mon–Fri filter | `25..4500` (`LOG_NORMAL`) or `TODAY-6m..TODAY` | `148.50`, `2026-08-14` |
| **Relative Date (`RELATIVE_DATE`)** | Date anchored after another column on the same row | `+15..45d` after `invoice_date` | `due_date` always ≥ `invoice_date` |
| **Legacy Date (`LEGACY_DATE`)** | Mainframe / DB2 integer or string dates (`yyyyMMdd`) | `yyyyMMdd` as integer | `20260415` |
| **Faker (`FAKER`)** | Names, companies, IBAN, valid Luhn test cards, ABA routing, test SSN | `finance.luhnCard`, `company.name` | `4242...`, `Acme Corp` |
| **Conditional (`CONDITIONAL`)** | `If / Then / Else` business logic based on another column | If `status == 'OVERDUE'` → fee `25..150`, else `0` | Context-aware values |
| **Formula (`COMPUTED`)** | Sandboxed SpEL calculation across columns in the row | `#row['quantity'] * #row['unit_price']` | Exact line total |
| **Payload (`PAYLOAD`)** | Valid JSON/XML with row token interpolation | `{"status":"{{row.status}}","id":"{{uuid}}"}` | Valid JSON string |
| **Fixed Value (`CONSTANT`)** | Constant literal or dynamic date | `USD` or `TODAY-1d` | `USD` |

> **Automatic Protection:** `IDENTITY` / `BIGSERIAL` PKs, Foreign Keys (`MAPPED FK` / `MANAGED`), and DB-managed `COMPUTED` / `TEMPORAL` columns are automatically respected so inserts never violate constraints.

---

## 6. Dynamic Dates, Distributions, Business Days & Conditional Rules

Click **Edit Rule** on a date or numeric column to configure **Dynamic Date Expressions**, **Statistical Distributions**, and **Business Days Only**.

![Rule Editor Drawer with Dynamic Dates, Distributions, and Business Days](images/10-rule-drawer.png)

### Dynamic Date Expressions (Never Go Stale)
Instead of hardcoding dates that expire next year, use dynamic anchors + offsets:
* **Anchors:** `TODAY`, `CURRENT_DATE`, `NOW`, `START_OF_MONTH`, `END_OF_MONTH`, `START_OF_YEAR`, `END_OF_YEAR`
* **Offsets:** `d` (days), `w` (weeks), `m` (months), `y` (years), `h` (hours), `min` (minutes)
* **Examples:** `TODAY-1d` (yesterday), `TODAY-6m` (6 months ago), `START_OF_MONTH-3m`, `TODAY+30d`
* **CI Determinism:** Set an optional **Reference Date** (e.g. `2026-12-10`) under **Templates & Quality Gates** so `TODAY` resolves identically on every CI run.

### Distributions & Business Days
* **Numeric `RANGE`:** `UNIFORM` (flat), `NORMAL` (bell curve around mean/stdDev—ideal for salaries/ages), or `LOG_NORMAL` (right-skewed—many small invoices plus realistic high-value outliers).
* **Date `RANGE`:** `UNIFORM` or `RECENT_WEIGHTED` (heavier activity near the end date).
* **Business Days Only (`Mon–Fri`):** Keeps settlement, billing, and payroll dates off weekends.

### Visual Conditional Rules (`If / Then / Else`)
1. Pick **Conditional (`If / Then / Else`)** inside the rule drawer.
2. Pick **If Column** (e.g., `status`), operator (`==`, `!=`, `>`, `<`), and value (e.g., `CLOSED`) → click **Set IF**.
3. Set the **THEN** generator (e.g., `RANGE` `TODAY-30d..TODAY`) and **ELSE** generator (e.g., `Leave NULL`).

---

## 7. Built-in Presets vs. Custom Lookup CSVs (Including Mismatched Column Names)

Below the column table in any table editor, the first two tabs solve **multi-column consistency** (columns that must agree on every row):

### Tab 1: Built-in Presets (`PERSON_EMAIL` & `US_ADDRESS`)
* **`PERSON_EMAIL`:** Map `First Name`, `Last Name`, and `Email` → generates `Sarah`, `Connor`, and `sarah.connor42@example.test` together.
* **`US_ADDRESS`:** Map `Street (opt)`, `City`, `State`, and `ZIP` → generates matching US city/state/ZIP tuples like `Austin`, `TX`, `78701`.
* Click **+ Add Another Built-in Preset** if a single table has multiple addresses (e.g., billing + shipping) or multiple contacts.

### Tab 2: Custom Lookup CSVs (Your Own Correlated Columns)
Need correlated columns for **your own domain** (branches, insurance plans, ICD-10 diagnosis codes, product catalogs, GL accounts)? Click **Custom Lookup CSVs**.

![Lookup CSV Upload and Column Mapping Tab on pg-core.members](images/04-lookup-csv.png)

#### How Lookup CSV Mapping Works When Column Names Do NOT Match
Your CSV headers **never** need to match your database column names:

```csv
OfficeCity,RegionState,Postal,TrafficWeight
Chicago,IL,60601,50
Dallas,TX,75201,35
Seattle,WA,98101,15
```

1. Click **Upload Lookup CSV** and pick `offices.csv`. SDG automatically reads the header row (`OfficeCity`, `RegionState`, `Postal`, `TrafficWeight`).
2. Map each **DB Table Column** ← **CSV Header**: `city ← OfficeCity`, `state_code ← RegionState`, `zip_code ← Postal`.
3. *(Optional)* Select **`TrafficWeight`** as the **Weight Column** (so Chicago appears ~50% of the time, Dallas ~35%, Seattle ~15%).
4. Click **Add Lookup Group**, then **Save Table Rules**.

---

## 8. Parent Rollups (Cross-Table Totals)

Use **Parent Rollups** when a parent table holds a summary column that **must equal the exact aggregate of its child rows**—for example, making `billing.invoices.amount` equal the exact `SUM` of `billing.invoice_items.line_total`.

![Parent Rollups Tab on pg-billing.invoices](images/05-parent-rollups.png)

1. Open the **parent table** (`invoices` under `PG-BILLING`) → **Parent Rollups**.
2. Set **Parent Column:** `amount`, **Aggregate:** `SUM` *(or `COUNT`, `MIN`, `MAX`, `AVG`)*, **Child Table:** `pg-billing::billing.invoice_items`, **Child Column:** `line_total`.
3. Click **+ Add Rollup** and **Save Table Rules**. SDG automatically emits `UPDATE billing.invoices SET amount = <exact sum> WHERE invoice_id = ...` after inserting child rows.

---

## 9. SCD Type 2 (Effective-Dated History Chains)

Use **SCD Type 2** on history or Slowly Changing Dimension tables where one entity has multiple effective-dated versions over time with **zero date gaps and zero overlaps**.

![SCD Type 2 Effective-Date History Chain Tab](images/06-scd2.png)

Toggle **Enable SCD Type 2 effective-date chains** and configure **Entity Key Column**, **Effective Date**, **Expiration Date**, **Current Flag** (`Y`/`N`, `true`/`false`, or `1`/`0`), **History Start** (`TODAY-2y`), **Open End Date** (`9999-12-31`), and **Versions / Entity** (`2..4`).

---

## 10. QA Scenarios (Guaranteed Test Personas)

Random synthetic data might miss a critical edge case that your automated QA tests expect. **QA Scenarios** guarantee an exact number of specific test records in every run (e.g., 5 rows of `High-Value Overdue Invoice` with `status = OVERDUE` and `amount = 99999.99`), tracked by name in the Quality Report.

![QA Scenarios Tab on pg-billing.invoices](images/07-qa-scenarios.png)

---

## 11. Templates & Quality Gates

Click **Templates & Quality Gates** in the left sidebar to configure:
1. **Project Defaults & Datafaker Locale:** Locale (`en-US`, `en-GB`, `de-DE`, etc.), optional **Reference Date**, **Default Seed**, **Default Rows / Table**, and **Edge-Case Injection (%)**.
2. **Reusable Column Templates & Wildcard Patterns:** Define a rule once (e.g., `nine_digit_member`) and bind it via wildcards like `*_MEMBER_ID` across all tables.
3. **Quality-Gate Assertions (CI/CD Data Contracts):** Define automated post-run assertions (`Min Rows`, `Max Null %`, `Min Distinct`). `sdg-cli` exits with a non-zero status code if any assertion fails in CI/CD.

![Templates, Locale, and Quality-Gate Assertions](images/08-templates-quality-gates.png)

---

## 12. YAML & Ready-to-Copy CLI, CI/CD & Spring Boot 4 Snippets

Click **YAML & CI/CD** in the left sidebar to inspect or directly edit `sdg-project.yaml`—the single source of truth shared by the Web UI, CLI, CI pipelines, and Spring Boot integration tests.

![YAML Specification and Ready-to-Copy CLI, CI/CD & Spring Boot 4 Snippets](images/09-yaml-cicd.png)

Copy ready-to-run automation from the bottom snippet tabs: **CLI / Podman**, **GitHub Actions**, **GitLab CI**, and **Spring Boot 4 (`@SdgSeed`)**.

---

## 13. Generate & Runs: Custom Slice, Connected Preview, Runs & Rollback

Click **Generate & Runs** in the left sidebar to preview connected data, run full or sliced generations, inspect reports/files, and roll back Direct DB loads.

![Generate and Runs with Custom Slice Scope and Human-Readable Run History](images/11-generate-runs.png)

* **Inline Seed & Output Formats:** Override **Seed** and pick any combination of **SQL**, **CSV**, **JSON**, **NDJSON**, **Parquet**, and **Direct DB (JDBC)** (with per-datasource Test Connection, `APPEND` vs `CLEAN_AND_LOAD`, and Production Host Guard).
* **Custom Slice:** Switch `All Tables` → **`Custom Slice`** to generate just your target table(s) while SDG automatically includes required FK parents.
* **Preview Graph:** Inspect an instant in-memory parent → child slice before running a large job:

![Connected Multi-Table Preview Modal](images/12-connected-graph-preview.png)

* **Human-Readable Runs & Surgical Rollback:** Every run shows total rows, duration (`s` + `ms`), throughput (`rows/s`), FK verification, **Target Live DB Counts**, artifact downloads, and 1-click **Rollback** using the gzipped PK Run Manifest.

---

## 14. Copy & Mask (Migrate): 4-Step PII Anonymization & Separation of Duties

Click **Copy & Mask (Migrate)** in the left sidebar to stream real rows from a **Read-Only Source DB**, deterministically mask PII columns using keyed **HMAC-SHA256**, verify **0 PII leaks**, and write to a **Target Dev/QA DB** (or masked SQL/CSV/JSON/Parquet files).

### Step 1: Connections, FK Handling Strategy & High-Speed Parallel Engine
![Copy and Mask Step 1 — Connections, FK Mode, Scope, and Parallel Workers](images/13-copy-mask-step1.png)

* **Zero Saved Passwords:** Source/target credentials live in browser `sessionStorage` only—never persisted to YAML, DB, or logs.
* **3 Foreign Key Handling Modes:** **FK-Coherent Subset** (parent → child FK filtering), **Suspend Target FKs** (auto-disables & restores Target FKs in a guaranteed `finally` block), or **Ignore FKs** (copy selected tables directly).
* **High-Speed Virtual-Thread Engine:** Toggle **All rows** (chunked streaming), set **Batch Commit Size**, pick **1x / 2x / 4x / 8x Parallel Table Workers**, and apply optional sanitized SQL `WHERE` filters per table.

### Step 2: Per-Table PII Masking Policy
![Copy and Mask Step 2 — Per-Table PII Masking Policy](images/14-copy-mask-step2.png)

* Click **Auto-Detect PII Columns**, choose from 19 deterministic masking strategies (`FIRST_NAME`, `LAST_NAME`, `EMAIL`, `EMAIL_PRESERVE_DOMAIN`, `PHONE`, `SSN`, `CREDIT_CARD`, `DATE_SHIFT`, `NUMERIC_NOISE`, `HASH_PRESERVE_FORMAT`, `TEXT_REDACT`, `NULLIFY`, etc.), and click **Save Policy**.
* **PII Separation of Duties:** Once an `EDITOR` or `PROJECT_ADMIN` saves a PII masking policy, a `RUNNER` can execute migrations using that policy, **but cannot disable, remove, or weaken any saved PII mask**—attempting to do so is blocked with `403 Forbidden` and recorded as `PII_POLICY_VIOLATION_BLOCKED` in the audit trail.

### Steps 3 & 4: Dry-Run Preview & Live Audited Execution
* **Step 3:** Reads up to 5 real rows per table in read-only mode, applies HMAC-SHA256 masking in memory, verifies **`Zero PII Leak Verified`**, and checks Target tables/columns without writing a single row.
* **Step 4:** Streams asynchronously with live SSE progress, shows **Rows Copied**, **PII Values Masked**, **Throughput**, **0 Leaks Audit**, **Target Live DB Count**, surgical **Rollback Target DB**, and a ready-to-copy `sdg-cli copy-mask` command.

---

## 15. Project Settings & Access, Version History & Concurrent Edit Guard

Click **Settings & Access** in the left sidebar (or from the top `⋯` menu) to manage a project's lifecycle, team/user access, and audit trail:

![Project Settings and Access — Rename, Clone, Members, Role Matrix, and Audit](images/20-project-settings-access.png)

### Key Capabilities
* **Rename Project (`PROJECT_ADMIN` / `APP_ADMIN`):** Atomically renames the project across every metadata table (`sdg_projects`, files, revisions, memberships, runs, and API token scopes) inside a single transaction.
* **Clone Project (`PROJECT_CREATE`):** Creates a private copy of all YAML rules, DDLs, and Lookup CSVs with you as its `PROJECT_ADMIN`.
* **Project Members & Groups (`PROJECT_ADMIN` / `APP_ADMIN`):**
  * Grant access to an individual **User Email** (autocomplete from `sdg_users` or type any corporate SSO email—works even before their first login!) or to a **Team / Group** (live autocomplete from DB-managed `sdg_teams` or Entra/Keycloak groups).
  * Change roles inline via the Role dropdown, including appointing additional **co-`PROJECT_ADMIN`s**.
  * **Last-Admin Lockout Guard:** Non-`APP_ADMIN` users cannot remove or downgrade the final remaining `PROJECT_ADMIN` on a project.
* **Version History & Optimistic Locking (`v1`, `v2`, `v3`…):** Click the `vN` badge in the top bar to inspect immutable YAML revisions, compare who changed what, and 1-click **Restore** any prior revision (`REVISION_RESTORE`). If two teammates edit the same project concurrently, `ETag` / `If-Match` detects the stale save (`409 Conflict`) and lets you **Reload Latest** or **Overwrite Anyway**.
* **Danger Zone:** Permanently delete a project (unless globally locked via `SDG_ALLOW_PROJECT_DELETE=false`).

---

## 16. Enterprise Admin Portal (Projects, DB Teams, Users, Audit & CI/CD Tokens)

Click **`Admin`** in the top bar (visible to **`APP_ADMIN`** and **`PROJECT_ADMIN`**). The Admin Portal is engineered for **1,000+ users, 30+ teams, and 100+ projects** using **true SQL server-side pagination**, search/filtering, and **Right Slide-Over Inspector Drawers**—eliminating card/pill clutter.

### Platform Admin (`APP_ADMIN`) vs. Scoped Project Admin (`PROJECT_ADMIN`)
* **`APP_ADMIN`** sees **All Projects**, **Teams & Groups**, **Users & App Admins**, **Global Audit Log**, **CI/CD API Tokens**, and the **DBA DDL** offline SQL download menu.
* **`PROJECT_ADMIN`** sees a **Scoped Project Admin Portal** containing **only** the projects where they hold `PROJECT_ADMIN` (with a clear header note like `2 administered (3 accessible in top menu)`), **Project Audit Log**, and their own **CI/CD API Tokens**—no global Users tab, no global DB Teams tab, and no other teams' projects.

![Platform Admin Portal — All Projects, KPI Strip, DBA DDL, and Role Guide](images/17-admin-portal-projects.png)

### Tab 1: Projects + Slide-Over Project Access Inspector
* Search by project name, filter by SQL dialect, paginate cleanly, and view compact access summaries (`3 teams · 1 user`).
* Click any row or **`Access →`** to open the **Project Access Inspector** right drawer to grant/edit/revoke Team or User roles inline.
* Click **`Role Guide`** in the header anytime for a quick RBAC reference drawer, or **`DBA DDL`** (`APP_ADMIN`) to download offline dialect-specific metadata DDL scripts for DBA change tickets.

### Tab 2: DB-Managed Teams & Groups (`sdg_teams` + `sdg_team_members`)
Designed specifically for organizations whose OIDC Identity Provider (such as **Microsoft Entra ID**) only handles login (`oid`, `email`, `name`) and **does not emit security groups or app roles in the token**:

![Teams and Groups Tab with Internal DB Team Inspector Slide-Over Drawer](images/18-admin-portal-teams-drawer.png)

1. Click **`+ New Team`** to define reusable organizational teams once (e.g., `payments-devs`, `qa-runners`, `compliance-auditors`).
2. Click any team row to open the **Internal DB Team Inspector** right drawer:
   * **Members Tab:** Server-side searched & paginated member list—add or remove corporate SSO emails in one click.
   * **Assigned Projects Tab:** Shows every project bound to that team and its granted role (click any project to jump straight to its Access Inspector).
3. On authorization, SDG automatically unions **IdP token groups** (if present) **`∪` DB Team memberships** by verified email—so adding or removing a teammate in one place immediately updates access across every project bound to that team.

### Tab 3: Users & App Admins + Slide-Over User Access Inspector
Built for 1,000+ users with instant SQL search (`name` / `email`), status filter (`All` / `Global APP_ADMIN` / `With Project Access` / `No Projects`), and pagination:

![Users and App Admins Tab with User Access Inspector Slide-Over Drawer](images/19-admin-portal-user-drawer.png)

Click any user row or **`Inspect →`** to open the **User Access Inspector** right drawer (loaded on demand):
* Toggle **`Global APP_ADMIN Privilege`** (with self-demotion and last-admin lockout protection).
* View, add, or remove the user's **DB Team Memberships** directly from the drawer.
* Inspect the searchable **Effective Project Access** table showing every project the user can open, their highest effective role, and **where it came from** (`DIRECT` vs `TEAM:sdg-project-leads`).

### Tab 4: Audit Log (Server-Paginated Compliance Trail)
Search by actor, project, or action, filter by category (**Security & Denials**, **RBAC & Teams**, **Projects & Runs**), and review clean human-readable summaries of every save, restore, rename, delete, team change, role grant, and blocked PII violation.

### Tab 5: CI/CD API Tokens (`sdg_pat_...`)
Headless CI/CD pipelines (GitHub Actions, Jenkins, GitLab CI, nightly cron jobs) cannot complete browser SSO/MFA. Mint a least-privilege token scoped to a single project and capped at `RUNNER`:
* Plaintext secret (`sdg_pat_...`) is displayed **once** at creation and stored exclusively as a **SHA-256 hash** (verified in constant time).
* Authenticate headless API calls via `X-SDG-API-Key: sdg_pat_...` (or `Authorization: Bearer sdg_pat_...`) and revoke compromised tokens in one click.

---

## 17. Quick-Start Commands & Standalone CLI Reference

### Local Containers (Podman or Docker Compose)
```bash
# 1. Start SDG Studio (http://localhost:8080) with Dev Role Switcher + PostgreSQL 19 + MySQL 8.4
podman compose up -d --build

# 2. Start with Real Keycloak 26.8.2 OIDC SSO (http://localhost:8180, demo password: sdg123)
SDG_AUTH_MODE=oidc podman compose --profile auth up -d

# 3. Optional enterprise database profiles (SQL Server 2025 GA, IBM DB2 LUW)
podman compose --profile mssql up -d
podman compose --profile db2 up -d

# 4. Stop stack
podman compose --profile auth down
```

### Offline DBA Metadata DDL Export (No DB Connection Required)
```bash
# Export dialect-exact SQL for DBA change tickets (postgresql, mssql, db2, db2_zos, oracle, mysql)
java -jar sdg-server/target/sdg-server-0.1.0-SNAPSHOT.jar \
  --export-meta-ddl db2 --schema SDG_META --output sdg-meta-db2.sql
```

### Standalone CLI (`sdg-cli`)
```bash
# Validate rules against schema (non-zero exit code on errors)
java -jar sdg-cli/target/sdg-cli.jar validate \
  -p workspaces/live-pg-mysql-multi-db/sdg-project.yaml

# Generate deterministic SQL + CSV + Parquet
java -jar sdg-cli/target/sdg-cli.jar generate \
  -p workspaces/live-pg-mysql-multi-db/sdg-project.yaml \
  -f SQL,CSV,PARQUET -o ./output/ci-run --seed 20260601

# Scheduled Copy & Mask migration with 4x parallel Virtual-Thread workers
java -jar sdg-cli/target/sdg-cli.jar copy-mask \
  -p workspaces/ecommerce-postgres/sdg-project.yaml \
  --source-url "jdbc:postgresql://staging:5432/appdb" \
  --source-user "$SDG_SRC_USER" --source-password "$SDG_SRC_PASS" \
  --target-url "jdbc:postgresql://qa:5432/appdb" \
  --target-user "$SDG_TGT_USER" --target-password "$SDG_TGT_PASS" \
  --fk-mode FK_COHERENT --max-rows 0 --parallelism 4 -f JDBC,SQL
```

For full production deployment instructions, Entra ID / Keycloak / Okta configuration, DBA-governed database mode, every `SDG_*` environment variable, and architecture diagrams, continue to the **[Application Setup & Operations Guide](SETUP_AND_OPERATIONS_GUIDE.md)**.
