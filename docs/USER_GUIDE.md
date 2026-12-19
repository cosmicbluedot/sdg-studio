# SDG Studio — Complete User Guide & End-to-End Walkthrough

Welcome to **SDG Studio**, an open-source (**Apache License 2.0**) enterprise synthetic test data generation, statistical modeling, data vending, and PII anonymization platform for relational databases (**IBM DB2 z/OS & LUW**, **Microsoft SQL Server 2025/2022**, **PostgreSQL 19+**, **MySQL 8.4 LTS**, and **Oracle**).

> Looking for installation, environment variables, Microsoft Entra ID / Keycloak / Okta SSO setup, DBA-governed database mode (`--export-meta-ddl`), observability, multi-replica scale, or Kubernetes deployment? See the companion **[Application Setup, Configuration & Operations Guide](SETUP_AND_OPERATIONS_GUIDE.md)**.

---

## How This Guide Is Organized

This guide walks step by step through **every screen, rule engine, statistical model, masking policy, API, SDK, and CLI command** in SDG Studio using its bundled sample projects:

* **Section 1 — Signing In, Navigation & Workspace Ergonomics:** OIDC BFF SSO / Dev Personas / Open mode, clean 8-item sidebar, History API deep links, `⌘K` Command Palette, 25-step Undo (`⌘Z`), pre-save **Review diff**, and optimistic-locking conflict resolution.
* **Section 2 (Part I) — Building 100%-Legal Business Data (`enterprise-invariants`):** Follow a 9-table B2B SaaS Subscriptions, Cost-Center Billing & Payment Fulfillment platform through all **12 Business Rule patterns**, **32 contextual `(i)` scenario popovers**, live **Rule Conflict Detection & Auto-Fix**, completed **Quality Reports (`6/6 PASS`)**, and integrity-hashed **PII Compliance Attestation Certificates**.
* **Section 3 (Part II) — Multi-Database Federation, Statistical Modeling & Zero-PII Profiling (`live-pg-mysql-multi-db` & `banking-db2-zos`):** Connect **3 live heterogeneous databases** (`pg-core`, `pg-billing`, `mysql-analytics`), run **Zero-PII Statistical Profiling** (with Differential Privacy ε and *k*-anonymity) and **Auto-PII Classification**, inspect the Interactive ER Graph (Light & Dark), master all **15 Column Generators**, **8 Numeric Distributions**, **Seasonal Date Patterns**, **Copulas (Gaussian & Student-*t*)**, **AR(1) Time-Series Drift**, **CPTs**, **Lookup CSVs**, **Parent Rollups**, **SCD Type 2**, **QA Scenarios**, **Connected Preview**, **Native Bulk Loaders**, and **Surgical Rollback**.
* **Section 4 (Part III) — Templates, Platform Integrations, Copy & Mask, Smart Subsetting, FPE, RBAC & CLI:** Master **Templates & Quality Gates**, **CodeMirror 6 YAML**, **Data Vending API & TTL Pools**, **HMAC-SHA256 Webhooks**, **Version History**, **OpenAPI 3.1 & SDKs (`@sdg-studio/sdk`, `sdg-studio-client`, `@SdgSeed`/`@SdgVend`)**, **4-Step Copy & Mask** with **Smart Relational Subsetting** & **Format-Preserving Encryption (FPE)**, **Settings & JDBC Drivers**, **RBAC & Read-Only `VIEWER`**, **Enterprise Admin Portal**, and all **15 `sdg` CLI commands**.

### Bundled Sample Projects (`examples/`)

Six ready-to-explore sample projects seed automatically on first boot when the workspace store is empty:

| Project | Dialect(s) | Tables | Key Features Demonstrated |
|---|---|---|---|
| **`enterprise-invariants`** | `POSTGRESQL` | 9 | Self-ref org tree, conditional child counts, step-by-step lifecycle, exact 100% splits, partial unique keys, `#fk` cross-parent date bounds, XOR payment rails, row checks, regulatory check-digit IDs, 6 verified invariants |
| **`live-pg-mysql-multi-db`** | `POSTGRESQL` (×2) + `MYSQL` 8.4 | 5 | Live 3-database federation (`pg-core`, `pg-billing`, `mysql-analytics`), 3 cross-DB logical key mappings, correlated `US_ADDRESS` / `PERSON_EMAIL`, relative dates, computed totals |
| **`banking-db2-zos`** | `DB2_ZOS` | 4 | DB2 z/OS DDL (`GENERATED ALWAYS AS IDENTITY`, `SYSTEM_TIME` temporal columns), `LEGACY_DATE` (`yyyyMMdd`), reusable templates, `delinquent_vip` QA scenario, JSON `PAYLOAD`, `SKIP` audit table, 3% edge-case injection |
| **`ecommerce-postgres`** | `POSTGRESQL` | 4 | `SEED_FILE` (`categories.csv`), filtered FKs (`status IN ['ACTIVE']`), polymorphic FKs (`CUSTOMER`/`ORDER`), computed line totals, Data Vending scenarios |
| **`enterprise-multi-db`** | `DB2_ZOS` + `SQL_SERVER` | 3 | Composite 2-column cross-database logical FK (`[TenantId, MemberId]`) bridging IBM DB2 z/OS and Microsoft SQL Server |
| **`orders-sqlserver`** | `SQL_SERVER` | 3 | Raw multi-schema SQL Server DDL (`GO`, `IDENTITY`, `PERSISTED` computed `LineTotal`, `CHECK`, `UNIQUE`) ready for 1-click **Auto-Configure** |

---

## Table of Contents

