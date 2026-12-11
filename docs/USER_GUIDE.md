# Synthetic Data Generator (SDG Studio) — Complete User Guide

Welcome to **SDG Studio**, an open-source (**Apache License 2.0**) synthetic test data generation and PII anonymization platform for enterprise relational databases (**IBM DB2 LUW / z/OS**, **Microsoft SQL Server**, **PostgreSQL**, **MySQL**, and **Oracle**).

Most walkthroughs in this guide use the bundled **`live-pg-mysql-multi-db`** sample workspace—a realistic 3-database project spanning:
* **`pg-core`** (PostgreSQL DB 1) → `core.members`
* **`pg-billing`** (PostgreSQL DB 2) → `billing.invoices`, `billing.invoice_items`
* **`mysql-analytics`** (MySQL 8.4) → `sdg_analytics.member_events`, `sdg_analytics.event_tags`

---

## Table of Contents

1. [Workspace Layout, Resizable Sidebar & Navigation](#1-workspace-layout-resizable-sidebar--navigation)
2. [Data Sources & Cross-Database / Logical Key Mappings](#2-data-sources--cross-database--logical-key-mappings)
3. [Interactive Schema Map (ER Graph — Light & Dark Mode)](#3-interactive-schema-map-er-graph--light--dark-mode)
4. [Editing Table Settings, Column Rules & Generated Values](#4-editing-table-settings-column-rules--generated-values)
5. [Dynamic Dates, Distributions, Business Days & Conditional Rules](#5-dynamic-dates-distributions-business-days--conditional-rules)
6. [Built-in Presets vs. Custom Lookup CSVs (Including Mismatched Column Names)](#6-built-in-presets-vs-custom-lookup-csvs-including-mismatched-column-names)
7. [Parent Rollups (Cross-Table Totals)](#7-parent-rollups-cross-table-totals)
8. [SCD Type 2 (Effective-Dated History Chains)](#8-scd-type-2-effective-dated-history-chains)
9. [QA Scenarios (Guaranteed Test Personas)](#9-qa-scenarios-guaranteed-test-personas)
10. [Templates & Quality Gates](#10-templates--quality-gates)
11. [YAML & Ready-to-Copy CLI, CI/CD & Spring Boot 4 Snippets](#11-yaml--ready-to-copy-cli-cicd--spring-boot-4-snippets)
12. [Generate & Runs: Custom Slice, Connected Preview, Runs & Rollback](#12-generate--runs-custom-slice-connected-preview-runs--rollback)
13. [Copy & Mask (Migrate): 4-Step PII Anonymization Workflow](#13-copy--mask-migrate-4-step-pii-anonymization-workflow)
14. [Running With & Without Containers + CLI Reference](#14-running-with--without-containers--cli-reference)

---

## 1. Workspace Layout, Resizable Sidebar & Navigation

Open **SDG Studio** at `http://localhost:8080`. Every project is self-contained: switching the active project immediately scopes all data sources, ER diagrams, tables, templates, YAML, and run history to that project.

### Top Navigation Bar
| Control | What It Does |
|---|---|
| **Project Dropdown** | Switch between **My Projects** and **Sample Projects**. |
| **`⋯` Project Actions Menu** | **Export Project (`.zip`)**, **Import Project (`.zip`)**, or **Delete Project** (can be locked down via `SDG_ALLOW_PROJECT_DELETE=false`). |
| **Jump (`⌘K` / `Ctrl+K`)** | Quick command palette to jump straight to any table, project, or action. |
| **Auto-Configure** | Analyzes column names, SQL types, `CHECK` constraints, and foreign keys to propose realistic rules without overwriting rules you already set. |
| **Drivers** | Shows bundled drivers (PostgreSQL, MySQL) and lets you upload enterprise JDBC JARs (`jcc-*.jar` for DB2, `mssql-jdbc-*.jar` for SQL Server, `ojdbc*.jar` for Oracle) at runtime. |
| **+ New Project** | Create a new project from DDLs or a live database connection. |
| **Theme Toggle** | Switch between Light Mode and Dark Mode. |

### Resizable & Collapsible Left Sidebar
* **Drag to Resize:** Drag the vertical border along the right edge of the left sidebar (`220px`–`480px`) to give long table names more room or expand the ER Graph canvas. Your width is saved automatically.
* **Collapsible `PROJECT WORKSPACE`:** Click the `PROJECT WORKSPACE` header to collapse the 6 workspace links (showing a compact active-view pill like `ER MAP`) so large table trees get the full vertical height.
* **Collapsible Data Source Tree & `Scope`:** Under **`PROJECT TABLES`**, each data source (`PG-CORE`, `PG-BILLING`, `MYSQL-ANALYTICS`) expands/collapses cleanly. Click **Scope** when working with massive 100–1,000+ table schemas to pick just your team's core tables (and toggle `Proj` / `+FK` / `All` anytime).

> **Manual Save & Revert Safety:** Changes stay staged in memory until you click **Save Table Rules** / **Save Policy**. Click **Revert** at any time to discard unsaved edits.

---

## 2. Data Sources & Cross-Database / Logical Key Mappings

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

**How to add one:** Click **+ Add Mapping**, pick the **Child Table & Column(s)** and **Parent Table & Column(s)**, and click Save (or simply drag a column handle in the **Schema Map**!). SDG automatically generates parent tables first so every child key matches a real parent row.

---

## 3. Interactive Schema Map (ER Graph — Light & Dark Mode)

Click **Schema Map (ER Graph)** to visualize physical foreign keys (solid lines) alongside cross-database/logical mappings (dashed green lines).

![Interactive Multi-DB ER Schema Map (Light Mode)](images/02-er-schema-map.png)

* **Drag-to-Link Any Column:** Hover any column row and drag its left/right dot to another table's column dot to create a Logical / Cross-DB Mapping visually (with a **Swap Parent ↔ Child** toggle).
* **Lineage Hover & Inspector:** Hover a table to highlight its upstream/downstream lineage; click a table card to inspect columns or jump straight to its rule editor.
* **Toolbar Controls:** Filter with **Focus table...**, switch **Horizontal / Vertical** layout, **Export SVG**, or **Reset Layout**.

Dark Mode styles the entire ER canvas, controls, and MiniMap natively:

![Interactive Multi-DB ER Schema Map (Dark Mode)](images/15-dark-mode-er-map.png)

---

## 4. Editing Table Settings, Column Rules & Generated Values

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

## 5. Dynamic Dates, Distributions, Business Days & Conditional Rules

Click **Edit Rule** on a date or numeric column (such as `created_date` or `enrolled_date`) to use **Dynamic Date Expressions**, **Statistical Distributions**, and **Business Days Only**.

![Rule Editor Drawer with Dynamic Dates, Distributions, and Business Days](images/10-rule-drawer.png)

### Dynamic Date Expressions (Never Go Stale!)
Instead of hardcoding dates that expire next year, use dynamic anchors + offsets:
* **Anchors:** `TODAY`, `CURRENT_DATE`, `NOW`, `START_OF_MONTH`, `END_OF_MONTH`, `START_OF_YEAR`, `END_OF_YEAR`
* **Offsets:** `d` (days), `w` (weeks), `m` (months), `y` (years), `h` (hours), `min` (minutes)
* **Examples:** `TODAY-1d` (yesterday), `TODAY-6m` (6 months ago), `START_OF_MONTH-3m`, `TODAY+30d`
* **CI Determinism:** Set an optional **Reference Date** (e.g. `2026-12-10`) under **Templates & Quality Gates** so `TODAY` resolves identically every time CI runs.

### Distributions & Business Days
* **Numeric `RANGE`:** `UNIFORM` (flat), `NORMAL` (bell curve around mean/stdDev—great for salaries/ages), or `LOG_NORMAL` (right-skewed—many small invoices plus realistic high-value outliers).
* **Date `RANGE`:** `UNIFORM` or `RECENT_WEIGHTED` (heavier activity near the end date).
* **Business Days Only (`Mon–Fri`):** Keeps settlement, billing, and payroll dates off weekends.

### Visual Conditional Rules (`If / Then / Else`)
Pick **Conditional (`If / Then / Else`)** inside the rule drawer:
1. Pick **If Column** (e.g., `status`), operator (`==`, `!=`, `>`, `<`), and value (e.g., `CLOSED`) → click **Set IF**.
2. Set the **THEN** generator (e.g., `RANGE` `TODAY-30d..TODAY`) and **ELSE** generator (e.g., `Leave NULL`).

---

## 6. Built-in Presets vs. Custom Lookup CSVs (Including Mismatched Column Names)

Below the column table in any table editor, the first two tabs solve **multi-column consistency** (columns that must agree with each other on every row):

### Tab 1: Built-in Presets (`PERSON_EMAIL` & `US_ADDRESS`)
Use **Built-in Presets** for SDG's two built-in smart generators:
* **`PERSON_EMAIL`:** Map `First Name`, `Last Name`, and `Email` → generates `Sarah`, `Connor`, and `sarah.connor42@example.test` together.
* **`US_ADDRESS`:** Map `Street (opt)`, `City`, `State`, and `ZIP` → generates matching US city/state/ZIP tuples like `Austin`, `TX`, `78701` (never `Austin, NY 90210`).
* Click **+ Add Another Built-in Preset** only if a single table has multiple addresses (e.g., billing + shipping) or multiple contacts.

### Tab 2: Custom Lookup CSVs (Your Own Correlated Columns!)
Need correlated columns for **your own domain** (branches, insurance plans, ICD-10 diagnosis codes, product catalogs, GL accounts)? Click **Custom Lookup CSVs** (or **Use Custom Lookup CSVs →**).

![Lookup CSV Upload and Column Mapping Tab on pg-core.members](images/04-lookup-csv.png)

#### How Lookup CSV Mapping Works When Column Names Do NOT Match
Your CSV headers **never** need to match your database column names!

**Concrete Example:** Suppose on `core.members` you want `city`, `state_code`, and `zip_code` (or custom branch/plan columns) to come from your company's real office list, saved as `offices.csv` with totally different header names:

```csv
OfficeCity,RegionState,Postal,TrafficWeight
Chicago,IL,60601,50
Dallas,TX,75201,35
Seattle,WA,98101,15
```

**Step-by-Step:**
1. Click **Upload Lookup CSV** and pick `offices.csv`. SDG saves it inside the workspace and **automatically reads the header row** (`OfficeCity`, `RegionState`, `Postal`, `TrafficWeight`).
2. Add column pairs mapping each **DB Table Column** → **CSV Header**:
   * DB Column `city` ← CSV Header `OfficeCity`
   * DB Column `state_code` ← CSV Header `RegionState`
   * DB Column `zip_code` ← CSV Header `Postal`
3. *(Optional)* Select **`TrafficWeight`** as the **Weight Column** (so Chicago appears ~50% of the time, Dallas ~35%, Seattle ~15%).
4. Click **Add Lookup Group**, then **Save Table Rules**.

**What happens when you generate:**
* For every row, SDG picks **one complete row** from `offices.csv` and fills all mapped DB columns together (automatically coercing numbers/dates to the DB column's type and trimming to max length if needed).
* Any CSV column you did not map is ignored; any DB column you did not map keeps using its normal column rule.

---

## 7. Parent Rollups (Cross-Table Totals)

Use **Parent Rollups** when a parent table holds a summary column that **must equal the exact aggregate of its child rows**—for example, making `billing.invoices.amount` equal the exact `SUM` of `billing.invoice_items.line_total`.

![Parent Rollups Tab on pg-billing.invoices](images/05-parent-rollups.png)

**Step-by-Step Example (`pg-billing::billing.invoices`):**
1. Open the **parent table** (`invoices` under `PG-BILLING`) and click the **Parent Rollups** tab.
2. Fill in the 4 fields:
   * **Parent Column:** `amount`
   * **Aggregate:** `SUM` *(also supports `COUNT`, `MIN`, `MAX`, `AVG`)*
   * **Child Table:** `pg-billing::billing.invoice_items`
   * **Child Column:** `line_total` *(or `unit_price`)*
3. Click **+ Add Rollup** and **Save Table Rules**.

**Result:** SDG generates each `invoice` and its `1–3` `invoice_items`, sums each invoice's exact child values, and automatically emits `UPDATE billing.invoices SET amount = <exact sum> WHERE invoice_id = ...`—so financial totals reconcile to the penny!

---

## 8. SCD Type 2 (Effective-Dated History Chains)

Use **SCD Type 2** on history or Slowly Changing Dimension tables where one business entity has multiple effective-dated versions over time with **zero date gaps and zero overlaps**.

![SCD Type 2 Effective-Date History Chain Tab](images/06-scd2.png)

**Step-by-Step Example:**
Suppose you have a `member_plan_history` table with `(history_id, member_no, eff_date, exp_date, is_current, plan_tier)`:
1. Open the **SCD Type 2** tab and toggle **Enable SCD Type 2 effective-date chains**.
2. Configure:
   * **Entity Key Column:** `member_no` *(stays identical across every version of the same entity)*
   * **Effective Date Column:** `eff_date`
   * **Expiration Date Column:** `exp_date`
   * **Current Flag Column:** `is_current` (`Current = Y`, `Historical = N` — also supports `BOOLEAN` or `1`/`0`)
   * **History Start:** `TODAY-2y`, **Open End Date:** `9999-12-31`, **Versions / Entity:** `2` to `4`
3. Click **Save Table Rules**.

**Example Generated Output:**
```text
history_id | member_no | eff_date   | exp_date   | is_current | plan_tier
1          | 200000001 | 2024-03-10 | 2025-01-19 | N          | BASIC
2          | 200000001 | 2025-01-20 | 2025-11-04 | N          | PRO
3          | 200000001 | 2025-11-05 | 9999-12-31 | Y          | ENT
```
Notice every prior version's `exp_date + 1 day == next eff_date`, and only the final row has `9999-12-31` and `Y`.

---

## 9. QA Scenarios (Guaranteed Test Personas)

Random synthetic data might miss a critical edge case that your automated QA tests expect. **QA Scenarios** guarantee an exact number of specific test records in every run.

![QA Scenarios Tab on pg-billing.invoices](images/07-qa-scenarios.png)

**Step-by-Step Example (`pg-billing::billing.invoices`):**
1. Open the **QA Scenarios** tab.
2. Enter:
   * **Scenario Name:** `High-Value Overdue Invoice`
   * **Row Count:** `5`
   * **Column Overrides:** `status` = `OVERDUE` (Constant), `amount` = `99999.99` (Constant)
3. Click **Add Scenario** and **Save Table Rules**.

**Result:** Every generation run is **guaranteed** to produce 5 rows matching `High-Value Overdue Invoice` (tracked by name in the Quality Report!) alongside your regular synthetic population.

---

## 10. Templates & Quality Gates

Click **Templates & Quality Gates** in the left sidebar to configure project-wide defaults, reusable column templates, and automated CI quality assertions.

![Templates, Locale, and Quality-Gate Assertions](images/08-templates-quality-gates.png)

### 1. Project Defaults & Datafaker Locale
Set the project's **Datafaker Locale** (`en-US`, `en-GB`, `de-DE`, `fr-FR`, etc.), optional **Reference Date** (pins `TODAY` for deterministic CI runs), **Default Seed**, **Default Rows / Table**, and **Edge-Case Injection (%)** (injects boundary strings like `O'Brien`, max-length strings, leap days, and min/max numbers to test escaping and field sizing).

### 2. Reusable Column Templates (Define Once, Reuse Everywhere)
In `live-pg-mysql-multi-db`, the template **`nine_digit_member`** (`SEQUENCE %09d from 200000001`) is defined once here and applied on `core.members.member_no`.
* You can also add a **Column Name Pattern** wildcard (e.g., `*_MEMBER_ID` → `nine_digit_member`) so every matching column across all 30+ tables automatically inherits that template without manual setup!

### 3. Quality-Gate Assertions (CI/CD Data Contracts)
Define automated checks evaluated at the end of every run—for example:
* **Assertion Name:** `Billing invoices minimum volume`
* **Table:** `pg-billing::billing.invoices`, **Min Rows:** `50`, **Column:** `amount`, **Max Null %:** `0`, **Min Distinct:** `10`

Results show `PASS` / `FAIL` in the Quality Report, and `sdg-cli` exits with a non-zero code if any assertion fails in CI/CD.

---

## 11. YAML & Ready-to-Copy CLI, CI/CD & Spring Boot 4 Snippets

Click **YAML & CI/CD** in the left sidebar to inspect or directly edit `sdg-project.yaml`—the single source of truth shared by the Web UI, CLI, CI pipelines, and Spring Boot integration tests.

![YAML Specification and Ready-to-Copy CLI, CI/CD & Spring Boot 4 Snippets](images/09-yaml-cicd.png)

Switch between the 4 snippet tabs at the bottom to copy ready-to-run automation:
* **CLI / Podman:** Run `sdg-cli validate` and `sdg-cli generate` headless from your terminal or cron jobs.
* **GitHub Actions / GitLab CI:** Drop straight into `.github/workflows/` or `.gitlab-ci.yml` to validate schema rules and seed CI test databases on every Pull Request.
* **Spring Boot 4 (`@SdgSeed`):** Add `dev.sdg:sdg-spring-boot-starter` and annotate any JUnit 5 `@SpringBootTest` method with `@SdgSeed(project = "classpath:sdg/.../sdg-project.yaml", seed = 20260601L, rollbackAfter = true)` to seed deterministic data before the test and surgically roll it back afterward.

---

## 12. Generate & Runs: Custom Slice, Connected Preview, Runs & Rollback

Click **Generate & Runs** in the left sidebar to preview connected data, run full or sliced generations, inspect reports/files, and roll back Direct DB loads.

![Generate and Runs with Custom Slice Scope and Human-Readable Run History](images/11-generate-runs.png)

### Key Features
1. **Inline Seed & Output Formats:** Override the **Seed** inline and pick any combination of **SQL Script**, **CSV**, **JSON**, **NDJSON**, **Parquet**, and **Direct DB (JDBC)** (with per-datasource Test Connection, `APPEND` vs `CLEAN_AND_LOAD`, and Production Host Guard).
2. **Custom Slice (Generate Just a Subset!):**
   * Switch `All Tables` → **`Custom Slice`** and pick just the target table(s) you're testing (e.g., `billing.invoice_items`).
   * SDG **automatically includes every required FK parent** (`billing.invoices` + `core.members`) so foreign keys never fail, while skipping unrelated tables. Toggle **Also include dependent child tables** if you want children too.
3. **Preview Graph (Connected Multi-Table Preview):**
   * Click **Preview Graph** before launching a big run to inspect an instant in-memory parent → child slice and verify PK/FK alignment across all tables:

![Connected Multi-Table Preview Modal](images/12-connected-graph-preview.png)

4. **Human-Readable Runs, Downloads & Surgical Rollback:**
   * The **Project Runs** list clearly distinguishes **`Copy & Mask #9`** (teal shield + masked count) from **`Synthetic Generate #7`** (indigo play icon), with a 1-click copyable readable Run ID pill (`run-yyyyMMdd-HHmmss-xxxx` / `mask-yyyyMMdd-HHmmss-xxxx`) in the detail header.
   * **Quality Report:** Shows total rows, duration (`s` + `ms`), throughput (`rows/s`), FK integrity, assertion results, and **Target Live DB Counts** (`SELECT COUNT(*)` after Direct DB loads).
   * **Downloads:** **Inspect** any SQL/CSV/JSON artifact directly in the browser or click **Download All (.zip)**.
   * **Rollback:** Every Direct DB load records a gzipped PK **Run Manifest**—click **Rollback** to surgically delete *only* the rows inserted by that run in reverse FK order without touching other data.

---

## 13. Copy & Mask (Migrate): 4-Step PII Anonymization Workflow

Click **Copy & Mask (Migrate)** in the left sidebar to stream real rows from a **Read-Only Source DB**, deterministically mask PII columns using keyed **HMAC-SHA256**, verify **0 PII leaks**, and write to a **Target Dev/QA DB** (or masked SQL/CSV/JSON/Parquet files).

### Step 1: Connections, FK Handling Strategy & High-Speed Parallel Engine
![Copy and Mask Step 1 — Connections, FK Mode, Scope, and Parallel Workers](images/13-copy-mask-step1.png)

* **Zero Saved Passwords:** Source/target credentials live in browser `sessionStorage` only—never written to YAML or logs.
* **3 Foreign Key Handling Modes:**
  * **FK-Coherent Subset (Recommended):** Orders parent → child, pulls required parent tables, and filters child rows so 100% of copied FKs match copied parent PKs.
  * **Suspend Target FKs:** Copies *only* the exact tables you selected; automatically disables Target DB FKs (`NOCHECK CONSTRAINT ALL`, `FOREIGN_KEY_CHECKS=0`, `NOT ENFORCED`, `session_replication_role='replica'`) and restores them in a guaranteed `finally` block.
  * **Ignore FKs:** Copies *only* your selected tables without altering Target constraints—ideal for standalone dumps or unenforced FKs.
* **High-Speed Engine:** Toggle **All rows** (unlimited streaming with `setFetchSize(1000)`), tune **Batch Commit Size**, pick **1x / 2x / 4x / 8x Parallel Table Workers** (Java 25 Virtual Threads), and add optional SQL-injection-sanitized `WHERE` filters per table.

### Step 2: Per-Table PII Masking Policy
![Copy and Mask Step 2 — Per-Table PII Masking Policy](images/14-copy-mask-step2.png)

* Defaults to **`In Scope`** tables matching your Step 1 selection (showing an `FK Parent` badge for auto-included parents in FK-Coherent mode).
* Click **Auto-Detect PII Columns** to scan columns in scope, toggle individual columns on/off, or pick from 19 deterministic masking strategies (`FIRST_NAME`, `LAST_NAME`, `EMAIL`, `EMAIL_PRESERVE_DOMAIN`, `PHONE`, `SSN`, `CREDIT_CARD`, `DATE_SHIFT`, `NUMERIC_NOISE`, `HASH_PRESERVE_FORMAT`, `TEXT_REDACT`, `NULLIFY`, etc.).
* Click **Save Policy** to persist your masking rules, FK mode, and table filters to `sdg-project.yaml` (without passwords).

### Steps 3 & 4: Dry-Run Preview & Live Audited Execution
* **Step 3 (Dry-Run Preview):** Reads up to 5 real rows per table in read-only mode, applies your HMAC-SHA256 policy in memory, verifies **`Zero PII Leak Verified`**, previews planned FK DDL statements, and checks Target table/column existence—without writing a single row.
* **Step 4 (Run & Audit):** Streams asynchronously with live SSE progress, shows **Rows Copied**, **PII Values Masked**, **Throughput (`rows/s`)**, **0 Leaks Audit**, **Target Live DB Count**, inline **Artifact Inspect/Download**, surgical **Rollback Target DB**, and a ready-to-copy `sdg-cli copy-mask` command for scheduled refreshes!

---

## 14. Running With & Without Containers + CLI Reference

### With Containers (Podman or Docker Compose)
```bash
# Start SDG Studio (http://localhost:8080) + Demo PostgreSQL & MySQL
podman compose up -d --build

# Optional enterprise database profiles
podman compose --profile mssql up -d
podman compose --profile db2 up -d

# Stop stack
podman compose down
```

### Without Containers (Local Java 25 + Maven 3.9+ + Node 26 LTS)
```bash
# Build UI and copy into sdg-server static bundle
cd sdg-ui && npm install && npm run build && cd ..
rm -rf sdg-server/src/main/resources/static
cp -R sdg-ui/dist sdg-server/src/main/resources/static

# Package and run SDG Studio on http://localhost:8080
mvn -B package
java -jar sdg-server/target/sdg-server-0.1.0-SNAPSHOT.jar
```

### Standalone CLI (Generate & Copy-and-Mask)
```bash
# Validate rules against schema (non-zero exit code on errors)
java -jar sdg-cli/target/sdg-cli.jar validate \
  -p workspaces/live-pg-mysql-multi-db/sdg-project.yaml

# Generate deterministic SQL + CSV + Parquet
java -jar sdg-cli/target/sdg-cli.jar generate \
  -p workspaces/live-pg-mysql-multi-db/sdg-project.yaml \
  -f SQL,CSV,PARQUET -o ./output/ci-run --seed 20260601

# Scheduled Copy & Mask migration with 4x parallel workers
java -jar sdg-cli/target/sdg-cli.jar copy-mask \
  -p workspaces/ecommerce-postgres/sdg-project.yaml \
  --source-url "jdbc:postgresql://staging:5432/appdb" \
  --source-user "$SDG_SRC_USER" --source-password "$SDG_SRC_PASS" \
  --target-url "jdbc:postgresql://qa:5432/appdb" \
  --target-user "$SDG_TGT_USER" --target-password "$SDG_TGT_PASS" \
  --fk-mode FK_COHERENT --max-rows 0 --parallelism 4 -f JDBC,SQL
```
