# Synthetic Data Generator (SDG Studio) — Complete User Guide & End-to-End Walkthrough

Welcome to **SDG Studio**, an open-source (**Apache License 2.0**) enterprise synthetic test data generation and PII anonymization platform for relational databases (**IBM DB2 LUW / z/OS**, **Microsoft SQL Server 2025/2022**, **PostgreSQL 19+**, **MySQL 8.4 LTS**, and **Oracle**).

> Looking for installation, environment variables, Microsoft Entra ID / Keycloak SSO setup, DBA-governed database mode, or Kubernetes deployment? See the companion **[Application Setup & Operations Guide](SETUP_AND_OPERATIONS_GUIDE.md)**.

---

## How This Guide Is Organized

This guide is a **complete, action-by-action walkthrough** covering **100% of SDG Studio's screens, controls, and rules** using two bundled sample projects:

* **Part I — End-to-End Business Rules Scenario (`enterprise-invariants`):** Follow a realistic B2B SaaS Subscriptions, Cost-Center Billing & Payment Fulfillment team from raw SQL DDL to **100%-legal generated data**. For **every single business rule type**, you will learn **why** naive random data breaks real applications, **why** we choose that specific SDG rule pattern, **exact UI steps** to build and live-preview it, and **how** SDG proves **0 violations** in every Quality Report.
* **Part II — Multi-Database Federation & Advanced Data Modeling (`live-pg-mysql-multi-db`):** Walk through generating consistent data across **3 live heterogeneous databases** (`pg-core` PostgreSQL DB 1 + `pg-billing` PostgreSQL DB 2 + `mysql-analytics` MySQL 8.4) using Cross-DB Logical Key Mappings, the Interactive ER Schema Map (Light & Dark), all 15 Column Generators (including Multi-Branch `If / Else If / Else` and `Weighted Mix`), Column-Level Extra Checks, Dynamic Dates & Distributions, Custom Lookup CSVs with mismatched column names, Parent Rollups, SCD Type 2, QA Scenarios, Connected Preview, and Surgical Rollback.
* **Part III — Enterprise Governance, PII Masking & Operations:** Complete walkthrough of **Templates & Quality Gates**, **YAML & CI/CD + Version History**, **Copy & Mask (4-Step PII Anonymization)**, **Settings & Access** (Defaults, Rename/Duplicate/Import/Export, RBAC, JDBC Drivers, Audit Log), **SSO & Read-Only `VIEWER`**, **Enterprise Admin Portal**, and **Standalone CLI**.

---

## Table of Contents

