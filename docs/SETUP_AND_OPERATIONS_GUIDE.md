# SDG Studio — Application Setup, Configuration & Operations Guide

This guide is the complete engineering and operations reference for deploying, securing, and running **SDG Studio** (**Apache License 2.0**) across local workstations, shared dev/QA environments, and regulated enterprise production clusters (including **DBA-governed databases** and **Microsoft Entra ID / Keycloak / Okta SSO**).

> Looking for feature walkthroughs with UI screenshots? See the companion **[Complete User Guide](USER_GUIDE.md)**.

---

## Table of Contents

1. [System Architecture & Technology Stack](#1-system-architecture--technology-stack)
2. [Deployment Modes Matrix (Choose Your Profile)](#2-deployment-modes-matrix-choose-your-profile)
3. [Complete Environment Variables & Configuration Reference](#3-complete-environment-variables--configuration-reference)
4. [Metadata Storage & DBA-Governed Database Setup](#4-metadata-storage--dba-governed-database-setup)
5. [Metadata Schema & Performance Index Reference (10 Tables · 14 Indexes)](#5-metadata-schema--performance-index-reference-10-tables--14-indexes)
6. [Authentication Modes & Enterprise SSO Setup](#6-authentication-modes--enterprise-sso-setup)
7. [External JDBC Drivers (Boot Classpath vs. Runtime Upload)](#7-external-jdbc-drivers-boot-classpath-vs-runtime-upload)
8. [Running With Containers (Podman / Docker Compose)](#8-running-with-containers-podman--docker-compose)
9. [Running Without Containers (Native Java 25 + Node 26)](#9-running-without-containers-native-java-25--node-26)
10. [Kubernetes / OpenShift Production Deployment Blueprint](#10-kubernetes--openshift-production-deployment-blueprint)
11. [Security Hardening Checklist & Troubleshooting](#11-security-hardening-checklist--troubleshooting)

---

## 1. System Architecture & Technology Stack

SDG Studio runs as a single self-contained **Spring Boot 4 (Java 25)** server that bundles the **React 19 + TypeScript + Mantine v8 + React Flow** Web UI and acts as a **Backend-for-Frontend (BFF)** security boundary.

```mermaid
flowchart TB
    subgraph Clients["Clients & Automation"]
        Browser["Browser SPA\n(React 19 + Mantine)"]
        CICD["CI/CD & CLI\n(Actions / Jenkins / sdg-cli)"]
    end

    IdP["Identity Provider (Optional)\nEntra ID / Keycloak / Okta"]

    subgraph Server["SDG Studio Server (Java 25 · Spring Boot 4 · Virtual Threads)"]
        BFF["OIDC BFF + Session Cookie\n(HttpOnly + SPA CSRF)"]
        TokenFilter["API Token Filter (SHA-256)\n+ Bearer JWT"]
        PEP["AuthorizationService\n(Capability PBAC + PII SoD)"]
        Engine["Generate & Copy/Mask Engine\n(HMAC-SHA256 · Parallel Workers)"]
        Stores["JdbcClient Stores\n(Workspaces · Audit · Teams)"]
        Drivers["JDBC Drivers\n(/app/ext-drivers + /app/drivers)"]
    end

    subgraph MetaDB["Metadata Storage"]
        PG["Enterprise Meta DB\n(PG 19 / MSSQL / DB2 / Oracle / MySQL)"]
        FS["Local Filesystem\n(./workspaces + ./runs)"]
    end

    subgraph Targets["Application Databases"]
        SrcDB["Read-Only Source DB\n(Copy & Mask)"]
        TgtDB["Dev / QA Target DBs\n(DB2 / MSSQL / PG / MySQL / Oracle)"]
    end

    Browser -->|"Cookie + CSRF"| BFF
    Browser -.->|"OIDC Login / Logout"| IdP
    BFF <-->|"Token + JWKS"| IdP
    CICD -->|"X-SDG-API-Key / JWT"| TokenFilter
    BFF --> PEP
    TokenFilter --> PEP
    PEP --> Engine
    PEP --> Stores
    Stores -->|"database mode"| PG
    Stores -.->|"filesystem mode"| FS
    Engine --> Drivers
    Drivers -->|"Read-Only SELECT"| SrcDB
    Drivers -->|"Batch INSERT / Rollback"| TgtDB
```

### Verified Baseline Stack Versions
| Component | Version | Notes |
|---|---|---|
| **Java Runtime / Compiler** | **Java 25 LTS** (`eclipse-temurin:25-jre-alpine`) | Virtual Threads enabled (`spring.threads.virtual.enabled=true`) |
| **Framework** | **Spring Boot 4.0.10** + Spring Security 7 | OIDC BFF, Resource Server JWT, Spring `JdbcClient` |
| **Schema Migrations** | **Liquibase 4.33.0** | Pinned to latest Apache-2.0 release; offline DDL export supported |
| **Frontend Toolchain** | **Node 26 Active LTS**, React 19, TypeScript 5.8, Vite 6, Mantine 8.3 | Bundled into `sdg-server.jar` static resources |
| **Default Meta / Demo DB** | **PostgreSQL 19.0** (`postgres:19-alpine`) | PG 18+/19 volume path `/var/lib/postgresql` |
| **Demo Analytics DB** | **MySQL 8.4 LTS** (`mysql:8.4`) | Native ARM64 & AMD64 |
| **Local Dev SSO** | **Keycloak 26.8.2** (`quay.io/keycloak/keycloak:26.8.2`) | Pre-loaded `sdg-dev` realm with 5 personas |
| **Optional Enterprise DBs** | **SQL Server 2025 GA** (`2025-latest`), **IBM DB2 LUW CE** | Opt-in Compose profiles (`--profile mssql`, `--profile db2`) |

---

## 2. Deployment Modes Matrix (Choose Your Profile)

SDG Studio decouples **Storage Mode**, **DB Migration Mode**, and **Authentication Mode** so the exact same JAR/container fits every environment from a developer laptop to a locked-down bank:

| Deployment Profile | `SDG_STORAGE_MODE` | `SDG_META_DB_MIGRATION_MODE` | `SDG_AUTH_MODE` | Best For |
|---|---|---|---|---|
| **1. Zero-Setup Local Quickstart** | `filesystem` | *(n/a)* | `none` | Solo evaluation; zero DB or IdP setup |
| **2. Local Team Dev (Default Compose)** | `database` | `auto` | `dev` | Testing RBAC roles locally with PostgreSQL 19 + 5-persona switcher |
| **3. Local Full SSO Testing** | `database` | `auto` | `oidc` | Testing real OIDC login/logout with local Keycloak 26.8.2 (`--profile auth`) |
| **4. Cloud / K8s Automated Prod** | `database` | `auto` (InitContainer) + `validate` (App Pod) | `oidc` | Cloud-native GitOps with separate migration & runtime DB credentials |
| **5. Strict DBA-Governed Enterprise Prod** | `database` | **`validate`** (Zero DDL!) | `oidc` | Banks/healthcare where DBAs execute exported SQL tickets & runtime app user is DML-only |

---

## 3. Complete Environment Variables & Configuration Reference

Every setting in [application.yml](../sdg-server/src/main/resources/application.yml) can be overridden via environment variables or Spring Boot `--property=value` flags.

### 3.1 Paths & Operational Guardrails
| Env Variable | `application.yml` Property | Default | Description & Security Guidance |
|---|---|---|---|
| `SDG_WORKSPACES_DIR` | `sdg.workspaces-dir` | `./workspaces` | Local workspace mirror / filesystem storage root. In `database` mode, still used as a fast local cache for DDL/CSV staging. |
| `SDG_DRIVERS_DIR` | `sdg.drivers-dir` | `./drivers` | Directory for runtime-uploaded JDBC JARs (hot-loaded via `DriverLoader`). |
| `SDG_OUTPUT_DIR` | `sdg.output-dir` | `./output` | Output directory for generated SQL/CSV/JSON/Parquet artifacts and downloadable `.zip` bundles. |
| `SDG_RUNS_DIR` | `sdg.runs-dir` | `./runs` | Directory for gzipped PK Run Manifests (used for surgical rollback) and run artifact files. |
| `SDG_EXAMPLES_DIR` | `sdg.examples-dir` | `./examples` | Bundled sample projects seeded once on first boot if the metadata store is empty. |
| `SDG_APP_NAME` | `sdg.app-name` | `SDG Studio` | Custom organization brand name shown in the top header, SSO Sign-In Gate, and browser tab title (e.g., `Acme Data Studio`). |
| `SDG_ALLOW_PROJECT_DELETE` | `sdg.allow-project-delete` | `true` | Set `false` in shared production/UAT environments to disable project deletion globally for all users. |
| `SDG_ALLOW_DRIVER_UPLOAD` | `sdg.allow-driver-upload` | `true` | Set `false` in hardened production when JDBC drivers are baked into `/app/ext-drivers` (read-only mount) instead of uploaded via UI. |

### 3.2 Metadata Storage & DBA Governance
| Env Variable | `application.yml` Property | Default | Valid Values & Behavior |
|---|---|---|---|
| `SDG_STORAGE_MODE` | `sdg.storage-mode` | `auto` | `auto` (uses DB if `SDG_META_DB_URL` is set, else filesystem) \| `database` (fails fast if URL missing) \| `filesystem` (local disk only). |
| `SDG_META_DB_URL` | `sdg.meta-db.url` | *(empty)* | JDBC URL of the metadata database (e.g., `jdbc:postgresql://host:5432/sdg_meta`, `jdbc:sqlserver://...`, `jdbc:db2://...`, `jdbc:oracle:thin:@...`, `jdbc:mysql://...`). |
| `SDG_META_DB_USER` | `sdg.meta-db.username` | *(empty)* | Database username. In DBA-governed prod (`validate` mode), grant **DML-only** (`SELECT, INSERT, UPDATE, DELETE`). |
| `SDG_META_DB_PASSWORD` | `sdg.meta-db.password` | *(empty)* | Database password. Inject via Kubernetes Secret / Vault / container secret—never commit to git. |
| `SDG_META_DB_DRIVER` | `sdg.meta-db.driver-class-name` | *(auto)* | Optional explicit JDBC driver class name (e.g., `com.ibm.db2.jcc.DB2Driver`, `com.microsoft.sqlserver.jdbc.SQLServerDriver`). Auto-detected from URL if omitted. |
| `SDG_META_DB_SCHEMA` | `sdg.meta-db.schema` | *(empty)* | Optional dedicated DB schema (e.g., `SDG_META`, `sdg_meta`). Applied to both Liquibase (in `auto` mode) and HikariCP connection default schema for all runtime DML queries. |
| `SDG_META_DB_MIGRATION_MODE` | `sdg.meta-db.migration-mode` | `auto` | `auto` (runs Liquibase DDL on startup) \| **`validate`** (DBA mode: **ZERO DDL**, verifies all 10 `sdg_*` tables are readable, fails fast if missing) \| `none` (pure DML, skips validation). |
| `SDG_META_DB_MAX_POOL_SIZE` | `sdg.meta-db.max-pool-size` | `10` | Maximum HikariCP connections dedicated to metadata queries. Size to `10–25` for large multi-team deployments. |

### 3.3 Authentication & Enterprise OIDC SSO
| Env Variable | `application.yml` Property | Default | Description |
|---|---|---|---|
| `SDG_AUTH_MODE` | `sdg.auth.mode` | `none` | `none` (open local) \| `dev` (5-persona Dev Role Switcher) \| `oidc` (Enterprise OIDC BFF + Bearer JWT + API Tokens). |
| `SDG_OIDC_PROVIDER_NAME` | `sdg.auth.oidc.provider-name` | `OIDC SSO` | Label displayed on the Sign-In button and user menu (e.g., `Microsoft Entra ID`, `Keycloak (sdg-dev)`, `Okta SSO`). |
| `SDG_OIDC_ISSUER_URI` | `sdg.auth.oidc.issuer-uri` | *(empty)* | **Public/Browser-reachable** OIDC issuer URL (e.g., `https://login.microsoftonline.com/<tenant-id>/v2.0` or `http://localhost:8180/realms/sdg-dev`). Used for browser redirects and `iss` claim verification. |
| `SDG_OIDC_BACKCHANNEL_URI` | `sdg.auth.oidc.backchannel-uri` | *(same as issuer)* | **Container/Internal-reachable** OIDC base URL for server-to-server token exchange, discovery, and JWKS fetch (e.g., `http://sdg-keycloak:8080/realms/sdg-dev` in Docker/Podman). Leave blank when `issuer-uri` is directly reachable from the server (e.g., Entra ID / Okta). |
| `SDG_OIDC_CLIENT_ID` | `sdg.auth.oidc.client-id` | *(empty)* | OIDC confidential client / Application (client) ID registered in Entra ID / Keycloak / Okta. |
| `SDG_OIDC_CLIENT_SECRET` | `sdg.auth.oidc.client-secret` | *(empty)* | OIDC client secret (stored server-side only; never exposed to browser JS). |
| `SDG_OIDC_GROUPS_CLAIM` | `sdg.auth.oidc.groups-claim` | `groups` | Token claim containing group names/IDs (optional—can be absent when using SDG DB-managed Teams). |
| `SDG_OIDC_ROLES_CLAIM` | `sdg.auth.oidc.roles-claim` | `roles` | Token claim containing realm/app roles (optional—Entra ID App Roles also use `roles`). |
| `SDG_OIDC_ADMIN_ROLES` | `sdg.auth.oidc.admin-roles` | `APP_ADMIN,SDG_ADMIN` | Comma-separated IdP role values that automatically grant global `APP_ADMIN` on login. |
| `SDG_OIDC_ADMIN_GROUPS` | `sdg.auth.oidc.admin-groups` | `sdg-admins,/sdg-admins` | Comma-separated IdP group values that automatically grant global `APP_ADMIN` on login. |
| `SDG_OIDC_ADMIN_EMAILS` | `sdg.auth.oidc.admin-emails` | *(empty)* | **Essential for minimal Entra ID setups!** Comma-separated corporate emails (e.g., `platform-lead@company.com,sec-admin@company.com`) automatically bootstrapped as `APP_ADMIN` on first login when Entra sends no roles/groups. |

### 3.4 Spring Boot Server & Reverse-Proxy TLS Settings (Production)
| Env Variable | Default | Production Recommendation |
|---|---|---|
| `SERVER_PORT` | `8080` | Container/internal listen port behind TLS ingress/load balancer. |
| `SERVER_FORWARD_HEADERS_STRATEGY` | *(none)* | Set `framework` when behind NGINX / ALB / Envoy / OpenShift Route so OIDC `redirect_uri` uses `https://` and the external hostname. |
| `SERVER_SERVLET_SESSION_COOKIE_SECURE` | `false` | Set `true` whenever serving over HTTPS so `JSESSIONID` is never transmitted over plaintext HTTP. |
| `SERVER_SERVLET_SESSION_TIMEOUT` | `30m` | Adjust idle session timeout (e.g., `60m` or `8h`) to match enterprise security policy. |

---

## 4. Metadata Storage & DBA-Governed Database Setup

SDG Studio's metadata schema is 100% ANSI-portable (`VARCHAR` IDs, `BIGINT` UTC epoch-millis timestamps, `CLOB` YAML/JSON payloads, identifiers ≤ 28 characters, zero SQL reserved words) and runs on **PostgreSQL 19+**, **SQL Server 2025/2022**, **IBM DB2 LUW / z/OS**, **Oracle 19c/23ai**, **MySQL 8.4 LTS**, and **H2**.

### Standard DBA Change-Control Workflow (Zero Runtime DDL)

In regulated enterprises where **only DBAs hold `CREATE TABLE` / `ALTER TABLE` privileges** and the application DB account is strictly **DML-only**, follow this zero-conflict workflow:

```mermaid
sequenceDiagram
    actor Eng as Engineer
    participant CLI as sdg-server.jar
    actor DBA as DBA
    participant DB as Prod Meta DB
    participant App as sdg-server Pod

    Eng->>CLI: --export-meta-ddl db2 --schema SDG_META
    CLI-->>Eng: Clean SQL file (offline, zero DATABASECHANGELOG)
    Eng->>DBA: Attach SQL to Change Ticket
    DBA->>DB: Execute DDL + grant DML-only to sdg_app_user
    App->>DB: Boot with MIGRATION_MODE=validate
    App->>DB: Read-only SELECT 1 check on all 10 sdg_* tables
    DB-->>App: All 10 tables readable (zero DDL run)
    App-->>Eng: Healthy and ready (DML-only runtime)
```

### Step 1: Export Dialect-Exact SQL Offline (No DB Connection Needed)
Run from the JAR (or download directly from **Admin Portal → DBA DDL** in a dev/staging instance):
```bash
# IBM DB2 LUW
java -jar sdg-server.jar --export-meta-ddl db2 --schema SDG_META --output sdg-meta-db2.sql

# IBM DB2 z/OS
java -jar sdg-server.jar --export-meta-ddl db2_zos --schema SDGMETA --output sdg-meta-db2z.sql

# Microsoft SQL Server
java -jar sdg-server.jar --export-meta-ddl mssql --schema sdg_meta --output sdg-meta-mssql.sql

# PostgreSQL
java -jar sdg-server.jar --export-meta-ddl postgresql --schema sdg_meta --output sdg-meta-pg.sql

# Oracle
java -jar sdg-server.jar --export-meta-ddl oracle --schema SDG_META --output sdg-meta-oracle.sql

# MySQL 8.4
java -jar sdg-server.jar --export-meta-ddl mysql --output sdg-meta-mysql.sql
```

### Step 2: DBA Grants Least-Privilege DML-Only Access
Example PostgreSQL / SQL Server / DB2 grants for the runtime account (`sdg_app_user`):
```sql
-- PostgreSQL example (dedicated schema sdg_meta)
CREATE SCHEMA IF NOT EXISTS sdg_meta;
-- (DBA runs sdg-meta-pg.sql here)
GRANT USAGE ON SCHEMA sdg_meta TO sdg_app_user;
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA sdg_meta TO sdg_app_user;
-- Note: ZERO CREATE / ALTER / DROP privileges granted!
```

### Step 3: Start `sdg-server` in `validate` Mode
```bash
SDG_STORAGE_MODE=database \
SDG_META_DB_URL="jdbc:postgresql://prod-pg:5432/sdg_meta" \
SDG_META_DB_USER="sdg_app_user" \
SDG_META_DB_PASSWORD="$SDG_META_DB_PASSWORD" \
SDG_META_DB_SCHEMA="sdg_meta" \
SDG_META_DB_MIGRATION_MODE="validate" \
java -Dloader.path=/app/ext-drivers -jar /app/sdg-server.jar
```
If a DBA has not yet applied a new release's DDL script, `validate` fails fast at boot with the exact missing table names and the `--export-meta-ddl` command—never attempting DDL.

---

## 5. Metadata Schema & Performance Index Reference (10 Tables · 14 Indexes)

Defined across 3 versioned Liquibase changelogs (`001-initial-enterprise-schema.yaml`, `002-internal-teams.yaml`, `003-performance-indexes.yaml`):

| # | Table | Purpose | Primary / Unique Keys | Secondary & Covering Indexes |
|---|---|---|---|---|
| 1 | `sdg_projects` | Active project YAML, dialect, content hash, optimistic-lock `version` | PK `(project_name)` | *(PK-indexed)* |
| 2 | `sdg_project_files` | Uploaded `.sql` DDLs and Lookup/Seed `.csv` files per project | PK `(project_name, file_path)` | *(Leading `project_name` PK)* |
| 3 | `sdg_project_revisions` | Immutable YAML revision history (`v1`, `v2`, …) for 1-click Restore | PK `(revision_id)`, UK `(project_name, rev_no)` | *(UK covers project history)* |
| 4 | `sdg_runs` | Generation & Copy/Mask run history, manifests, quality reports, post-load counts | PK `(run_id)` | `idx_sdg_runs_proj_time (project_name, started_at)`<br>`idx_sdg_runs_status_hb (run_status, heartbeat_at)` |
| 5 | `sdg_users` | JIT-provisioned SSO users (`issuer`, `subject`, `email`, `app_admin`) | PK `(user_id)`, UK `(issuer, subject)` | `idx_sdg_users_email (email)`<br>`idx_sdg_users_iss_email (issuer, email)`<br>`idx_sdg_users_admin (app_admin, email)` |
| 6 | `sdg_teams` | Internal DB-managed organizational teams (`sdg-editors`, `payments-devs`, …) | PK `(team_name)` | *(PK-indexed)* |
| 7 | `sdg_team_members` | Maps corporate user emails to one or more DB teams (`ON DELETE CASCADE`) | PK `(team_name, user_email)` | `idx_sdg_tm_email (user_email)` |
| 8 | `sdg_project_memberships` | Project-level RBAC grants (`USER` email or `GROUP` team → role) | PK `(membership_id)`, UK `(project_name, principal_type, principal_id)` | **`idx_sdg_memb_principal (principal_type, principal_id, project_name, role_name)`** *(covering index for O(log n) authz!)*<br>`idx_sdg_memb_proj_role (project_name, role_name)` |
| 9 | `sdg_audit_log` | Append-only compliance audit trail (saves, restores, RBAC, blocked PII violations) | PK `(event_id)` | `idx_sdg_audit_proj_time (project_name, occurred_at)`<br>`idx_sdg_audit_time (occurred_at)`<br>`idx_sdg_audit_action_time (action, occurred_at)`<br>`idx_sdg_audit_actor_time (actor_email, occurred_at)` |
| 10 | `sdg_api_tokens` | Scoped CI/CD tokens (`sdg_pat_...`) stored strictly as SHA-256 hashes | PK `(token_id)`, UK `(token_hash)` | `idx_sdg_tokens_owner_time (owner_user_id, created_at)`<br>`idx_sdg_tokens_scope (project_scope)` |

> **Pagination Portability:** All Admin Portal list endpoints execute true SQL-level `COUNT(*)` + pagination using `LIMIT :limit OFFSET :offset` (PostgreSQL, MySQL, H2) and ANSI `OFFSET :offset ROWS FETCH NEXT :limit ROWS ONLY` (SQL Server, DB2, Oracle), with SARGable lowercase-normalized predicates that hit the B-tree indexes natively.

---

## 6. Authentication Modes & Enterprise SSO Setup

### How Server-Side OIDC BFF + RP-Initiated Logout Works

Unlike SPA MSAL patterns that store access tokens in browser `localStorage`/`sessionStorage`, SDG Studio terminates OIDC completely on the server:

```mermaid
sequenceDiagram
    actor User as Browser
    participant SDG as SDG Server (BFF)
    participant IdP as Entra / Keycloak / Okta
    participant Meta as Metadata DB

    User->>SDG: GET / (unauthenticated)
    SDG-->>User: Sign-In Gate (authMode=oidc)
    User->>SDG: GET /oauth2/authorization/sdg
    SDG-->>User: 302 Redirect to IdP /authorize
    User->>IdP: Corporate Password + MFA
    IdP-->>User: 302 Redirect /login/oauth2/code/sdg?code=...
    User->>SDG: GET /login/oauth2/code/sdg?code=...
    SDG->>IdP: Backchannel POST /token (with client_secret)
    IdP-->>SDG: id_token + access_token (kept on server only)
    SDG->>Meta: Upsert user + load DB teams and project roles
    SDG-->>User: Set HttpOnly JSESSIONID + XSRF-TOKEN cookie
    Note over User,SDG: Browser JS never sees any OIDC token
    User->>SDG: POST /api/auth/logout (with X-XSRF-TOKEN)
    SDG-->>User: Clear session + return IdP end_session_endpoint
    User->>IdP: Navigate to IdP end_session_endpoint
    IdP-->>User: Clear SSO cookie and redirect to Sign-In Gate
```

### 6.1 Microsoft Entra ID (Azure AD) Setup — Works Even with ZERO Entra Groups/Roles!

Many corporate Entra ID app registrations only control site access and return minimal claims (`oid`, `preferred_username`/`email`, `name`) with **no `groups` or `roles` claims**. SDG Studio is built for this exact setup:

1. **Register App in Microsoft Entra ID:**
   * **Redirect URI (Web):** `https://<your-sdg-host>/login/oauth2/code/sdg`
   * **Front-channel / Post-logout Redirect URI:** `https://<your-sdg-host>/`
   * **API Permissions (Delegated):** `openid`, `profile`, `email` (no privileged Graph permissions required!).
   * **Certificates & Secrets:** Create a Client Secret (store in your secret manager).
2. **Configure Environment Variables:**
   ```bash
   SDG_AUTH_MODE=oidc
   SDG_OIDC_PROVIDER_NAME="Microsoft Entra ID"
   SDG_OIDC_ISSUER_URI="https://login.microsoftonline.com/<YOUR-TENANT-ID>/v2.0"
   SDG_OIDC_CLIENT_ID="<YOUR-APPLICATION-CLIENT-ID>"
   SDG_OIDC_CLIENT_SECRET="<YOUR-CLIENT-SECRET>"
   # Bootstrap initial Platform Admin(s) by corporate email (no Entra role needed!)
   SDG_OIDC_ADMIN_EMAILS="you@company.com,lead-admin@company.com"
   # Reverse-proxy HTTPS settings
   SERVER_FORWARD_HEADERS_STRATEGY=framework
   SERVER_SERVLET_SESSION_COOKIE_SECURE=true
   ```
3. **Manage Teams & Roles Inside SDG Studio (Zero IT Tickets):**
   * Sign in as your bootstrapped `APP_ADMIN` email → open **User Menu → `Platform Admin Portal` → `Teams & Groups`** → create reusable teams (`payments-devs`, `qa-runners`, `auditors`) and add corporate emails.
   * Bind each team (or individual user) to projects with their exact role (`PROJECT_ADMIN`, `EDITOR`, `RUNNER`, `VIEWER`).
   * *(Optional)* If your org **does** emit Entra Security Groups or App Roles (`groups` / `roles` claims), SDG automatically unions them with DB teams!

### 6.2 Local & Production Keycloak 26.8 Setup
`compose.yaml` includes a pre-configured **Keycloak 26.8.2** container (`--profile auth`) loaded from [docker/keycloak/sdg-dev-realm.json](../docker/keycloak/sdg-dev-realm.json):
```bash
SDG_AUTH_MODE=oidc podman compose --profile auth up -d
```
* **SDG Studio:** `http://localhost:8080`
* **Keycloak Admin Console:** `http://localhost:8180` (`admin` / `admin`)
* **Pre-Seeded Test Accounts (Password: `sdg123` for all 5):**

| Email | Display Name | Default Role / Groups | Visible Sample Projects |
|---|---|---|---|
| `admin@sdg.local` | Alex Admin | `APP_ADMIN` (`sdg-admins`) | All 6 projects + full Platform Admin Portal |
| `lead@sdg.local` | Priya Lead | `PROJECT_ADMIN` / `EDITOR` (`sdg-project-leads`) | 4 projects (`enterprise-invariants`, `ecommerce-postgres`, `live-pg-mysql-multi-db` as `PROJECT_ADMIN`; `orders-sqlserver` as `EDITOR`) + Scoped Project Admin Portal |
| `dev@sdg.local` | Sam Developer | `EDITOR` (`sdg-editors`) | 4 projects (`enterprise-invariants`, `ecommerce-postgres`, `live-pg-mysql-multi-db`, `orders-sqlserver`) |
| `qa@sdg.local` | Jordan QA | `RUNNER` (`sdg-qa-runners`) | 4 projects (`enterprise-invariants`, `ecommerce-postgres`, `enterprise-multi-db`, `live-pg-mysql-multi-db`) — PII masks locked |
| `auditor@sdg.local` | Morgan Auditor | `VIEWER` (`sdg-auditors`) | 3 projects (`enterprise-invariants`, `banking-db2-zos`, `live-pg-mysql-multi-db`) — strictly read-only |

> **Why `SDG_OIDC_BACKCHANNEL_URI` exists:** Inside Docker/Podman, the browser reaches Keycloak at `http://localhost:8180/realms/sdg-dev` (`SDG_OIDC_ISSUER_URI`), whereas `sdg-server` inside the container network reaches it at `http://sdg-keycloak:8080/realms/sdg-dev` (`SDG_OIDC_BACKCHANNEL_URI`). In cloud/Entra deployments where both use the same public HTTPS URL, omit `SDG_OIDC_BACKCHANNEL_URI`.

### 6.3 Okta / Google Workspace / Generic OIDC
```bash
# Okta example
SDG_AUTH_MODE=oidc
SDG_OIDC_PROVIDER_NAME="Okta SSO"
SDG_OIDC_ISSUER_URI="https://your-org.okta.com/oauth2/default"
SDG_OIDC_CLIENT_ID="<okta-client-id>"
SDG_OIDC_CLIENT_SECRET="<okta-client-secret>"
SDG_OIDC_ADMIN_EMAILS="admin@company.com"

# Google Workspace example
SDG_AUTH_MODE=oidc
SDG_OIDC_PROVIDER_NAME="Google Workspace"
SDG_OIDC_ISSUER_URI="https://accounts.google.com"
SDG_OIDC_CLIENT_ID="<google-client-id>.apps.googleusercontent.com"
SDG_OIDC_CLIENT_SECRET="<google-client-secret>"
SDG_OIDC_ADMIN_EMAILS="admin@company.com"
```

### 6.4 Dev Role Switcher (`dev`) & Open Quickstart (`none`)
* **`SDG_AUTH_MODE=dev`** (default in `compose.yaml`): No external IdP required. Click the user menu in the top-right to switch instantaneously between the 5 demo personas (`Alex Admin`, `Priya Lead`, `Sam Developer`, `Jordan QA`, `Morgan Auditor`).
* **`SDG_AUTH_MODE=none`**: Disables authentication completely for single-user local prototyping. **Never use `none` or `dev` on shared networks.**

### 6.5 Headless CI/CD API Token Authentication
Mint a scoped `RUNNER` token in **Admin Portal → CI/CD API Tokens** (`sdg_pat_...`) and pass it via header:
```bash
curl -fsS -X POST "https://sdg.company.com/api/workspaces/ecommerce-postgres/generate" \
  -H "X-SDG-API-Key: $SDG_API_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"formats":["SQL","PARQUET"]}'
```

---

## 7. External JDBC Drivers (Boot Classpath vs. Runtime Upload)

PostgreSQL (`postgresql-42.7.15`) and MySQL (`mysql-connector-j`) drivers are bundled out of the box (Apache/OSS compatible). Proprietary enterprise drivers (**IBM DB2** `jcc-*.jar`, **Microsoft SQL Server** `mssql-jdbc-*.jar`, **Oracle** `ojdbc11.jar`) are supported in two ways:

1. **Boot Classpath (`/app/ext-drivers` — Required if Metadata DB itself is DB2 / SQL Server / Oracle, and Recommended for Hardened Prod):**
   * `sdg-server` packages with Spring Boot's `PropertiesLauncher` (`<layout>ZIP</layout>`) and boots with `-Dloader.path=/app/ext-drivers`.
   * Mount your proprietary JARs directory read-only at `/app/ext-drivers:ro` (see the commented optional mount in `compose.yaml` or a Kubernetes volume mount) and set `SDG_ALLOW_DRIVER_UPLOAD=false` in locked-down production.
2. **Runtime Hot-Upload (`/app/drivers` — Convenient for Target/Source DBs in Dev/QA):**
   * `APP_ADMIN` users open **`Settings & Access` → `JDBC Drivers` → `Upload JDBC Driver (.jar)`** (or press `⌘K` → **JDBC Drivers Manager**). SDG stores the JAR in `SDG_DRIVERS_DIR` and hot-registers the driver with zero restart.

---

## 8. Running With Containers (Podman / Docker Compose)

All commands work identically with `podman compose` or `docker compose`:

```bash
# Default stack: SDG Studio (dev auth mode) + PostgreSQL 19.0 + MySQL 8.4 LTS
podman compose up -d --build

# Full Enterprise SSO stack: SDG Studio (OIDC mode) + Keycloak 26.8.2 + PostgreSQL 19.0 + MySQL 8.4
SDG_AUTH_MODE=oidc podman compose --profile auth up -d

# Include optional Microsoft SQL Server 2025 GA Developer Edition (port 1433)
podman compose --profile mssql up -d

# Include optional IBM DB2 LUW Community Edition (port 50000)
podman compose --profile db2 up -d

# Start everything (Auth + PostgreSQL 19 + MySQL 8.4 + SQL Server 2025 + DB2 LUW)
SDG_AUTH_MODE=oidc podman compose --profile auth --profile all-dbs up -d

# Run full Maven build & test suite inside a clean Java 25 container (zero host JDK required)
podman compose --profile dev run --rm maven-dev mvn -B test

# Stop & remove containers (preserves named DB volumes pg-data-19, mysql-data, etc.)
podman compose --profile auth --profile all-dbs down
```

> **PostgreSQL 19 Volume Note:** Official PostgreSQL 18+ / 19 images shifted their declared `VOLUME` from `/var/lib/postgresql/data` to `/var/lib/postgresql` (`PGDATA=/var/lib/postgresql/19/docker`). `compose.yaml` mounts `pg-data-19:/var/lib/postgresql` cleanly.

---

## 9. Running Without Containers (Native Java 25 + Node 26)

### Prerequisites
* **JDK 25** (Eclipse Temurin 25 or equivalent)
* **Apache Maven 3.9+**
* **Node.js 26 LTS** (only needed when building/modifying `sdg-ui`)

### Build & Run Full Server
```bash
# 1. Build React UI bundle and embed into sdg-server
cd sdg-ui && npm install && npm run build && cd ..
rm -rf sdg-server/src/main/resources/static
cp -R sdg-ui/dist sdg-server/src/main/resources/static

# 2. Compile, test all 7 modules, and package executable JARs
mvn -B test package

# 3a. Run in local Filesystem + Open mode (zero DB needed)
SDG_STORAGE_MODE=filesystem SDG_AUTH_MODE=none \
  java -jar sdg-server/target/sdg-server-0.1.0-SNAPSHOT.jar

# 3b. Run against PostgreSQL 19 / DB2 / SQL Server with external drivers
SDG_STORAGE_MODE=database \
SDG_META_DB_URL="jdbc:postgresql://localhost:5432/sdg_meta" \
SDG_META_DB_USER="sdg" \
SDG_META_DB_PASSWORD="sdg_dev_password" \
SDG_AUTH_MODE=dev \
  java -Dloader.path=./ext-drivers -jar sdg-server/target/sdg-server-0.1.0-SNAPSHOT.jar
```

### Frontend Hot-Reload Development Mode
Run the backend on `:8080` and Vite dev server on `:5173` (automatically proxies `/api` and `/oauth2` to `:8080`):
```bash
cd sdg-ui && npm run dev
```

---

## 10. Kubernetes / OpenShift Production Deployment Blueprint

Example hardened Deployment for **Entra ID + DBA-Governed DB (`validate` mode) + Read-Only External Drivers**:

```yaml
apiVersion: apps/v1
kind: Deployment
metadata:
  name: sdg-studio
spec:
  replicas: 2
  selector:
    matchLabels:
      app: sdg-studio
  template:
    metadata:
      labels:
        app: sdg-studio
    spec:
      containers:
        - name: sdg-server
          image: ghcr.io/your-org/sdg-server:latest
          ports:
            - containerPort: 8080
          env:
            - name: SDG_STORAGE_MODE
              value: "database"
            - name: SDG_META_DB_URL
              value: "jdbc:postgresql://prod-pg.internal:5432/sdg_meta"
            - name: SDG_META_DB_SCHEMA
              value: "sdg_meta"
            - name: SDG_META_DB_MIGRATION_MODE
              value: "validate"            # ZERO DDL at runtime — DBA-managed tables
            - name: SDG_AUTH_MODE
              value: "oidc"
            - name: SDG_OIDC_PROVIDER_NAME
              value: "Microsoft Entra ID"
            - name: SDG_OIDC_ISSUER_URI
              value: "https://login.microsoftonline.com/<TENANT_ID>/v2.0"
            - name: SDG_OIDC_ADMIN_EMAILS
              value: "platform-admin@company.com"
            - name: SDG_ALLOW_PROJECT_DELETE
              value: "false"
            - name: SDG_ALLOW_DRIVER_UPLOAD
              value: "false"
            - name: SERVER_FORWARD_HEADERS_STRATEGY
              value: "framework"
            - name: SERVER_SERVLET_SESSION_COOKIE_SECURE
              value: "true"
          envFrom:
            - secretRef:
                name: sdg-studio-secrets   # SDG_META_DB_USER, SDG_META_DB_PASSWORD, SDG_OIDC_CLIENT_ID, SDG_OIDC_CLIENT_SECRET
          volumeMounts:
            - name: ext-drivers
              mountPath: /app/ext-drivers
              readOnly: true
            - name: shared-runs
              mountPath: /app/runs
          readinessProbe:
            httpGet:
              path: /api/auth/me
              port: 8080
            initialDelaySeconds: 10
            periodSeconds: 10
```

> **Multi-Replica Sticky Sessions Note:** When running `replicas > 1` with server-side BFF OIDC sessions, either enable Ingress session affinity (sticky cookie on `JSESSIONID`) or add `spring-session-jdbc` backed by the same metadata database.

---

## 11. Security Hardening Checklist & Troubleshooting

### Production Hardening Checklist
- [ ] **`SDG_AUTH_MODE=oidc`** enabled (never `none` or `dev` in shared environments).
- [ ] **TLS terminated at ingress/proxy** with `SERVER_FORWARD_HEADERS_STRATEGY=framework` and `SERVER_SERVLET_SESSION_COOKIE_SECURE=true`.
- [ ] **DBA Least-Privilege DB Account:** Runtime DB user has **DML only** (`SELECT, INSERT, UPDATE, DELETE`) and `SDG_META_DB_MIGRATION_MODE=validate`.
- [ ] **Lock Down Destructive/Admin Surfaces:** Set `SDG_ALLOW_PROJECT_DELETE=false`, `SDG_ALLOW_PRIVATE_JDBC_HOSTS=false`, keep `SDG_ALLOW_MYSQL_LOCAL_INFILE=false`, and leave `SDG_ALLOW_DRIVER_UPLOAD` unset (defaults to `false` in `oidc` mode; mount signed JDBC JARs read-only under `/app/ext-drivers`).
- [ ] **Non-Root Container & Observability:** Container runs as `USER 10001` (`sdg`). Probe `/actuator/health/liveness` and `/actuator/health/readiness`; scrape `/actuator/prometheus` with `ROLE_APP_ADMIN` credentials; optionally set `SDG_LOG_FORMAT=logstash` (or `ecs`), `SDG_CORS_ALLOWED_ORIGINS`, `SDG_MAX_CONCURRENT_RUNS` (default `4`), `SDG_RUN_STALE_TIMEOUT_SECONDS` (default `120`), and `SDG_RATE_LIMIT_RPM` / `SDG_RATE_LIMIT_VEND_RPM` (defaults `600` / `1200`).
- [ ] **PII Masking Governance:** Ensure every project migrating from staging/prod has a saved PII masking policy edited by `EDITOR`/`PROJECT_ADMIN`, while automated refresh jobs run under least-privilege `RUNNER` accounts or scoped `sdg_pat_...` tokens.
- [ ] **Source/Target Credentials:** Never store target DB passwords in `sdg-project.yaml`—SDG redacts credentials from metadata and keeps UI passwords strictly in **React component memory only** (never `sessionStorage` or `localStorage`).
- [ ] **Production Host Guard:** Leave prod-host protection enabled so Direct DB loads refuse hosts matching `prod`/`prd` unless explicitly overridden.

### Troubleshooting Reference
| Symptom | Root Cause | Resolution |
|---|---|---|
| Startup fails with `Missing or unreadable tables` in `validate` mode | DBA has not yet executed the latest DDL script (or `SDG_META_DB_SCHEMA` mismatch) | Run `--export-meta-ddl <dialect> --schema <schema>`, apply SQL, and confirm `SDG_META_DB_SCHEMA` matches the DBA schema. |
| OIDC redirect sends `http://` instead of `https://` behind reverse proxy | Proxy `X-Forwarded-Proto` header not honored | Set `SERVER_FORWARD_HEADERS_STRATEGY=framework`. |
| Sign Out logs back in automatically when clicking Sign In | IdP post-logout redirect URI not registered | Add `https://<host>/*` to Post-Logout Redirect URIs in Entra ID / Keycloak (`post.logout.redirect.uris`). |
| `403 Forbidden` with `PII Separation of Duties` message | A `RUNNER` tried to disable or omit a column from the saved PII masking policy | Expected security behavior (logged in Audit Trail). Have an `EDITOR` or `PROJECT_ADMIN` update the saved policy if the column is genuinely non-PII. |
| `409 Conflict` when saving rules or YAML | Optimistic lock caught a concurrent edit by another teammate/tab | Click **Reload Latest** to merge cleanly, or **Overwrite Anyway** to force-save a new revision. |
| `No suitable driver found` for DB2 / SQL Server / Oracle metadata DB | Proprietary JAR not on boot classpath | Mount the JAR into `/app/ext-drivers` (or pass `-Dloader.path=/path/to/ext-drivers` when running bare-metal) and restart. |
