# Synthetic Data Generator (SDG Studio) — Complete User Guide

Welcome to **SDG Studio**, an open-source (Apache License 2.0) synthetic test data generation and PII anonymization platform for enterprise relational databases (**IBM DB2 LUW / z/OS**, **Microsoft SQL Server**, **PostgreSQL**, **MySQL**, and **Oracle**).

---

## Table of Contents

1. [Getting Started & Workspace Navigation](#1-getting-started--workspace-navigation)
2. [Data Sources, Live Introspection & 1,000+ Table Scope Picker](#2-data-sources-live-introspection--1000-table-scope-picker)
3. [Cross-Database & Logical Key Mappings](#3-cross-database--logical-key-mappings)
4. [Interactive Schema Map (ER Graph)](#4-interactive-schema-map-er-graph)
5. [Table Settings & Column Rules Engine](#5-table-settings--column-rules-engine)
6. [Dynamic Date Expressions, Distributions & Business Days](#6-dynamic-date-expressions-distributions--business-days)
7. [Visual Conditional Rules (`If / Then / Else`) & Formulas](#7-visual-conditional-rules-if--then--else--formulas)
8. [Correlated Groups, Lookup CSVs, SCD Type 2, Parent Rollups & QA Scenarios](#8-correlated-groups-lookup-csvs-scd-type-2-parent-rollups--qa-scenarios)
9. [Templates, Quality-Gate Assertions, YAML & CI/CD](#9-templates-quality-gate-assertions-yaml--cicd)
10. [Connected Multi-Table Preview](#10-connected-multi-table-preview)
11. [Copy & Mask (PII Anonymization)](#11-copy--mask-pii-anonymization)
12. [Running Generation, Table Subsets, Post-Load DB Verification & Rollback](#12-running-generation-table-subsets-post-load-db-verification--rollback)
13. [Running With & Without Containers + CLI Reference](#13-running-with--without-containers--cli-reference)

---

## 1. Getting Started & Workspace Navigation

Open **SDG Studio** at `http://localhost:8080`. Everything in SDG Studio is organized around **Projects (Workspaces)** stored as Git-friendly folders under `./workspaces/<project-name>/` containing `sdg-project.yaml`, DDLs/snapshots, and optional seed/lookup CSVs.

### Top Navigation Bar Controls
| Control | What It Does |
|---|---|
| **Project Dropdown** | Switch between projects — all tabs, tables, ER graphs, and run history strictly reflect the selected project. |
| **Delete Project (Trash Icon)** | Removes the current workspace (can be locked down for non-admins via `SDG_ALLOW_PROJECT_DELETE=false`). |
| **Jump (`⌘K` / `Ctrl+K`)** | Command palette for jumping directly to any table, column, or view across large schemas. |
| **Auto-Configure Rules** | One-click **Smart Rule Suggester** that inspects column names, SQL types, `CHECK` constraints, and naming patterns (PascalCase & `SNAKE_CASE`) to propose realistic patterns, correlated person/address groups, and date rules. |
| **Drivers** | Shows built-in JDBC drivers (PostgreSQL, MySQL) and lets you upload proprietary enterprise JDBC JARs (`jcc-*.jar` for IBM DB2, `mssql-jdbc-*.jar` for SQL Server, `ojdbc*.jar` for Oracle) without rebuilding the server. |
| **Export / Import ZIP** | Download an entire workspace (YAML + DDLs + CSVs) as a portable `.zip`, or import a teammate's `.zip` into a new workspace. |
| **+ New Project** | Create a new project from scratch (upload DDLs or connect directly to a live database). |
| **Theme Toggle** | Switch between crisp Light and Dark modes. |

> **Manual Save & Revert Safety:** Rule edits are staged in memory until you click **Save Table Rules** (or **Save** in YAML). You can click **Revert** at any time to discard unsaved edits cleanly.

---

## 2. Data Sources, Live Introspection & 1,000+ Table Scope Picker

A single SDG project can contain **one database** or **multiple databases** across different engines (for example, **IBM DB2 LUW** + **Microsoft SQL Server**, or **PostgreSQL** + **MySQL**).

![Data Sources and Cross-DB Mappings](images/01-datasources.png)

### Connecting Schemas (Two Ways)
1. **Upload / Paste DDL:** Upload `.sql` DDL exports from DBeaver, DataGrip, or Flyway/Liquibase. SDG automatically parses DB2 z/OS & LUW (`GENERATED ALWAYS AS IDENTITY`, `SYSTEM_TIME` temporal columns, `CCSID EBCDIC`, `IN TABLESPACE`), SQL Server (`IDENTITY`, `PERSISTED` computed columns, `PERIOD FOR SYSTEM_TIME`), PostgreSQL (`BIGSERIAL`, `ENUM`, `CHECK`), MySQL, and Oracle.
2. **Connect Live DB / Auto-Profile:**
   - Enter a JDBC URL, username, and password, then click **Test Connection** to verify reachability.
   - Click **Discover Schemas** to list schemas in the live database.
   - **1,000+ Table Scope Picker:** For massive enterprise schemas containing hundreds or thousands of tables, click **Browse & Pick Specific Tables** to search/select just the 10–30 tables your team needs. Click **Auto-Resolve Dependencies** (with an optional **Include Child Tables** toggle) to trace live database foreign keys and automatically pull in every required parent table (and optionally dependent children) — SDG then introspects **only those selected tables** in seconds.
   - **Privacy-Safe Auto-Profiler (Optional):** Enable **Auto-Profile** to collect aggregate-only statistics (min/max, null rates, string lengths, low-cardinality code weights) from live Dev/QA tables without copying a single PII row.
   - **Schema Drift Detection:** Re-introspecting a live DB compares the new metadata against the saved snapshot and alerts you to added, removed, or type-changed columns while preserving existing rules on untouched columns.

---

## 3. Cross-Database & Logical Key Mappings

Real enterprise architectures often join tables across separate databases (e.g., a SQL Server `sales.Contracts.ContractNo` referencing a DB2 `CORP.PROJECTS.PROJECT_CODE`), or have legacy tables without formal database `FOREIGN KEY` constraints.

In **Data Sources & Mappings → Cross-DataSource & Logical Key Mappings**:
- Click **+ Add Mapping**, pick the **Child Table & Column(s)** and **Parent Table & Column(s)** (even across two different DB engines).
- SDG automatically sorts the parent table ahead of the child table during generation and guarantees **100% matching key values** across both databases.
- You can also create these links visually by dragging handles directly in the **Schema Map (ER Graph)**!

---

## 4. Interactive Schema Map (ER Graph)

Click **Schema Map (ER Graph)** in the left sidebar to explore and edit relationships visually.

![Interactive ER Schema Map](images/02-er-schema-map.png)

### What You Can Do on the Schema Map
- **Color-Coded Data Sources:** Each database gets a distinct color pill (e.g., blue for `DB2-CORP`, teal for `MSSQL-SALES`).
- **Solid vs. Dashed Edges:** Solid lines represent real database `FOREIGN KEY` constraints; dashed green lines represent Cross-DB or Logical Key Mappings.
- **Drag-to-Link Any Column:** Every column displays left/right connection handles. Drag from any column dot on one table card to a column dot on another card to open the **Create Logical / Cross-DB Mapping** dialog (with automatic PK parent detection and a **Swap Parent ↔ Child** button).
- **Expandable Cards & Lineage Focus:** Cards show the top 10 columns by default with a **+N more columns — click to expand** toggle. Hover any card to highlight its upstream/downstream lineage, use **Focus table...** to search and zoom to a table, switch between **Horizontal / Vertical** layouts, **Reset Layout**, or **Export SVG** for architecture docs.
- **Click Any Card** to jump straight into that table's rule editor.

---

## 5. Table Settings & Column Rules Engine

Click any table under **PROJECT TABLES** in the left sidebar to configure how SDG populates that table and each of its columns.

![Table and Column Rules Editor](images/03-table-rules-editor.png)

### Table Population Settings
- **How should SDG populate this table?**
  - `Generate synthetic rows` (`GENERATE`): Synthesize rows using your rules.
  - `Skip table` (`SKIP`): Do not insert rows (useful for trigger-populated audit tables).
  - `Use existing rows from live DB` (`EXISTING_DB`): Read real primary/lookup keys from an existing DB table so child tables reference real live reference codes without inserting duplicates.
  - `Load static rows from CSV file` (`SEED_FILE`): Load reference rows directly from an uploaded CSV file.
- **Row Count Strategy:**
  - **Fixed row count** (e.g., `25` rows), OR
  - **Per parent record** (e.g., `1` to `5` child rows per parent record, with `Uniform` or `80/20 Skew (Zipf)` parent distribution so power-users/top accounts get more child records).
- **Preview Sample Rows:** Click **Preview Sample Rows** at the top right to see an instant live sample of generated rows for this table before saving.

### Built-In Constraint Intelligence
SDG automatically inspects every column and protects database invariants:
- **DB-Managed (`COMPUTED` / `TEMPORAL`)** columns (e.g., DB2 `GENERATED ALWAYS` computed columns, SQL Server `PERSISTED` / `SYSTEM_TIME` columns) are locked as `DB MANAGED` and excluded from `INSERT`s automatically.
- **Foreign Keys** are marked `MANAGED` and automatically inherit valid parent keys (including composite FKs and multi-hop identity remapping during live DB inserts).
- **SQL `CHECK` Constraints & `ENUM`s** (such as `SALARY > 30000 AND SALARY < 500000`, `STATUS IN ('ACTIVE','CLOSED')`, or two-column checks like `TERM_DATE IS NULL OR TERM_DATE >= HIRE_DATE`) are parsed and satisfied automatically (`AUTO CHECK`).

### Supported Column Rule Types
Click **Edit Rule** on any column to open the slide-over rule drawer and pick from 13 generators:

| Generator Type | Best For | Example |
|---|---|---|
| **Auto (Smart Inference)** | Default — respects SQL type, length, `CHECK` bounds, and smart name heuristics | Auto-fills `DECIMAL(12,2)`, `CHAR(2)`, `CHECK` ranges |
| **Pattern Mask** (`PATTERN`) | Fixed-format IDs & codes (`#` digit, `?` upper, `@` lower, `*` alnum) | `#########` (9-digit numeric string), `CUST-#####`, `ACC-####-????` |
| **Regular Expression** (`REGEX`) | Complex structured strings | `[A-Z]{3}-[0-9]{6}` |
| **Sequence** (`SEQUENCE`) | Deterministic formatted counters (`start`, `step`, `printf` format) | `%09d` starting at `100001` |
| **Random String** (`STRING`) | Bounded length + charset (`NUMERIC`, `ALPHA`, `UPPERCASE`, `ALPHANUMERIC`) | 6–12 numeric characters |
| **Weighted Code Set** (`CODE_SET`) | Static reference codes & status enums with custom percentages | `ACTIVE (70%)`, `PENDING (20%)`, `CLOSED (10%)` |
| **Number or Date Range** (`RANGE`) | Numeric intervals or dates with distributions & business-day filtering | `100..5000` (`LOG_NORMAL`), `TODAY-5m..TODAY-1d` |
| **Relative Date** (`RELATIVE_DATE`) | Dates anchored after another column on the same row | `+1..30` business days after `HIRE_DATE` |
| **Legacy Date** (`LEGACY_DATE`) | Mainframe / DB2 integer or string dates (`yyyyMMdd`, `yyyyDDD`, `yyMMdd`) | `20261210` |
| **Faker Provider** (`FAKER`) | Realistic domain data via Datafaker 3 (names, companies, IBAN, Luhn cards, test SSN/EIN) | `finance.luhnCard`, `id.testSsn`, `company.name` |
| **Conditional (`If / Then / Else`)** | Branching logic based on another column's value in the same row | If `EMP_STATUS == 'TERMINATED'` → date, else `NULL` |
| **Formula (SpEL Expression)** (`COMPUTED`) | Cross-column math or string formatting | `#row['QUANTITY'] * #row['UNIT_PRICE']` |
| **Structured Payload** (`PAYLOAD`) | Valid JSON or XML documents with row-variable interpolation | `{"orderId":"${ORDER_NO}","channel":"WEB"}` |
| **Fixed Value** (`CONSTANT`) | Constant literal or dynamic date expression | `USD`, `TODAY-1d` |

You can also set a **Null Rate (%)** on any nullable column or attach a reusable **Column Template**.

---

## 6. Dynamic Date Expressions, Distributions & Business Days

When configuring any `RANGE`, `RELATIVE_DATE`, `LEGACY_DATE`, or `CONSTANT` date/timestamp column, SDG supports both fixed ISO dates and **Dynamic Date Expressions** with live resolved previews and one-click preset pills.

![Dynamic Date Expressions, Distributions, and Business Days](images/04-rule-drawer-dates-dist.png)

### Dynamic Date Expression Syntax
- **Anchors:** `TODAY`, `CURRENT_DATE`, `NOW`, `CURRENT_TIMESTAMP`, `START_OF_MONTH`, `END_OF_MONTH`, `START_OF_YEAR`, `END_OF_YEAR`
- **Offsets (chainable):** `+/-N` with units `d` (days), `w` (weeks), `m` / `mo` (months), `y` (years), `h` (hours), `min` (minutes)
- **Examples:**
  - `TODAY-1d` or `CURRENT_DATE - 1` → yesterday
  - `TODAY-5m` → 5 months ago
  - `START_OF_MONTH-3m` → first day of the month 3 months back
  - `TODAY+90d` → 90 days in the future
  - `NOW-24h` → 24 hours ago (for `TIMESTAMP` columns)
- **Deterministic CI Pinning:** Set an optional project-level `referenceDate` (e.g., `2026-12-10`) in **Templates & Quality Gates** so dynamic expressions stay 100% reproducible in CI pipelines regardless of when tests run.

### Realistic Statistical Distributions & Business Days
- **Numeric Distributions (`RANGE`):**
  - `UNIFORM` — flat across `[min, max]`
  - `NORMAL` (Bell Curve) — clustered around an optional `mean` and `stdDev` (great for ages, salaries, test scores)
  - `LOG_NORMAL` (Right-Skewed) — many small values plus a realistic long tail of large values (great for order amounts, claim totals, latencies)
- **Date Distributions (`RANGE`):**
  - `UNIFORM` — spread evenly across the window
  - `RECENT_WEIGHTED` — skews heavily toward the most recent dates in the range (mimics real growing production activity)
- **Business Days Only (`Mon–Fri`):** Toggle **Business days only (Mon–Fri)** on `RANGE`, `RELATIVE_DATE`, or `LEGACY_DATE` columns so generated settlement dates, payroll dates, or trade dates never land on Saturday or Sunday.

---

## 7. Visual Conditional Rules (`If / Then / Else`) & Formulas

Select **Conditional (If / Then / Else)** inside any column's rule drawer to build business-logic rules without hand-writing SpEL syntax.

![Visual Conditional If-Then-Else Rule Builder](images/05-rule-drawer-conditional.png)

### How It Works
1. Use the **Quick Condition Builder** to pick **If Column**, operator (`==`, `!=`, `>`, `>=`, `<`, `<=`), and **Value**, then click **Set IF** (or edit the SpEL expression directly, e.g., `#row['EMP_STATUS'] == 'TERMINATED'`).
2. Configure **THEN (When Condition is True)** — choose `Leave NULL`, `Fixed Value`, `Pattern`, `Number/Date Range`, `Relative Date`, `Weighted Code Set`, `Faker`, or `Formula`.
3. Configure **ELSE (When Condition is False)** with its own independent generator.

Example use cases:
- Populate `CLOSED_DATE` only when `STATUS == 'CLOSED'`, otherwise leave `NULL`.
- Give `VIP` tier customers a `20–30%` discount range, and `STANDARD` customers `0–5%`.
- Generate a `DENIAL_REASON_CODE` only when `CLAIM_STATUS == 'DENIED'`.

---

## 8. Correlated Groups, Lookup CSVs, SCD Type 2, Parent Rollups & QA Scenarios

Below the column table in any table editor, five tabs unlock multi-column and relational realism:

![SCD Type 2, Correlated Groups, Lookup CSVs, Parent Rollups, and QA Scenarios](images/06-scd2-and-lookup.png)

### 1. Correlated Groups (`PERSON_EMAIL`, `US_ADDRESS`)
- **`PERSON_EMAIL`**: Generates `FIRST_NAME`, `LAST_NAME`, and `EMAIL` together so `Keneth Gerhold` gets `keneth.gerhold@...` (randomized per row from Datafaker, never hardcoded).
- **`US_ADDRESS`**: Generates internally consistent `CITY`, `STATE_CODE`, and `ZIP_CODE` tuples.

### 2. Correlated Custom Lookup CSVs
- Upload any custom domain CSV (e.g., `icd10_codes.csv`, `branches_regions.csv`, `insurance_plans.csv`).
- SDG reads the CSV headers automatically and lets you map multiple table columns to CSV columns (plus an optional **Weight Column** for frequency control).
- For every generated row, SDG picks **one CSV row** so all mapped columns stay 100% consistent (e.g., `PLAN_CODE`, `PLAN_NAME`, and `COPAY_AMT` always match).

### 3. SCD Type 2 (Effective-Date History Chains)
- Toggle **Enable SCD Type 2** to generate Slowly Changing Dimension Type 2 history tables.
- Pick the **Entity Key Column** (shared across versions of the same entity), **Effective Date Column**, **Expiration Date Column**, optional **Current Flag Column** (`Y`/`N`), **Open End Date** (`9999-12-31`), **History Start Date** (supports `TODAY-2y`), and **Min/Max Versions per Entity**.
- SDG generates contiguous, non-overlapping date ranges where each prior version ends exactly 1 day before the next version begins (`exp_date + 1 day == next_eff_date`), and the final version carries `9999-12-31` + current flag `Y`.

### 4. Parent Rollups
- Automatically reconcile parent summary columns from generated child rows (`SUM`, `COUNT`, `MIN`, `MAX`, `AVG`) — including multi-level grandchild rollups (e.g., `sales_orders.total_amount = SUM(order_lines.line_total)`).

### 5. QA Scenarios (Named Edge-Case Personas)
- Inject guaranteed counts of specific test personas into any run (e.g., `5` rows of `"High-Value Overdue Invoice"` with `STATUS = 'OVERDUE'` and `AMOUNT = 99999.99`) so QA suites always find their target test cases deterministically.

---

## 9. Templates, Quality-Gate Assertions, YAML & CI/CD

### Templates & Quality Gates
Navigate to **Templates & Quality Gates** in the left sidebar to manage workspace-wide settings:
- **Global Settings:** Default `seed`, `locale` (e.g., `en-US`, `en-GB`, `de-DE`), optional `referenceDate` for reproducible dynamic dates, `edgeCaseRate` (boundary value injection), and `chunkCommitSize`.
- **Reusable Column Templates:** Define a rule once (e.g., `us_ssn`, `member_code_9d`) and apply it to individual columns or automatically match column names via regex patterns (`templateColumnPatterns`).
- **Quality-Gate Assertions:** Define post-generation invariants per table/column (`minRows`, `maxRows`, `maxNullRate`, `minDistinct`). Every run evaluates all assertions and surfaces `PASS`/`FAIL` badges in the Quality Report (and returns a non-zero exit code in CLI CI runs if any assertion fails).

### YAML & CI/CD
Navigate to **YAML & CI/CD** to view or directly edit the complete `sdg-project.yaml` source of truth and copy ready-to-run automation snippets:

![YAML Configuration and CI/CD Snippets](images/07-yaml-cicd.png)

- Edit YAML directly with validation and **Save** / **Revert** controls — ideal for Git pull-request workflows where teams version `sdg-project.yaml` alongside application code.
- Switch between **CLI / Podman**, **GitHub Actions**, **GitLab CI**, and **Spring Boot 4 (`@SdgSeed`)** tabs to copy ready-to-paste pipeline or JUnit 5 integration snippets.

---

## 10. Connected Multi-Table Preview

Before running a large generation or loading a database, open **Generate & Runs** and click **Preview Graph** to inspect a lightweight, FK-consistent slice across your entire connected schema (or active table subset).

![Connected Multi-Table Preview Modal](images/08-connected-graph-preview.png)

- Tables appear in exact **topological parent → child generation order** (`#1`, `#2`, `#3`, ...).
- Immediately verify that parent primary keys (e.g., `CORP.DEPARTMENTS.DEPT_ID`) match child foreign keys (`CORP.EMPLOYEES.DEPT_ID`), self-referencing `MANAGER_ID`s are valid, and cross-DB mappings align.
- Toggle between **3**, **4**, or **8 rows/table** and click **Regenerate** at any time.

---

## 11. Copy & Mask (PII Anonymization)

Need realistic data derived from an existing staging or pre-production database without exposing sensitive customer PII? Open **Generate & Runs** and click **Copy & Mask (PII)**.

![Copy and Mask PII Anonymizer Modal](images/09-copy-and-mask-pii.png)

### How Copy & Mask Works
1. **Source Database (Read-Only):** Pick the source data source (for multi-DB projects), enter the source JDBC URL & read-only credentials, set **Max Rows per Table**, and choose a **Deterministic Mask Seed**.
2. **Automatic PII Detection & Strategy Review:**
   - SDG automatically scans every column in the project and pre-selects PII columns (`FIRST_NAME`, `LAST_NAME`, `FULL_NAME`, `EMAIL`, `PHONE`, `SSN`, `ADDRESS`, `CITY`, `ZIP`, `COMPANY`, `CREDIT_CARD`, `TEXT_REDACT`).
   - Uncheck any column you want kept intact, change any masking strategy, or add additional custom columns (including `ACCOUNT_CODE` or `HASH_PRESERVE_FORMAT`).
   - **Cross-Table Deterministic Consistency:** Masking uses salted SHA-256 + Datafaker so the same original value (e.g., `alice@corp.com`) maps to the exact same masked value across every table and database — keeping joins and lookup references 100% valid while preserving `NULL`s and column max lengths.
3. **Anonymized Output:** Export masked datasets to **SQL Script**, **CSV**, **JSON**, **NDJSON**, **Parquet**, and/or load directly into a target **Dev/QA database (JDBC)** (`APPEND` or `CLEAN_AND_LOAD`). The resulting anonymized run appears immediately in **Project Runs** so you can inspect or download the masked files.

---

## 12. Running Generation, Table Subsets, Post-Load DB Verification & Rollback

Open **Generate & Runs** to launch full or scoped data generation runs and inspect results.

![Generate and Runs with Quality Report and Post-Load DB Verification](images/10-generate-runs-postload.png)

### Launching a Run
1. **Deterministic Seed:** Keep the default seed for identical reproducible datasets across teammates/CI, or override it for fresh values.
2. **Output Formats:** Select one or more formats simultaneously:
   - `SQL Script` (dialect-accurate per data source — includes `SET IDENTITY_INSERT ON/OFF` for SQL Server, `RESTART WITH` / `GENERATED BY DEFAULT` for DB2, `OVERRIDING SYSTEM VALUE` for PostgreSQL)
   - `CSV` (FastCSV), `JSON`, `NDJSON`, `Parquet` (pure Java NIO)
   - `Direct DB (JDBC)` — displays per-datasource connection cards with **Test Connection**, **Copy credentials to all**, `APPEND` vs `CLEAN_AND_LOAD` write mode, and **Production Host Guard** protection.
3. **Table Subset Slice (Optional):** Switch from `All Tables` to `Table Subset Slice` to generate only specific target tables. SDG automatically pulls in every required FK parent table (and optionally child tables if you toggle **Also include dependent child tables**).
4. Click **Run Generator** and watch live SSE streaming progress.

### Inspecting Runs, Live DB Verification & Surgical Rollback
- **Quality Report Tab:** Shows total rows, duration, rows/sec throughput, `100% Pass` FK integrity, Quality-Gate assertion results, per-table row breakdown, and — for Direct DB runs — the **Post-Load DB Verification** banner and **Live DB Count** column queried directly via `SELECT COUNT(*)` against each target database.
- **Downloads Tab:** Preview any generated SQL/CSV/JSON/NDJSON file right inside the browser (**Inspect**), download individual files, or click **Download All (.zip)**.
- **Rollback Tab:** Every Direct DB run records a gzipped primary-key **Run Manifest**. Click **Rollback This Run** (or **Rollback All Databases** for multi-DB runs) to surgically delete **only** the synthetic rows inserted by that specific run in reverse foreign-key order (safely nulling self-referencing FKs first) without touching teammates' data.

---

## 13. Running With & Without Containers + CLI Reference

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

### Standalone CLI (Local & CI/CD)
```bash
# Validate rules against schema (non-zero exit code on errors)
java -jar sdg-cli/target/sdg-cli.jar validate \
  -p workspaces/live-db2-mssql-enterprise/sdg-project.yaml

# Generate deterministic SQL + CSV + Parquet
java -jar sdg-cli/target/sdg-cli.jar generate \
  -p workspaces/live-db2-mssql-enterprise/sdg-project.yaml \
  -f SQL,CSV,PARQUET -o ./output/ci-run --seed 42
```

### Spring Boot 4 Integration Testing (`sdg-spring-boot-starter`)
```java
@SpringBootTest
@SdgSeed(project = "classpath:sdg/sdg-project.yaml", seed = 42, rollbackAfter = true)
class OrderServiceIntegrationTest {
    @Test
    void processesGeneratedOrders() {
        // Database is seeded before the test and surgically rolled back afterward
    }
}
```