1. [Signing In, Workspace Navigation & Global Ergonomics (Every Action)](#1-signing-in-workspace-navigation--global-ergonomics-every-action)
2. [PART I — Real-World Scenario: Building 100%-Legal Business Data (`enterprise-invariants`)](#2-part-i--real-world-scenario-building-100-legal-business-data-enterprise-invariants)
   * [2.1 The Scenario & Why Naive Random Data Fails](#21-the-scenario--why-naive-random-data-fails)
   * [2.2 Starting in Data Sources & Tables Hub](#22-starting-in-data-sources--tables-hub)
   * [2.3 Managing All Rules in the Business Rules & Lifecycles Hub (and Blue `(i)` Scenario Popovers)](#23-managing-all-rules-in-the-business-rules--lifecycles-hub-and-blue-i-scenario-popovers)
   * [2.4 Rule 1 — Org Chart / Tree Depth Limit (`organizations`)](#24-rule-1--org-chart--tree-depth-limit-organizations)
   * [2.5 Rule 2 — Child Row Count (By Parent) (`workspace_seats`)](#25-rule-2--child-row-count-by-parent-workspace_seats)
   * [2.6 Rule 3 — Step-by-Step History & Live Rule Preview (`subscription_events`)](#26-rule-3--step-by-step-history--live-rule-preview-subscription_events)
   * [2.7 Rule 4 — Add Up to an Exact Total & Double-Entry Balance (`cost_allocations`)](#27-rule-4--add-up-to-an-exact-total--double-entry-balance-cost_allocations)
   * [2.8 Rule 5 — Multi-Parent Junction Tables & No Duplicate Values (`entitlements`)](#28-rule-5--multi-parent-junction-tables--no-duplicate-values-entitlements)
   * [2.9 Rules 6 & 7 — Fill Only One Column (Either / Or), Row Must Pass a Check & Regulatory Checksums (`settlements`)](#29-rules-6--7--fill-only-one-column-either--or-row-must-pass-a-check--regulatory-checksums-settlements)
   * [2.10 Advanced Tier-1 Rules — Same-Owner Tenant Scope, Branching Workflows & No Double-Booking Dates](#210-advanced-tier-1-rules--same-owner-tenant-scope-branching-workflows--no-double-booking-dates)
   * [2.11 Running the Generator & Proving 0 Violations (6/6 Business Invariants PASS)](#211-running-the-generator--proving-0-violations-66-business-invariants-pass)
   * [2.12 Playbook: Designing Business Rules for Your Own Project & Industry Cookbook](#212-playbook-designing-business-rules-for-your-own-project--industry-cookbook)
3. [PART II — Multi-Database Federation & Advanced Modeling (`live-pg-mysql-multi-db`)](#3-part-ii--multi-database-federation--advanced-modeling-live-pg-mysql-multi-db)
   * [3.1 Data Sources, Scope & Cross-Database Logical Key Mappings](#31-data-sources-scope--cross-database-logical-key-mappings)
   * [3.2 Interactive Schema Map (ER Graph — Light & Dark Mode)](#32-interactive-schema-map-er-graph--light--dark-mode)
   * [3.3 Table Editor, Top-Level Tabs & All 15 Column Generators](#33-table-editor-top-level-tabs--all-15-column-generators)
   * [3.4 Column Rule Drawer: Dynamic Dates, Multi-Branch `If / Else If`, Weighted Mix & Extra Column Checks](#34-column-rule-drawer-dynamic-dates-multi-branch-if--else-if-weighted-mix--extra-column-checks)
   * [3.5 Built-in Presets vs. Custom Lookup CSVs (Mismatched Column Names)](#35-built-in-presets-vs-custom-lookup-csvs-mismatched-column-names)
   * [3.6 Parent Rollups (Financial Totals, Filtered `FIRST`/`LAST` & Multi-Level Cascades)](#36-parent-rollups-financial-totals-filtered-firstlast--multi-level-cascades)
   * [3.7 SCD Type 2 (Effective-Dated History Chains)](#37-scd-type-2-effective-dated-history-chains)
   * [3.8 QA Scenarios (Guaranteed Test Personas)](#38-qa-scenarios-guaranteed-test-personas)
   * [3.9 Connected Multi-Table Preview, Custom Slice, Direct DB Load & Surgical Rollback](#39-connected-multi-table-preview-custom-slice-direct-db-load--surgical-rollback)
4. [PART III — Governance, Pipelines, PII Masking & Operations](#4-part-iii--governance-pipelines-pii-masking--operations)
   * [4.1 Templates, Regulatory Checksums & Quality Gates](#41-templates-regulatory-checksums--quality-gates)
   * [4.2 YAML & CI/CD: Spec Editor, Pipeline Snippets & Version History](#42-yaml--cicd-spec-editor-pipeline-snippets--version-history)
   * [4.3 Copy & Mask (Migrate): 4-Step PII Anonymization & Separation of Duties](#43-copy--mask-migrate-4-step-pii-anonymization--separation-of-duties)
   * [4.4 Settings & Access: Defaults, Rename/Duplicate/Import/Export, RBAC, JDBC Drivers & Audit Log](#44-settings--access-defaults-renameduplicateimportexport-rbac-jdbc-drivers--audit-log)
   * [4.5 Role-Based Access Control, Read-Only `VIEWER` & Enterprise Admin Portal](#45-role-based-access-control-read-only-viewer--enterprise-admin-portal)
   * [4.6 Quick-Start Commands & Standalone CLI Reference](#46-quick-start-commands--standalone-cli-reference)

---

## 1. Signing In, Workspace Navigation & Global Ergonomics (Every Action)

### Signing In (`oidc`, `dev`, or `none`)
SDG Studio supports three authentication modes (`SDG_AUTH_MODE`):
* **`oidc` (Enterprise SSO — Production Recommended):** Server-side **Backend-for-Frontend (BFF)** OIDC login with **Microsoft Entra ID**, **Keycloak**, **Okta**, or **Google Workspace**. Sessions use `HttpOnly; SameSite=Lax` cookies with zero tokens in browser JavaScript, and Sign Out performs full OIDC RP-Initiated Logout (`end_session_endpoint`).
* **`dev` (Local Dev Role Switcher):** Switch instantaneously between 5 demo personas (`APP_ADMIN`, `PROJECT_ADMIN`, `EDITOR`, `RUNNER`, `VIEWER`) from the user menu with no external IdP.
* **`none` (Open Local Quickstart):** Single-user local access with no sign-in gate.

![SDG Studio Enterprise OIDC Sign-In Gate](images/16-sso-signin-gate.png)

> **Zero Password Storage:** SDG Studio **never stores or creates passwords**. Passwords & MFA stay inside your corporate Identity Provider, while project/team roles live in SDG's metadata database.

### Top Navigation Bar — Every Action

| Control | What It Does |
|---|---|
| **Project Switcher Dropdown** | Lists **only** projects granted to you (grouped into **My Projects** and **Sample Projects**) with an inline role pill beside each project. Switching projects immediately scopes every screen and run list. |
| **`SAMPLE` / `N DBS` Badges** | Identifies bundled sample workspaces and multi-database federated projects. |
| **Version Pill (`v1`)** | Shows the current optimistic-locking revision. Click it from anywhere to jump straight to **YAML & CI/CD → Version History** (with `← Back` navigation). |
| **`Jump to table or page... ⌘K`** | Spotlight command palette (`⌘K` on macOS, `Ctrl+K` on Windows/Linux) to jump instantly to any table, project, screen, or action. |
| **`Auto-Configure`** | Analyzes SQL types, column names, `CHECK` constraints, and foreign keys to propose realistic rules without overwriting your custom rules (`PROJECT_EDIT`). |
| **`+ New Project`** | Creates a new private project where you are automatically granted `PROJECT_ADMIN`. |
| **User Profile Menu (`[Avatar] Name ▾`)** | Opens your identity card showing your **Active Role badge** (`APP_ADMIN`, `PROJECT_ADMIN`, `EDITOR`, `RUNNER`, `VIEWER`), email, OIDC provider, Dev Persona Switcher (in `dev` mode), **Platform / Project Admin Portal** shortcut, **CI/CD API Tokens** shortcut, and **Sign Out**. |
| **Theme Toggle (Moon / Sun)** | Toggles Light Mode and Dark Mode across the entire app, drawers, and ER Graph canvas. |

### Clean Left Sidebar (8 Project Sections)
Drag the vertical right edge of the sidebar (`210px`–`420px`, persisted in `localStorage`). The sidebar stays clean and focused on 8 project destinations:
1. **`Schema`** *(badge = total table count; shows a subtle indented active-table indicator while editing a specific table)*
2. **`Graph`** *(interactive ER diagram with drag-to-connect logical keys)*
3. **`Rules`** *(badge = total active project business rules)*
4. **`Templates`** *(badge = templates + assertions + verification checks)*
5. **`Integrate`** *(CodeMirror 6 YAML, CI/CD snippets, Data Vending API, HMAC-SHA256 Webhooks, Version History, OpenAPI 3.1 link)*
6. **`Runs`** *(badge = project run count; includes Cancel & PII Compliance Attestation)*
7. **`Migrate`** *(badge = PII columns configured; Copy & Mask + FPE + Smart Subsetting)*
8. **`Settings`**

### Global UX & Safety Controls
* **Breadcrumb + `← Back` + Instant Table Switcher:** Opening any table renders a persistent breadcrumb bar (`← Back to Schema  |  project / Tables / [table switcher ▾]`) so you always know where you came from and can switch between sibling tables in one click.
* **Clean History API Routing (`/projects/<project>/tables/<table>`, `/admin`):** Browser Back/Forward, Page Refresh, and shared deep links land directly on the exact project, screen, and table (legacy `#/p/...` bookmarks automatically upgrade via `replaceState`).
* **Sticky Unsaved-Changes Bar + Undo (`⌘Z`) + Review Diff + `⌘S`:** Any rule or YAML edit reveals a sticky bottom bar (`Unsaved Changes` · **`Undo`** · **`Review diff`** · **`Discard Changes`** · **`Save Changes ⌘S`**) backed by a 25-step draft undo stack and a browser close/refresh guard.
* **1-Click `Undo` Toasts & `Esc` Key:** Deleting any business rule pops a 6-second **`Undo`** notification; deleting a multi-step **Step-by-Step History** or **Workflow with Branches & Loops** requires confirmation first; pressing **`Esc`** exits any inline rule edit immediately.

---

## 2. PART I — Real-World Scenario: Building 100%-Legal Business Data (`enterprise-invariants`)

### 2.1 The Scenario & Why Naive Random Data Fails

Imagine your engineering & QA team is launching a **B2B SaaS Subscriptions, Cost-Center Billing & Payment Fulfillment** platform with **9 relational tables**:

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
1. **Broken Organization Trees:** Random `parent_org_id` values create infinite cycles (`Org A → Org B → Org A`) or 18-level hierarchies that crash recursive org-rollup queries.
2. **Illegal Seat Quotas:** Random child counts assign 5 seats to a `SOLO` organization (which allows 0 extra seats!) and 0 seats to an `ENTERPRISE` organization (which requires 3–6 seats).
3. **Impossible Event Timelines:** Random events generate `CLOSED` *before* `CREATED`, emit `CLOSED` on `ACTIVE` accounts, or land on Sundays with out-of-order dates.
4. **Penny-Drift Accounting Failures:** Random percentages in `cost_allocations` sum to `99.98%` or `142.30%` instead of exact `100.00%`—causing billing reconciliation jobs to abort.
5. **Duplicate Active Entitlements & Out-of-Window Dates:** Random rows give the same org **two `ACTIVE` SSO entitlements** at once, or activate an entitlement outside its `service_plans` effective window `[eff_date, exp_date]`.
6. **Corrupt Payment Rails & Fake Bank Numbers:** Random nullable FKs populate **both** `bank_account_id` AND `card_id` (or neither!) on the same `settlements` row, generate negative amounts, or emit invalid routing/IBAN/card digits rejected by payment middleware.

Below is how we solve **all 7 problems** in SDG Studio—constructively on the first pass (`O(N)`) and verified with **0 violations**.

---

### 2.2 Starting in Data Sources & Tables Hub

Select **`enterprise-invariants (Sample)`** in the top Project Switcher and open **`Data Sources & Tables`**. All 9 tables appear as modern scannable cards displaying row counts, column/FK counts, and colored badges for every active business rule:

![Data Sources and Tables Hub for enterprise-invariants](images/25-enterprise-tables-hub.png)

* **Filter by `With Rules (6)`** to focus solely on tables carrying business rules, or switch **`Cards` ↔ `List`** for compact browsing on 100+ table schemas.
* Click **`Columns`** on any card to configure column generators (for example, `bank_accounts.routing_num` = `finance.routingNumber`, `bank_accounts.iban` = `finance.validIban`, and `payment_cards.card_number` = `finance.luhnCard` so every generated payment instrument passes real mathematical check digits).
* Click **`Business Rules`** (or any colored rule pill on a card) to jump directly into that table's Business Rules tab.

---

### 2.3 Managing All Rules in the Business Rules & Lifecycles Hub (and Blue `(i)` Scenario Popovers)

Click **`Business Rules & Lifecycles`** in the left sidebar to see all active rules across the entire project in plain English:

![Business Rules and Lifecycles Hub showing all 8 plain-English patterns and blue info popovers](images/22-business-rules-overview.png)

From this single command center you can:
* **Create any new rule** via the **8 plain-English pattern cards** at the top:
  1. **Child Row Count (By Parent)** (`parentCardinalityRules`)
  2. **Step-by-Step History** (`lifecycleChain`)
  3. **Workflow with Branches & Loops** (`stateMachine`)
  4. **Add Up to an Exact Total** (`siblingSplits`)
  5. **Keep Within Same Owner / Tenant** (`scopedForeignKeys`)
  6. **No Double-Booking (Date Ranges)** (`nonOverlappingRanges`)
  7. **Fill Only One Column (Either / Or)** (`exclusiveGroups`)
  8. **No Duplicate Values** (`logicalUniqueKeys`)
* **Click the blue `(i)` button** on **any** pattern card, Add-Rule wizard header, or Table Editor accordion header to open a self-contained **Scenario & Field-by-Field Example Popover** showing the tables involved, the problem without the rule, exact example values for every input box, and what SDG generates:

![Blue Info Icon Scenario Popover for Keep Within Same Owner Tenant](images/30-business-rules-info-popover.png)

* **Toggle `Quality Check` (`Verified` / `Off`)** inline on every rule to attach or detach automated Quality-Report verification—zero double entry.
* Click **`Edit Rule`** to open the **Slide-Over Rule Editor Drawer** right on top of this screen (never losing your overview!), or click the external-link icon to open the full table editor.
* Click the **Trash** icon to delete any rule (with a 6-second **`Undo`** toast, and confirmation on multi-step histories/workflows).

---

### 2.4 Rule 1 — Org Chart / Tree Depth Limit (`organizations`)

* **The Business Problem:** `organizations.parent_org_id` references `organizations.org_id`. Naive FK sampling creates cycles (`A → B → A`) and unbounded nesting depth.
* **Why We Choose `Org Chart / Tree Depth Limit` (`selfRefHierarchy`):** SDG's `SelfReferenceHierarchyTracker` builds a guaranteed **acyclic forest** in `O(1)` per row where every root has depth 1 and no node ever exceeds `Max Tree Depth`.
* **How to Configure:**
  1. Open `public.organizations` → **`Business Rules & Lifecycles`** tab.
  2. Notice the helpful **parent / root table banner** with 1-click links to all 5 child tables (`cost_allocations →`, `entitlements →`, `settlements →`, `subscription_events →`, `workspace_seats →`).
  3. Expand **`Org Chart / Tree Depth Limit`**: set **`Max Tree Depth = 4`** and **`Top-Level Root Chance (%) = 10%`**.
  4. On the **`Parent Rollups (1)`** tab of `organizations`, we also attach `closed_date = LAST(subscription_events.event_date WHERE event_type == 'CLOSED' ORDER BY event_seq)` so every churned organization's `closed_date` matches its exact closing event date!

![Organizations Root Table and Org Chart Tree Depth Limit](images/29-business-rules-tree-rollup.png)

---

### 2.5 Rule 2 — Child Row Count (By Parent) (`workspace_seats`)

* **The Business Problem:** In our SaaS billing rules, seat counts strictly depend on the parent organization's `plan_tier`:
  * `ENTERPRISE` → **3 to 6** seats
  * `TEAM` → **exactly 2** collaborator seats
  * `SOLO` → **0** additional seats
* **Why We Choose `Child Row Count (By Parent)` (`parentCardinalityRules`):** Instead of one flat `min..max` range across all parents, SDG evaluates rules top-to-bottom per parent row (first match wins; unmatched parents automatically get `0` rows—making it equally ideal for subtype tables like `auto_claims` / `home_claims`).
* **How to Configure (Guided Wizard):**
  1. On **Business Rules & Lifecycles**, click the **`Child Row Count (By Parent)`** card to open the Guided Wizard (notice the blue **`(i)`** button right beside the modal title for instant field help):
     ![Guided Rule Creation Wizard showing plain-English title and blue info icon](images/24-business-rules-wizard.png)
  2. Pick **`public.workspace_seats`** (SDG automatically detects its linked parent `public.organizations`).
  3. Under **`2. When parent row matches`**, use the plain-English dropdowns: `plan_tier` · `equals (=)` · `ENTERPRISE`.
  4. Set **`Minimum = 3`**, **`Maximum = 6`**, keep **`Automatically verify 0 violations in Quality Report`** ON, and click **`Create Business Rule`**.
  5. Repeat for `TEAM` (`2..2`, setting optional fixed column `seat_role = COLLABORATOR`) and `SOLO` (`0..0`). Press **`⌘S`** to save.

---

### 2.6 Rule 3 — Step-by-Step History & Live Rule Preview (`subscription_events`)

* **The Business Problem:** Every organization's subscription history must:
  1. Start with **1× `CREATED`** on the org's `created_date`,
  2. Optionally have **0–3× `UPGRADED`** events **15–120 days apart** on business days (`Mon–Fri`), and
  3. End with **1× `CLOSED`** **30–180 days later** *only when* `organizations.account_status = CHURNED`.
* **Why We Choose `Step-by-Step History` (`lifecycleChain`):** Constructively emits per-parent sequences (`event_seq = 1, 2, 3…`) with strictly monotonic dates anchored to a parent column—eliminating illegal state orders like `CLOSED` before `CREATED`. *(Tip: Step-by-Step History also solves **Per-Parent Role Slot Caps**, such as `1 OWNER + 0..1 BILLING_ADMIN + 1..4 MEMBER`!)*
* **How to Configure & Live-Preview Inside the Slide-Over Drawer:**
  1. In **Business Rules & Lifecycles**, click **`Edit Rule`** on `public.subscription_events` (opens the right-hand Drawer without leaving the overview).
  2. In **1. Lifecycle Timeline Settings**, set `Parent Table = public.organizations`, `Sequence # Column = event_seq`, `Increasing Event Date Column = event_date`, **`Start Event Dates From = Start from organizations.created_date`**, and toggle **`Snap lifecycle dates to business days (Mon–Fri)`**.
  3. In **2. Ordered Steps** & **3. Add / Edit Step**, add the 3 steps (reorder anytime with **`↑` / `↓`**, edit inline with **Pencil**, or remove with **Trash**).
  4. Click **`Test & Preview Rows`** at the top of the drawer to verify generated rows live against your draft before saving:

![Slide-Over Rule Editor Drawer with Step-by-Step History and Live Rule Preview](images/23-business-rules-drawer.png)

Look at the **Live Rule Preview (8 rows)** in the screenshot above:
* `org_id 10001`: `seq 1 CREATED (2021-04-13)` → `seq 2 UPGRADED (2021-08-02)` → `seq 3 UPGRADED (2021-09-21)` → `seq 4 UPGRADED (2021-11-08)` — strictly increasing weekdays!

---

### 2.7 Rule 4 — Add Up to an Exact Total & Double-Entry Balance (`cost_allocations`)

* **The Business Problem:** Each organization splits its monthly SaaS invoice across 1–4 department cost centers in `cost_allocations.allocation_pct`. Accounting rejects any organization whose shares sum to `99.99%` or `100.01%`.
* **Why We Choose `Add Up to an Exact Total` (`siblingSplits`):** SDG partitions the target total in **exact integer minor units** (cents/basis points) across all sibling rows of a parent, guaranteeing **exact `100.00%` with zero floating-point rounding drift**.
* **How to Configure & Edit Inline:**
  1. Open `public.cost_allocations` → **`Business Rules & Lifecycles`** → expand **`Add Up to an Exact Total`**.
  2. Choose **`How Should Numbers Add Up?`**:
     * **`Split to Exact Total (e.g. 100%)`** (`PARTITION`): Enter **`Exact Total per Parent = 100`** (or pick a parent numeric column under **`Match Parent Column Total (optional)`**, e.g. `Match invoices.total_amount`), **`Number Column to Split = allocation_pct`**, and **`Min Share per Row = 5`**.
     * **`Double-Entry Balance (Debits = Credits)`** (`BALANCED_PAIRS`): Balances ledger lines so `SUM(DEBIT) == SUM(CREDIT)` per parent (with an optional Debit/Credit indicator column or signed `+/-` amounts summing to `0.00`).
  3. Click the **Pencil** icon anytime to edit inline—click **`Update Split`** or red **`Cancel Edit`** (or press **`Esc`**):

![Inline Editing Add Up to an Exact Total Rule on public.cost_allocations](images/27-business-rules-split-edit.png)

---

### 2.8 Rule 5 — Multi-Parent Junction Tables & No Duplicate Values (`entitlements`)

* **The Business Problem:** `public.entitlements` is a **multi-parent junction table** linking **`organizations`** (`org_id`) AND **`service_plans`** (`plan_id`). Two business rules apply:
  1. An organization can have **at most one `ACTIVE`** entitlement per `feature_module` (e.g., `SSO`, `AUDIT_API`, `BI_CONNECTOR`), while historical `EXPIRED` / `REVOKED` rows may repeat—a partial unique constraint often missing in SQL DDL.
  2. Each entitlement's `activated_on` date must fall inside its linked service plan's active window `[service_plans.eff_date, service_plans.exp_date]`.
* **Why We Choose `Multi-Parent Context` + `No Duplicate Values` (`logicalUniqueKeys`):**
  * SDG detects all parent FKs and displays the **`MULTI-PARENT TABLE (2 PARENTS)`** banner with a **`Primary driver`** dropdown (`public.organizations`) while automatically exposing columns from **every linked parent table** in visual condition dropdowns (`#parent[...]` for primary, `#fk['plan_id'][...]` for secondary parents!).
  * **`No Duplicate Values`** (`logicalUniqueKeys`) enforces filtered uniqueness in memory during streaming generation without requiring a physical SQL partial index.
* **How to Configure:**
  1. Open `public.entitlements` → **`Business Rules & Lifecycles`** tab.
  2. Expand **`No Duplicate Values`**: set `Columns That Cannot Repeat Together = [org_id, feature_module]` and `Only Apply When Row Matches = status equals (=) ACTIVE`.
  3. On the **`Columns`** tab, `activated_on` uses `RANGE` with `startDate: "#fk['plan_id']['eff_date']"` and `endDate: "#fk['plan_id']['exp_date']"` so every activation date is strictly valid for that plan!

![Multi-Parent Table and No Duplicate Values on public.entitlements](images/26-business-rules-multiparent.png)

---

### 2.9 Rules 6 & 7 — Fill Only One Column (Either / Or), Row Must Pass a Check & Regulatory Checksums (`settlements`)

* **The Business Problem:** `public.settlements` links to **3 parents** (`organizations`, `bank_accounts`, `payment_cards`). Every settlement must:
  1. Populate **either** `bank_account_id` **OR** `card_id` — **never both and never neither**,
  2. Always have a strictly positive **`amount > 0`**, and
  3. Reference bank accounts and cards whose `routing_num`, `iban`, and `card_number` pass real regulatory check-digit validation (`finance.routingNumber`, `finance.validIban`, `finance.luhnCard`).
* **Why We Choose `Fill Only One Column (Either / Or)` + `Row Must Pass a Check`:**
  * **`exclusiveGroups`** guarantees **EXACTLY 1** (`Must Fill Exactly One = ON`) or **AT MOST 1** (`OFF`) nullable branch is populated while forcing sibling branches to `NULL`.
  * **`rowInvariants`** verifies any custom row predicate (including **Column-vs-Column** comparisons via the **`Value | Another Column`** toggle!) during generation with automatic deterministic retries.
* **How to Configure:**
  1. Open `public.settlements` → **`Business Rules & Lifecycles`** tab.
  2. Expand **`Fill Only One Column (Either / Or)`**: pick `Nullable Columns = [bank_account_id, card_id]`, toggle **`Required = ON`**, click **`+ Add XOR`**.
  3. Expand **`Row Must Pass a Check`**: set `Every generated row must satisfy: amount greater than (>) 0`, click **`+ Add Row Rule`**, and press **`⌘S`**.

![Fill Only One Column Either Or and Row Must Pass a Check on public.settlements](images/28-business-rules-xor-row.png)

---

### 2.10 Advanced Tier-1 Rules — Same-Owner Tenant Scope, Branching Workflows & No Double-Booking Dates

Beyond the core 7 patterns above, SDG Studio includes **three enterprise constructive engines** built right into **Business Rules & Lifecycles** and every table's Business Rules tab (click the blue **`(i)`** icon on each accordion for a full scenario walkthrough):

![Workflow with Branches and Loops and Keep Within Same Owner Tenant panels](images/31-business-rules-state-machine-intervals.png)

#### A. Keep Within Same Owner / Tenant (`scopedForeignKeys` + `SCOPED_FK`)
* **When to use it:** Multi-tenant diamond joins where a child row references both an owner (`org_id`) and a second resource (`bank_account_id`), and SQL FKs alone would let SDG mix Org #12's settlement with Org #99's bank account!
* **How it works:** `ScopedForeignKeyIndex` partitions the target parent pool by `Owner Column on Target Table` (`matchColumn`) into an **`O(1)` lookup map** (zero cost when unused) and populates scoped FKs in Pass 2 after `Matching Owner Column on This Table` (`localColumn`) is set. Supports 3 fallback policies (`NULL_IF_NULLABLE`, `ANY_PARENT`, `ERROR`) and verifies **`0 cross-owner leaks (100% tenant-isolated)`** via `SCOPED_FK`.
```yaml
scopedForeignKeys:
  - name: Settlement bank account belongs to same org
    fkColumns: [bank_account_id]
    matchColumn: org_id
    localColumn: org_id
    fallbackPolicy: NULL_IF_NULLABLE
```

#### B. Workflow with Branches & Loops (`stateMachine` + `STATE_MACHINE`)
* **When to use it:** Real workflows that don't follow a straight line — e.g., insurance claims or loan approvals that branch (`IN_REVIEW → APPROVED (70%) | REJECTED (30%)`), conditionally route high-value items (`when: "#parent['claim_amount'] > 10000" → MANUAL_AUDIT`), or loop back (`REJECTED → APPEALED → IN_REVIEW`).
* **How it works:** `StateMachinePlanner` runs deterministic weighted random walks per parent row with `Max Events per Parent` (`maxTransitions`), `Max Repeats per Status` (`maxVisitsPerState`) loop caps, optional Mon–Fri snapping, and `#parent`/`#step` guards. Verified automatically via `STATE_MACHINE` (`0 illegal transitions`).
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
* **When to use it:** Room reservations, physician shifts, equipment loans, shared desk capacity (`maxConcurrent: 2`), or contiguous seasonal rate windows (`contiguous: true` so `next.start == prev.end + 1 day`).
* **How it works:** `IntervalSchedulePlanner` schedules conflict-free `[startColumn, endColumn]` intervals per partition (`No Overlap Per`) in **`O(N log k)`** using a retry-safe min-heap (`O(1)` when `maxConcurrent == 1`), honoring `Min/Max Duration`, `Min/Max Gap`, Mon–Fri business-day snapping, and `Blackout Dates` (`YYYY-MM-DD`). Verified via `NON_OVERLAPPING_RANGE` (`0 overlaps, 100% conflict-free`).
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

### 2.11 Running the Generator & Proving 0 Violations (6/6 Business Invariants PASS)

Now click **`Generate & Runs`** in the left sidebar and click **`Run Generator`**. Within **0.80 seconds**, SDG generates all **1,338 rows** across all 9 tables in topological order, executes the `organizations.closed_date` rollup cascade, streams every invariant check, and produces a provable **Quality Report**:

![Generate and Runs Completed Quality Report proving 6/6 Business Invariants PASS](images/11-generate-runs.png)

Every single business invariant passes with **0 violations (100% legal)**:
* `PASS` — **ENTERPRISE orgs always have 3-6 seats** (`0 violations across 43 matching parents`)
* `PASS` — **SOLO orgs always have 0 additional seats** (`0 violations across 39 matching parents`)
* `PASS` — **Subscription lifecycle starts with CREATED and advances monotonically** (`0 violations across 100 lifecycle chains`)
* `PASS` — **Cost-center allocations sum to exact 100.00%** (`0 violations across 100 sibling groups`)
* `PASS` — **At most 1 ACTIVE entitlement per org + feature_module** (`0 duplicates across 135 rows`)
* `PASS` — **Settlements use exactly one rail (`bank_account_id` XOR `card_id`)** (`0 XOR violations across 153 rows`)

---

### 2.12 Playbook: Designing Business Rules for Your Own Project & Industry Cookbook

Whenever you create a new project (**`+ New Project`** → upload DDL or connect Live DB → click **`Auto-Configure`**), walk through these **7 questions** to map your business requirements directly onto SDG rules:

| # | Question About Your Business Domain | Choose This SDG Rule |
|---|---|---|
| 1 | *"Does the number of child rows vary by a parent attribute (tier, type, region, status) — or is this a subtype table?"* | **Child Row Count (By Parent)** (`parentCardinalityRules`) |
| 2 | *"Must child rows follow a linear ordered timeline (`A → B* → C?`), OR fixed per-parent role slots (`1 OWNER + 0..1 ADMIN`)?"* | **Step-by-Step History** (`lifecycleChain`) |
| 3 | *"Can a workflow fork into mutually exclusive branches (`APPROVED` vs `REJECTED`) or loop back (`APPEALED → IN_REVIEW`)?"* | **Workflow with Branches & Loops** (`stateMachine`) |
| 4 | *"Must sibling rows add up to `100.00%`, match a parent total column, or balance `SUM(DEBIT) == SUM(CREDIT)`?"* | **Add Up to an Exact Total** (`siblingSplits`) |
| 5 | *"Must a foreign key stay strictly inside the same tenant/org/customer (prevent cross-owner diamond joins)?"* | **Keep Within Same Owner / Tenant** (`scopedForeignKeys`) |
| 6 | *"Must start/end date ranges never overlap per room/resource (or run back-to-back with zero gap / max concurrency)?"* | **No Double-Booking (Date Ranges)** (`nonOverlappingRanges`) |
| 7 | *"Must a row fill either Column A OR Column B, prevent filtered duplicates, obey a row check (`colA < colB`), or cap tree depth?"* | **Fill Only One Column (Either / Or)** / **No Duplicate Values** / **Row Must Pass a Check** / **Org Chart / Tree Depth Limit** |

#### Multi-Industry Reference Cookbook

| Industry | Plain-English Business Rules | SDG Studio Setup |
|---|---|---|
| **Multi-Tenant SaaS & FinTech** | Settlements reference a bank account belonging to the **same `org_id`**, never mix ACH + card, balance `SUM(DEBIT) == SUM(CREDIT)`, and use valid ABA routing + IBAN check digits. | `settlements`: **Keep Within Same Owner / Tenant** (`bank_account_id` → `org_id`) + **Fill Only One Column (Either / Or)** · `journal_lines`: **Add Up to an Exact Total** (`Debits = Credits`) · `bank_accounts`: Faker `finance.routingNumber` & `finance.validIban` |
| **Insurance Claims** | `AUTO` policies generate 1–3 `auto_claims`; claim adjudication forks `SUBMITTED → IN_REVIEW → APPROVED / REJECTED → APPEALED → IN_REVIEW`; high-value claims route to `MANUAL_AUDIT`; co-insurance sums to `100.00%`; valid ISO 3779 VINs. | `auto_claims`: **Child Row Count (By Parent)** · `claim_events`: **Workflow with Branches & Loops** (`when: "#parent['claim_amount'] > 10000"`) · `coinsurance`: **Add Up to an Exact Total** (`100.00%`) · `vehicles.vin`: Faker `auto.vin` |
| **Hospitality & Healthcare Scheduling** | Rooms/clinics never double-book (`maxConcurrent: 1`), skip holidays, and seasonal rate windows run back-to-back with zero gap; shared coworking pods allow up to 2 simultaneous bookings. | `bookings`: **No Double-Booking (Date Ranges)** (`No Overlap Per = room_id`, `Blackout Dates`) · `rate_windows`: **No Double-Booking** (`Back-to-back = ON`) · `pods`: `Max Allowed at Same Time = 2` |
| **E-Commerce & Logistics** | Orders progress `CREATED → PAID → SHIPPED → DELIVERED`; split payments equal `orders.total_amount`; 1 `DEFAULT` shipping address per customer; `orders.total_amount = SUM(order_items.line_total)`. | `order_events`: **Step-by-Step History** · `order_payments`: **Add Up to an Exact Total** (`Match orders.total_amount`) · `addresses`: **No Duplicate Values** `(customer_id)` when `is_default = Y` · `orders`: Parent Rollup `SUM(order_items.line_total)` |

> **Built for 50 to 1,000+ Tables:** `ParentProjectionAnalyzer` statically scans all `#parent` and `#fk` references upfront, caches *only* the specific parent columns referenced, and automatically **evicts each parent table from RAM** the moment its final child table finishes streaming.

---

## 3. PART II — Multi-Database Federation & Advanced Modeling (`live-pg-mysql-multi-db`)

Switch the top Project Switcher to **`live-pg-mysql-multi-db (Sample)`** to see how SDG Studio handles **multi-database federation** (PostgreSQL DB 1 + PostgreSQL DB 2 + MySQL 8.4) and all advanced single-table/cross-table generators.

### 3.1 Data Sources, Scope & Cross-Database Logical Key Mappings

Open **`Data Sources & Tables`** to inspect all 3 connected databases (`pg-core`, `pg-billing`, `mysql-analytics`) and all 5 tables across them:

![Data Sources and Tables Hub — live-pg-mysql-multi-db](images/01-datasources.png)

* **`+ Add Data Source`:** Add additional heterogeneous databases to a project.
* **`Upload DDL` / `Live DB`:** Upload `.sql` DDLs or connect via JDBC to **Test Connection**, **Discover Schemas**, **Browse & Pick Specific Tables + Auto-Resolve Dependencies**, **Introspect**, or run **Privacy-Safe Auto-Profile** (aggregate-only stats, zero raw rows copied).
* **`Table Scope`:** On 100–1,000+ table schemas, focus the workspace on your team's core tables while keeping required FK parents linked.
* **Switch to `Logical & Cross-DB Mappings (3)`** to view and add cross-database relationships that SQL cannot enforce natively (plus 1-click **Suggested Cross-Database Links**):

![Logical and Cross-DB Key Mappings Tab in live-pg-mysql-multi-db](images/01b-datasources-mappings.png)

---

### 3.2 Interactive Schema Map (ER Graph — Light & Dark Mode)

Click **`Schema Map (ER Graph)`** in the left sidebar to inspect physical foreign keys (solid lines) alongside cross-database/logical mappings (dashed teal lines):

![Interactive Multi-DB ER Schema Map — Light Mode](images/02-er-schema-map.png)

* **Drag-to-Link Any Column (`SCHEMA_EDIT`):** Drag any column's side handle onto another table's column handle to create a Cross-DB / Logical Mapping visually (with a **Swap Parent ↔ Child** toggle).
* **Lineage Hover & Click Navigation:** Hover any table node to highlight upstream/downstream lineage; click a table node to open it in the Table Editor.
* **Toolbar Actions:** Filter with **`Focus table...`**, toggle **`Horizontal` / `Vertical`** layout, **`Export SVG`**, or **`Reset Layout`**.

Toggle the Moon icon in the top-right header for native Dark Mode across the entire ER canvas and MiniMap:

![Interactive Multi-DB ER Schema Map — Dark Mode](images/15-dark-mode-er-map.png)

---

### 3.3 Table Editor, Top-Level Tabs & All 15 Column Generators

Click **`Columns`** on the `members` card in **Data Sources & Tables** (or pick any table from the Breadcrumb Table Switcher or `⌘K`):

![Table Editor with Breadcrumb Table Switcher and Top-Level Tabs](images/03-table-rules-editor.png)

* **Table Population Modes:** `Generate synthetic rows` (`GENERATE`), `Skip table` (`SKIP`), `Use existing rows from live DB` (`EXISTING_DB`), or `Load static rows from CSV file` (`SEED_FILE` with inline CSV upload).
* **Row Count Strategy:** **Fixed row count**, **Per parent record** (`Uniform` or `80/20 Skew (Zipf)`), or **Automatic Business-Rule Driven** (Step-by-Step History / Branching Flow / Child Row Count).
* **Unified Top-Level Tabs (Zero Scrolling):** Switch directly between **`Columns`**, **`Business Rules & Lifecycles`**, **`Built-in Presets`**, **`Custom Lookup CSVs`**, **`SCD Type 2`**, **`Parent Rollups`**, and **`QA Scenarios`** right below the table header.
* **`Preview Sample Rows`:** Populates a live `Sample Value` column right inside the Columns grid using your current draft rules.

#### All 15 Built-In Column Generators

| Generator Type | Best Used For | Example Config | Example Output |
|---|---|---|---|
| **Auto (`AUTO`)** | Smart inference from SQL type, length, `CHECK` constraints, and name | `CHECK (status IN ('ACTIVE','PENDING'))` | `ACTIVE`, `PENDING` |
| **Sequence (`SEQUENCE`)** | Zero-padded counters or numeric IDs | `%09d` from `200000001` | `200000001`, `200000002` |
| **Pattern Mask (`PATTERN`)** | Fixed-format IDs (`#` digit, `?` upper, `a` lower, `*` alnum) | `INV-####-????` | `INV-4821-KQZR` |
| **Regex (`REGEX`)** | Custom structured codes | `[A-Z]{3}-[0-9]{6}` | `TXN-849201` |
| **Random String (`STRING`)** | Bounded length + explicit charset | `8..12`, `ALPHANUMERIC_UPPER` | `K9P2M8QX4R` |
| **Weighted Code Set (`CODE_SET`)** | Business codes with realistic probability weights | `ACTIVE (75)`, `PENDING (15)`, `SUSPENDED (10)` | 75% `ACTIVE` |
| **Number / Date Range (`RANGE`)** | Distributions (`UNIFORM`, `NORMAL`, `LOG_NORMAL`, `RECENT_WEIGHTED`) + Mon–Fri filter | `25..4500` (`LOG_NORMAL`), `TODAY-6m..TODAY` | `148.50`, `2026-08-14` |
| **Relative Date (`RELATIVE_DATE`)** | Anchored after another column (`afterColumn` or `parent.col`) | `+15..45d` after `invoice_date` | `due_date ≥ invoice_date` |
| **Legacy Date (`LEGACY_DATE`)** | Mainframe / DB2 `yyyyMMdd` integer or text dates *(auto-warns if `MM...`/`dd...` drops leading zeros on numeric columns)* | `yyyyMMdd` as `DECIMAL(8,0)` | `20260415` |
| **Faker (`FAKER`)** | Realistic names/companies + mathematical regulatory checksums | `finance.luhnCard`, `finance.validIban`, `auto.vin` | Valid check-digit values |
| **Conditional (`CONDITIONAL`)** | Multi-branch `If / Else If / Else` (`cases[]`) referencing `#row` or `#parent` | If `risk >= 750` → `25k..100k`; Else if `>= 600` → `5k..25k`; Else `500..5k` | Tiered values |
| **Weighted Mix (`WEIGHTED_MIX`)** | Blend 2+ generators on one column by percentage weight (`variants[]`) | `80%` Normal (`10..500`) + `20%` Outlier (`5000..50000`) | Realistic bimodal data |
| **Formula (`COMPUTED`)** | Sandboxed SpEL across `#row`, `#parent`, or `#fk` | `#row['quantity'] * #row['unit_price']` | Exact line total |
| **Payload (`PAYLOAD`)** | Valid JSON/XML templates with `{{row.col}}`, `{{uuid}}`, `{{enum:...}}` | `{"status":"{{row.status}}","ref":"{{uuid}}"}` | Valid JSON payload |
| **Fixed Value (`CONSTANT`)** | Static literal or dynamic date | `USD` or `TODAY-1d` | `USD` |

---

### 3.4 Column Rule Drawer: Dynamic Dates, Multi-Branch `If / Else If`, Weighted Mix & Extra Column Checks

Click **`Edit Rule`** on any column to open the spacious right-hand **Column Rule Editor Drawer**:

![Column Rule Editor Drawer with Legacy Date and Extra Column Checks](images/10-rule-drawer.png)

* **Dynamic Date Anchors & Offsets:** Never write brittle hardcoded dates—use `TODAY`, `CURRENT_DATE`, `NOW`, `START_OF_MONTH`, `END_OF_MONTH`, `START_OF_YEAR`, `END_OF_YEAR` plus offsets (`d`, `w`, `m`, `y`, `h`, `min`), or click the 1-click preset pills (`TODAY-6m`, `TODAY-30d`, `TODAY`). Pin a **Reference Date** in **Settings & Access → General & Defaults** for 100% deterministic CI runs. *(Tip: for DB2 Temporal tables where `SYS_START` is `DB MANAGED` at insert time, set `ENROLL_DATE_NUM`'s End Date to `TODAY-1d` to guarantee `ENROLL_DATE_NUM < SYS_START`.)*
* **Multi-Branch `If / Else If / Else` (`CONDITIONAL`):** Click **`+ Add Else If Branch`** to build an ordered condition ladder with visual dropdowns (supporting both **Value** and **Another Column** comparisons) plus a fallback **ELSE** generator.
* **Weighted Mix (`WEIGHTED_MIX`) & Extra Checks on the Same Column:** Pick **`Weighted Mix`** to combine multiple sub-generators by weight (live `%` badges), and scroll to **`Extra Checks & Business Rules on <column>`** right inside the same drawer to see any Business Rules touching that column or click **`+ Add Check`** (comparing against a **Value** or **Another Column**, automatically synced to **Business Rules & Lifecycles** and the **Quality Report**):

![Column Rule Editor Drawer showing Weighted Mix and Extra Checks with Value vs Another Column](images/32-column-drawer-weighted-checks.png)

When a `DATE` or `TIMESTAMP` column uses row-relative `#fk[...]` or `#parent[...]` bounds, the drawer collapses the live shape preview into a single relative-range strip with an on-demand **Preview shape** toggle (shown in dark mode):

![Column Rule Editor Drawer in dark mode with collapsed relative-range date preview](images/34-dark-dynamic-date-drawer.png)

* **Distributions, Business Days & Null Rate %:** Choose `UNIFORM`, `NORMAL`, `LOG_NORMAL`, or `RECENT_WEIGHTED`, toggle **Business days only (Mon–Fri)**, and configure per-column Null Rate %, uniqueness, and boundary-value injection right in the drawer.

---

### 3.5 Built-in Presets vs. Custom Lookup CSVs (Mismatched Column Names)

* **`Built-in Presets` Tab:** Map `PERSON_EMAIL` (matching First Name + Last Name + Email) or `US_ADDRESS` (matching Street + City + State + ZIP). Click **`+ Add Another Built-in Preset`** for tables with multiple addresses (billing + shipping).
* **`Custom Lookup CSVs` Tab:** Upload any domain reference CSV (offices, rate tables, ICD-10 codes, GL accounts)—CSV headers **do not** need to match SQL column names:

![Custom Lookup CSV Upload and Column Mapping Tab](images/04-lookup-csv.png)

1. Click **`Upload Lookup CSV`** (SDG automatically parses the CSV headers).
2. Map each **DB Table Column ← CSV Header** (`city ← OfficeCity`, `state_code ← RegionState`, `zip_code ← Postal`).
3. *(Optional)* Pick a **Weight Column** (e.g., `TrafficWeight`) for realistic weighted frequencies → click **`Add Lookup Group`** and save (`⌘S`).

---

### 3.6 Parent Rollups (Financial Totals, Filtered `FIRST`/`LAST` & Multi-Level Cascades)

Switch to `billing.invoices` via the Breadcrumb Table Switcher and open the **`Parent Rollups`** tab:

![Parent Rollups Tab on billing.invoices](images/05-parent-rollups.png)

* Supports **`SUM`**, **`COUNT`**, **`MIN`**, **`MAX`**, **`AVG`**, **`FIRST`**, and **`LAST`**, plus optional **`WHERE` Filter** and **`Order By` Column** (e.g., `organizations.closed_date = LAST(subscription_events.event_date WHERE event_type == 'CLOSED' ORDER BY event_seq)`).
* **3+ Level Cascading Rollups:** SDG evaluates rollups in reverse-topological order (`invoice_items` → `invoices` → `accounts`) and emits deferred parent `UPDATE`s automatically so every tier balances to the penny.

---

### 3.7 SCD Type 2 (Effective-Dated History Chains)

Open **`SCD Type 2`** on any slowly changing dimension or history table to generate contiguous, non-overlapping multi-version entity histories:

![SCD Type 2 Effective-Dated History Chain Tab](images/06-scd2.png)

Toggle **Enable SCD Type 2 effective-date chains** and configure **Entity Key Column**, **Effective Date**, **Expiration Date**, **Current Flag** (`Y`/`N`, `true`/`false`, `1`/`0`), **History Start** (`TODAY-2y`), **Open End Date** (`9999-12-31`), and **Versions / Entity** (`2..4`).

---

### 3.8 QA Scenarios (Guaranteed Test Personas)

Open **`QA Scenarios`** to guarantee an exact number of specific test records in every generation run (for example, 5 `High-Value Overdue Invoice` records with `status = OVERDUE` and `amount = 99999.99`), reported by name inside the Quality Report:

![QA Scenarios Tab on billing.invoices](images/07-qa-scenarios.png)

---

### 3.9 Connected Multi-Table Preview, Custom Slice, Direct DB Load & Surgical Rollback

On **`Generate & Runs`**, click **`Preview Graph`** to inspect a live connected parent → child slice across all 3 databases before running a full load:

![Connected Multi-Table Preview Modal across 3 Databases](images/12-connected-graph-preview.png)

* **Output Formats:** Pick any combination of **SQL**, **CSV**, **JSON**, **NDJSON**, **Parquet**, and **Direct DB (JDBC)**.
* **Table Scope:** Choose **`All Tables`**, **`Project Scope`**, or **`Custom Slice`** (pick specific tables and SDG pulls in required FK parents automatically).
* **Direct DB Safety:** Per-datasource **Test Connection**, **`APPEND`** (captures live `IDENTITY`/`BIGSERIAL` keys and remaps child FKs automatically) vs. **`CLEAN_AND_LOAD`**, chunked commits, **Production Host Guard**, and 1-click **Surgical Rollback** via gzipped PK Run Manifests.

---

## 4. PART III — Governance, Pipelines, PII Masking & Operations

### 4.1 Templates, Regulatory Checksums & Quality Gates

Click **`Templates & Quality Gates`** in the left sidebar to manage reusable generators and CI/CD pass/fail contracts:

![Templates and Quality Gates showing Plain-English Verification Checks](images/08-templates-quality-gates.png)

1. **Reusable Column Templates & Wildcard Patterns:** Define a rule once (e.g., `luhn_test_card`, `nine_digit_member`, `valid_iban`) and auto-bind it across all tables via column-name wildcards (`*_MEMBER_ID`, `*_IBAN`).
2. **Quality-Gate Assertions:** Set automated post-run thresholds (`Min Rows`, `Max Rows`, `Max Null %`, `Min Distinct`). `sdg-cli` exits non-zero in CI if any assertion fails.
3. **Active Business-Rule Verification Checks:** Plain-English summary of all cross-table legal-record verification checks attached from **Business Rules & Lifecycles** (click **`Manage in Business Rules →`** to toggle or edit inline).

#### Built-In Regulatory Check-Digit Identifiers (`FAKER` Providers)

| Provider Name | Format & Mathematical Verification |
|---|---|
| `finance.luhnCard` | 16-digit Luhn-valid test card (`4242...`) |
| `finance.routingNumber` | 9-digit US ABA routing number (mod-10 weighted checksum) |
| `finance.validIban` | ISO 13616 IBAN (`DE`, `GB`, `FR`, `NL`) passing exact **mod-97** check |
| `finance.cusip` | 9-character CUSIP with exact mod-10 check digit |
| `finance.isin` | 12-character ISO 6166 ISIN with Luhn check digit |
| `healthcare.npi` | 10-digit US Healthcare NPI passing Luhn with `80840` prefix |
| `auto.vin` | 17-character ISO 3779 VIN (no `I`/`O`/`Q`) with position-9 check digit |
| `id.validSsn` | Syntactically valid non-reserved US SSN (`001–665` / `667–899`) |

---

### 4.2 YAML & CI/CD: Spec Editor, Pipeline Snippets & Version History

Click **`YAML & CI/CD`** in the left sidebar (or click the **`vN`** pill in the top header) to open the 3-tab engineering workspace:

![YAML and CI/CD — Project Specification Tab](images/09-yaml-cicd.png)

The **Webhooks** tab inside **Integrate** registers outbound HMAC-SHA256 signed endpoints (`run.completed`, `run.failed`, `schema.drift_detected`, `lease.expired_pending_rollback`) with one-time secret reveal, SSRF host validation, 1s/4s/16s retries, and a 1-click **Test** ping:

![Integrate — Outbound HMAC-SHA256 Webhooks Tab](images/33-integrate-webhooks.png)

* **Tab 1 — `sdg-project.yaml`:** Direct editor with **`Copy YAML`**, **`Download`**, **`Revert`**, and **`Save YAML`** (`⌘S`).
* **Tab 2 — `CI/CD & Spring Boot`:** Copy-paste snippets pre-filled with your active project and seed for **CLI / Podman**, **GitHub Actions**, **GitLab CI**, and **Spring Boot 4 (`@SdgSeed`)**.
* **Tab 3 — `Version History (vN)`:** Every saved change creates an immutable SHA-256 snapshot—inspect any prior revision and click **`Restore vN`** non-destructively (concurrent saves are guarded via `ETag` / `If-Match` `409 Conflict` detection):

![YAML and CI/CD — Version History Tab](images/09b-yaml-version-history.png)

---

### 4.3 Copy & Mask (Migrate): 4-Step PII Anonymization & Separation of Duties

Click **`Copy & Mask (Migrate)`** in the left sidebar to stream real rows from a **Read-Only Source DB**, deterministically mask PII with keyed **HMAC-SHA256**, verify **0 PII leaks**, and write to a **Target Dev/QA DB** or masked export files.

#### Step 1 — Connections, FK Handling Mode & Parallel Virtual-Thread Engine
![Copy and Mask Step 1 — Connections, FK Strategy, and Parallel Workers](images/13-copy-mask-step1.png)

* **Zero Saved Passwords:** Database passwords stay strictly in **React component memory only**—never saved to `sessionStorage`, `localStorage`, YAML, DB, or logs.
* **3 FK Handling Modes:** **FK-Coherent Subset**, **Suspend Target FKs** (auto-restored in a guaranteed `finally` block), or **Ignore FKs**.
* **High-Speed Streaming:** Toggle **All rows**, configure **Batch Commit Size**, pick **1x / 2x / 4x / 8x Parallel Table Workers**, and apply optional sanitized per-table SQL `WHERE` filters.

#### Step 2 — Per-Table PII Masking Policy & Separation of Duties
![Copy and Mask Step 2 — Per-Table PII Masking Policy](images/14-copy-mask-step2.png)

* Click **`Auto-Detect PII Columns`**, pick from 19 deterministic masking strategies (`FIRST_NAME`, `LAST_NAME`, `EMAIL`, `EMAIL_PRESERVE_DOMAIN`, `PHONE`, `SSN`, `CREDIT_CARD`, `DATE_SHIFT`, `NUMERIC_NOISE`, `HASH_PRESERVE_FORMAT`, `TEXT_REDACT`, `NULLIFY`, etc.), and click **`Save Policy`**.
* **PII Separation of Duties:** Once an `EDITOR` or `PROJECT_ADMIN` saves a masking policy, a `RUNNER` can execute migrations using it **but cannot disable, remove, or weaken any saved PII mask** (`403 Forbidden` + `PII_POLICY_VIOLATION_BLOCKED` audit entry).

#### Steps 3 & 4 — Dry-Run Preview & Live Audited Execution
* **Step 3 (Dry-Run):** Samples up to 5 real rows per table in memory, applies HMAC-SHA256 masking, proves **`Zero PII Leak Verified`**, and validates target schema compatibility without writing a single row.
* **Step 4 (Execute):** Streams live with SSE progress, reports **Rows Copied**, **PII Values Masked**, **Throughput**, **0 Leaks Audit**, **Target Live DB Count**, 1-click **Rollback Target DB**, and a ready-to-copy `sdg-cli copy-mask` command.

---

### 4.4 Settings & Access: Defaults, Rename/Duplicate/Import/Export, RBAC, JDBC Drivers & Audit Log

Click **`Settings & Access`** in the left sidebar to manage everything about the active project in one clean 4-tab workspace:

![Settings and Access — General and Defaults Tab](images/20-project-settings-access.png)

#### Compact Header Project Actions
* **`Rename`** (`PROJECT_ADMIN` / `APP_ADMIN`) — atomically renames the project across all metadata tables in one transaction.
* **`Duplicate`** (`PROJECT_CREATE`) — creates a private copy of YAML, DDLs, and Lookup CSVs with you as its `PROJECT_ADMIN`.
* **`Export (.zip)`** — downloads a complete portable workspace archive.
* **`Import (.zip)`** (`PROJECT_CREATE`) — imports a workspace `.zip` archive as a new project.

#### The 4 Settings Tabs
1. **`General & Defaults`:** Configure **Datafaker Locale**, **Reference Date (`TODAY`)**, **Default Seed**, **Default Rows / Table**, **Edge-Case Injection (%)**, and **Danger Zone** (**Delete Project**, unless locked via `SDG_ALLOW_PROJECT_DELETE=false`).
2. **`Members & Access (N)`:** Grant/change/revoke access for individual **User Emails** or **Teams / Groups** (autocomplete from `sdg_users`, `sdg_teams`, and OIDC groups), appoint co-`PROJECT_ADMIN`s (with Last-Admin lockout protection), and expand **`View Role Permissions Reference`** anytime.
3. **`JDBC Drivers`:** View all supported database dialects and loaded driver classes, and hot-upload enterprise JDBC driver JARs (`jcc-*.jar`, `mssql-jdbc-*.jar`, `ojdbc11.jar`) without restarting SDG (`DRIVER_UPLOAD` capability):

![Settings and Access — JDBC Drivers Manager Tab](images/20b-settings-drivers.png)

4. **`Audit Log (N)` (`PROJECT_ADMIN` / `APP_ADMIN`):** Review project-scoped security and governance audit events (access changes, masking runs, schema updates, and blocked PII violations).

---

### 4.5 Role-Based Access Control, Read-Only `VIEWER` & Enterprise Admin Portal

#### Capability-Based Roles (PBAC)

| Role | Scope | Allowed Actions | Blocked Actions |
|---|---|---|---|
| **`VIEWER`** | Per-project | Read schemas, ER graph, rules, YAML, saved PII policies (read-only), previews, and run history. | Cannot edit schemas/rules/YAML, run jobs, create projects, mint tokens, or upload drivers. |
| **`RUNNER`** | Per-project | `VIEWER` + execute **Generate** and **Copy & Mask** runs, roll back runs, mint `RUNNER` API tokens. | Cannot edit schemas/rules/YAML; **PII Separation of Duties** locks saved PII masks (`403`). |
| **`EDITOR`** | Per-project | `RUNNER` + edit schemas, data sources, column & business rules, templates, YAML, PII policies, restore revisions. | Cannot manage project members, rename/delete projects, or open Admin Portal. |
| **`PROJECT_ADMIN`** | Per-project | Full ownership of assigned projects: members/teams, rename/delete, Project Audit Log, **Scoped Project Admin Portal**. | Cannot access other teams' projects, global Users/Teams, or upload server-wide drivers. |
| **`APP_ADMIN`** | Global platform | Full **Platform Admin Portal**: all projects, DB Teams, Users & App Admins, Global Audit, JDBC drivers, DBA DDL export. | Last remaining `APP_ADMIN` cannot self-demote. |

#### Read-Only `VIEWER` Experience (`auditor@sdg.local`)
When signed in as a `VIEWER`, SDG Studio shows a read-only banner, lists only explicitly granted projects, hides all write/execute controls, and renders a dedicated **`Saved PII Masking Policy (Read-Only)`** card on Copy & Mask:

![Read-Only VIEWER PII Masking Policy View](images/21-viewer-readonly-pii.png)

#### Enterprise Admin Portal (via User Profile Menu → `Platform Admin Portal`)
Engineered for **1,000+ users, 30+ teams, and 100+ projects** with true SQL server-side pagination, search/filtering, and **Right Slide-Over Inspector Drawers**:

![Platform Admin Portal — All Projects Tab](images/17-admin-portal-projects.png)

* **Tab 1 — `All Projects`:** Search by name, filter by dialect, download offline **`DBA DDL`** scripts, open **`Role Guide`**, or click **`Access →`** to inspect/edit memberships in a right drawer.
* **Tab 2 — `Teams & Groups` (`sdg_teams`):** Ideal when Entra ID / OIDC handles login without emitting security groups—define teams once and bind them across projects (SDG automatically unions IdP groups `∪` DB Team memberships by verified email):

![Admin Portal — Teams and Groups with Slide-Over Team Inspector Drawer](images/18-admin-portal-teams-drawer.png)

* **Tab 3 — `Users & App Admins`:** Server-paginated user search with **`User Access Inspector`** right drawer to toggle global `APP_ADMIN`, edit DB Team memberships, and audit **Effective Project Access** (`DIRECT` vs `TEAM:...`):

![Admin Portal — Users and App Admins with Slide-Over User Access Inspector Drawer](images/19-admin-portal-user-drawer.png)

* **Tab 4 — `Global Audit Log`:** Filterable compliance trail across **Security & Denials**, **RBAC & Teams**, and **Projects & Runs**.
* **Tab 5 — `CI/CD API Tokens` (`sdg_pat_...`):** Mint single-project, `RUNNER`-capped tokens (displayed once, stored as SHA-256 hash) for headless GitHub Actions / GitLab / Jenkins jobs (`X-SDG-API-Key: sdg_pat_...`).

---

### 4.6 Quick-Start Commands & Standalone CLI Reference

```bash
# 1. Start SDG Studio (http://localhost:8080) with Dev Role Switcher + PostgreSQL 19 + MySQL 8.4
podman compose up -d --build

# 2. Start with live Keycloak 26.8.2 OIDC SSO (http://localhost:8180, demo password: sdg123)
SDG_AUTH_MODE=oidc podman compose --profile auth up -d

# 3. Optional enterprise database profiles (SQL Server 2025 GA, IBM DB2 LUW)
podman compose --profile mssql up -d
podman compose --profile db2 up -d

# 4. Offline DBA Metadata DDL export (postgresql, mssql, db2, db2_zos, oracle, mysql)
java -jar sdg-server/target/sdg-server-0.1.0-SNAPSHOT.jar \
  --export-meta-ddl db2 --schema SDG_META --output sdg-meta-db2.sql

# 5. Standalone CLI — validate & generate enterprise-invariants with 0-violation Quality Report
java -jar sdg-cli/target/sdg-cli.jar validate \
  -p examples/enterprise-invariants/sdg-project.yaml

java -jar sdg-cli/target/sdg-cli.jar generate \
  -p examples/enterprise-invariants/sdg-project.yaml \
  -f SQL,CSV,PARQUET -o ./output/invariants-run --seed 2026 \
  --report-md ./output/invariants-run/quality-report.md

# 6. Standalone CLI — scheduled Copy & Mask with 4x parallel Virtual-Thread workers
java -jar sdg-cli/target/sdg-cli.jar copy-mask \
  -p workspaces/ecommerce-postgres/sdg-project.yaml \
  --source-url "jdbc:postgresql://staging:5432/appdb" \
  --source-user "$SDG_SRC_USER" --source-password "$SDG_SRC_PASS" \
  --target-url "jdbc:postgresql://qa:5432/appdb" \
  --target-user "$SDG_TGT_USER" --target-password "$SDG_TGT_PASS" \
  --fk-mode FK_COHERENT --max-rows 0 --parallelism 4 -f JDBC,SQL
```

For production deployment architecture, Entra ID / Keycloak / Okta configuration, DBA-governed database mode, and every `SDG_*` environment variable, continue to the **[Application Setup & Operations Guide](SETUP_AND_OPERATIONS_GUIDE.md)**.