1. [Signing In, Navigation, Routing & Global Ergonomics](#1-signing-in-navigation-routing--global-ergonomics)
2. [PART I — Real-World Scenario: Building 100%-Legal Business Data (`enterprise-invariants`)](#2-part-i--real-world-scenario-building-100-legal-business-data-enterprise-invariants)
   * [2.1 The Scenario & Why Naive Random Data Fails](#21-the-scenario--why-naive-random-data-fails)
   * [2.2 Starting in Schema (`Data Sources & Tables`)](#22-starting-in-schema-data-sources--tables)
   * [2.3 Rules Command Center, All 12 Patterns, `(i)` Scenario Popovers & Live Conflict Auto-Fix](#23-rules-command-center-all-12-patterns-i-scenario-popovers--live-conflict-auto-fix)
   * [2.4 Rule 1 — Org Chart / Tree Depth Limit (`organizations`)](#24-rule-1--org-chart--tree-depth-limit-organizations)
   * [2.5 Rule 2 — Child Row Count (By Parent) (`workspace_seats`)](#25-rule-2--child-row-count-by-parent-workspace_seats)
   * [2.6 Rule 3 — Step-by-Step History & Live Rule Preview (`subscription_events`)](#26-rule-3--step-by-step-history--live-rule-preview-subscription_events)
   * [2.7 Rule 4 — Add Up to an Exact Total & Double-Entry Balance (`cost_allocations`)](#27-rule-4--add-up-to-an-exact-total--double-entry-balance-cost_allocations)
   * [2.8 Rule 5 — Multi-Parent Junction Tables & No Duplicate Values (`entitlements`)](#28-rule-5--multi-parent-junction-tables--no-duplicate-values-entitlements)
   * [2.9 Rules 6 & 7 — Fill Only One Column (Either / Or), Row Must Pass a Check & Regulatory Checksums (`settlements`)](#29-rules-6--7--fill-only-one-column-either--or-row-must-pass-a-check--regulatory-checksums-settlements)
   * [2.10 Advanced Constructive Engines — Same-Owner Tenant Scope, Branching Workflows & No Double-Booking](#210-advanced-constructive-engines--same-owner-tenant-scope-branching-workflows--no-double-booking)
   * [2.11 Running the Generator, Proving 0 Violations & Downloading Compliance Attestations](#211-running-the-generator-proving-0-violations--downloading-compliance-attestations)
   * [2.12 Business Rules Design Playbook, Industry Cookbook & Scale Architecture](#212-business-rules-design-playbook-industry-cookbook--scale-architecture)
3. [PART II — Multi-Database Federation, Statistical Modeling & Zero-PII Profiling](#3-part-ii--multi-database-federation-statistical-modeling--zero-pii-profiling)
   * [3.1 Multi-Database Data Sources, Scope, Schema Drift Auto-Heal & Cross-DB Mappings](#31-multi-database-data-sources-scope-schema-drift-auto-heal--cross-db-mappings)
   * [3.2 Zero-PII Statistical Profiler (DP ε & *k*-Anonymity) and Auto-PII Scan](#32-zero-pii-statistical-profiler-dp-ε--k-anonymity-and-auto-pii-scan)
   * [3.3 Interactive ER Graph (Light & Dark Mode) & Drag-to-Link](#33-interactive-er-graph-light--dark-mode--drag-to-link)
   * [3.4 Table Editor, Population Modes, 7 Top-Level Tabs & All 15 Column Generators](#34-table-editor-population-modes-7-top-level-tabs--all-15-column-generators)
   * [3.5 Column Rule Drawer: Curves, What-If Stress Overlays, Dynamic Dates, Weighted Mix & Extra Checks](#35-column-rule-drawer-curves-what-if-stress-overlays-dynamic-dates-weighted-mix--extra-checks)
   * [3.6 Multivariate Statistical Rules (Copulas, AR(1) Drift, Null Groups, CPTs) & Fidelity Telemetry](#36-multivariate-statistical-rules-copulas-ar1-drift-null-groups-cpts--fidelity-telemetry)
   * [3.7 Built-in Presets & Custom Lookup CSVs (Mismatched Column Names)](#37-built-in-presets--custom-lookup-csvs-mismatched-column-names)
   * [3.8 Parent Rollups (Financial Totals, Filtered `FIRST`/`LAST` & 3-Level Cascades)](#38-parent-rollups-financial-totals-filtered-firstlast--3-level-cascades)
   * [3.9 SCD Type 2 (Effective-Dated History Chains)](#39-scd-type-2-effective-dated-history-chains)
   * [3.10 QA Scenarios (Guaranteed Test Personas)](#310-qa-scenarios-guaranteed-test-personas)
   * [3.11 Connected Multi-Table Preview, Native Bulk Loaders, Direct DB Load & Surgical Rollback](#311-connected-multi-table-preview-native-bulk-loaders-direct-db-load--surgical-rollback)
4. [PART III — Templates, Integrations, Copy & Mask, Subsetting, FPE, RBAC & CLI](#4-part-iii--templates-integrations-copy--mask-subsetting-fpe-rbac--cli)
   * [4.1 Templates, Regulatory Checksums & Quality Gates](#41-templates-regulatory-checksums--quality-gates)
   * [4.2 Integrate: CodeMirror 6 YAML, CI/CD, Data Vending API, Webhooks, Version History & OpenAPI 3.1](#42-integrate-codemirror-6-yaml-cicd-data-vending-api-webhooks-version-history--openapi-31)
   * [4.3 Migrate (Copy & Mask): 4-Step PII Anonymization, Smart Relational Subsetting & FPE Sandbox](#43-migrate-copy--mask-4-step-pii-anonymization-smart-relational-subsetting--fpe-sandbox)
   * [4.4 Settings: Defaults, Rename/Duplicate/Export/Import, RBAC, JDBC Drivers & Audit Log](#44-settings-defaults-renameduplicateexportimport-rbac-jdbc-drivers--audit-log)
   * [4.5 Role-Based Access Control (PBAC), Read-Only `VIEWER` & Enterprise Admin Portal](#45-role-based-access-control-pbac-read-only-viewer--enterprise-admin-portal)
   * [4.6 Complete Standalone CLI (`sdg`) Reference (All 15 Subcommands)](#46-complete-standalone-cli-sdg-reference-all-15-subcommands)

---

## 1. Signing In, Navigation, Routing & Global Ergonomics

### Signing In (`oidc`, `dev`, or `none`)
SDG Studio supports three authentication modes configured via `SDG_AUTH_MODE`:
* **`oidc` (Enterprise SSO — Production Recommended):** Server-side **Backend-for-Frontend (BFF)** OIDC authentication with **Microsoft Entra ID**, **Keycloak**, **Okta**, or **Google Workspace**. Sessions use `HttpOnly; SameSite=Lax` cookies (`SDG_SESSION_TIMEOUT`, default `8h`) with zero tokens in browser JavaScript, SPA CSRF protection (`XSRF-TOKEN` cookie), and full OIDC RP-Initiated Logout (`end_session_endpoint`). Headless automation authenticates via `X-SDG-API-Key: sdg_pat_...` or OIDC `Authorization: Bearer <jwt>`.
* **`dev` (Local Dev Role Switcher):** Default in `compose.yaml`. Switch instantaneously between all 5 demo personas (`APP_ADMIN`, `PROJECT_ADMIN`, `EDITOR`, `RUNNER`, `VIEWER`) from the top-right user menu with no external IdP.
* **`none` (Open Local Quickstart):** Single-user local workstation mode with full privileges and no sign-in gate.

![SDG Studio Enterprise OIDC Sign-In Gate](images/16-sso-signin-gate.png)

> **Zero Credential Persistence:** SDG Studio **never creates or stores user passwords** (authentication and MFA remain in your corporate IdP), and database credentials entered in the UI live strictly in **React component memory only**—never saved to `sessionStorage`, `localStorage`, YAML, metadata DB, or logs.

### Top Navigation Bar — Every Control

| Control | Behavior |
|---|---|
| **Brand Lockup (`SDG Studio`)** | Clicking the logo or custom organization brand name (`SDG_APP_NAME`) navigates home to the active project's **Schema** view. |
| **Project Selector** | Lists **only** projects granted to you, grouped into **My Projects** and **Sample Projects**, with inline role badges when auth is enabled. |
| **`Sample` / `N DBs` / `vN` Badges** | Displayed on wide viewports (`xl+`). Click **`vN`** (the optimistic-locking revision pill; tooltip shows the active metadata storage engine) to jump straight to **Integrate → Version History**. |
| **`Search or jump... ⌘K`** | Opens the Spotlight **Command Palette** (`⌘K` / `Ctrl+K`, collapses to a compact search icon below `lg`) to search any table, switch projects, or run 16 workspace actions. Press **`⌘⇧↵`** (`Ctrl+Shift+Enter`) outside text inputs to jump straight to **Runs**. |
| **`Auto-Configure`** | Analyzes SQL types, column names, `CHECK` constraints, and foreign keys across 8 smart categories (`Code Set`, `Relative Date`, `Computed Formula`, `Pattern`, `Faker`, `Correlated Group`, `Parent Rollup`, `Cardinality`) and proposes non-destructive rules (`PROJECT_EDIT`). |
| **`+ New Project`** | Creates a new private project where you are automatically granted `PROJECT_ADMIN` (`PROJECT_CREATE`). |
| **User Profile Menu** | Shows your active **Role Badge**, email, provider (`DEV ROLE MODE` or OIDC provider), **Dev Persona Switcher** (`dev` mode), **Platform / Project Admin Portal** (`/admin`), **CI/CD API Tokens**, and **Sign Out** (`oidc` mode). |
| **Theme Toggle (Moon / Sun)** | Toggles the Slate/Ink design system between Light Mode and Dark Mode across all screens, drawers, CodeMirror 6 YAML, and the ER Graph canvas. |

### Clean Left Sidebar (8 Project Destinations)
Drag the right border of the sidebar (`210px`–`420px`, persisted in `localStorage`). All project capabilities live in 8 concise sections with clean History API routes:

| # | Sidebar Item | Route | Badge / Purpose |
|---|---|---|---|
| 1 | **`Schema`** | `/projects/:name/sources` | Total table count; displays an indented active-table pill directly underneath while editing a table (`/projects/:name/tables/:table`). |
| 2 | **`Graph`** | `/projects/:name/diagram` | Interactive ER diagram (Light & Dark) with drag-to-link cross-DB keys and SVG export. |
| 3 | **`Rules`** | `/projects/:name/business-rules` | Active project business rule count; 12 plain-English patterns, `(i)` popovers, and slide-over drawer. |
| 4 | **`Templates`** | `/projects/:name/templates` | Templates + assertions + verification checks count. |
| 5 | **`Integrate`** | `/projects/:name/yaml` | CodeMirror 6 YAML, CI/CD & Spring Boot snippets, Data Vending API, HMAC-SHA256 Webhooks, Version History, and OpenAPI 3.1 link. |
| 6 | **`Runs`** | `/projects/:name/runs` | Project run count; launcher, Connected Graph Preview, Bulk Load report, Quality & Fidelity Report, Cancel, Rollback, and Compliance Attestation. |
| 7 | **`Migrate`** | `/projects/:name/copy-mask` | Orange `{N} PII` badge when masking columns are configured; 4-step Copy & Mask, Smart Relational Subsetting, and FPE Sandbox. |
| 8 | **`Settings`** | `/projects/:name/settings` | Project defaults, Rename/Duplicate/Export/Import/Delete, Members & Access, JDBC Drivers, and Audit Log. |

*(Platform and scoped Project governance lives at `/admin` via the User Profile Menu. Legacy `#/p/...` and `#/admin` bookmarks automatically upgrade via `history.replaceState`.)*

### Global Safety, Undo & Pre-Save Diff Controls
* **Breadcrumb + Instant Table Switcher:** Opening any table pins a persistent breadcrumb bar (`← Back to Schema  |  project / Tables / [searchable table picker]`) plus an **`All Business Rules`** shortcut.
* **25-Step Draft Undo (`⌘Z` / `Ctrl+Z`) & Sticky Unsaved Changes Bar:** Any draft rule or settings edit reveals a sticky bottom bar with **`Undo`**, **`Review diff`**, **`Discard Changes`**, and **`Save Changes ⌘S`** (plus a browser unload warning). Pressing `⌘Z` outside text inputs and CodeMirror steps backward through up to 25 draft states.
* **Pre-Save Diff Review (`ConfigDiffModal`):** Click **`Review diff`** before saving to inspect exact `+added` / `-removed` lines with 3-line context hunks and save directly from the modal:

![Pre-Save Review Diff Modal showing added and removed configuration lines](images/43-config-diff-modal.png)

* **Optimistic Concurrency (`409 Conflict`):** Every save sends `If-Match` / `expectedVersion`. If a teammate saved a newer version first, SDG opens a `Concurrent Edit Conflict (409)` modal offering **`Reload Latest`** or **`Overwrite Anyway`**.
* **Fast Recovery:** Deleting any business rule displays a 6-second **`Undo`** toast (multi-step histories and workflows require confirmation first), and pressing **`Esc`** exits any inline rule edit or modal immediately.

---

## 2. PART I — Real-World Scenario: Building 100%-Legal Business Data (`enterprise-invariants`)

### 2.1 The Scenario & Why Naive Random Data Fails

Imagine your engineering and QA teams operate a **B2B SaaS Subscriptions, Cost-Center Billing & Payment Fulfillment** platform with **9 relational tables**:

```mermaid
flowchart TD
    ORG["public.organizations (Root + Self-Ref Tree)"]
    PLANS["public.service_plans (Reference)"]
    BANKS["public.bank_accounts (Reference)"]
    CARDS["public.payment_cards (Reference)"]

    SEATS["public.workspace_seats"]
    EVENTS["public.subscription_events"]
    ALLOC["public.cost_allocations"]
    ENT["public.entitlements (2 Parents)"]
    SETTLE["public.settlements (3 Parents)"]

    ORG -->|"parent_org_id (tree)"| ORG
    ORG -->|"org_id"| SEATS
    ORG -->|"org_id"| EVENTS
    ORG -->|"org_id"| ALLOC
    ORG -->|"org_id"| ENT
    PLANS -->|"plan_id"| ENT
    ORG -->|"org_id"| SETTLE
    BANKS -.->|"bank_account_id (XOR)"| SETTLE
    CARDS -.->|"card_id (XOR)"| SETTLE
```

**Why standard SQL-only / Faker generators immediately fail on this schema:**
1. **Broken Organization Trees:** Random `parent_org_id` values create cycles (`Org A → Org B → Org A`) or 18-level nesting that breaks recursive queries.
2. **Illegal Seat Quotas:** Random child counts give 5 seats to a `SOLO` org (allowed `0`!) and 0 seats to an `ENTERPRISE` org (requires `3–6`).
3. **Impossible Event Timelines:** Random events generate `CLOSED` *before* `CREATED`, emit `CLOSED` on `ACTIVE` orgs, or schedule events on Sundays out of chronological order.
4. **Penny-Drift Accounting Failures:** Random percentages in `cost_allocations` sum to `99.98%` or `142.30%` instead of exact `100.00%`.
5. **Duplicate Active Entitlements & Out-of-Window Dates:** Random rows grant two simultaneous `ACTIVE` `SSO` entitlements to one org, or activate an entitlement outside its `service_plans` effective window `[eff_date, exp_date]`.
6. **Corrupt Payment Rails & Fake Bank Numbers:** Random nullable FKs populate **both** `bank_account_id` and `card_id` (or neither!) on the same `settlements` row, generate negative amounts, or emit invalid routing/IBAN/card check digits rejected by payment middleware.

Below is how SDG Studio solves all 7 problems constructively on the first pass (`O(N)`) and proves **0 violations** in every Quality Report.

---

### 2.2 Starting in Schema (`Data Sources & Tables`)

Select **`enterprise-invariants (Sample)`** in the top Project Selector and open **`Schema`**. All 9 tables appear as scannable cards with row counts, column/FK/rollup counts, and clean badges for active business rules:

![Schema hub showing all 9 enterprise-invariants table cards and business rule badges](images/25-enterprise-tables-hub.png)

* Use the filter pills (**`All`**, **`With Rules (6)`**, **`Root Tables`**, **`Child Tables`**) or switch **`Cards` ↔ `List`** (automatically switches to `List` on schemas with > 24 tables).
* Click **`Columns`** on any table card to edit column rules (for example, `bank_accounts.routing_num` uses `finance.routingNumber`, `bank_accounts.iban` uses `finance.validIban`, and `payment_cards.card_number` uses `finance.luhnCard` so every payment instrument passes real mathematical check digits).
* Click **`Business Rules`** (or any rule pill) to jump straight into that table's Business Rules tab.

---

### 2.3 Rules Command Center, All 12 Patterns, `(i)` Scenario Popovers & Live Conflict Auto-Fix

Click **`Rules`** in the left sidebar to open **`Business Rules & Lifecycles`**—the project-wide command center for all domain constraints and structural statistical rules:

![Rules command center showing all 12 plain-English patterns and configured project rules](images/22-business-rules-overview.png)

#### All 12 Plain-English Rule Patterns (Plus 2 Table-Specific Accordions)
1. **Child Row Count (By Parent)** (`parentCardinalityRules`) — *Guided Wizard*
2. **Step-by-Step History** (`lifecycleChain`) — *Guided Wizard*
3. **Workflow with Branches & Loops** (`stateMachine`) — *Guided Wizard*
4. **Add Up to an Exact Total** (`siblingSplits`: `PARTITION` or `BALANCED_PAIRS`) — *Guided Wizard*
5. **Keep Within Same Owner / Tenant** (`scopedForeignKeys`) — *Guided Wizard*
6. **No Double-Booking (Date Ranges)** (`nonOverlappingRanges`) — *Guided Wizard*
7. **Fill Only One Column (Either / Or)** (`exclusiveGroups`) — *Guided Wizard*
8. **No Duplicate Values** (`logicalUniqueKeys`) — *Guided Wizard*
9. **Linked Columns (Move Together)** (`linkedColumns` — Gaussian / Student-*t* copulas) — *Direct Drawer*
10. **Blank Together (Null Groups)** (`nullGroups`) — *Direct Drawer*
11. **Time-Series Drift (AR(1))** (`timeSeriesDrifts`) — *Direct Drawer*
12. **Conditional Categories (CPT)** (`categoricalDependencies`) — *Direct Drawer*
*(Inside each table's `Business Rules & Lifecycles` tab, two additional accordions appear: **Row Must Pass a Check** [`rowInvariants`] and **Org Chart / Tree Depth Limit** [`selfRefHierarchy`, shown on self-referencing tables], making **14 total rule accordions**.)*

#### Contextual `(i)` Scenario & Field-by-Field Example Popovers
Click the **`(i)`** icon on **any** pattern card, wizard header, statistical editor, or table accordion (32 built-in guides across SDG Studio) to inspect a complete real-world scenario—tables involved, what breaks without the rule, exact example values for every input box, and what SDG generates:

![Scenario and field-by-field example popover for Keep Within Same Owner Tenant](images/30-business-rules-info-popover.png)

#### Live Rule Conflict Analyzer & 1-Click Auto-Fix (`ValidationIssuesBanner`)
Every draft edit is validated live (300ms debounce) against **75 blocking `ERROR` codes** and **13 `WARNING` precedence codes** (e.g., `CHECK` vs. `RANGE` bounds, unsorted quantiles, non-PSD correlation matrices, lifecycle vs. state-machine clashes, impossible sibling splits). Blocking errors disable **`Run Generator`** until resolved; **9 deterministic quick-fix actions** (`RuleConflictFixer`: clamp range to CHECK, reset null/zero rate, sort quantiles, repair correlation matrix, merge linked columns, remove duplicate branches/rules, remove overridden curves) appear as 1-click fix buttons directly inside the banner and via `sdg validate --fix`.

#### Inline Governance Controls
* Toggle **`Quality Check`** (`Verified` / `Off`) inline on any configured rule to attach or detach an automated `BusinessInvariantConfig` verification check without double entry.
* Click **`Edit Rule`** to open the **Slide-Over Rule Editor Drawer** on top of the overview, or click the external-link icon to open the full Table Editor.

---

### 2.4 Rule 1 — Org Chart / Tree Depth Limit (`organizations`)

* **Business Problem:** `organizations.parent_org_id` references `organizations.org_id`. Naive FK sampling creates cycles (`A → B → A`) and unbounded nesting depth.
* **SDG Solution (`selfRefHierarchy`):** `SelfReferenceHierarchyTracker` builds a guaranteed **acyclic forest** in `O(1)` per row where root nodes have depth 1 and no node exceeds `Max Tree Depth`.
* **Configuration:**
  1. Open `public.organizations` → **`Business Rules & Lifecycles`** tab. Notice the parent/root table banner with 1-click links to all 5 child tables (`cost_allocations →`, `entitlements →`, `settlements →`, `subscription_events →`, `workspace_seats →`).
  2. Expand **`Org Chart / Tree Depth Limit`**, set **`Max Tree Depth = 4`** and **`Top-Level Root Chance (%) = 10%`**.
  3. On `organizations`'s **`Parent Rollups`** tab, `closed_date` uses `LAST(subscription_events.event_date WHERE event_type == 'CLOSED' ORDER BY event_seq)` so every churned org's `closed_date` matches its closing event date.

![Organizations table showing child table links and Org Chart Tree Depth Limit configured to Max 4](images/29-business-rules-tree-rollup.png)

---

### 2.5 Rule 2 — Child Row Count (By Parent) (`workspace_seats`)

* **Business Problem:** Seat counts depend strictly on `organizations.plan_tier`: `ENTERPRISE` → **3–6** seats, `TEAM` → **exactly 2** collaborator seats, `SOLO` → **0** additional seats.
* **SDG Solution (`parentCardinalityRules`):** Rules evaluate top-to-bottom per parent row (first match wins; unmatched parents receive `0` rows—equally effective for subtype tables like `auto_claims` / `home_claims`). Each rule also supports count shape curves (`UNIFORM`, `POISSON`, `NEGATIVE_BINOMIAL`) and fixed `columnOverrides`.
* **Configuration (Guided Wizard):**
  1. In **`Rules`**, click **`Child Row Count (By Parent)`** to open the Guided Wizard:
     ![Guided Rule Creation Wizard for Child Row Count By Parent on public.workspace_seats](images/24-business-rules-wizard.png)
  2. Pick **`public.workspace_seats`** (SDG automatically detects parent `public.organizations`).
  3. Under **`2. When parent row matches`**, select `plan_tier` · `equals (=)` · `ENTERPRISE`, set **`Minimum = 3`**, **`Maximum = 6`**, keep **`Automatically verify 0 violations in Quality Report`** enabled, and click **`+ Create Business Rule`**.
  4. Repeat for `TEAM` (`2..2`, overriding `seat_role = COLLABORATOR`) and `SOLO` (`0..0`). Press **`⌘S`** to save.

---

### 2.6 Rule 3 — Step-by-Step History & Live Rule Preview (`subscription_events`)

* **Business Problem:** Every organization's subscription history must begin with **1× `CREATED`** on `organizations.created_date`, optionally emit **0–3× `UPGRADED`** events **15–120 business days apart**, and end with **1× `CLOSED`** **30–180 days later** *only when* `organizations.account_status = CHURNED`.
* **SDG Solution (`lifecycleChain`):** Constructively emits per-parent sequences (`event_seq = 1, 2, 3…`) with strictly monotonic dates anchored to a parent column. *(Also ideal for fixed per-parent role slot caps such as `1 OWNER + 0..1 BILLING_ADMIN + 1..4 MEMBER`.)*
* **Configuration & Live Preview in the Slide-Over Drawer:**
  1. In **`Rules`**, click **`Edit Rule`** on `public.subscription_events`.
  2. Configure `Parent Table = public.organizations`, `Sequence # Column = event_seq`, `Increasing Event Date Column = event_date`, `Start Event Dates From = Start from organizations.created_date`, and toggle **`Snap lifecycle dates to business days (Mon–Fri)`**.
  3. Add the ordered steps (`Account Created`, `Plan Upgrades & Renewals`, `Account Closed`). Reorder anytime with **`↑` / `↓`** or edit inline.
  4. Click **`Test & Preview Rows`** at the top of the drawer to generate 8 live draft rows before saving:

![Slide-over Rule Editor Drawer showing Step-by-Step History settings and 8 live preview rows](images/23-business-rules-drawer.png)

Verify the preview directly: `org_id 10001` progresses cleanly `seq 1 CREATED (2021-04-13)` → `seq 2 UPGRADED (2021-08-02)` → `seq 3 UPGRADED (2021-09-21)` → `seq 4 UPGRADED (2021-11-08)`.

---

### 2.7 Rule 4 — Add Up to an Exact Total & Double-Entry Balance (`cost_allocations`)

* **Business Problem:** Each organization splits its monthly invoice across 1–4 department cost centers in `cost_allocations.allocation_pct`; totals like `99.99%` or `100.01%` fail accounting reconciliation.
* **SDG Solution (`siblingSplits`):** Partitions the target total in **exact integer minor units** (cents/basis points) across sibling rows per parent with **zero floating-point drift**.
* **Two Modes:**
  * **`Split to Exact Total (e.g. 100%)`** (`PARTITION`): Set a fixed total (`100`) or bind **`Match Parent Column Total (optional)`** (e.g. `invoices.total_amount`), plus an optional **`Min Share per Row`**.
  * **`Double-Entry Balance (Debits = Credits)`** (`BALANCED_PAIRS`): Guarantees `SUM(DEBIT) == SUM(CREDIT)` per parent (with an indicator column or signed `+/-` ledger lines summing to `0.00`).
* Click the pencil icon anytime to edit inline (`Update Split`, `Cancel Edit`, or press **`Esc`**):

![Inline editing Add Up to an Exact Total split rule on public.cost_allocations](images/27-business-rules-split-edit.png)

---

### 2.8 Rule 5 — Multi-Parent Junction Tables & No Duplicate Values (`entitlements`)

* **Business Problem:** `public.entitlements` links **2 parents** (`organizations` via `org_id` and `service_plans` via `plan_id`). Each org may hold **at most one `ACTIVE`** entitlement per `feature_module` (while historical `EXPIRED`/`REVOKED` rows may repeat), and `activated_on` must lie inside the linked plan's `[eff_date, exp_date]` window.
* **SDG Solution (`Multi-Parent Context` + `logicalUniqueKeys`):**
  * SDG detects all parent FKs, renders the **`Multi-Parent Table (2 parents)`** banner with a **`Primary driver`** picker (`public.organizations`), and exposes columns from **every linked parent** in conditions and expressions (`#parent['col']` for primary, `#fk['plan_id']['col']` for secondary parents).
  * **`No Duplicate Values`** (`logicalUniqueKeys`) enforces unconditional or filtered uniqueness in memory during generation without requiring a physical SQL partial index.
* Configure `Unique Columns = [org_id, feature_module]` with filter `status equals (=) ACTIVE` on `Business Rules & Lifecycles`, and set `activated_on` to `RANGE` from `#fk['plan_id']['eff_date']` to `#fk['plan_id']['exp_date']` on the **`Columns`** tab:

![Multi-parent table banner and filtered No Duplicate Values rule on public.entitlements](images/26-business-rules-multiparent.png)

---

### 2.9 Rules 6 & 7 — Fill Only One Column (Either / Or), Row Must Pass a Check & Regulatory Checksums (`settlements`)

* **Business Problem:** `public.settlements` links to **3 parents** (`organizations`, `bank_accounts`, `payment_cards`). Every row must populate **either** `bank_account_id` **OR** `card_id` (never both, never neither), satisfy `amount > 0`, and point to payment instruments with real check digits.
* **SDG Solution (`exclusiveGroups` + `rowInvariants`):**
  * **`Fill Only One Column (Either / Or)`** (`exclusiveGroups`) enforces **EXACTLY 1** (`Required = ON`) or **AT MOST 1** (`Required = OFF`) populated branch while forcing sibling branches to `NULL`.
  * **`Row Must Pass a Check`** (`rowInvariants`) evaluates custom row predicates—including **Column-vs-Column** checks via the **`Value | Another Column`** toggle—with automatic deterministic retry.

![Fill Only One Column Either Or and Row Must Pass a Check on public.settlements](images/28-business-rules-xor-row.png)

---

### 2.10 Advanced Constructive Engines — Same-Owner Tenant Scope, Branching Workflows & No Double-Booking

Beyond the 7 rules in `enterprise-invariants`, SDG Studio ships **three additional enterprise constructive engines** inside **`Rules`** and each table's `Business Rules & Lifecycles` tab:

![Workflow with Branches and Loops state machine editor in Business Rules panel](images/31-business-rules-state-machine-intervals.png)

#### A. Keep Within Same Owner / Tenant (`scopedForeignKeys` + `SCOPED_FK`)
Prevents cross-tenant diamond joins (e.g., ensuring a settlement for Org #12 only picks a `bank_account_id` owned by Org #12). `ScopedForeignKeyIndex` partitions target parent pools by `matchColumn` into an `O(1)` lookup map, supports 3 fallback policies (`NULL_IF_NULLABLE`, `ANY_PARENT`, `ERROR`), and verifies `0 cross-owner leaks`.
```yaml
scopedForeignKeys:
  - name: Settlement bank account belongs to same org
    fkColumns: [bank_account_id]
    matchColumn: org_id
    localColumn: org_id
    fallbackPolicy: NULL_IF_NULLABLE
```

#### B. Workflow with Branches & Loops (`stateMachine` + `STATE_MACHINE`)
Models non-linear workflows with weighted transitions, `#parent`/`#step` branch guards, lag curves (`UNIFORM`/`EXPONENTIAL`/`LOG_NORMAL`/`NORMAL`), Mon–Fri snapping, `maxTransitions`, and `maxVisitsPerState` loop caps (e.g., `SUBMITTED → MANUAL_AUDIT | IN_REVIEW → APPROVED | REJECTED → APPEALED → IN_REVIEW`). Verified via `STATE_MACHINE`.
```yaml
stateMachine:
  name: Claim Adjudication Workflow
  parentTable: claims
  stateColumn: status
  sequenceColumn: event_seq
  dateColumn: event_date
  anchorDateExpression: "#parent['filed_date']"
  businessDaysOnly: true
  initialState: SUBMITTED
  maxTransitions: 10
  maxVisitsPerState: 2
  states:
    - name: SUBMITTED
      dayGapMin: 0
      dayGapMax: 0
      transitions:
        - { to: MANUAL_AUDIT, weight: 60, when: "#parent['claim_amount'] > 10000" }
        - { to: IN_REVIEW, weight: 40 }
    - name: IN_REVIEW
      dayGapMin: 1
      dayGapMax: 5
      transitions:
        - { to: APPROVED, weight: 70 }
        - { to: REJECTED, weight: 30 }
    - name: APPROVED
      terminal: true
    - name: REJECTED
      terminal: true
```

#### C. No Double-Booking (Date Ranges) (`nonOverlappingRanges` + `NON_OVERLAPPING_RANGE`)
Schedules conflict-free `[startColumn, endColumn]` intervals per partition (`room_id`, `physician_id`, `rate_plan_id`) in `O(N log k)` using a min-heap (`O(1)` when `maxConcurrent: 1`). Supports shared capacity (`maxConcurrent > 1`), gapless back-to-back windows (`contiguous: true`), Mon–Fri snapping, and `blackoutDates` (`YYYY-MM-DD`). Verified via `NON_OVERLAPPING_RANGE`.
```yaml
nonOverlappingRanges:
  - name: Exclusive room booking schedule
    partitionColumns: [room_id]
    startColumn: check_in_date
    endColumn: check_out_date
    anchorDateExpression: "#parent['open_date']"
    minDurationDays: 2
    maxDurationDays: 5
    minGapDays: 1
    maxGapDays: 4
    maxConcurrent: 1
    businessDaysOnly: true
    blackoutDates: ["2026-07-04", "2026-12-25"]
```

---

### 2.11 Running the Generator, Proving 0 Violations & Downloading Compliance Attestations

Open **`Runs`** in the left sidebar and click **`Run Generator`**. Live progress streams over Server-Sent Events (with a **`Cancel`** button for cooperative mid-run cancellation). Within **0.13 seconds**, SDG generates all **1,338 rows** across 9 tables (`10,619 rows/s`), cascades `organizations.closed_date` rollups, evaluates all 6 invariants, and renders the **Quality Report**:

![Completed enterprise-invariants run proving 6 of 6 Business Invariants PASS with Statistical Fidelity](images/11-generate-runs.png)

Every invariant verifies **0 violations (100% legal)**:
* `PASS` — **ENTERPRISE orgs always have 3–6 seats** (`0 violations across 43 matching parents`)
* `PASS` — **SOLO orgs always have 0 additional seats** (`0 violations across 39 matching parents`)
* `PASS` — **Subscription lifecycle starts with CREATED and advances monotonically** (`0 violations across 100 lifecycle chains`)
* `PASS` — **Cost-center allocations sum to exact 100.00%** (`0 violations across 100 sibling groups`)
* `PASS` — **At most 1 ACTIVE entitlement per org + feature_module** (`0 duplicates across 135 rows`)
* `PASS` — **Settlements use exactly one rail (`bank_account_id` XOR `card_id`)** (`0 XOR violations across 153 rows`)

#### Signed PII Compliance Attestation Certificates
Click **`Attestation`** next to **`Download All (.zip)`** (or call `GET /api/v1/runs/{runId}/attestation?format=json|markdown|html`, and `POST /api/v1/projects/{project}/profile/attestation` for Zero-PII profile certificates) to download an auditor-ready, print-friendly, **zero-JS CSP-strict** compliance certificate containing zero raw data rows, passwords, or secrets—recording the authenticated `Triggered By` identity, row count, seed, assertion status, FPE/masking summary, `0` PII leaks, and a canonical 64-character **SHA-256** digest (upgraded to **HMAC-SHA256** when `SDG_MASK_SECRET` is configured on the server):

![PII Compliance Attestation Certificate showing authenticated Triggered By, 0 PII leaks, and SHA-256 integrity hash](images/35-compliance-attestation.png)

---

### 2.12 Business Rules Design Playbook, Industry Cookbook & Scale Architecture

When onboarding your own schema (**`+ New Project`** → upload DDL or connect Live DB → click **`Auto-Configure`**), map your business requirements with these 8 questions:

| # | Business Question | Choose This SDG Rule |
|---|---|---|
| 1 | *"Does the child row count depend on a parent column (tier, type, status) — or is it a subtype table?"* | **Child Row Count (By Parent)** (`parentCardinalityRules`) |
| 2 | *"Must child rows follow a linear ordered timeline (`A → B* → C?`), or fixed per-parent role slots?"* | **Step-by-Step History** (`lifecycleChain`) |
| 3 | *"Can a workflow branch conditionally (`APPROVED` vs. `REJECTED`) or loop (`APPEALED → IN_REVIEW`)?"* | **Workflow with Branches & Loops** (`stateMachine`) |
| 4 | *"Must sibling rows sum to `100.00%`, match a parent total, or balance `DEBIT == CREDIT`?"* | **Add Up to an Exact Total** (`siblingSplits`) |
| 5 | *"Must a foreign key stay within the same tenant/org/customer?"* | **Keep Within Same Owner / Tenant** (`scopedForeignKeys`) |
| 6 | *"Must date ranges never double-book per resource (or run contiguous / with concurrency caps)?"* | **No Double-Booking (Date Ranges)** (`nonOverlappingRanges`) |
| 7 | *"Must a row populate column A XOR B, avoid filtered duplicates, obey a row check, or limit tree depth?"* | **Either / Or** / **No Duplicate Values** / **Row Must Pass a Check** / **Org Chart / Tree Depth Limit** |
| 8 | *"Must numeric columns correlate, move smoothly across time, go NULL together, or depend on parent categories?"* | **Linked Columns (Copula)** / **Time-Series Drift (AR(1))** / **Blank Together (Null Groups)** / **Conditional Categories (CPT)** |

#### Multi-Industry Reference Cookbook

| Industry | Plain-English Rules | SDG Studio Configuration |
|---|---|---|
| **Multi-Tenant SaaS & FinTech** | Same-org bank accounts, ACH XOR card, double-entry journals (`DEBIT == CREDIT`), valid ABA + IBAN check digits, correlated credit score ↔ credit limit. | `scopedForeignKeys` + `exclusiveGroups` + `siblingSplits` (`BALANCED_PAIRS`) + `finance.routingNumber` / `finance.validIban` + `linkedColumns` (Student-*t* copula) |
| **Insurance Claims** | Subtype counts (`AUTO` → 1–3 `auto_claims`), branching adjudication with high-value audit guard & appeals loop, 100% co-insurance split, valid ISO 3779 VINs. | `parentCardinalityRules` + `stateMachine` (`when: "#parent['claim_amount'] > 10000"`) + `siblingSplits` + `auto.vin` |
| **Hospitality & Healthcare** | Conflict-free room/clinic schedules skipping holidays, gapless seasonal rate windows, valid Luhn NPIs, realistic monthly demand seasonality. | `nonOverlappingRanges` (`maxConcurrent`, `blackoutDates`, `contiguous`) + `healthcare.npi` + `SEASONAL` date weights |
| **E-Commerce & Logistics** | Monotonic order lifecycles, split payments equal to `orders.total_amount`, 1 `DEFAULT` address per customer, cascading order totals, blank-together shipping columns when `PENDING`. | `lifecycleChain` + `siblingSplits` (`Match orders.total_amount`) + `logicalUniqueKeys` + `Parent Rollup SUM` + `nullGroups` |

> **Engineered for 50 to 1,000+ Tables:** `ParentProjectionAnalyzer` statically caches only referenced parent columns and evicts each parent pool from RAM as soon as its last child table finishes. `ColumnarRowPool` packs parent pools into 4,096-row typed primitive chunks (`int[]`, `long[]`, `double[]`, null `BitSet`s) rather than boxed `HashMap`s, and `DagWavePlanner` executes pure independent `GENERATE` table waves concurrently on Java 25 virtual threads with bit-exact deterministic topological replay.

---

## 3. PART II — Multi-Database Federation, Statistical Modeling & Zero-PII Profiling

Switch the Project Selector to **`live-pg-mysql-multi-db (Sample)`** to explore multi-database federation across **3 live databases** (`pg-core` PostgreSQL DB 1 + `pg-billing` PostgreSQL DB 2 + `mysql-analytics` MySQL 8.4), then pair it with **`banking-db2-zos (Sample)`** for statistical curves, mainframe legacy dates, and QA scenarios.

### 3.1 Multi-Database Data Sources, Scope, Schema Drift Auto-Heal & Cross-DB Mappings

Open **`Schema`** to view all 3 connected data sources and 5 federated tables:

![Schema hub for enterprise-multi-db showing connected databases and table cards](images/01-datasources.png)

* **`+ Add Data Source`:** Add heterogeneous databases (`DB2_ZOS`, `DB2_LUW`, `SQL_SERVER`, `POSTGRESQL`, `MYSQL`, `ORACLE`, `GENERIC`).
* **`Upload DDL` / `Live DB`:** Drop `.sql` files or connect over JDBC (memory-only password) to **Test Connection**, **Discover Schemas**, browse/paste tables with **`TableScopePicker`** (`+ Required Parents`, `+ Parents & Direct Children`, `+ Full Child Tree`), **Introspect**, or run **Privacy-Safe Auto-Profile**.
* **Automatic Schema Drift Detection & Auto-Heal:** Whenever a new DDL upload or live re-introspection changes existing tables, **`SchemaDriftModal`** opens automatically—listing added/removed tables, 7 column change types (`ADDED`, `REMOVED`, `TYPE_CHANGED`, `LENGTH_NARROWED/WIDENED`, `NULLABILITY_TIGHTENED/RELAXED`), 7 constraint change types (`PK`, `FK`, `UNIQUE`, `CHECK`), every impacted rule, and a 1-click **`Auto-Heal Draft Rules`** action (draft-only for review before saving).
* **`Table Scope`:** Focus large 100–1,000+ table projects on your team's core tables while automatically retaining required FK parents.
* Switch to **`Logical & Cross-DB Mappings (3)`** to inspect or create logical relationships spanning separate databases—or accept 1-click **`Suggested Cross-Database Links`**:

![Logical and Cross-DB Key Mappings tab showing Suggested Cross-Database Links and 3 active mappings](images/01b-datasources-mappings.png)

---

### 3.2 Zero-PII Statistical Profiler (DP ε & *k*-Anonymity) and Auto-PII Scan

#### Zero-PII Statistical Profiler (`Zero-PII Profile` button in `Schema`)
Learn real production distributions, correlations, null groups, parent-child count curves, CPTs, time-series drift, and PII columns **without ever storing or transferring raw production rows**:

![Zero-PII Statistical Profiler modal showing CSV, Live DB, Air-Gapped profile.json tabs and Differential Privacy guardrails](images/36-zero-pii-profiler.png)

* **3 Ingestion Modes:**
  1. **`Upload CSV(s)`:** Streamed in memory only; raw rows never touch disk.
  2. **`Live Database`:** Read-only JDBC (`setMaxRows` / `setFetchSize` + pure-aggregate cardinality queries); password never stored.
  3. **`Import profile.json (Air-Gapped)`:** Run `sdg profile` inside an isolated production VPC to produce an aggregate-only `profile.json`, then upload or paste it here.
* **Privacy & Sampling Guardrails:**
  * **Differential Privacy (ε):** Optional Laplace noise (`0.5`–`10`, default `2.0`; CLI `0.1`–`100.0`) on counts/histograms plus **PAVA isotonic monotonicity** on quantiles so P10 ≤ P50 ≤ P90 stays mathematically valid.
  * ***k*-Anonymity Minimum:** Default `5` — folds rare category values below *k* into `__OTHER__` or suppresses them.
  * **Bounded Reservoir & PII Suppression:** Configurable `Max rows / table` (`100`–`25,000`, default `5,000`) and **`Suppress PII histograms`** (enabled by default).
* **Selective Draft Application:** Review the 4 KPI summary cards (`Tables Profiled`, `Curves & Categories`, `Relationships Found` via Cramér's V and Jaccard index, `PII Columns Detected`), pick any combination of 11 apply checkboxes, download `profile.json`, and click **`Apply to Project Draft`**.

#### Auto-PII Classification & Rule Binding (`Auto-PII Scan` button in `Schema`)
Scans schema metadata (and content regexes/check digits like Luhn PAN, ISO 7064 mod-97 IBAN, SSN, EIN, email, phone, IPv4, ZIP when run through the profiler) to classify columns by **Category**, **Sensitivity** (`High` / `Medium` / `Low`), and **Confidence** (`Name` / `Content` / `Name + Content`), binding realistic synthetic Faker/Pattern rules and Copy & Mask strategies in one click:

![Auto-PII Classification and Rule Binding modal showing classified columns, sensitivity, synthetic rules, and mask strategies](images/37-auto-pii-modal.png)

---

### 3.3 Interactive ER Graph (Light & Dark Mode) & Drag-to-Link

Click **`Graph`** in the left sidebar to explore physical SQL foreign keys (solid indigo lines) alongside logical / cross-database mappings (animated dashed teal `(mapped)` lines):

![Interactive ER Schema Map in Light Mode showing compact cardinality badges, right-side self-ref loop, and Rules Overlay chips](images/02-er-schema-map.png)

* **Hover, Click & Inspect:** Hover any table node to spotlight its lineage, or hover any edge to spotlight ONLY the connected source and target column rows and show the bottom-left **Relationship HUD**. Click any edge to open the **Relationship Inspector Drawer** (with 1-click links to tune child row counts/skew, tree depth, or same-owner scoping). Click any editable column directly inside a table card to jump straight to that column in the **Live Split-Pane Table Studio**, or click a table header to open the **Quick Table Inspector** drawer.
* **Drag-to-Link (`SCHEMA_EDIT`):** Drag any column's side handle onto another table's column handle to open the **Link Tables** modal (with smart PK detection and **`Swap Parent ↔ Child`**).
* **Toolbar Controls:** Multi-DB legend pills, **`Project` / `+ FK` / `All`** scope control (when scoped), **`Rules`** overlay toggle (active business rule chips directly on table cards), **`FK Labels`** toggle (compact cardinality vs. full column pairs), searchable **`Focus table...`**, **`Horizontal` / `Vertical`** auto-layout, **`SVG`** export, and **`Reset`**.

Click the Moon icon in the top-right header for synchronized **Dark Mode** across the ER canvas and MiniMap (shown on the 9-table `enterprise-invariants` graph):

![Interactive ER Schema Map in Dark Mode on enterprise-invariants with MiniMap](images/15-dark-mode-er-map.png)

---

### 3.4 Table Editor, Population Modes, 7 Top-Level Tabs & All 15 Column Generators

Click **`Columns`** on any table in `Schema` (or jump via the ER Graph, Breadcrumb Table Switcher, or `⌘K`) to open the **Live Split-Pane Table Studio**. All 7 table tabs (`Columns`, `Rules`, `Presets`, `Lookups`, `SCD Type 2`, `Rollups`, `Scenarios`) stay on a single non-wrapping strip, and clicking any column (or navigating with **`j` / `k` / `↑` / `↓`**, **`↵`** to inspect, and **`Esc`** to close) opens the docked **Live Column Inspector** right beside the table with an auto-updating **`Live Sample Values`** strip and zero darkened overlay (automatically falling back to a slide-out Drawer on narrower screens):

![Live Split-Pane Table Studio for CORE.MEMBER showing single-row tabs and docked Live Column Inspector](images/03-table-rules-editor.png)

* **4 Table Population Modes:**
  * **`GENERATE` (`Generate synthetic rows`)** — full constraint-aware generation.
  * **`SKIP` (`Skip table`)** — omit DB-trigger-populated audit tables.
  * **`EXISTING_DB` (`Use existing rows from live DB`)** — sample real reference/lookup keys without inserting.
  * **`SEED_FILE` (`Load static rows from CSV file`)** — load deterministic reference data from an uploaded CSV.
* **Row Count Strategies (for `GENERATE`):** **Fixed row count**, **Per parent record** (`min..max` with **`UNIFORM`**, **`POISSON`**, or **`NEGATIVE_BINOMIAL`** count curves, plus **`Uniform`** vs. **`80/20 Skew (Zipf)`** parent distribution), or automatic business-rule driven counts.
* **7 Top-Level Tabs:** **`Columns`**, **`Business Rules & Lifecycles`**, **`Built-in Presets`**, **`Custom Lookup CSVs`**, **`SCD Type 2`**, **`Parent Rollups`**, and **`QA Scenarios`**.

#### All 15 Built-In Column Generators (`GeneratorType`)

| Generator | Best Used For | Example Configuration | Example Output |
|---|---|---|---|
| **Auto (`AUTO`)** | Smart inference from SQL type, length, `CHECK` constraints, and name | `CHECK (status IN ('ACTIVE','PENDING'))` | `ACTIVE`, `PENDING` |
| **Sequence (`SEQUENCE`)** | Zero-padded IDs or monotonic counters | `%09d` starting from `200000001` | `200000001`, `200000002` |
| **Pattern Mask (`PATTERN`)** | Fixed masks (`#` digit, `?` upper, `a` lower, `*` alnum) | `INV-####-????` | `INV-4821-KQZR` |
| **Regex (`REGEX`)** | Custom regular-expression codes | `[A-Z]{3}-[0-9]{6}` | `TXN-849201` |
| **Random String (`STRING`)** | Length bounds + explicit character set | `8..12`, `ALPHANUMERIC_UPPER` | `K9P2M8QX4R` |
| **Weighted Code Set (`CODE_SET`)** | Enumerated business codes with explicit weights | `ACTIVE (75)`, `PENDING (15)`, `SUSPENDED (10)` | 75% `ACTIVE` |
| **Number / Date Range (`RANGE`)** | 8 numeric curves + zero-inflation + What-If overlay, or seasonal/dynamic dates | `0..75000` (`LOG_NORMAL`), `TODAY-6m..TODAY` | `16042.50`, `2026-08-14` |
| **Relative Date (`RELATIVE_DATE`)** | Anchored after another column (`afterColumn` / `#parent`) with lag curve (`UNIFORM`, `EXPONENTIAL`, `LOG_NORMAL`, `NORMAL`) | `+15..45d` after `invoice_date` | `due_date ≥ invoice_date` |
| **Legacy Date (`LEGACY_DATE`)** | Mainframe/DB2 integer or text dates (`yyyyMMdd`, auto-warns on numeric leading-zero loss) | `yyyyMMdd` on `DECIMAL(8,0)` | `20260415` |
| **Faker (`FAKER`)** | Datafaker 3 names/companies + mathematical regulatory check-digit IDs | `finance.luhnCard`, `finance.validIban`, `auto.vin` | Valid check-digit IDs |
| **Conditional (`CONDITIONAL`)** | Multi-branch `If / Else If / Else` (`cases[]`) over `#row`, `#parent`, or `#fk` | If `risk >= 750` → `25k..100k`; Else if `>= 600` → `5k..25k` | Tiered values |
| **Weighted Mix (`WEIGHTED_MIX`)** | Blend 2+ sub-generators on one column by weight (`variants[]`) | `80%` Normal (`10..500`) + `20%` Outlier (`5000..50000`) | Realistic bimodal data |
| **Formula (`COMPUTED`)** | Sandboxed read-only SpEL across `#row`, `#parent`, or `#fk` | `#row['quantity'] * #row['unit_price']` | Exact computed total |
| **Payload (`PAYLOAD`)** | Valid JSON/XML templates with `{{row.col}}`, `{{uuid}}`, `{{enum:...}}` | `{"status":"{{row.status}}","ref":"{{uuid}}"}` | Valid JSON/XML payload |
| **Fixed Value (`CONSTANT`)** | Static literal or dynamic date token | `USD` or `TODAY-1d` | `USD` |

---

### 3.5 Column Rule Drawer: Curves, What-If Stress Overlays, Dynamic Dates, Weighted Mix & Extra Checks

Click any editable column row (or **`Edit`**) to open the right-hand **Live Column Inspector** (docked split-pane on desktop, slide-out Drawer on smaller viewports). While editing, the **`Sample Preview`** table below highlights the active column in sync—click any preview column header to jump directly to its rule.

#### Legacy Dates, Dynamic Date Tokens & Extra Column Checks
On `banking-db2-zos` → `CORE.MEMBER.ENROLL_DATE_NUM`, configure `Legacy Date` (`yyyyMMdd`), dynamic date tokens (`TODAY`, `CURRENT_DATE`, `NOW`, `START_OF_MONTH`, `END_OF_MONTH`, `START_OF_YEAR`, `END_OF_YEAR` plus offsets `d`, `w`, `m`, `y`, `h`, `min`), and column-level **`Extra Checks`** (automatically synced with **`Rules`** and the **Quality Report**):

![Live Split-Pane Column Inspector on ENROLL_DATE_NUM showing Legacy Date, synced Extra Checks, and live Sample Preview](images/10-rule-drawer.png)

> **DB2 `SYSTEM_TIME` Tip:** Because DB-managed columns like `SYS_START` are populated by the database at insert time, set `ENROLL_DATE_NUM`'s End Date to `TODAY-1d` to guarantee `ENROLL_DATE_NUM < SYS_START`. Pin a **Reference Date** in **`Settings → General & Defaults`** for 100% reproducible CI runs.

#### Statistical Range Editor & Live Curve Preview (`StatisticalRangeEditor`)
On any numeric `RANGE` column (shown on `BILLING.ACCOUNT.BALANCE_AMT`), shape values with **8 statistical distributions** (`UNIFORM`, `NORMAL`, `LOG_NORMAL`, `BETA` [Left-Skewed / Right-Skewed / U-Shaped], `PARETO` [80/20], `POISSON`, `NEGATIVE_BINOMIAL`, and `EMPIRICAL` percentile breakpoints):

![Statistical Range Editor drawer showing Log-Normal curve preview, P10 Median P90, Zero-Inflation, Fit from Pasted Numbers, and What-If overlay](images/38-statistical-curve-drawer.png)

* Tune intuitive **`Typical (Median)`**, **`Low 10% (P10)`**, **`High 90% (P90)`** (or expand **`Advanced: Mean & Std Dev`**).
* Add **`Exact-Zero Chance`** (`zeroRate`, e.g., 70% of discounts are `0.00`).
* Click **`Fit from Pasted Numbers`** to estimate a curve directly from pasted sample numbers (raw values are immediately discarded on the server).
* Expand **`What-If / Stress Test Overlay`** (`Shift Median %`, `Spread / Volatility ×`, `Outlier Chance %`, `Outlier Min/Max ×`) to simulate inflation shocks or tail-risk stress tests while watching the live SVG **`Shape Preview`** curve update in real time.

#### `Weighted Mix`, Multi-Branch `If / Else If / Else` & Column-vs-Column Extra Checks
Choose **`Weighted Mix`** to combine multiple sub-generators by weight with live percentage badges, or **`Conditional`** to build an ordered `If / Else If / Else` ladder. Right below inside the same drawer, **`Extra Checks & Business Rules on <column>`** lets you attach `Value` or **`Another Column`** predicates without leaving the column:

![Column Rule Editor Drawer showing Weighted Mix slices and Extra Checks with Value vs Another Column toggle](images/32-column-drawer-weighted-checks.png)

#### Row-Relative Dynamic Date Bounds & Seasonal Date Patterns
When a `DATE` or `TIMESTAMP` column uses row-relative `#fk['plan_id']['eff_date']` or `#parent['created_date']` bounds, the drawer collapses the live shape preview into a crisp relative-range strip with an on-demand **`Preview shape`** toggle (shown in Dark Mode on `enterprise-invariants` → `entitlements.activated_on`):

![Dark mode Column Rule Drawer showing collapsed relative-range preview for row-relative foreign key date bounds](images/34-dark-dynamic-date-drawer.png)

For fixed or `TODAY`-anchored date ranges, select **`SEASONAL`** under **Date Distribution** to apply presets (`BUSINESS_HOURS`, `MONTH_END_SURGE`, `Q4_RETAIL`, `WEEKEND_HEAVY`, `GROWTH_TREND`, `CUSTOM`), custom 7-weekday / 12-month / 24-hour weights, **`Yearly Trend %`**, **`Month-End Boost ×`**, and **`Spike / Anomaly Windows`**.

---

### 3.6 Multivariate Statistical Rules (Copulas, AR(1) Drift, Null Groups, CPTs) & Fidelity Telemetry

Inside **`Rules`** (or any table's `Business Rules & Lifecycles` tab), configure four multivariate statistical engines that work seamlessly alongside business invariants:

1. **Linked Columns (Move Together) (`linkedColumns`):**
   * Models joint correlation across 2+ numeric/date columns within the same table or across `parent.<col>` / `fk.<fkCol>.<col>` using a **Conditional Gaussian Copula** (default) or a heavy-tailed **Student-*t* Copula** (`tailDegreesOfFreedom` `6`, `3`, or `2.5` so extreme joint crashes/spikes occur together).
   * Features pairwise correlation sliders (`-0.95` to `+0.95`), **`Check & Repair Matrix`** (nearest positive-semidefinite projection for conflicting 3+ column triangles), **`Repeat-Parent / Sibling Consistency`** (`withinParentConsistency` `0.00–0.99`), and a live **`ScatterPreviewChart`**.
2. **Blank Together (Null Groups) (`nullGroups`):**
   * Keeps optional columns all `NULL` together or all populated together at a configured `nullRate`, optionally gated by a SpEL `when` predicate (e.g., shipping columns blank when `status == 'PENDING'`).
3. **Time-Series Drift (AR(1)) (`timeSeriesDrifts`):**
   * Evolves per-entity balances, MRR, or telemetry smoothly across sequential rows via an AR(1) process (`autocorrelation` φ ∈ `[-0.99, 1.0]`, where `1.0` is a random walk) with `driftPerStep`, `driftPctPerStep`, `shockStdDev`, `min`/`max`, `initialValue`/`initialExpression`, and a live **`DriftPreviewChart`**.
4. **Conditional Categories (CPT) (`categoricalDependencies`):**
   * Samples weighted categorical outcomes conditioned on local or parent/FK columns (`givenColumns` → `targetColumn` with `|`-joined lookup keys and `*` fallback).

#### Statistical Fidelity Telemetry (Constant-Memory Quality Report)
Every generation run tracks a constant-memory 2,048-item Algorithm-R reservoir and Welford moments (`StatisticalFidelityMonitor`) and scores generated data directly inside **`Runs → Quality Report → Statistical Fidelity`**:
* **Numeric Curves, Cardinality & Date Lags:** **Kolmogorov–Smirnov distance (`ksDistance`)**, observed vs. target P10 / Median / P90, and `% Match` (`PASS` / `DRIFT` / `LOW_SAMPLE`).
* **Linked Column Pairs:** **Spearman rank correlation** mapped to latent copula `r` (`targetR` vs. `observedR`) plus Student-*t* **top-10% joint tail `%`**.
* **Categoricals, Seasonal Dates & CPTs:** **Total Variation Distance (`TVD`)**.
* **Time-Series Drift:** Observed vs. target **Lag-1 autocorrelation (φ)** and step drift.

---

### 3.7 Built-in Presets & Custom Lookup CSVs (Mismatched Column Names)

* **`Built-in Presets` Tab:** Bind **`PERSON_EMAIL`** (consistent First Name + Last Name + Email) or **`US_ADDRESS`** (consistent Street + City + State + ZIP). Add multiple presets when a table carries separate billing and shipping addresses.
* **`Custom Lookup CSVs` Tab:** Upload any reference CSV (offices, rate cards, ICD-10 codes, GL accounts)—CSV column headers **do not** need to match your SQL column names. Map each **DB Column ← CSV Header** and optionally pick a **Weight Column** for weighted frequency sampling:

![Custom Lookup CSVs tab on core.members](images/04-lookup-csv.png)

---

### 3.8 Parent Rollups (Financial Totals, Filtered `FIRST`/`LAST` & 3-Level Cascades)

Switch to `billing.invoices` via the Breadcrumb Table Switcher and open **`Parent Rollups`**:

![Parent Rollups tab on billing.invoices showing SUM COUNT MIN MAX AVG FIRST LAST with optional WHERE](images/05-parent-rollups.png)

* Supports **`SUM`**, **`COUNT`**, **`MIN`**, **`MAX`**, **`AVG`**, **`FIRST`**, and **`LAST`**, plus optional SpEL **`WHERE`** filters and **`Order By`** columns.
* **Multi-Level Cascading Rollups:** SDG evaluates rollups bottom-up (up to 3 levels, e.g. `invoice_items` → `invoices` → `accounts`) and emits deferred parent `UPDATE`s so every financial hierarchy balances to the cent.

---

### 3.9 SCD Type 2 (Effective-Dated History Chains)

Open the **`SCD Type 2`** tab on any dimension or history table to generate contiguous, non-overlapping effective-dated version chains per entity:

![SCD Type 2 tab configured on billing.invoices with sticky Unsaved Changes bar](images/06-scd2.png)

Toggle **`Enable SCD Type 2`** and configure **Entity Key Column**, **Effective Date Column**, **Expiration Date Column**, optional **Current Flag Column** (`Y`/`N`, `true`/`false`, `1`/`0`), **Open End Date** (`9999-12-31`), **History Start Date** (`TODAY-2y`), and **Min/Max Versions / Entity**.

---

### 3.10 QA Scenarios (Guaranteed Test Personas)

Switch to `banking-db2-zos` → `CORE.MEMBER` and open **`QA Scenarios`** to guarantee an exact number of edge-case or VIP test personas in every run (such as 25 `delinquent_vip` rows with overridden `STATUS_CODE` and `RISK_SCORE`), tracked by name in every Quality Report:

![QA Scenarios tab on CORE.MEMBER showing delinquent_vip guaranteed test persona](images/07-qa-scenarios.png)

---

### 3.11 Connected Multi-Table Preview, Native Bulk Loaders, Direct DB Load & Surgical Rollback

Switch back to `live-pg-mysql-multi-db` and open **`Runs`**. Click **`Preview Graph`** to inspect a live parent → child FK-consistent slice spanning all 3 databases (`pg-core`, `pg-billing`, `mysql-analytics`) before executing a full load:

![Connected Multi-Table Preview modal showing FK-consistent rows across 3 databases](images/12-connected-graph-preview.png)

* **6 Delivery Formats:** Pick any combination of **`SQL Script`**, **`CSV`** (with optional **`Include offline native bulk loader scripts`** generating ready-to-run `bulk-loaders/` scripts: PostgreSQL `psql \copy`, MySQL `LOAD DATA LOCAL INFILE`, SQL Server `bcp`, Oracle `sqlldr` `.ctl`, DB2 `LOAD CLIENT FROM ... OF DEL`), **`JSON`**, **`NDJSON`**, **`Parquet`** (pure Java 25 NIO), and **`Direct DB (JDBC)`**.
* **Table Scope:** Run **`All Tables`**, **`Project Scope`**, or **`Custom Slice`** (pick specific tables + optional dependent children; SDG pulls required FK parents automatically).
* **Direct DB Native Bulk Loaders & Safety:**
  * Per-datasource **`Test Connection`** and **`Copy credentials to all`** (for multi-DB projects), with **`Password (memory only)`**.
  * **Write Mode:** **`APPEND`** (captures live `IDENTITY`/`BIGSERIAL` keys and remaps child FKs automatically) or **`CLEAN_AND_LOAD`**.
  * **Load Engine (`BulkLoadMode`):** **`AUTO`** (selects native `PG_COPY`, opt-in in-memory `MYSQL_LOAD_DATA`, `MSSQL_BULK_COPY`, or tuned `JDBC_BATCH_TUNED` / `JDBC_BATCH`, with automatic safe fallback shown in `BulkLoadReportCard`), **`NATIVE_ONLY`**, or **`JDBC_BATCH`**.
  * **Production Host Guard:** Refuses Direct DB writes to hosts matching `protectedHostPatterns` (default `(?i).*prod.*`, `(?i).*prd.*`) unless explicitly overridden.
  * **Surgical PK-Manifest Rollback:** Every Direct DB run records a gzipped PK manifest (`*.manifest.jsonl.gz`). Open the run's **`Rollback`** tab to surgically delete *only* that run's inserted rows in reverse FK order.

---

## 4. PART III — Templates, Integrations, Copy & Mask, Subsetting, FPE, RBAC & CLI

### 4.1 Templates, Regulatory Checksums & Quality Gates

Open **`Templates`** in the left sidebar to manage reusable generators and CI/CD pass/fail contracts across three sections:

![Templates and Quality Gates view showing Reusable Column Templates, Quality-Gate Assertions, and Active Business-Rule Verification Checks](images/08-templates-quality-gates.png)

1. **Reusable Column Templates & Wildcard Patterns:** Define `PATTERN`, `SEQUENCE`, `REGEX`, `FAKER`, `STRING`, or `RANGE` rules once and bind them across tables by name or wildcard (`*_MEMBER_ID`, `*_IBAN`).
2. **Quality-Gate Assertions:** Set automated post-run thresholds (`Min Rows`, `Max Rows`, `Max Null %`, `Min Distinct`). `sdg generate` exits with code **`2`** in CI/CD if any assertion fails.
3. **Active Business-Rule Verification Checks:** Plain-English inventory of every cross-table invariant attached from **`Rules`** (click **`Manage in Business Rules →`** to toggle or edit).

#### Built-In Regulatory Check-Digit `FAKER` Providers

| Provider | Format & Mathematical Checksum |
|---|---|
| `finance.luhnCard` | 16-digit Luhn-valid test card (`4242...`) |
| `finance.routingNumber` | 9-digit US ABA routing number (mod-10 weighted checksum) |
| `finance.validIban` | ISO 13616 IBAN (`DE`, `GB`, `FR`, `NL`) passing exact **mod-97** check |
| `finance.cusip` | 9-character CUSIP passing mod-10 check digit |
| `finance.isin` | 12-character ISO 6166 ISIN passing Luhn check digit |
| `healthcare.npi` | 10-digit US Healthcare NPI passing Luhn with `80840` prefix |
| `auto.vin` | 17-character ISO 3779 VIN (no `I`/`O`/`Q`) with position-9 check digit |
| `id.validSsn` | Syntactically valid non-reserved US SSN (`001–665` / `667–899`) *(plus `id.testSsn` and `id.testEin` UI presets)* |

---

### 4.2 Integrate: CodeMirror 6 YAML, CI/CD, Data Vending API, Webhooks, Version History & OpenAPI 3.1

Open **`Integrate`** in the left sidebar (or click the **`vN`** pill in the top bar) to access all 5 engineering integration tabs plus the **`OpenAPI 3.1`** explorer link and metadata engine badge:

#### Tab 1 — `sdg-project.yaml` (CodeMirror 6) & Tab 2 — `CI/CD & Spring Boot`
Syntax-highlighted YAML editor with line numbers, Dark/Light OneDark sync, `Mod-s` save, **`Copy YAML`**, **`Download`**, **`Revert`**, and **`Save YAML`**. For IDE autocomplete and validation in VS Code / IntelliJ, reference [sdg-project.schema.json](../sdg-project.schema.json) (JSON Schema draft 2020-12).

![Integrate tab showing CodeMirror 6 YAML specification editor and OpenAPI 3.1 link](images/09-yaml-cicd.png)

Tab 2 (**`CI/CD & Spring Boot`**) generates ready-to-copy snippets pre-filled with your active project and seed for **CLI / Podman**, **GitHub Actions**, **GitLab CI**, and **Spring Boot 4** (`@SdgSeed` and `@SdgVend`):

```java
@SpringBootTest
@SdgSeed(project = "classpath:sdg/sdg-project.yaml", seed = 42,
         bulkLoadMode = BulkLoadMode.AUTO, rollbackAfter = true)
class OrderServiceIT { ... }

// Or check out an exclusive TTL-leased slice from a running SDG Studio server:
@Test
@SdgVend(project = "ecommerce-postgres", scenario = "active-customer", ttlSeconds = 600)
void createsOrderWithIsolatedCustomer(VendingLease lease) {
    var customers = lease.tables().get("shop.customers");
    // Lease is automatically released (and rolled back if DB-seeded) after the test!
}
```

#### Tab 3 — `Data Vending API` (Stateless Slices & Atomic TTL-Leased Pools)
Serve referentially intact synthetic mini-graphs on demand (JSON, SQL, or CSV) or pre-warm exclusive **TTL-leased scenario pools** (`FOR UPDATE SKIP LOCKED` on PostgreSQL/MySQL, optimistic CAS on SQL Server/DB2/Oracle/H2) so parallel Playwright, pytest, and JUnit CI workers never collide on shared test records:

![Integrate Data Vending API tab showing interactive stateless vend controls and curl, Playwright, and JUnit snippets](images/39-integrate-vending-api.png)

* **Scenarios & Pools:** Define reusable scenarios (`Subset Tables`, `Rows/Table`, `JSON`/`SQL`/`CSV`, `Seed Mode` [`SEQUENTIAL`/`RANDOM`/`FIXED`], `Default TTL` `30–86400s`, `Pool Target Size` `0–200`, `Burn after use`, `Auto-replenish`) with 1-click **`Refill`** and **`Checkout`**.
* **Leases & Pool Items:** Track `AVAILABLE`, `CHECKED_OUT`, `CONSUMED`, and `EXPIRED_PENDING_ROLLBACK` leases (30-second background reaper), **`Renew`** active leases, or **`Release / Rollback`** DB-seeded leases by supplying ephemeral one-time target credentials.
* **Canonical API v1 vs. Legacy Alias:** Canonical Platform API v1 paths are `POST /api/v1/projects/{project}/vend`, `/api/v1/projects/{project}/scenarios/{slug}/checkout`, and `/api/v1/projects/{project}/leases/{leaseId}/release` (legacy `/api/v1/vend/{project}/...` aliases remain active with `Deprecation`/`Sunset` headers through Dec 31, 2027).

#### Tab 4 — `Webhooks` (Signed Outbound HMAC-SHA256)
Register up to 25 HTTPS/HTTP endpoints per project for **`run.completed`**, **`run.failed`**, **`schema.drift_detected`**, and **`lease.expired_pending_rollback`**:

![Integrate Outbound Webhooks tab showing HMAC-SHA256 headers and subscribed event chips](images/33-integrate-webhooks.png)

* Auto-generates a `whsec_...` signing secret (displayed once on creation, masked `whsec_••••xxxx` afterward).
* Every delivery includes `X-SDG-Event`, `X-SDG-Delivery`, `X-SDG-Timestamp`, and `X-SDG-Signature: sha256=<hex>` (HMAC-SHA256 over `timestamp + "." + body`), runs on virtual threads with 3 exponential-backoff retries (`1s`, `4s`, `16s`), blocks cloud metadata / SSRF targets, and offers a synchronous **`Test`** ping.

#### Tab 5 — `Version History (vN)`
Every saved YAML change creates an immutable SHA-256 snapshot—inspect any prior revision and click **`Restore vN`** non-destructively:

![Integrate Version History tab showing immutable SHA-256 revisions and Restore button](images/09b-yaml-version-history.png)

#### Unified OpenAPI 3.1 Spec, Zero-JS Explorer & Zero-Dependency SDKs
Click **`OpenAPI 3.1`** in the `Integrate` header (or open `/api/v1/docs` and `/api/v1/openapi.json` directly—both work offline/air-gapped with zero external CDN scripts under strict CSP):

![Server-rendered zero-JS OpenAPI 3.1 Platform API v1 Explorer at /api/v1/docs](images/40-openapi-docs.png)

Zero-dependency typed clients wrap all Platform API v1 endpoints:
* **TypeScript ([`sdg-sdk-ts`](../sdg-sdk-ts/)) — `@sdg-studio/sdk` (Node 18+, Deno, Bun, browsers):**
  ```ts
  import { SdgClient } from '@sdg-studio/sdk';
  const sdg = new SdgClient({ baseUrl: process.env.SDG_URL ?? 'http://localhost:8080', apiKey: process.env.SDG_API_KEY });
  const lease = await sdg.vending.checkout('ecommerce-postgres', 'active-customer', { holder: 'playwright-1', ttlSeconds: 600 });
  try { /* run test with lease.tables */ } finally { await sdg.vending.release('ecommerce-postgres', lease.lease.leaseId); }
  ```
* **Python ([`sdg-sdk-python`](../sdg-sdk-python/)) — `sdg-studio-client` (Python 3.10+):**
  ```python
  from sdg_client import SdgClient
  client = SdgClient("http://localhost:8080", api_key=os.environ["SDG_API_KEY"])
  with client.lease("ecommerce-postgres", "active-customer", holder="pytest-1", ttl_seconds=600) as checked_out:
      print(checked_out["tables"])  # automatically released on context exit
  ```

---

### 4.3 Migrate (Copy & Mask): 4-Step PII Anonymization, Smart Relational Subsetting & FPE Sandbox

Open **`Migrate`** in the left sidebar to stream real rows from a **Read-Only Source DB**, optionally carve a referentially intact slice via **Smart Relational Subsetting**, deterministically mask PII via keyed **HMAC-SHA256** or bijective **Format-Preserving Encryption (FPE)**, prove **0 PII leaks**, and write to a Target Dev/QA DB or masked export files.

#### Step 1 — Connections, FK Strategy, Parallel Workers & Smart Relational Subsetting
![Copy and Mask Step 1 showing Read-Only Source DB, Target Destination, Load Engine, and FK Handling Strategy](images/13-copy-mask-step1.png)

* **Memory-Only Credentials & Guards:** Source/Target passwords and optional HMAC salt stay strictly in React memory. Source connections run `setReadOnly(true)`, Target connections enforce the Production Host Guard, and Source == Target self-overwrite is blocked by default.
* **3 FK Handling Modes:** **`FK-Coherent Subset`** (`FK_COHERENT`), **`Suspend Target FKs`** (`DISABLE_TARGET_FKS`, auto-restored in a `finally` block with optional re-validation), or **`Ignore FKs`** (`IGNORE_FKS`), plus **`Preserve original source PK / Identity IDs`**.
* **Throughput:** Configure **All rows (`0`)** or per-table cap, **Batch Commit Size** (`100–50,000`, default `2,000`), **Parallel Table Workers** (`1x` / `2x` / `4x` / `8x`), **Load Engine** (`AUTO` / `NATIVE_ONLY` / `JDBC_BATCH`), and sanitized per-table `WHERE` filters.

Scroll down in Step 1 to enable **Smart Relational Subsetting (Anchor Slice)**—slice a tiny consistent subset (e.g., 5% of orders or a single tenant) from one anchor table, walk child descendants downward, and transitively close all required parent FKs and self-referencing ancestors upward with **zero orphans** and **zero upward-to-downward explosion**:

![Smart Relational Subsetting panel showing Anchor Slice settings and offline Graph Plan with ANCHOR, DOWNWARD_CHILD, and UPWARD_PARENT closure](images/41-migrate-smart-subset.png)

* Choose **`% of Anchor`** (`0.01–100%`), **`Row Count`**, or **`WHERE Only`**, add optional **`Full-Copy Reference Tables`** (e.g., currencies/countries), **`Exclude Tables from Downward Walk`** (e.g., noisy audit logs), **`Max Downward Depth`**, **`Max Children / Parent`**, and **`Safety Cap / Table`**.
* Click **`Preview Graph Plan (Offline)`** to inspect the exact table traversal roles (`ANCHOR`, `DOWNWARD_CHILD`, `DOWNWARD_AND_UPWARD`, `UPWARD_PARENT`, `FULL_COPY`), or **`Estimate Live Row Counts`** (aggregate counts only—zero raw rows or PKs leave the server).

#### Step 2 — Per-Table PII Masking Policy (24 Strategies) & FPE Sandbox
![Copy and Mask Step 2 showing Auto-Detected PII columns and masking strategy selectors](images/14-copy-mask-step2.png)

* Click **`Auto-Detect PII Columns`** and pick from **24 deterministic masking strategies**:
  * **19 Keyed HMAC-SHA256 / Redaction Strategies:** `FIRST_NAME`, `LAST_NAME`, `FULL_NAME`, `EMAIL`, `EMAIL_PRESERVE_DOMAIN`, `PHONE`, `SSN`, `ADDRESS`, `CITY`, `ZIP`, `COMPANY`, `ACCOUNT_CODE`, `CREDIT_CARD`, `DATE_SHIFT`, `NUMERIC_NOISE`, `NULLIFY`, `CONSTANT`, `TEXT_REDACT`, `HASH_PRESERVE_FORMAT`.
  * **5 Bijective Format-Preserving Encryption (FPE) Strategies** *(10-round unbalanced Feistel + HMAC-SHA256 PRF + Black–Rogaway cycle walking; 0 collisions, ideal for `UNIQUE`/PK/FK columns, reversible with key)*: **`FPE_FORMAT`** (preserves mixed-radix digits/upper/lower/punctuation), **`FPE_CREDIT_CARD`** (preserves BIN prefix, last-4, and Luhn check digit), **`FPE_SSN`**, **`FPE_IBAN`** (preserves country code and valid mod-97 check digits), and **`FPE_INTEGER`** (bounded `[minValue, maxValue]`). Click the gear icon next to any FPE column to configure **`Shared Tweak / Domain`**, **`Keep Prefix`**, **`Keep Suffix`**, **`Min/Max Value`**, and check-digit preservation.
* **PII Separation of Duties:** Once an `EDITOR` or `PROJECT_ADMIN` saves a PII masking policy, a `RUNNER` can execute migrations using it **but cannot disable, omit, or weaken any saved PII mask** (`403 Forbidden` + `PII_POLICY_VIOLATION_BLOCKED` audit entry).

Click **`Test FPE`** to open the in-memory **Deterministic FPE & Masking Sandbox**—verify exact format preservation, Luhn/IBAN check digits, tweak isolation, encrypt → decrypt round-trip, and `0 collisions` before running a migration:

![Deterministic FPE and Masking Sandbox verifying Format preservation, Round-trip bijection, and 0 collisions](images/42-fpe-tester-modal.png)

#### Steps 3 & 4 — Dry-Run Zero-PII-Leak Preview & Audited Execution
* **Step 3 (`Dry-Run Preview`):** Samples ≤ 5 real rows per table in memory (read-only), runs masking, proves **`Zero PII Leak Verified`**, validates target schema compatibility, and previews any FK-suspend DDL statements before writing a single row.
* **Step 4 (`Run & Audit`):** Streams live progress over SSE, displays **Rows Copied**, **PII Values Masked**, **Throughput**, **PII Leak Audit**, **Target Live DB Count**, **`BulkLoadReportCard`**, **`Download Artifacts (.zip)`**, 1-click **`Rollback Target DB`**, and a ready-to-copy `sdg copy-mask` CLI command.

---

### 4.4 Settings: Defaults, Rename/Duplicate/Export/Import, RBAC, JDBC Drivers & Audit Log

Open **`Settings`** in the left sidebar to manage the active project across 4 tabs and 4 compact header actions (**`Rename`**, **`Duplicate`**, **`Export (.zip)`**, **`Import (.zip)`**):

![Settings General and Defaults tab showing project actions, locale, reference date, seed, edge-case injection, and Danger Zone](images/20-project-settings-access.png)

1. **`General & Defaults`:** Configure **Datafaker Locale** (`en-US`, `en-GB`, `en-IN`, `de-DE`, `fr-FR`, `es-MX`, `pt-BR`, `ja-JP`), **Reference Date (`TODAY`)**, **Default Seed**, **Default Rows / Table**, **Edge-Case Injection (%)** (`0–50%`, injecting quotes like `O'Brien`, max-length strings, leap days `2024-02-29`, and numeric min/max boundaries while honoring `CHECK` constraints), and **Danger Zone** (**`Delete Project`**, disabled globally when `SDG_ALLOW_PROJECT_DELETE=false`).
2. **`Members & Access (N)`:** Grant, edit, or revoke per-project roles (`PROJECT_ADMIN`, `EDITOR`, `RUNNER`, `VIEWER`) for **User Emails** or **Teams / Groups** (protected by Last-Admin lockout guards), with an expandable **Role Permissions Reference**.
3. **`JDBC Drivers`:** View bundled PostgreSQL and MySQL driver status alongside native bulk-loader capability badges, and hot-upload enterprise JDBC JARs (`jcc-*.jar`, `mssql-jdbc-*.jar`, `ojdbc11.jar`) without restarting SDG (`APP_ADMIN` only; disabled by default when `SDG_AUTH_MODE=oidc`, override via `SDG_ALLOW_DRIVER_UPLOAD`):

![Settings JDBC Drivers tab showing bundled PostgreSQL and MySQL drivers, bulk loader badges, and enterprise driver upload](images/20b-settings-drivers.png)

4. **`Audit Log (N)`** (`PROJECT_ADMIN` / `APP_ADMIN`): Project-scoped compliance trail of access changes, config saves/restores, webhook changes, masking runs, and blocked PII violations.

---

### 4.5 Role-Based Access Control (PBAC), Read-Only `VIEWER` & Enterprise Admin Portal

#### Capability Matrix (12 Permissions × 4 Project Roles + Global `APP_ADMIN`)

| Role | Scope | Allowed Actions | Blocked Actions |
|---|---|---|---|
| **`VIEWER`** | Per-project | `PROJECT_READ`, `RUN_READ`: inspect schemas, ER graph, rules, YAML, saved PII policies (read-only), previews, and runs. | Cannot edit schemas/rules/YAML, execute runs, create projects, mint tokens, or upload drivers. |
| **`RUNNER`** | Per-project | `VIEWER` + `RUN_EXECUTE`, `RUN_COPY_MASK_EXECUTE`, `RUN_ROLLBACK`, mint project-scoped `RUNNER` API tokens. | Cannot edit schemas/rules/YAML; **PII Separation of Duties** blocks weakening saved PII masks (`403`). |
| **`EDITOR`** | Per-project | `RUNNER` + `PROJECT_EDIT`, `PII_POLICY_EDIT`, `SCHEMA_EDIT`, `REVISION_RESTORE`, register webhooks, manage vending scenarios. | Cannot manage memberships, rename/delete projects, read Audit Log, or open Admin Portal. |
| **`PROJECT_ADMIN`** | Per-project | `EDITOR` + `MEMBERSHIP_MANAGE`, `PROJECT_DELETE`, `AUDIT_READ`, rename/delete project, **Scoped Project Admin Portal**. | Cannot access unassigned projects, global Teams/Users, DBA DDL export, or upload server-wide drivers. |
| **`APP_ADMIN`** | Global | Full **Platform Admin Portal** across all projects, `sdg_teams`, `sdg_users`, Global Audit Log, JDBC Drivers, and offline DBA DDL export. | Cannot self-demote or remove the last remaining `APP_ADMIN`. |

#### Read-Only `VIEWER` Experience (`auditor@sdg.local`)
When signed in as a `VIEWER`, SDG Studio hides all write/run buttons, scopes the Project Selector strictly to granted projects, shows a persistent read-only banner, and presents a read-only **`Saved PII Masking Policy`** view on **`Migrate`**:

![Read-Only VIEWER experience showing read-only banner and Saved PII Masking Policy card](images/21-viewer-readonly-pii.png)

#### Enterprise Admin Portal (`/admin`, via User Profile Menu)
Built for **1,000+ users, 30+ teams, and 100+ projects** with server-side SQL pagination, filtering, and slide-over inspector drawers (`APP_ADMIN` sees all 5 tabs; `PROJECT_ADMIN` sees a scoped 3-tab view):

![Platform Admin Portal All Projects tab with KPI strip, DBA DDL export, Role Guide, and Access actions](images/17-admin-portal-projects.png)

* **Tab 1 — `All Projects`:** Filter by search or dialect, download offline **`DBA DDL`** scripts (`postgresql`, `mssql`, `db2`, `db2_zos`, `oracle`, `mysql`), open **`Role Guide`**, or click **`Access >`** to edit project memberships in a drawer.
* **Tab 2 — `Teams & Groups`** (`APP_ADMIN`): Define reusable internal DB teams (`sdg_teams`)—works even when Microsoft Entra ID / OIDC emits zero group claims (SDG automatically unions IdP groups ∪ DB teams by verified email):

![Admin Portal Teams and Groups tab with Slide-Over Internal DB Team Inspector Drawer](images/18-admin-portal-teams-drawer.png)

* **Tab 3 — `Users & App Admins`** (`APP_ADMIN`): Server-paginated user search with **`User Access Inspector`** drawer to toggle global `APP_ADMIN`, edit DB team memberships, and audit **Effective Project Access** (`DIRECT` vs. `TEAM:...`):

![Admin Portal Users and App Admins tab with Slide-Over User Access Inspector Drawer](images/19-admin-portal-user-drawer.png)

* **Tab 4 — `Global Audit Log`:** Searchable compliance trail filterable by **Security & Denials**, **RBAC & Teams**, and **Projects & Runs**.
* **Tab 5 — `CI/CD API Tokens` (`sdg_pat_...`):** Mint project-scoped API tokens (default `90` days, max `365` days; shown once, stored as SHA-256 hex digest) for `X-SDG-API-Key` or `Authorization: Bearer` automation.

---

### 4.6 Complete Standalone CLI (`sdg`) Reference (All 15 Subcommands)

Run via the shaded JAR (`java -jar sdg-cli/target/sdg-cli.jar ...`), the non-root container image (`podman build --target cli -t sdg-cli -f Containerfile .`), or a GraalVM native release binary.

#### Global Flags, Secret Resolution & Exit Codes
* **Global Flags (inherited by every command):** `--json` (machine-readable output), `-q` / `--quiet`, `-v` / `--verbose`, `--no-color` (also respects `NO_COLOR` env var; interactive TTY displays live progress bars).
* **Zero-Hardcode Secret Precedence (`SecretResolver`):** `(1) --password-stdin` → `(2) --password-env VAR` (process env, then `<projectDir>/.env`, then `./.env`) → `(3) env:VAR` inline → `(4) literal flag`. Vending commands default to `SDG_URL` and `SDG_API_KEY`.
* **Exit Codes:** `0` = success · `1` = runtime/usage/validation error (or warning under `validate --strict`) · `2` = CI quality-gate failure (`diff --fail-on-breaking`, failed `generate` quality-gate assertion, or failed `copy-mask` PII leak check).

#### All 15 Subcommands

| Command | Purpose & Key Flags |
|---|---|
| `init [dir]` | Scaffold starter `sdg-project.yaml` and `schema.sql` (`-n`/`--name`, `--dialect`, `--force`). |
| `doctor` | Inspect Java 25 runtime, heap, loaded JDBC drivers, and optional server readiness (`--drivers-dir`, `--server-url`, `--json`). |
| `inspect` | Summarize tables, columns, PKs, FKs, and `CHECK` constraints from DDL or live DB (`-p`, `-d`, `--dialect`, `--jdbc-url`, `--schema`). |
| `validate` | Validate `sdg-project.yaml` with Rust/`uv`-style diagnostics (`-p`, `--strict`, **`--fix`** applies up to 10 rounds of `RuleConflictFixer` quick-fixes and saves YAML). |
| `diff` *(alias `drift`)* | Compare `--baseline` DDL against `--current` DDL or live DB and list impacted rules (`--fail-on-breaking` exits `2`). |
| `plan` | Print topological insert order, reverse delete order, and deferred cycle FKs (`-p`, `-d`). |
| `profile` | Run Zero-PII profiling against live DB or `--csv` files (`--out-profile`, `--epsilon`, `--k-anonymity`, `--max-rows`, `--apply-masking`). |
| `apply-profile` | Apply an air-gapped `profile.json` onto `sdg-project.yaml` (`-p`, `--profile`, `--overwrite`, `--no-pii`, `--apply-masking`). |
| `generate` | Generate to `JDBC`, `SQL`, `CSV`, `JSON`, `NDJSON`, `PARQUET` (`-f`, `-o`, `--seed`, `--load-mode`, `--bulk-mode`, `--allow-local-infile`, `--bulk-scripts`, `--manifest-dir`, `--report-json`, `--report-md`). |
| `copy-mask` | Stream Source DB → HMAC-SHA256 / FPE masking + optional Smart Relational Subsetting → Target DB/files (`--fk-mode`, `--parallelism 1–8`, `--mask-secret-env`, `--anchor-table`, `--subset-mode`, `--subset-percent`/`--subset-rows`/`--subset-where`, `--subset-dry-run`). |
| `rollback` | Surgically delete prior JDBC run rows via `--manifest <run>.manifest.jsonl.gz` (`--jdbc-url`, `--chunk-size`). |
| `vend` | Vend a stateless mini-graph from a running SDG server (`-p`, `--rows`, `--format`, `--tables`, `--idempotency-key`, `--server-url`, `--api-key`). |
| `checkout` | Atomically check out an exclusive TTL lease from a vending scenario (`-p`, `-s`, `--holder`, `--ttl`, `--format`, `--idempotency-key`). |
| `release` | Release or burn an active vending lease (`-p`, `-l`, `--burn`, `--skip-rollback`). |
| `generate-completion` | Emit Bash/Zsh tab-completion script (`source <(sdg generate-completion)`). |

#### Common CLI Recipes

```bash
# 1. Scaffold a project, verify runtime/drivers, and install shell completions
sdg init ./payments-test --dialect POSTGRESQL
sdg doctor --server-url http://localhost:8080 --json
source <(sdg generate-completion)

# 2. Validate rules (and auto-fix deterministic conflicts) + check breaking schema drift in CI
sdg validate -p examples/enterprise-invariants/sdg-project.yaml --fix --json
sdg diff --baseline ddls/v1.sql --current ddls/v2.sql --dialect DB2_ZOS --fail-on-breaking

# 3. Air-gapped Zero-PII profiling (inside prod VPC) -> apply profile in Dev/QA
sdg profile --jdbc-url "jdbc:postgresql://prod-ro:5432/app" --user ro_user --password-env PROD_RO_PASS \
  --epsilon 2.0 --k-anonymity 5 --out-profile ./profile.json
sdg apply-profile -p ./sdg-project.yaml --profile ./profile.json --apply-masking

# 4. Generate files + offline native bulk scripts + Quality Report proving 0 violations
sdg generate -p examples/enterprise-invariants/sdg-project.yaml \
  -f SQL,CSV,PARQUET --bulk-scripts -o ./output/invariants-run --seed 2026 \
  --report-json ./output/invariants-run/quality-report.json \
  --report-md ./output/invariants-run/quality-report.md

# 5. Direct DB load with native bulk loader + surgical PK-manifest rollback
sdg generate -p examples/ecommerce-postgres/sdg-project.yaml \
  -f JDBC --jdbc-url "jdbc:postgresql://qa-pg:5432/sdg_demo" --user sdg --password-env QA_DB_PASS \
  --load-mode APPEND --bulk-mode AUTO --manifest-dir ./runs
sdg rollback --manifest ./runs/<run-id>.manifest.jsonl.gz \
  --jdbc-url "jdbc:postgresql://qa-pg:5432/sdg_demo" --user sdg --password-env QA_DB_PASS

# 6. Copy & Mask with Smart Relational Subsetting (5% anchor slice) & 4x parallel workers
sdg copy-mask -p workspaces/ecommerce-postgres/sdg-project.yaml \
  --source-url "jdbc:postgresql://staging:5432/appdb" --source-user ro_user --source-password-env SRC_PASS \
  --target-url "jdbc:postgresql://qa:5432/appdb" --target-user qa_user --target-password-env TGT_PASS \
  --mask-secret-env SDG_MASK_SECRET --fk-mode FK_COHERENT --parallelism 4 \
  --anchor-table shop.customers --subset-mode PERCENT --subset-percent 5 -f JDBC,SQL

# 7. Vend, check out, and release isolated test data slices in CI
export SDG_URL="http://localhost:8080" SDG_API_KEY="sdg_pat_..."
sdg vend -p ecommerce-postgres --rows 2 --format SQL --idempotency-key ci-job-42
sdg checkout -p ecommerce-postgres -s active-customer --holder ci-worker-1 --ttl 600 --json
sdg release -p ecommerce-postgres -l <lease-id>
```

---

For deployment topologies, all `SDG_*` environment variables, the 15-table enterprise Liquibase metadata schema, Entra ID / Keycloak / Okta setup, observability & Prometheus metrics, multi-replica scaling, security controls, and Kubernetes manifests, continue to the **[Application Setup, Configuration & Operations Guide](SETUP_AND_OPERATIONS_GUIDE.md)**.
