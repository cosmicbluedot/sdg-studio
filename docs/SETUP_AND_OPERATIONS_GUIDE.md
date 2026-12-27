# SDG Studio — Application Setup, Configuration & Operations Guide

This guide is the complete engineering, security, and operations reference for deploying, hardening, monitoring, and scaling **SDG Studio** (**Apache License 2.0**) across developer workstations, shared Dev/QA environments, and regulated multi-replica enterprise clusters (including **DBA-governed metadata databases** and **Microsoft Entra ID / Keycloak / Okta / Google Workspace OIDC SSO**).

> Looking for illustrated end-to-end feature walkthroughs, business rules, statistical modeling, Copy & Mask, and CLI recipes? See the companion **[Complete User Guide](USER_GUIDE.md)**.

---

## Table of Contents

1. [System Architecture & Verified Baseline Stack](#1-system-architecture--verified-baseline-stack)
2. [Deployment Modes Matrix (Choose Your Profile)](#2-deployment-modes-matrix-choose-your-profile)
3. [Complete Environment Variables & Configuration Reference](#3-complete-environment-variables--configuration-reference)
4. [Metadata Storage & DBA-Governed Database Setup](#4-metadata-storage--dba-governed-database-setup)
5. [Enterprise Metadata Schema & Index Reference (17 Tables · 20 Changesets · 22 Indexes)](#5-enterprise-metadata-schema--index-reference-17-tables--20-changesets--22-indexes)
6. [Authentication Modes, Enterprise OIDC SSO & RBAC Operations](#6-authentication-modes-enterprise-oidc-sso--rbac-operations)
7. [Platform API v1, Webhooks, Data Vending, Compliance Attestations & SDKs](#7-platform-api-v1-webhooks-data-vending-compliance-attestations--sdks)
8. [Observability, Multi-Replica Scale & Run Lifecycle](#8-observability-multi-replica-scale--run-lifecycle)
9. [External JDBC Drivers & Two-Tier SPI Plugins](#9-external-jdbc-drivers--two-tier-spi-plugins)
10. [Running With Containers, Bare Metal & CI/CD Pipelines](#10-running-with-containers-bare-metal--cicd-pipelines)
11. [Kubernetes / OpenShift Deployment (Helm Chart & Raw Manifest)](#11-kubernetes--openshift-deployment-helm-chart--raw-manifest)
12. [Security Architecture, Hardening Checklist & Troubleshooting](#12-security-architecture-hardening-checklist--troubleshooting)

---

## 1. System Architecture & Verified Baseline Stack

SDG Studio runs as a single self-contained **Spring Boot 4.2.1 (Java 25 LTS)** server running as non-root **`USER 10001` (`sdg`)** with **Java 25 virtual threads** and **Compact Object Headers** (`-XX:+UseCompactObjectHeaders`). It embeds the statically built **React 19 + TypeScript + Mantine 8 + CodeMirror 6 + React Flow** SPA and enforces all authentication, RBAC, SSRF, and PII boundaries server-side.

```mermaid
flowchart TB
    subgraph Clients["Clients & Automation"]
        Browser["Web SPA\n(React 19 · Mantine 8 · CodeMirror 6)"]
        Automation["CI/CD, CLI & SDKs\n(sdg-cli · TS · Python · Spring Boot)"]
    end

    IdP["Identity Provider (Optional)\nEntra ID / Keycloak / Okta / Google"]
    Hooks["Outbound Webhook Receivers\n(HMAC-SHA256 · SSRF-Validated)"]
    Prom["Prometheus / Probes\n(/actuator/health/* · /prometheus)"]

    subgraph Server["SDG Studio Server (Java 25 · Spring Boot 4 · Non-Root USER 10001)"]
        Edge["RequestIdFilter · SecurityHeadersFilter\nRateLimitFilter"]
        Auth["OIDC BFF (HttpOnly Cookie + CSRF)\nAPI Token Filter (SHA-256) · Bearer JWT"]
        PEP["AuthorizationService\n(12 Permissions · PII Separation of Duties)"]
        API["Platform API v1 (74 Paths · 85 Ops · 37 Schemas · RFC 9457)\nOpenAPI 3.1 · Zero-JS Docs · Attestations"]
        Engine["Generate, Copy/Mask, NIST FF1 & Subsetting\n(Columnar Pools · Parallel DAG · Bulk Loaders)"]
        Coord["SSE Broadcaster (PG LISTEN/NOTIFY or Redis Pub/Sub)\nVending Pools · Durable Webhook Outbox · Dist Locks"]
        Drivers["JDBC Drivers\n(/app/ext-drivers + /app/drivers)"]
    end

    subgraph MetaDB["Metadata Storage"]
        DB["Enterprise Meta DB (17 Tables · Liquibase)\nPG 19 / MSSQL / DB2 / Oracle / MySQL / H2"]
        FS["Filesystem Mode\n(/app/workspaces + /app/runs)"]
    end

    subgraph Targets["Target & Source Databases"]
        SrcDB["Read-Only Source DB\n(Copy & Mask / Zero-PII Profiler)"]
        TgtDB["Dev / QA Target DBs\n(PG / MySQL / MSSQL / DB2 / Oracle)"]
    end

    Browser -->|"HTTPS Cookie + CSRF"| Edge
    Browser -.->|"OIDC Login / RP-Logout"| IdP
    Automation -->|"X-SDG-API-Key / Bearer JWT"| Edge
    Prom -->|"Health / ROLE_APP_ADMIN"| Edge
    Edge --> Auth
    Auth <-->|"Backchannel Token / JWKS"| IdP
    Auth --> PEP
    PEP --> API
    API --> Engine
    API --> Coord
    Coord -->|"HMAC-SHA256 + Retries"| Hooks
    Coord -->|"database mode"| DB
    Coord -.->|"filesystem mode"| FS
    Engine --> Drivers
    Drivers -->|"Read-Only SELECT"| SrcDB
    Drivers -->|"Native Bulk / Batch / Rollback"| TgtDB
```

### Verified Baseline Versions (From `pom.xml`, `Containerfile`, `package-lock.json`, `compose.yaml`)

| Component | Exact Version | Notes |
|---|---|---|
| **Java Runtime / Compiler** | **Java 25 LTS** (`eclipse-temurin:25-jre-alpine`, `maven:3.9-eclipse-temurin-25`) | Virtual threads enabled (`spring.threads.virtual.enabled=true`), `-XX:+UseCompactObjectHeaders`, `-XX:MaxRAMPercentage=75.0`, non-root `USER 10001` |
| **Framework & Security** | **Spring Boot `4.2.1`** (Tomcat `11.0.30`) + Spring Security 7 + Jackson 3 (`tools.jackson.*`) | OIDC BFF, SPA Cookie CSRF, Resource Server JWT, Spring `JdbcClient`, Actuator + Micrometer |
| **Schema Migrations** | **Liquibase `4.33.0`** | 9 changelogs (`001`–`009`), 20 changesets, 17 tables, offline DBA DDL export |
| **Core Engine Libraries** | **BouncyCastle `bcprov-jdk18on:1.87` (NIST SP 800-38G FF1)**, **Datafaker `3.0.0`**, **JSqlParser `5.4`**, **JGraphT `1.5.3`**, **FastCSV `4.4.1`**, **Picocli `4.7.7`**, **Apache Parquet `1.18.2`** (`hadoop-client-api:3.5.0` signatures only; zero Hadoop runtime, zero Jackson 2 in compile/runtime, pure-Jackson-3 Delta Lake `_delta_log`) | 6 core Maven modules + standalone `sdg-it` Testcontainers module (`-Pit`) + `dev.sdg.core.plugin` Two-Tier SPI |
| **Bundled JDBC Drivers** | **PostgreSQL `42.7.15`**, **MySQL Connector/J** (Spring Boot 4.2.1 BOM; wire-compatible with Tier-A `MARIADB` and `COCKROACHDB`) | Proprietary DB2, SQL Server, Oracle, DuckDB, and ClickHouse drivers load via `/app/ext-drivers:ro` or opt-in runtime upload |
| **Quality & Supply-Chain Gates** | **Precision Maven Enforcer `3.7.0`** (bans Jackson 2, Hadoop runtime, Guava, Netty; test-scoped `avro:test` whitelist in `sdg-exporter-parquet` only), **SpotBugs `4.10.5.0` (`Medium`) + `find-sec-bugs:1.14.0`**, **ArchUnit `1.5.1`**, **JaCoCo `0.8.16`**, **`jqwik 1.10.2`**, **Jazzer `0.24.0`**, **PITest `1.31.0`** (`-Pmutation`), **JMH** (`-Pjmh`), **CycloneDX `2.9.3`**, **Cosign + SLSA Provenance**, **OpenSSF Scorecard**, **Code Hygiene Ratchet (`0` ratcheted files)** | Enforced in `./mvnw -B verify`, `ci.yml`, `security.yml`, `scorecard.yml`, and `release.yml` |
| **Frontend Toolchain** | **Node `26` Active LTS** (`node:26-alpine`), **React `19`**, **TypeScript `5.8`**, **Vite `6`**, **Mantine `8.3`**, **CodeMirror `6`**, **React Flow `12`**, **TanStack Query `5`**, **Inter & JetBrains Mono Variable** | Verified with **Biome `1.9.4`** (`lint` + `format:check`), **Vitest `4.1.12`**, Playwright E2E + **WCAG 2.2 AA** (`axe-core`, [VPAT 2.5](accessibility-vpat.md)), and bundle budget (`<= 40 kB` entry / `<= 260 kB` eager gzip) |
| **Local Compose Stack** | **PostgreSQL `19`** (`postgres:19-alpine`), **MySQL `8.4`** LTS, **Keycloak `26.8.2`** (`--profile auth`), **SQL Server `2025`** (`--profile mssql`), **IBM DB2 LUW CE** (`--profile db2`) | Multi-arch ARM64/AMD64 for SDG, PG 19, MySQL 8.4, Keycloak 26.8; `linux/amd64` for MSSQL/DB2 |

---

## 2. Deployment Modes Matrix (Choose Your Profile)

SDG Studio decouples **Storage Mode**, **DB Migration Mode**, and **Authentication Mode** so the exact same artifact fits every deployment tier:

| Deployment Profile | `SDG_STORAGE_MODE` | `SDG_META_DB_MIGRATION_MODE` | `SDG_AUTH_MODE` | Best For |
|---|---|---|---|---|
| **1. Zero-Setup Local Quickstart** | `filesystem` | *(n/a)* | `none` | Solo evaluation; zero DB or IdP required |
| **2. Local Team Dev (Default Compose)** | `database` | `auto` | `dev` | Testing RBAC roles locally with PostgreSQL 19 + 5-persona switcher |
| **3. Local Full SSO Testing** | `database` | `auto` | `oidc` | End-to-end OIDC login/logout with local Keycloak 26.8.2 (`--profile auth`) |
| **4. Cloud / K8s Automated Prod** | `database` | `auto` (InitContainer) + `validate` (App Pod) | `oidc` | Cloud-native GitOps separating migration credentials from runtime DML credentials |
| **5. Strict DBA-Governed Enterprise Prod** | `database` | **`validate`** (Zero DDL!) | `oidc` | Regulated banking/healthcare where DBAs run exported SQL tickets & runtime user is DML-only |

---

## 3. Complete Environment Variables & Configuration Reference

Every property in [application.yml](https://github.com/cosmicbluedot/sdg-studio/blob/main/sdg-server/src/main/resources/application.yml) can be overridden via environment variables or Spring Boot `--property=value` flags.

### 3.1 Server, Observability, Concurrency, Rate Limiting & Secrets

| Env Variable | YAML Property | Default | Valid Values & Behavior |
|---|---|---|---|
| `SERVER_PORT` | `server.port` | `8080` | Internal HTTP listen port behind TLS ingress/load balancer. |
| `SERVER_FORWARD_HEADERS_STRATEGY` | `server.forward-headers-strategy` | **`framework`** | Enabled by default so `X-Forwarded-Proto`/`Host` preserve HTTPS OIDC redirect URIs and activate HSTS (`request.isSecure()`). |
| `SDG_SESSION_TIMEOUT` | `server.servlet.session.timeout` | **`8h`** | HTTP session idle timeout (`JSESSIONID` cookie is `HttpOnly; SameSite=Lax`). |
| `SERVER_SERVLET_SESSION_COOKIE_SECURE` | `server.servlet.session.cookie.secure` | `false` | **Set `true` in production HTTPS** so `JSESSIONID` is never sent over plaintext HTTP. |
| `SDG_LOG_FORMAT` | `logging.structured.format.console` | *(blank — plain text)* | Set to `ecs`, `logstash`, or `gelf` for structured JSON console logs. Plain text includes `%5p [%X{requestId:-},%X{traceId:-},%X{spanId:-}]`. |
| `SDG_OTEL_ENABLED` | `management.tracing.export.enabled` & `...otlp.enabled` | `false` | Enables OpenTelemetry OTLP distributed tracing (`sdg.run`, `sdg.table`, `sdg.export` spans + HTTP spans). |
| `SDG_OTEL_ENDPOINT` | `management.opentelemetry.tracing.export.otlp.endpoint` | `http://127.0.0.1:4318/v1/traces` | OTLP/HTTP collector endpoint receiving trace spans when `SDG_OTEL_ENABLED=true`. |
| `SDG_OTEL_SAMPLE_RATE` | `management.tracing.sampling.probability` | `1.0` | Trace sampling probability (`0.0`–`1.0`, e.g., `0.1` for 10% in high-volume production). |
| `SDG_CORS_ALLOWED_ORIGINS` | `sdg.cors-allowed-origins` | `http://localhost:*,http://127.0.0.1:*` | Comma-separated origin patterns allowed on `/api/**` with `allowCredentials=true`. Restrict to your exact UI origin(s) in production. |
| `SDG_MAX_CONCURRENT_RUNS` | `sdg.max-concurrent-runs` | `4` | Per-replica concurrent run semaphore (clamped `1..128`, `<1` → `4`). Overflow returns HTTP **`429 Too Many Requests`**. |
| `SDG_RUN_STALE_TIMEOUT_SECONDS` | `sdg.run-stale-timeout-seconds` | `120` | Minimum `15` (`<15` falls back to `120`). Background reaper marks `PENDING`/`RUNNING` runs with stale heartbeats as `INTERRUPTED`. |
| `SDG_RATE_LIMIT_ENABLED` | `sdg.rate-limit.enabled` | `true` | Enables per-caller token-bucket rate limiting on `/api/**` (skips `OPTIONS`, `/api/v1/openapi.json`, `/api/v1/docs`). |
| `SDG_RATE_LIMIT_RPM` | `sdg.rate-limit.requests-per-minute` | `600` | General `/api/**` lane requests/minute per caller (`<1` → `600`). |
| `SDG_RATE_LIMIT_VEND_RPM` | `sdg.rate-limit.vend-requests-per-minute` | `1200` | Higher-throughput lane requests/minute for `/vend`, `/scenarios/**`, and `/leases/**` (`<1` → `1200`). |
| `SDG_MASK_SECRET` | *(process env)* | *(unset)* | Optional secret salt mixed into HMAC-SHA256 PII masking & FPE (`DataMasker`) AND upgrades PII Compliance Attestation signatures from `SHA-256` to **`HMAC-SHA256`**. |
| `SDG_ENCRYPTION_KEY` | `sdg.secrets.encryption-key` | *(unset)* | **Recommended in production.** Enables **AES-256-GCM envelope encryption** (with authenticated project/webhook AAD and random 96-bit IVs) for webhook `signing_secret` values at rest in `sdg_webhooks` / filesystem storage. Accepts a raw passphrase (PBKDF2/SHA-256 derived), `base64:<32-bytes>`, or any server secret ref (`env:`, `file:`, `vault:`, `aws-sm:`). |
| `SDG_REDIS_URL` | `sdg.redis-url` | *(unset)* | Optional Redis / Valkey URL (`redis://[:pass@]host[:port][/db]` or TLS `rediss://...`) activating SDG's zero-dependency pure-Java **RESP2 Pub/Sub SSE relay** (`sdg:run_events`) so cross-replica live run SSE works identically on **Oracle, DB2, SQL Server, and MySQL** metadata DBs (as well as PostgreSQL). |
| `SDG_URL` / `SDG_API_KEY` | *(CLI / Starter / SDK env)* | *(unset)* | Default server URL and API key for `sdg vend`/`checkout`/`release`, `@SdgVend` (after `-Dsdg.server.url`/`-Dsdg.api.key`), and TS/Python SDK examples. |
| `NO_COLOR` | *(CLI env)* | *(unset)* | Standard terminal convention disabling ANSI colors in `sdg-cli`. |

*(Multipart upload limit is configured at `50MB` via `spring.servlet.multipart.max-file-size` / `max-request-size`.)*

### 3.2 Paths, Branding & Security Guardrails

| Env Variable | YAML Property | `application.yml` Default | Containerfile Default | Description & Security Guidance |
|---|---|---|---|---|
| `SDG_APP_NAME` | `sdg.app-name` | `SDG Studio` | `SDG Studio` | Organization brand name shown in top header, OIDC Sign-In Gate, and browser tab title. |
| `SDG_WORKSPACES_DIR` | `sdg.workspaces-dir` | `./workspaces` | `/app/workspaces` | Local workspace mirror / filesystem storage root. |
| `SDG_DRIVERS_DIR` | `sdg.drivers-dir` | `./drivers` | `/app/drivers` | Directory for runtime-uploaded JDBC JARs loaded by `DriverLoader`. |
| `SDG_OUTPUT_DIR` | `sdg.output-dir` | `./output` | `/app/output` | Generated SQL/CSV/JSON/NDJSON/Parquet run artifacts and `.zip` bundles. |
| `SDG_RUNS_DIR` | `sdg.runs-dir` | `./runs` | `/app/runs` | Gzipped PK rollback manifests (`*.manifest.jsonl.gz`) and filesystem run/idempotency/vending metadata. |
| `SDG_EXAMPLES_DIR` | `sdg.examples-dir` | `./examples` | `/app/examples` | Seeded into empty workspaces once on first boot. |
| `SDG_ALLOW_PROJECT_DELETE` | `sdg.allow-project-delete` | `true` | `true` | Set **`false`** in shared production/UAT to disable project deletion globally (`403`). |
| `SDG_ALLOW_DRIVER_UPLOAD` | `sdg.allow-driver-upload` | **`false`** | **`false`** | **Opt-in in every mode:** runtime JDBC JAR uploads are disabled by default across `none`, `dev`, and `oidc`. Pre-mount drivers in `/app/ext-drivers:ro` or set `true` explicitly in trusted local environments. |
| `SDG_ALLOW_INSECURE` | `sdg.allow-insecure` | **`false`** | **`false`** *(Compose: `true`)* | Required only when intentionally binding `SDG_AUTH_MODE=none` or `dev` to a non-loopback address (`SERVER_ADDRESS=0.0.0.0`). Bare-metal defaults `SERVER_ADDRESS=127.0.0.1`; `SecurityStartupGuard` fails fast on unauthenticated non-loopback startup unless set `true`. |
| `SDG_ALLOW_MYSQL_LOCAL_INFILE` | `sdg.allow-mysql-local-infile` | **`false`** | **`false`** | Server-wide opt-in for MySQL `LOAD DATA LOCAL INFILE` (strictly in-memory stream via `setLocalInfileInputStream`, never filesystem paths). Keep `false` unless explicitly vetted. |
| `SDG_ALLOW_PRIVATE_JDBC_HOSTS` | `sdg.allow-private-jdbc-hosts` | `true` | `true` | Controls private/loopback/RFC-1918/CGNAT/ULA/`.local` access for both **JDBC URLs** and **outbound webhooks** (cloud metadata endpoints are **always** blocked unconditionally). Set **`false`** in multi-tenant production. |

### 3.3 Metadata Storage & DBA Governance

| Env Variable | YAML Property | Default | Valid Values & Behavior |
|---|---|---|---|
| `SDG_STORAGE_MODE` | `sdg.storage-mode` | `auto` *(Compose: `database`)* | `auto` (uses DB iff `SDG_META_DB_URL` is non-blank, else filesystem) \| `database` (fails fast if URL blank) \| `filesystem`. |
| `SDG_META_DB_URL` | `sdg.meta-db.url` | *(blank)* | JDBC URL (`jdbc:postgresql://...`, `jdbc:sqlserver://...`, `jdbc:db2://...`, `jdbc:oracle:thin:@...`, `jdbc:mysql://...`). |
| `SDG_META_DB_USER` | `sdg.meta-db.username` | *(blank)* | Metadata DB username. In DBA-governed `validate` mode, grant **DML-only** (`SELECT, INSERT, UPDATE, DELETE`). |
| `SDG_META_DB_PASSWORD` | `sdg.meta-db.password` | *(blank)* | Inject via Kubernetes Secret / Vault—never commit to Git. |
| `SDG_META_DB_DRIVER` | `sdg.meta-db.driver-class-name` | *(auto)* | Optional explicit JDBC driver class name for HikariCP. |
| `SDG_META_DB_SCHEMA` | `sdg.meta-db.schema` | *(blank)* | Optional dedicated DB schema (e.g., `SDG_META`, `sdg_meta`), passed to both Liquibase and HikariCP default schema. |
| `SDG_META_DB_MIGRATION_MODE` | `sdg.meta-db.migration-mode` | `auto` | `auto` (runs Liquibase on startup) \| **`validate`** (DBA mode: **ZERO DDL**, runs `SELECT 1 FROM <table> WHERE 1 = 0` on all **17** required tables) \| `none` (pure DML, skips validation). Invalid values fail fast. |
| `SDG_META_DB_MAX_POOL_SIZE` | `sdg.meta-db.max-pool-size` | `10` | HikariCP `sdg-meta-pool` max connections (`<1` → `10`; `minimumIdle = min(2, maxPoolSize)`, `connectionTimeout = 15s`). Size `10–25` for large multi-team deployments. |

### 3.4 Authentication & Enterprise OIDC SSO

| Env Variable | YAML Property | Default | Description |
|---|---|---|---|
| `SDG_AUTH_MODE` | `sdg.auth.mode` | `none` *(Compose: `dev`)* | `none` (open local) \| `dev` (5-persona switcher + API tokens) \| `oidc` (OIDC BFF + Bearer JWT + API tokens). |
| `SDG_OIDC_PROVIDER_NAME` | `sdg.auth.oidc.provider-name` | `OIDC SSO` | Button & menu label (e.g., `Microsoft Entra ID`, `Keycloak (sdg-dev)`, `Okta SSO`). |
| `SDG_OIDC_ISSUER_URI` | `sdg.auth.oidc.issuer-uri` | *(blank)* | **Required in `oidc` mode.** Public/browser-reachable issuer URL (trailing `/` stripped). Used for browser redirects, `iss` validation, and standard OIDC discovery. |
| `SDG_OIDC_BACKCHANNEL_URI` | `sdg.auth.oidc.backchannel-uri` | *(blank)* | Optional container-internal Keycloak base URL for server-to-server `/protocol/openid-connect/{token,userinfo,certs}` calls (e.g., `http://sdg-keycloak:8080/realms/sdg-dev`). Leave blank for Entra ID, Okta, Google, or publicly reachable Keycloak. |
| `SDG_OIDC_CLIENT_ID` | `sdg.auth.oidc.client-id` | *(blank)* | **Required in `oidc` mode.** Confidential client / Application ID. |
| `SDG_OIDC_CLIENT_SECRET` | `sdg.auth.oidc.client-secret` | *(blank)* | Server-side OIDC client secret (never exposed to browser JS). |
| `SDG_OIDC_GROUPS_CLAIM` | `sdg.auth.oidc.groups-claim` | `groups` | Token claim containing IdP group list or comma-separated string (optional—unioned with internal `sdg_teams`). |
| `SDG_OIDC_ROLES_CLAIM` | `sdg.auth.oidc.roles-claim` | `roles` | Token claim containing realm/app roles (Keycloak's nested `realm_access.roles` is also extracted automatically). |
| `SDG_OIDC_ADMIN_ROLES` | `sdg.auth.oidc.admin-roles` | `APP_ADMIN,SDG_ADMIN` | Case-insensitive role names automatically granting global `APP_ADMIN`. |
| `SDG_OIDC_ADMIN_GROUPS` | `sdg.auth.oidc.admin-groups` | `sdg-admins,/sdg-admins` | Case-insensitive group names (leading `/` stripped) automatically granting global `APP_ADMIN`. |
| `SDG_OIDC_ADMIN_EMAILS` | `sdg.auth.oidc.admin-emails` | *(empty)* | Comma-separated corporate emails bootstrapped as global `APP_ADMIN` on first login—ideal when Entra ID emits no group/role claims. |

### 3.5 Pluggable Run Artifact Storage (`filesystem` vs. S3-Compatible Object Storage)

For stateless multi-replica Kubernetes deployments without shared RWX PersistentVolumes, switch `SDG_ARTIFACTS_BACKEND=s3` to persist run artifacts (`.sql`, `.csv`, `.json`, `.ndjson`, `.parquet`, PK rollback manifests, and streaming `.zip` bundles) in **AWS S3**, **MinIO**, **Cloudflare R2**, or **GCS S3-interoperability** using SDG's pure-Java AWS SigV4 client (zero SDK bloat):

| Env Variable | YAML Property | Default | Description |
|---|---|---|---|
| `SDG_ARTIFACTS_BACKEND` | `sdg.artifacts.backend` | `filesystem` | `filesystem` (local `SDG_OUTPUT_DIR` / `SDG_RUNS_DIR`) \| **`s3`** (S3-compatible object store). Reported under `/actuator/health/readiness` (`sdgStorage.details.artifacts` & `artifactsHealthy`). |
| `SDG_S3_BUCKET` | `sdg.artifacts.s3.bucket` | *(blank)* | **Required when `backend=s3`.** Target bucket name. |
| `SDG_S3_REGION` | `sdg.artifacts.s3.region` | `us-east-1` | AWS region used in SigV4 credential scope. |
| `SDG_S3_ENDPOINT` | `sdg.artifacts.s3.endpoint` | *(blank — AWS S3)* | Custom S3 endpoint URL (e.g., `http://minio:9000` or `https://<acct>.r2.cloudflarestorage.com`). |
| `SDG_S3_PREFIX` | `sdg.artifacts.s3.prefix` | **`sdg-artifacts`** | Key prefix inside the bucket (`<prefix>/<project>/<runId>/<artifact>`). |
| `SDG_S3_ACCESS_KEY` | `sdg.artifacts.s3.access-key` | *(blank — falls back to `AWS_ACCESS_KEY_ID`)* | S3 access key ID (also resolves server-side secret refs such as `env:`, `file:`, `vault:`, or `aws-sm:` via `ServerSecretService`). |
| `SDG_S3_SECRET_KEY` | `sdg.artifacts.s3.secret-key` | *(blank — falls back to `AWS_SECRET_ACCESS_KEY`)* | S3 secret access key (never logged or returned via API; supports server-side secret refs). |
| `SDG_S3_SESSION_TOKEN` | `sdg.artifacts.s3.session-token` | *(blank — falls back to `AWS_SESSION_TOKEN`)* | Optional STS temporary session token (`X-Amz-Security-Token`; supports server-side secret refs). |
| `SDG_S3_PATH_STYLE` | `sdg.artifacts.s3.path-style` | `true` | `true` for MinIO / path-style endpoints; `false` for virtual-hosted AWS S3 buckets. |
| `SDG_S3_DELETE_LOCAL_AFTER_UPLOAD` | `sdg.artifacts.s3.delete-local-after-upload` | `true` | Deletes temporary local staging files after a run's artifacts finish uploading to S3 so pods stay stateless. |

### 3.6 Server-Side Named Secret References (`env:`, `file:`, `vault:`, `aws-sm:`)

Avoid pasting raw database passwords, S3 keys, or masking secrets into browser sessions or CI payloads by referencing server-resolved secret pointers anywhere a JDBC password, metadata DB password, S3 credential, `SDG_ENCRYPTION_KEY`, or `maskSecret` is accepted (`GET /api/v1/secrets/providers` reports which backends are enabled without returning any secret values):

| Prefix Syntax | Backend | Guardrails & Configuration |
|---|---|---|
| `env:SDG_DB_PROD_PASS` | Server environment variable | Enabled by default (**`SDG_SECRETS_ALLOW_ENV=true`**, `sdg.secrets.allow-env-refs`). Restricted to allowlisted prefixes via **`SDG_SECRET_ENV_PREFIXES`** (`sdg.secrets.allowed-env-prefixes`, default: `SDG_SECRET_,SDG_DB_`) so arbitrary server secrets (e.g. `SDG_OIDC_CLIENT_SECRET`) can never be referenced or exfiltrated. |
| `file:qa-db/password` | Kubernetes CSI / mounted secret file | Enabled by default (**`SDG_SECRETS_ALLOW_FILE=true`**, `sdg.secrets.allow-file-refs`). Confined via realpath resolution under **`SDG_SECRET_FILES_DIR`** (`sdg.secrets.files-base-dir`, default: `/run/secrets`, 64 KB cap; rejects `..` traversal and escaping symlinks). |
| `vault:secret/data/sdg/qa#db_pass` | HashiCorp Vault KV v2 HTTP API | Activated when **`SDG_VAULT_ADDR`** (`sdg.secrets.vault-addr`) is configured with either a static **`SDG_VAULT_TOKEN`** (`sdg.secrets.vault-token`) **or** Kubernetes ServiceAccount JWT login via **`SDG_VAULT_K8S_ROLE`** (`sdg.secrets.vault-k8s-role`, posting the projected JWT from `SDG_VAULT_K8S_TOKEN_PATH`, default `/var/run/secrets/kubernetes.io/serviceaccount/token`, to `/v1/auth/<SDG_VAULT_K8S_AUTH_MOUNT>/login`, default mount `kubernetes`, with automatic token caching and `403` lease-expiry refresh). Optional **`SDG_VAULT_NAMESPACE`** (`sdg.secrets.vault-namespace`). Specify the KV v2 mount inline in the reference (`vault:<mount>/data/<path>#<key>` or shorthand `vault:<mount>/<path>#<key>`). |
| `aws-sm:prod/sdg/db#password` | AWS Secrets Manager (SigV4) | Activated automatically when both **`SDG_AWS_SECRETS_ACCESS_KEY`** (`sdg.secrets.aws-access-key`) and **`SDG_AWS_SECRETS_SECRET_KEY`** (`sdg.secrets.aws-secret-key`) are set (explicit opt-in; ignores ambient `AWS_*` vars). Optional **`SDG_AWS_SECRETS_REGION`** (default `us-east-1`), **`SDG_AWS_SECRETS_SESSION_TOKEN`**, and **`SDG_AWS_SECRETS_ENDPOINT`**. |

---

## 4. Metadata Storage & DBA-Governed Database Setup

SDG Studio's metadata schema is 100% ANSI-portable (`VARCHAR` IDs, `BIGINT` UTC epoch-millis timestamps, `CLOB` payloads, lowercase `snake_case` identifiers ≤ 28 characters, zero SQL reserved words) across **PostgreSQL**, **SQL Server**, **IBM DB2 LUW / z/OS**, **Oracle**, **MySQL**, **MariaDB**, and **H2**.

### Standard DBA Change-Control Workflow (Zero Runtime DDL)

```mermaid
sequenceDiagram
    actor Eng as Engineer
    participant CLI as sdg-server.jar
    actor DBA as DBA
    participant DB as Prod Meta DB
    participant App as sdg-server Pod

    Eng->>CLI: --export-meta-ddl db2 --schema SDG_META
    CLI-->>Eng: Clean offline SQL (17 tables, 22 indexes, zero DATABASECHANGELOG)
    Eng->>DBA: Attach SQL to Change Ticket
    DBA->>DB: Execute DDL + grant DML-only to sdg_app_user
    App->>DB: Boot with SDG_META_DB_MIGRATION_MODE=validate
    App->>DB: SELECT 1 FROM <table> WHERE 1 = 0 across all 17 sdg_* tables
    DB-->>App: All 17 tables readable (zero DDL executed)
    App-->>Eng: Readiness UP (/actuator/health/readiness)
```

### Step 1: Export Dialect-Exact SQL Offline (No DB Connection Needed)
Run from the server JAR (exits immediately without starting Spring) or download directly from **Admin Portal → `DBA DDL`** (`GET /api/admin/meta-ddl?dialect=<d>&schema=<s>`, requires `APP_ADMIN`):

```bash
# Supported dialects: postgresql (postgres|pg), mssql (sqlserver|sql_server),
#                     db2 (db2_luw), db2_zos (db2z), oracle, mysql, mariadb, h2
java -jar sdg-server.jar --export-meta-ddl db2        --schema SDG_META --output sdg-meta-db2.sql
java -jar sdg-server.jar --export-meta-ddl db2_zos    --schema SDGMETA  --output sdg-meta-db2z.sql
java -jar sdg-server.jar --export-meta-ddl mssql      --schema sdg_meta --output sdg-meta-mssql.sql
java -jar sdg-server.jar --export-meta-ddl postgresql --schema sdg_meta --output sdg-meta-pg.sql
java -jar sdg-server.jar --export-meta-ddl oracle     --schema SDG_META --output sdg-meta-oracle.sql
java -jar sdg-server.jar --export-meta-ddl mysql                        --output sdg-meta-mysql.sql
```

### Step 2: DBA Grants Least-Privilege DML-Only Access
```sql
-- PostgreSQL example (dedicated schema sdg_meta)
CREATE SCHEMA IF NOT EXISTS sdg_meta;
-- (DBA executes sdg-meta-pg.sql here)
GRANT USAGE ON SCHEMA sdg_meta TO sdg_app_user;
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA sdg_meta TO sdg_app_user;
-- ZERO CREATE / ALTER / DROP privileges required at runtime!
```

### Step 3: Start `sdg-server` in `validate` Mode
```bash
SDG_STORAGE_MODE=database \
SDG_META_DB_URL="jdbc:postgresql://prod-pg:5432/sdg_meta" \
SDG_META_DB_USER="sdg_app_user" \
SDG_META_DB_PASSWORD="$SDG_META_DB_PASSWORD" \
SDG_META_DB_SCHEMA="sdg_meta" \
SDG_META_DB_MIGRATION_MODE="validate" \
  java -XX:+UseCompactObjectHeaders -Dloader.path=/app/ext-drivers -jar /app/sdg-server.jar
```
If a DBA has not yet applied a release's DDL (for example, new tables from changelogs `004`–`009`), `validate` fails fast at startup listing the exact missing table(s) and the `--export-meta-ddl` command—never attempting DDL.

---

## 5. Enterprise Metadata Schema & Index Reference (17 Tables · 20 Changesets · 22 Indexes)

Defined in [db.changelog-master.yaml](https://github.com/cosmicbluedot/sdg-studio/blob/main/sdg-server/src/main/resources/db/changelog/db.changelog-master.yaml) across **9 versioned Liquibase changelogs** (`001`–`009`), totaling **20 changesets**, **17 tables**, **17 primary keys**, **5 unique constraints**, **8 cascading foreign keys** (`ON DELETE CASCADE`), and **22 secondary indexes**:

| # | Table | Changelog (Changeset) | Purpose | PK / UK / FK | Secondary Indexes | Notable Columns |
|---|---|---|---|---|---|---|
| 1 | `sdg_projects` | `001` (`001`) | Active project YAML, dialect, hash & optimistic lock | PK `(project_name)` | *(PK)* | `dialect`, `config_yaml` (`CLOB`), `content_hash`, `version`, `is_sample`, `updated_by` |
| 2 | `sdg_project_files` | `001` (`002`) | Uploaded `.sql` DDLs, `.csv` seeds & snapshots | PK `(project_name, file_path)`, FK → `sdg_projects` | *(Leading PK)* | `file_kind`, `content` (`CLOB`), `content_hash` |
| 3 | `sdg_project_revisions` | `001` (`003`) | Immutable config YAML snapshots for 1-click Restore | PK `(revision_id)`, UK `(project_name, rev_no)`, FK → `sdg_projects` | *(UK)* | `rev_no`, `config_yaml` (`CLOB`), `change_summary`, `created_by` |
| 4 | `sdg_runs` | `001` (`004`), `003` (`011`), `004` (`012`), `009` (`020`) | Generate, Copy/Mask & Vending runs, heartbeats & reports | PK `(run_id)` *(no FK; history survives project delete)* | `idx_sdg_runs_proj_time (project_name, started_at)`<br>`idx_sdg_runs_status_hb (run_status, heartbeat_at)` | `run_kind`, `run_status`, `heartbeat_at`, `claimed_by`, `triggered_by`, `rows_emitted`, `manifests_json`, `quality_report_json`, `post_load_json`, `copy_mask_audit_json`, `bulk_load_report_json` (`012`), `exported_files_json` (`020`) |
| 5 | `sdg_users` | `001` (`005`), `003` (`011`) | JIT-provisioned OIDC/dev users & global `app_admin` flag | PK `(user_id)`, UK `(issuer, subject)` | `idx_sdg_users_email (email)`<br>`idx_sdg_users_iss_email (issuer, email)`<br>`idx_sdg_users_admin (app_admin, email)` | `issuer`, `subject`, `email`, `display_name`, `app_admin`, `last_login_at` |
| 6 | `sdg_project_memberships` | `001` (`006`), `003` (`011`) | Per-project RBAC grants (`USER` email or `GROUP` team) | PK `(membership_id)`, UK `(project_name, principal_type, principal_id)`, FK → `sdg_projects` | **`idx_sdg_memb_principal (principal_type, principal_id, project_name, role_name)`** *(covering index)*<br>`idx_sdg_memb_proj_role (project_name, role_name)` | `principal_type`, `principal_id`, `role_name`, `granted_by` |
| 7 | `sdg_audit_log` | `001` (`007`), `003` (`011`) | Append-only security, RBAC, run, vending & webhook trail | PK `(event_id)` | `idx_sdg_audit_proj_time (project_name, occurred_at)`<br>`idx_sdg_audit_time (occurred_at)`<br>`idx_sdg_audit_action_time (action, occurred_at)`<br>`idx_sdg_audit_actor_time (actor_email, occurred_at)` | `occurred_at`, `actor_id`, `actor_email`, `action`, `project_name`, `target_env`, `metadata_json` |
| 8 | `sdg_api_tokens` | `001` (`008`), `003` (`011`) | Scoped CI/CD Personal Access Tokens (`sdg_pat_*`) | PK `(token_id)`, UK `(token_hash)` | `idx_sdg_tokens_owner_time (owner_user_id, created_at)`<br>`idx_sdg_tokens_scope (project_scope)` | `token_name`, `token_hash` (SHA-256 hex), `owner_user_id`, `project_scope`, `role_name`, `expires_at`, `revoked_at` |
| 9 | `sdg_teams` | `002` (`009`) | Internal DB-managed teams (works with zero IdP groups) | PK `(team_name)` | *(PK)* | `description`, `created_by`, `created_at` |
| 10 | `sdg_team_members` | `002` (`010`) | Maps user emails to internal DB teams | PK `(team_name, user_email)`, FK → `sdg_teams` | `idx_sdg_tm_email (user_email)` | `added_by`, `added_at` |
| 11 | `sdg_vend_scenarios` | `004` (`013`) | Saved Data Vending scenario specs & pool settings | PK `(scenario_id)`, UK `(project_name, slug)`, FK → `sdg_projects` | *(UK)* | `slug`, `subset_tables_json`, `rows_per_table`, `output_format`, `seed_mode`, `next_seed_seq`, `default_ttl_sec`, `burn_after_use`, `pool_target_size`, `auto_replenish` |
| 12 | `sdg_vend_leases` | `004` (`014`) | Pre-warmed vending slices & active/expired TTL leases | PK `(lease_id)`, FK → `sdg_vend_scenarios` | `idx_sdg_vl_scen_stat (scenario_id, item_status)`<br>`idx_sdg_vl_proj_stat (project_name, item_status)`<br>`idx_sdg_vl_expires (item_status, expires_at)` | `item_status` (`AVAILABLE`/`CHECKED_OUT`/`CONSUMED`/`EXPIRED_PENDING_ROLLBACK`), `seed_value`, `payload_json`, `holder`, `idempotency_key`, `manifest_run_id`, `expires_at` |
| 13 | `sdg_idempotency_keys` | `005` (`015`) | Persistent HTTP `Idempotency-Key` response cache | PK `(idem_scope, idem_key)` | `idx_sdg_idem_expires (expires_at)` | `request_hash` (SHA-256), `status_code`, `response_json` (`CLOB`), `expires_at` |
| 14 | `sdg_dist_locks` | `005` (`016`) | Portable JDBC lease locks (e.g., vending pool refill) | PK `(lock_key)` | *(PK)* | `owner_id`, `expires_at` |
| 15 | `sdg_webhooks` | `006` (`017`) | Outbound HMAC-SHA256 webhook registrations per project | PK `(webhook_id)`, FK → `sdg_projects` | `idx_sdg_wh_project (project_name)` | `target_url`, `signing_secret`, `events_json` (`CLOB`), `enabled`, `created_by` |
| 16 | `sdg_webhook_deliveries` | `007` (`018`) | Durable multi-replica webhook outbox & delivery audit log | PK `(delivery_id)`, FK → `sdg_webhooks` (`fk_sdg_wh_dlv_hook`) | `idx_sdg_wh_dlv_due (status, next_attempt_at)`<br>`idx_sdg_wh_dlv_hook (webhook_id, created_at)` | `event_type`, `payload_json` (`CLOB`), `status` (`PENDING`/`RETRYING`/`DELIVERED`/`DEAD_LETTER`), `attempts`, `max_attempts`, `next_attempt_at`, `last_status_code`, `last_error` |
| 17 | `sdg_crypto_keys` | `008` (`019`) | Multi-replica attestation signing key & JWKS verification ring | PK `(key_id)` | `idx_sdg_ckeys_scope_stat (key_scope, key_status, created_at)` | `key_scope`, `algorithm` (`EdDSA`/`ES256`), `key_status` (`active`/`verify-only`), `public_jwk_json` (`CLOB`), `private_key_enc` (`CLOB`), `created_at`, `rotated_at` |

> **Cross-Dialect Pagination:** Admin Portal queries execute native SQL `COUNT(*)` + pagination using `LIMIT :limit OFFSET :offset` (PostgreSQL, MySQL, H2) and ANSI `OFFSET :offset ROWS FETCH NEXT :limit ROWS ONLY` (SQL Server, DB2, Oracle) with SARGable lowercase predicates.

---

## 6. Authentication Modes, Enterprise OIDC SSO & RBAC Operations

### Server-Side OIDC BFF + RP-Initiated Logout Architecture
Unlike SPA token patterns that expose access tokens in browser storage, SDG Studio terminates OIDC completely on the server (registration ID `sdg`, callback `/login/oauth2/code/sdg`, scopes `openid profile email`):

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
    IdP-->>SDG: id_token + access_token (server session only)
    SDG->>Meta: Upsert sdg_users + load sdg_team_members & memberships
    SDG-->>User: Set HttpOnly JSESSIONID (8h) + XSRF-TOKEN cookie
    Note over User,SDG: Zero OIDC tokens in browser JavaScript
    User->>SDG: POST /api/auth/logout (with X-XSRF-TOKEN)
    SDG-->>User: Invalidate session + return end_session_endpoint
    User->>IdP: Navigate to IdP end_session_endpoint
    IdP-->>User: Clear SSO session and redirect to Sign-In Gate
```

![Enterprise OIDC Sign-In Gate in SDG Studio](images/16-sso-signin-gate.png)

### 6.1 Microsoft Entra ID (Works With ZERO Entra Groups/Roles!)
Many corporate Entra ID app registrations return only `oid`, `preferred_username`/`email`, and `name` with no group or role claims:

1. **Register Web App in Microsoft Entra ID:**
   * **Redirect URI (Web):** `https://<your-sdg-host>/login/oauth2/code/sdg`
   * **Post-logout Redirect URI:** `https://<your-sdg-host>/`
   * **Delegated Permissions:** `openid`, `profile`, `email` (no privileged Microsoft Graph scopes required).
   * Create a **Client Secret** in your secrets manager.
2. **Configure Server Env Vars:**
   ```bash
   SDG_AUTH_MODE=oidc
   SDG_OIDC_PROVIDER_NAME="Microsoft Entra ID"
   SDG_OIDC_ISSUER_URI="https://login.microsoftonline.com/<TENANT_ID>/v2.0"
   SDG_OIDC_CLIENT_ID="<APPLICATION_CLIENT_ID>"
   SDG_OIDC_CLIENT_SECRET="<CLIENT_SECRET>"
   SDG_OIDC_ADMIN_EMAILS="platform-lead@company.com,sec-admin@company.com"
   SERVER_SERVLET_SESSION_COOKIE_SECURE=true
   ```
3. **Manage Teams Inside SDG Studio:** Sign in as a bootstrapped `APP_ADMIN` → open **Admin Portal (`/admin`) → `Teams & Groups`** → create reusable teams (`sdg_teams`) and bind them to projects. If Entra later emits `groups` or `roles` claims, SDG automatically unions IdP groups with DB teams.

![Platform Admin Portal showing all projects, DB teams, users, audit log, and CI/CD API tokens](images/17-admin-portal-projects.png)

### 6.2 Local & Production Keycloak 26.8.2 (`--profile auth`)
`compose.yaml` bundles Keycloak `26.8.2` pre-loaded with [docker/keycloak/sdg-dev-realm.json](https://github.com/cosmicbluedot/sdg-studio/blob/main/docker/keycloak/sdg-dev-realm.json) (`sdg-dev` realm, client `sdg-studio` / `sdg-dev-secret`, admin console http://localhost:8180 `admin`/`admin`):

```bash
# macOS / Linux
SDG_AUTH_MODE=oidc podman compose --profile auth up -d
# Windows PowerShell
$env:SDG_AUTH_MODE="oidc"; podman compose --profile auth up -d
```

| Email | Display Name | Groups / Role | Seeded Access (Password: `sdg123` for all 5) |
|---|---|---|---|
| `admin@sdg.local` | Alex Admin | `APP_ADMIN` (`/sdg-admins`) | Global Platform Admin Portal + all projects |
| `lead@sdg.local` | Priya Lead | `/sdg-project-leads` | `PROJECT_ADMIN` (`enterprise-invariants`, `ecommerce-postgres`, `live-pg-mysql-multi-db`), `EDITOR` (`orders-sqlserver`) |
| `dev@sdg.local` | Sam Developer | `/sdg-editors` | `EDITOR` on 4 sample projects |
| `qa@sdg.local` | Jordan QA | `/sdg-qa-runners` | `RUNNER` on 4 sample projects (PII masks locked) |
| `auditor@sdg.local` | Morgan Auditor | `/sdg-auditors` | Strictly read-only `VIEWER` on 3 sample projects |

> **Why `SDG_OIDC_BACKCHANNEL_URI` Exists:** Inside containers, the user's browser reaches Keycloak at `http://localhost:8180/realms/sdg-dev` (`SDG_OIDC_ISSUER_URI`), whereas `sdg-server` inside the Compose network calls `http://sdg-keycloak:8080/realms/sdg-dev` (`SDG_OIDC_BACKCHANNEL_URI`) for token exchange, UserInfo, and JWKS. Omit `SDG_OIDC_BACKCHANNEL_URI` whenever `SDG_OIDC_ISSUER_URI` is directly reachable from the server.

### 6.3 Okta & Google Workspace
```bash
# Okta
SDG_AUTH_MODE=oidc SDG_OIDC_PROVIDER_NAME="Okta SSO" \
SDG_OIDC_ISSUER_URI="https://your-org.okta.com/oauth2/default" \
SDG_OIDC_CLIENT_ID="<id>" SDG_OIDC_CLIENT_SECRET="<secret>" SDG_OIDC_ADMIN_EMAILS="admin@company.com"

# Google Workspace
SDG_AUTH_MODE=oidc SDG_OIDC_PROVIDER_NAME="Google Workspace" \
SDG_OIDC_ISSUER_URI="https://accounts.google.com" \
SDG_OIDC_CLIENT_ID="<id>.apps.googleusercontent.com" SDG_OIDC_CLIENT_SECRET="<secret>" SDG_OIDC_ADMIN_EMAILS="admin@company.com"
```

### 6.4 Headless CI/CD Tokens (`sdg_pat_...`) & Bearer JWTs
* Mint scoped API tokens via **Admin Portal → `CI/CD API Tokens`** (`POST /api/tokens`): 256-bit CSPRNG, prefixed `sdg_pat_`, stored exclusively as SHA-256 hex digest in `sdg_api_tokens`, constant-time verified (`MessageDigest.isEqual`), default expiry `90` days (max `365` days). Non-`APP_ADMIN` callers can only mint project-scoped tokens at or below their own role.
* Pass via `X-SDG-API-Key: sdg_pat_...` or `Authorization: Bearer sdg_pat_...` (or an IdP OIDC Bearer JWT in `oidc` mode). Requests carrying `X-SDG-API-Key` or `Authorization: Bearer` bypass browser CSRF cookie checks automatically.
* **Security Filter Rules in `oidc` Mode:**
  * Public (`permitAll`): SPA routes (`/`, `/index.html`, `/assets/**`, `/projects/**`, `/admin/**`), `/actuator/health/**`, `/api/v1/openapi.json`, `/api/v1/docs`, `/api/auth/me`, `/api/auth/logout`, `/oauth2/**`, `/login/**`.
  * `ROLE_APP_ADMIN`: `/actuator/prometheus`, `/actuator/metrics/**`.
  * Authenticated: all remaining `/api/**` and `/actuator/**`.

---

## 7. Platform API v1, Webhooks, Data Vending, Compliance Attestations & SDKs

### Canonical Platform API v1 (`/api/v1/**` — 74 Paths · 85 Operations · 37 Schemas)
Inspect the complete machine-readable OpenAPI 3.1.0 spec at `GET /api/v1/openapi.json` or browse the air-gap-safe, **zero-JS CSP-strict** HTML explorer at `GET /api/v1/docs`:

![Server-rendered zero-JS OpenAPI 3.1 Platform API v1 Explorer](images/40-openapi-docs.png)

| Resource Group | Canonical Endpoints | Status Codes & Key Headers |
|---|---|---|
| **Docs & Schema** | `GET /api/v1/openapi.json` · `GET /api/v1/docs` | `200` (public, zero external JS) |
| **Projects** | `GET/POST /api/v1/projects` · `GET/PATCH/DELETE /api/v1/projects/{project}` · `POST .../clone` · `POST .../warehouse-ddl` | `200`/`201`/`204`/`422`, `Location`, `CursorPage` (`?cursor=&limit=`), `Permission.PROJECT_READ` on `/warehouse-ddl` |
| **Config & Revisions** | `GET/PUT /api/v1/projects/{project}/config` · `GET .../schema` · `GET .../revisions` · `POST .../revisions/{revNo}/restore` | `200`/`409`, `ETag: "v<n>"`, `If-Match`, `X-SDG-Version` |
| **Runs, Artifacts & Copy/Mask** | `POST/GET /api/v1/projects/{project}/runs` · `POST .../copy-mask` · `GET /api/v1/runs` · `GET /api/v1/runs/{runId}` · `POST .../cancel` · `POST .../rollback` · `GET .../events` · `GET .../download-zip` · `GET .../files/**` | `202` + `Location` + `Retry-After: 2`, `Idempotency-Key` (`409` on payload hash mismatch), `429`, SSE `Last-Event-ID`, streaming S3/disk ZIP |
| **Attestations** | `GET /api/v1/runs/{runId}/attestation?format=json\|markdown\|html` · `POST /api/v1/projects/{project}/profile/attestation` | `200`, SHA-256 or HMAC-SHA256 (`SDG_MASK_SECRET`), zero raw rows |
| **Data Vending** | `POST /api/v1/projects/{project}/vend` · `GET/POST .../scenarios` · `PUT/DELETE .../scenarios/{slug}` · `POST .../refill` · `POST .../checkout` · `GET .../leases` · `POST .../leases/{leaseId}/renew` · `POST .../release` | `200`/`201`/`204`/`409`, `Idempotency-Key`, `CursorPage` |
| **Webhooks** | `GET/POST /api/v1/projects/{project}/webhooks` · `DELETE .../webhooks/{id}` · `POST .../webhooks/{id}/test` · `GET .../webhooks/{id}/deliveries` | `200`/`201`/`204`/`422`; secret revealed once (`whsec_*`), masked on reads; durable outbox delivery history |
| **Secrets Discovery** | `GET /api/v1/secrets/providers` | `200`; reports enabled secret providers (`env`, `file`, `vault`, `aws-sm`) and examples without exposing secret values |

#### Standard Error Contract (RFC 9457 `ProblemDetail`)
* Every error returns `application/problem+json` with `type: urn:sdg:error:<code>`, `title`, `status`, `detail` (sanitized via `JdbcSecurityValidator.sanitizeErrorMessage`), `instance`, `code`, `timestamp`, and `requestId`. Bean Validation errors return HTTP **`422`** with `fieldErrors` (redacting `password`, `secret`, `token`, and `key` values to `***`).
* All project, run, copy-mask, profiling, vending, webhook, and compliance endpoints are unified cleanly under **`/api/v1/projects/**`** and **`/api/v1/runs/**`** with zero legacy deprecation shims.

#### Example Headless CI/CD Call (API v1)
```bash
curl -fsS -X POST "https://sdg.company.com/api/v1/projects/ecommerce-postgres/runs" \
  -H "X-SDG-API-Key: $SDG_API_KEY" \
  -H "Idempotency-Key: ci-build-$GITHUB_RUN_ID" \
  -H "Content-Type: application/json" \
  -d '{"formats":["SQL","PARQUET"]}'
```

### Outbound HMAC-SHA256 Webhooks
* **Events (`WebhookModels`):** `run.completed`, `run.failed`, `schema.drift_detected`, `lease.expired_pending_rollback` (plus synchronous `webhook.test` ping). Limit: 25 webhooks/project.
* **Durable Outbox, Delivery & Verification:** All domain-event deliveries persist in `sdg_webhook_deliveries` with Compare-And-Swap (CAS) visibility leases (`30s` initial dispatch lease preventing multi-replica double-delivery) and periodic polling (`sdg.webhooks.retry-poll-ms`, default `5000 ms`). Virtual-thread dispatch (`5s` connect timeout, `10s` read timeout, `HttpClient.Redirect.NEVER`, SSRF-validated via `JdbcSecurityValidator.validateHost`), 3 restart-safe exponential-backoff retries (`1s`, `4s`, `16s`) before transitioning to `DEAD_LETTER`. Headers: `X-SDG-Event`, `X-SDG-Delivery`, `X-SDG-Timestamp`, `X-SDG-Signature: sha256=<hex>`. Verify by computing `HMAC-SHA256(signingSecret, timestamp + "." + rawBody)` with constant-time comparison and rejecting timestamps outside your replay window. Set `SDG_ENCRYPTION_KEY` to envelope-encrypt stored `signing_secret` rows at rest with **AES-256-GCM** (`enc:v1:...`).

### Data Vending Pool Coordination & Compliance Attestations
* **Atomic Checkout:** Uses `SELECT ... FOR UPDATE SKIP LOCKED` on PostgreSQL and MySQL, and a portable optimistic CAS loop on SQL Server, DB2, Oracle, and H2. Background expiry sweep runs every **30 seconds**; pool replenishment coordinates across replicas via **`sdg_dist_locks`** (`60s` TTL).
* **Compliance Attestations:** Zero-JS, print-friendly HTML (plus JSON & Markdown) certificates signed with canonical SHA-256 or HMAC-SHA256 when `SDG_MASK_SECRET` is set:

![PII Compliance Attestation Certificate showing authenticated Triggered By and SHA-256 digest](images/35-compliance-attestation.png)

### Official SDKs, Spring Boot Starter & JSON Schema
* **TypeScript SDK (`sdg-sdk-ts/`, `@sdg-studio/sdk`):** Zero-dependency typed client (`SdgClient`: `projects`, `runs`, `vending`, `webhooks`, `verifyWebhookSignature`) with configurable timeouts, automatic `Retry-After` backoff retries on `429/502/503/504`, typed error hierarchy (`SdgError`, `SdgApiError`, `SdgAuthenticationError`, `SdgNotFoundError`, `SdgValidationError`, `SdgRateLimitError`, `SdgServerError`, `SdgTimeoutError`), and 21-endpoint OpenAPI parity verification.
* **Python SDK (`sdg-sdk-python/`, `sdg-studio-client`):** Zero-dependency Python 3.10+ client (`SdgClient` with `with client.lease(...):` context manager, `wait_for_run`, `verify_webhook_signature`) with matching timeouts, `Retry-After` backoff retries, typed exceptions, and OpenAPI parity tests.
* **Spring Boot 4 Starter (`sdg-spring-boot-starter`):** Auto-configured `SdgSeedingService`, JUnit 5 `@SdgSeed(project=..., bulkLoadMode=BulkLoadMode.AUTO, rollbackAfter=true)`, and `@SdgVend(project=..., scenario=...)` injecting `VendingLease`.
* **IDE Schema:** [sdg-project.schema.json](https://github.com/cosmicbluedot/sdg-studio/blob/main/sdg-project.schema.json) (JSON Schema draft 2020-12).

---

## 8. Observability, Multi-Replica Scale & Run Lifecycle

### Health Probes & Prometheus Metrics
* **Liveness:** `GET /actuator/health/liveness` (`livenessState`, unauthenticated).
* **Readiness:** `GET /actuator/health/readiness` (`readinessState` + `sdgStorage`, unauthenticated; used by Containerfile & Compose `HEALTHCHECK`). `SdgStorageHealthIndicator` validates a live HikariCP connection (`conn.isValid(2)`) in `database` mode, or writability of `SDG_OUTPUT_DIR` and `SDG_RUNS_DIR` in `filesystem` mode.
* **Metrics & Prometheus:** `GET /actuator/prometheus` and `GET /actuator/metrics/**` (restricted to **`ROLE_APP_ADMIN`** in `oidc` mode; scrape with an `APP_ADMIN` token or Bearer JWT).

#### Custom Micrometer Meters (Tagged `application=synthetic-data-generator`)

| Meter Name | Type | Description |
|---|---|---|
| `sdg.runs.started` | Counter | Total generation and Copy & Mask runs started |
| `sdg.runs.completed` | Counter | Total runs completed successfully |
| `sdg.runs.failed` | Counter | Total runs terminated with error |
| `sdg.runs.cancelled` | Counter | Total runs cooperatively cancelled |
| `sdg.runs.rows` | Counter | Cumulative synthetic/migrated rows emitted |
| `sdg.runs.active` | Gauge | Active in-flight runs on this replica |
| `sdg.vend.requests` | Counter | Stateless data vending requests served |
| `sdg.vend.checkouts` | Counter | Scenario pool checkouts served |
| `sdg.vend.pool.available` | Gauge | Available slices per pool (tags: `project`, `scenario`) |
| `sdg.webhooks.deliveries` | Counter | Outbound webhook delivery transitions (`outcome=delivered\|retried\|dead_lettered`) |
| `sdg.webhooks.outbox.depth` | Gauge | Pending / retrying deliveries currently queued in the durable webhook outbox |
| `sdg.webhooks.outbox.dead_letters` | Gauge | Webhook deliveries exhausted into `DEAD_LETTER` state |
| `sdg.webhooks.inflight` | Gauge | Active in-flight HTTP webhook dispatch attempts on this replica |

### OpenTelemetry Distributed Tracing & 18-Panel Grafana Dashboard
* **Micrometer Observations & OTLP Export (`RunTelemetry`):** Set `SDG_OTEL_ENABLED=true` and `SDG_OTEL_ENDPOINT=http://otel-collector:4318/v1/traces` (plus optional `SDG_OTEL_SAMPLE_RATE=0.1`) to export W3C-propagated spans for every HTTP request and three hierarchical generation spans: `sdg.run` (end-to-end job) → `sdg.table` (per-table generation) → `sdg.export` (artifact export, bulk scripts & publishing). Both `http.server.requests` and `sdg.run` expose percentile histograms for RED alerting.
* **Bundled Grafana Dashboard:** Enable `metrics.grafanaDashboard.enabled: true` in the Helm chart to deploy the 18-panel dashboard ConfigMap ([`charts/sdg-studio/dashboards/sdg-studio-overview.json`](https://github.com/cosmicbluedot/sdg-studio/blob/main/charts/sdg-studio/dashboards/sdg-studio-overview.json)) covering HTTP RED metrics, run throughput/latency/errors, data vending checkouts & pool availability, webhook outbox depth & dead letters, and JVM/HikariCP health.

### Structured Logging & Request Correlation
* `RequestCorrelationFilter` / `RequestIdFilter` honors inbound `X-Request-Id` (`^[A-Za-z0-9._-]{1,128}$`) or generates `req_<20-hex>`, echoes it in response headers, binds SLF4J MDC keys `requestId`, `traceId`, and `spanId`, and propagates them into async virtual-thread run executors.
* Enable JSON logs for Elasticsearch/Datadog/Splunk via `SDG_LOG_FORMAT=ecs`, `logstash`, or `gelf`.

### Multi-Replica Architecture & Operational Notes
* **Cross-Replica SSE (`RunEventBroadcaster`):**
  * **Redis / Valkey Relay (All Metadata DBs — Oracle, DB2, SQL Server, MySQL, PostgreSQL):** Set `SDG_REDIS_URL=redis://...` (or TLS `rediss://...`) to activate SDG's zero-dependency pure-Java RESP2 Pub/Sub relay (`RedisRunEventRelay` subscribing to `sdg:run_events` with automatic backoff reconnect). Every replica receives instant push run events regardless of metadata DB dialect.
  * **PostgreSQL Native `LISTEN/NOTIFY` (Zero External Infra):** When `SDG_REDIS_URL` is unset and metadata storage is **PostgreSQL**, SDG automatically opens a dedicated virtual thread (`sdg-pg-sse-listener`) running `LISTEN sdg_run_events` and publishes status transitions via `pg_notify('sdg_run_events', ...)`.
  * Streams hold open for 30 minutes with 15-second `:keepalive` comments and honor `Last-Event-ID` reconnects. *(If neither Redis nor PostgreSQL is used, enable ingress sticky sessions or poll `GET /api/v1/runs/{runId}`.)*
* **Heartbeat, Cross-Replica Cancellation & Crash Recovery:** Every **15 seconds**, `GenerationJobService` updates `sdg_runs.heartbeat_at` / `rows_emitted`, checks `isCancelledExternally(runId)` so a cancel issued on replica B stops a run executing on replica A, marks stale runs (`heartbeat_at < now - SDG_RUN_STALE_TIMEOUT_SECONDS`) as `INTERRUPTED`, and purges expired `sdg_idempotency_keys` (24-hour TTL for runs; 5-minute TTL for stateless vending). On boot, each replica safely recovers only its own prior hostname's or stale runs.
* **Shared Storage & Session Affinity:**
  * Use **`SDG_ARTIFACTS_BACKEND=s3`** (Section 3.5) for fully stateless multi-replica pods without shared volumes, or mount shared RWX storage (NFS/EFS/Azure Files) on `/app/runs` and `/app/output` when running `filesystem` backend with `replicas > 1`.
  * For browser OIDC BFF sessions across `replicas > 1`, enable Ingress cookie affinity on `JSESSIONID` (or add `spring-session-jdbc` against the metadata DB).
  * Note that `RateLimitFilter` enforces a bounded 10,000-bucket token bucket **per replica** (divide your target global RPM by replica count, or pair with an ingress/API-gateway rate limiter).

---

## 9. External JDBC Drivers & Two-Tier SPI Plugins

PostgreSQL (`42.7.15`) and MySQL Connector/J are bundled out of the box (providing wire-compatible drivers for `POSTGRESQL`, `COCKROACHDB`, `MYSQL`, and `MARIADB`). Proprietary enterprise drivers (**IBM DB2** `jcc-*.jar` + optional license JAR, **Microsoft SQL Server** `mssql-jdbc-*.jar`, **Oracle** `ojdbc11.jar`, **DuckDB**, **ClickHouse**) load via two mechanisms:

1. **Boot Classpath (`/app/ext-drivers` — Required if Metadata DB is DB2 / SQL Server / Oracle, and Recommended for Hardened Prod):**
   * `sdg-server` builds with Spring Boot's `PropertiesLauncher` (`<layout>ZIP</layout>`) and launches with `-Dloader.path=/app/ext-drivers`.
   * Mount vetted driver JARs read-only into `/app/ext-drivers:ro` and keep `SDG_ALLOW_DRIVER_UPLOAD=false` (the default in **every** auth mode).
2. **Runtime Hot-Upload (`/app/drivers` — Opt-In for Target/Source DBs in Trusted Dev/QA):**
   * When explicitly enabled (`SDG_ALLOW_DRIVER_UPLOAD=true`), `APP_ADMIN` users can upload `.jar` files under **`Settings → JDBC Drivers`** (verified for PKZip magic bytes `50 4B 03 04`, persisted in `SDG_DRIVERS_DIR`, hot-loaded with zero restart):

![Settings JDBC Drivers tab showing bundled drivers, bulk loader badges, and runtime upload](images/20b-settings-drivers.png)

### Two-Tier `PluginRegistry` (`dev.sdg.core.plugin`)

SDG Studio exposes five `@PublicApi` Service Provider Interfaces in `sdg-core`: `DatabaseDialect`, `RowSinkProvider`, `BulkWriterProvider`, `PayloadRenderer`, and `CustomRuleProvider`.

1. **Tier 1 (AOT / Classpath `ServiceLoader`):** Discovers `META-INF/services/*` implementations bundled on the JVM classpath or compiled into GraalVM native images.
2. **Tier 2 (JVM Isolated `URLClassLoader` via `--plugins-dir`):** Passing `--plugins-dir <dir>` on the `sdg` CLI scans `*.jar` and `<dir>/<plugin-name>/*.jar` after verifying canonical `toRealPath()` containment (rejecting symlink/path-traversal escapes), loads each plugin group in an isolated `URLClassLoader` parented to `PluginRegistry.class.getClassLoader()`, validates plugin JDBC prefixes against `^jdbc:[a-z0-9][a-z0-9_-]{1,30}:$` before registering into `DialectRegistry`, and closes all classloaders cleanly on exit.
3. **GraalVM Native-Image Guard:** When `PluginRegistry.isNativeImageRuntime()` (`org.graalvm.nativeimage.imagecode=runtime`) is `true`, passing a non-null `--plugins-dir` (or `--drivers-dir`) fails fast with `UnsupportedOperationException`. Compile Tier-1 plugins into the binary or use the JVM `sdg-cli.jar` for dynamic Tier-2 plugins.

---

## 10. Running With Containers, Bare Metal & CI/CD Pipelines

### 10.1 Container Compose Stack (Podman / Docker Compose)
All commands work identically with `podman compose` or `docker compose`:

```bash
# Default stack: SDG Studio (dev auth mode) + PostgreSQL 19 + MySQL 8.4 LTS
podman compose up -d --build

# Full Enterprise SSO stack: SDG Studio (OIDC mode) + Keycloak 26.8.2 + PG 19 + MySQL 8.4
SDG_AUTH_MODE=oidc podman compose --profile auth up -d --build

# Optional enterprise database profiles (SQL Server 2025 GA on :1433, IBM DB2 LUW CE on :50000)
podman compose --profile mssql up -d
podman compose --profile db2 up -d

# Start everything (Auth + PG 19 + MySQL 8.4 + SQL Server 2025 + DB2 LUW)
SDG_AUTH_MODE=oidc podman compose --profile auth --profile all-dbs up -d

# Build standalone non-root CLI container image
podman build --target cli -t sdg-cli -f Containerfile .
podman run --rm sdg-cli doctor --json

# Run full Maven build & tests inside a clean Java 25 container (zero host JDK required)
podman compose --profile dev run --rm maven-dev mvn -B test
```

| Database Container | Profile | Username / Password | JDBC URL (Compose Network) | Host Port |
|---|---|---|---|---|
| **PostgreSQL 19** (`sdg-postgres`) | Default | `sdg` / `sdg_dev_password` | `jdbc:postgresql://sdg-postgres:5432/sdg_demo` *(also `sdg_core`, `sdg_billing`, `sdg_meta`)* | `5432` |
| **MySQL 8.4** (`sdg-mysql`) | Default | `sdg` / `sdg_dev_password` *(root: `root` / `sdg_root_password`)* | `jdbc:mysql://sdg-mysql:3306/sdg_analytics?allowPublicKeyRetrieval=true&useSSL=false` | `3306` |
| **SQL Server 2025** (`sdg-mssql`) | `--profile mssql` / `all-dbs` | `sa` / `SdgDevPassword!2026` | `jdbc:sqlserver://sdg-mssql:1433;databaseName=master;encrypt=true;trustServerCertificate=true` | `1433` |
| **IBM DB2 LUW** (`sdg-db2`) | `--profile db2` / `all-dbs` | `db2inst1` / `SdgDevPassword!2026` | `jdbc:db2://sdg-db2:50000/SDGDEMO` | `50000` |

*(From your host machine, replace the container hostname with `localhost`. SQL Server and DB2 require uploading `mssql-jdbc` / IBM `jcc` via `Settings → JDBC Drivers` or mounting `./ext-drivers:/app/ext-drivers:ro`.)*

> **Volume & Windows Podman Desktop Notes:**
> * `compose.yaml` uses **named volumes** (`sdg-workspaces`, `sdg-drivers`, `sdg-output`, `sdg-runs`) instead of host bind mounts so Windows Podman Desktop / WSL2 works cleanly out of the box with zero `statfs` mount failures.
> * Because `sdg-server` runs as non-root **`USER 10001` (`sdg`)**, if you upgrade from an older root-owned volume, chown those named volumes once to `10001:10001` (or pass `fsGroup: 10001` in Kubernetes).
> * Official PostgreSQL 18+/19 images mount persistent storage at `/var/lib/postgresql` (`PGDATA=/var/lib/postgresql/19/docker`), already configured in `compose.yaml` (`pg-data-19:/var/lib/postgresql`). On first initialization, `sdg-postgres` pre-creates `sdg_meta`, `sdg_core`, `sdg_billing`, and loads both `ecommerce-postgres` and `enterprise-invariants` schemas into `sdg_demo`.

### 10.2 Running Without Containers (Native Java 25 + Node 26 Active LTS)

**Prerequisites:** JDK 25 (Eclipse Temurin 25), Apache Maven 3.9+, and **Node.js 26 Active LTS** (for building `sdg-ui`).

```bash
# 1. Lint, unit-test, build & verify bundle budget for Web UI, then embed in sdg-server
cd sdg-ui
npm ci --no-audit --no-fund
npm run check:api-types && npm run lint && npm test && npm run build && npm run check:budget
cd ..
rm -rf sdg-server/src/main/resources/static
cp -R sdg-ui/dist sdg-server/src/main/resources/static

# 2. Compile, run Enforcer, SpotBugs, unit/integration/ArchUnit tests, JaCoCo & CycloneDX SBOM
./mvnw -B verify

# 3a. Run in local Filesystem + Open mode (binds 127.0.0.1 by default, zero DB needed)
SDG_STORAGE_MODE=filesystem SDG_AUTH_MODE=none \
  java -XX:+UseCompactObjectHeaders -jar sdg-server/target/sdg-server-0.11.0.jar

# 3b. Run against PostgreSQL 19 / DB2 / SQL Server with external boot drivers
SDG_STORAGE_MODE=database \
SDG_META_DB_URL="jdbc:postgresql://localhost:5432/sdg_meta" \
SDG_META_DB_USER="sdg" SDG_META_DB_PASSWORD="sdg_dev_password" \
SDG_AUTH_MODE=dev \
  java -XX:+UseCompactObjectHeaders -Dloader.path=./ext-drivers \
  -jar sdg-server/target/sdg-server-0.11.0.jar

# Optional frontend hot-reload dev server (:5173 proxies /api & /oauth2 to :8080)
cd sdg-ui && npm run dev
```

### 10.3 Reusable GitHub Action, CI/CD Quality Gates & Release Pipelines
* **Reusable GitHub Action ([`action.yml`](https://github.com/cosmicbluedot/sdg-studio/blob/main/action.yml)):** Drop SDG Studio's rule validation, breaking DDL schema-drift detection, and synthetic generation quality gates directly into any repository workflow (posts Markdown findings & Quality Reports to `$GITHUB_STEP_SUMMARY`):
  ```yaml
  - name: SDG Schema Drift & Quality Gate
    uses: cosmicbluedot/sdg-studio@v0.11.0
    with:
      project: examples/enterprise-invariants/sdg-project.yaml
      command: validate-and-generate      # validate | diff | generate | validate-and-generate
      baseline-ddl: db/baseline.sql       # optional: enables drift gate
      current-ddl: db/current.sql
      fail-on-breaking: "true"
      formats: SQL,PARQUET
      seed: "2026"
  ```
* **[`.github/workflows/ci.yml`](https://github.com/cosmicbluedot/sdg-studio/blob/main/.github/workflows/ci.yml):** Runs on every push/PR to `main` — Node 26 OpenAPI typegen sync (`npm run check:api-types`), Biome strict `lint` + `format:check`, full-UI Vitest coverage (`82/70/70/80` floors), Vite build, bundle budget gate (`<= 40 kB` entry / `<= 260 kB` eager gzip); TypeScript & Python SDK test suites + 21-endpoint OpenAPI parity; JSON Schema validation; Java 25 `./mvnw -B verify` (Enforcer, SpotBugs `Medium` + `find-sec-bugs`, ArchUnit, OpenAPI spec sync, `jqwik` properties, Jazzer fuzz tests, CLI JSON-schema contracts, per-module JaCoCo Line+Branch gates, CycloneDX SBOM); real-database Testcontainers ITs (`-Pit`: PostgreSQL 17, MySQL 8.4, Multi-Replica Outbox, Keycloak 26.8.2 OIDC, Liquibase upgrade + JDBC rollback/reload); `scripts/verify-doc-snippets.sh`; strict Helm schema & template validation; `cli` + `server` container builds; and the **22-flow Playwright E2E + Light/Dark WCAG 2.2 AA** suite (`sdg-e2e/`).
* **[`.github/workflows/real-db-nightly.yml`](https://github.com/cosmicbluedot/sdg-studio/blob/main/.github/workflows/real-db-nightly.yml):** Nightly full 4-database Testcontainers matrix (**PostgreSQL 17**, **MySQL 8.4**, **SQL Server 2022**, **Oracle Free 23ai**) + multi-DB Liquibase migrations.
* **[`.github/workflows/security.yml`](https://github.com/cosmicbluedot/sdg-studio/blob/main/.github/workflows/security.yml), [`scorecard.yml`](https://github.com/cosmicbluedot/sdg-studio/blob/main/.github/workflows/scorecard.yml) & [`docs.yml`](https://github.com/cosmicbluedot/sdg-studio/blob/main/.github/workflows/docs.yml):** CodeQL (`security-extended`), Trivy FS + container scans, weekly PITest mutation testing (`-Pmutation`), OpenSSF Scorecard SARIF publishing, and strict MkDocs Material documentation builds (`mkdocs build --strict`).
* **[`.github/workflows/release.yml`](https://github.com/cosmicbluedot/sdg-studio/blob/main/.github/workflows/release.yml) & [`packaging/homebrew/sdg.rb`](https://github.com/cosmicbluedot/sdg-studio/blob/main/packaging/homebrew/sdg.rb):** Triggered on `v*` Git tags — runs full `./mvnw -B verify`, packages `sdg-cli.jar`, `sdg-server.jar`, `sdg-sbom.cdx.json`, `sdg-project.schema.json`, and `SHA256SUMS.txt`; compiles GraalVM 25 native CLI binaries (`sdg-linux-amd64` + optional `sdg-darwin-arm64`) with smoke-test verification; enforces `exit-code: "1"` Trivy `CRITICAL` gates (pre-push and on pushed multi-arch digests); signs multi-arch GHCR images and every release artifact with keyless **Cosign** (`.sigstore.json`); attaches **SLSA build provenance** (`.intoto.jsonl`) and CycloneDX SBOM attestations; pushes the **OCI Helm chart** (`oci://ghcr.io/cosmicbluedot/charts/sdg-studio`); and publishes the GitHub Release.

#### Verifying Signed Container Images & Release Artifacts

```bash
# Verify multi-arch GHCR container image with Cosign
cosign verify ghcr.io/cosmicbluedot/sdg-server:v0.11.0 \
  --certificate-identity-regexp "^https://github\.com/cosmicbluedot/sdg-studio/" \
  --certificate-oidc-issuer "https://token.actions.githubusercontent.com"

# Verify a downloaded release asset against its Cosign .sigstore.json bundle
cosign verify-blob sdg-cli.jar \
  --bundle sdg-cli.jar.sigstore.json \
  --certificate-identity-regexp "^https://github\.com/cosmicbluedot/sdg-studio/" \
  --certificate-oidc-issuer "https://token.actions.githubusercontent.com"

# Verify SLSA provenance attestation via GitHub CLI
gh attestation verify sdg-cli.jar --repo cosmicbluedot/sdg-studio
```

---

## 11. Kubernetes / OpenShift Deployment (Helm Chart & Raw Manifest)

### 11.1 Production Helm Chart (`charts/sdg-studio/` — Recommended)

SDG Studio ships a hardened, production-ready Helm 3 chart ([`charts/sdg-studio/`](https://github.com/cosmicbluedot/sdg-studio/tree/main/charts/sdg-studio)) supporting non-root `USER 10001`, DBA-governed `validate` mode, OIDC SSO, stateless S3 artifacts, HashiCorp Vault Kubernetes JWT auth, AES-256-GCM webhook encryption, Redis SSE relay, read-only external JDBC driver PVCs, `HorizontalPodAutoscaler`, `PodDisruptionBudget`, `Ingress`, and Prometheus Operator `ServiceMonitor`.

```bash
# Install from GHCR OCI registry
helm upgrade --install sdg-studio oci://ghcr.io/cosmicbluedot/charts/sdg-studio \
  --version 0.11.0 \
  --namespace sdg-studio --create-namespace \
  -f values-prod.yaml

# Or install directly from a local repository clone
helm upgrade --install sdg-studio ./charts/sdg-studio \
  --namespace sdg-studio --create-namespace \
  -f values-prod.yaml
```

Example hardened `values-prod.yaml` (Entra ID OIDC + DBA `validate` mode + S3 artifacts + Vault K8s JWT auth + Redis SSE):

```yaml
replicaCount: 2
image:
  repository: ghcr.io/cosmicbluedot/sdg-server
  tag: "v0.11.0"

config:
  logFormat: "ecs"
  corsAllowedOrigins: "https://sdg.company.com"
  allowProjectDelete: false
  allowPrivateJdbcHosts: false
  sessionCookieSecure: true

auth:
  mode: "oidc"
  oidc:
    providerName: "Microsoft Entra ID"
    issuerUri: "https://login.microsoftonline.com/<TENANT_ID>/v2.0"
    clientId: "<APPLICATION_CLIENT_ID>"
    existingSecret: "sdg-oidc-secret"         # key: oidc-client-secret
    adminEmails: "platform-admin@company.com"

storage:
  mode: "database"
  metaDb:
    url: "jdbc:postgresql://prod-pg.internal:5432/sdg_meta"
    username: "sdg_app_user"                  # DML-only runtime user
    schema: "sdg_meta"
    migrationMode: "validate"                 # ZERO DDL at runtime
    existingSecret: "sdg-metadb-secret"       # key: meta-db-password

artifacts:
  backend: "s3"                               # Stateless multi-replica (no RWX PVC required)
  s3:
    bucket: "company-sdg-artifacts"
    region: "us-east-1"
    pathStyle: false
    existingSecret: "sdg-s3-secret"           # keys: s3-access-key, s3-secret-key

secrets:
  existingSecret: "sdg-crypto-keys"           # keys: mask-secret, encryption-key
  vault:
    addr: "https://vault.internal:8200"
    k8sRole: "sdg-studio-prod"                # Automatic ServiceAccount JWT login + lease refresh

redis:
  existingSecret: "sdg-redis-secret"          # key: redis-url (for non-PG cross-replica SSE)

extDrivers:
  enabled: true
  existingClaim: "sdg-ext-drivers-ro"         # Mounted read-only at /app/ext-drivers

ingress:
  enabled: true
  className: "nginx"
  annotations:
    nginx.ingress.kubernetes.io/affinity: "cookie"
    nginx.ingress.kubernetes.io/session-cookie-name: "JSESSIONID"
    nginx.ingress.kubernetes.io/proxy-read-timeout: "1800"
    nginx.ingress.kubernetes.io/proxy-buffering: "off"
    nginx.ingress.kubernetes.io/proxy-body-size: "50m"
  hosts:
    - host: sdg.company.com
      paths:
        - path: /
          pathType: Prefix
  tls:
    - secretName: sdg-studio-tls
      hosts: [sdg.company.com]

autoscaling:
  enabled: true
  minReplicas: 2
  maxReplicas: 8

serviceMonitor:
  enabled: true
  bearerTokenSecret:
    name: sdg-metrics-token
    key: token

metrics:
  grafanaDashboard:
    enabled: true                             # Deploys 18-panel Grafana sidecar ConfigMap

tracing:
  enabled: true                               # Exports OTLP spans (sdg.run, sdg.table, sdg.export)
  otlpEndpoint: "http://otel-collector.monitoring:4318/v1/traces"
  sampleRate: 0.25

# Optional: Stateless Horizontal Sharding (Kubernetes batch/v1 Indexed Job)
# Consolidate shard-0000..shard-N outputs, KLL sketches, Delta _delta_log, and signed Merkle attestation via:
#   sdg reduce-shards -i /app/output -o /app/reduced --expected-shards 4 --delta
shardedJob:
  enabled: false                              # Set true to launch N independent CLI shard pods
  shardCount: 4
  parallelism: 4
  mode: COMPONENT                             # COMPONENT | FACT_RANGE | ROOT_RANGE
  phase: ALL                                  # ALL | REPLICATED | SHARDED
  format: PARQUET
  parquetCompression: SNAPPY                  # UNCOMPRESSED | SNAPPY | GZIP | ZSTD
  parquetLogicalTypes: true
```

### 11.2 Raw Kubernetes Deployment Manifest (No Helm)

For teams managing plain Kubernetes/OpenShift manifests (GitOps / Kustomize), here is the equivalent hardened Deployment using **Entra ID + DBA-Governed DB (`validate`) + Stateless S3 Artifacts + Non-Root `USER 10001` + Read-Only External Drivers**:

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
      securityContext:
        runAsNonRoot: true
        runAsUser: 10001
        runAsGroup: 10001
        fsGroup: 10001
        seccompProfile:
          type: RuntimeDefault
      containers:
        - name: sdg-server
          image: ghcr.io/cosmicbluedot/sdg-server:v0.11.0
          securityContext:
            allowPrivilegeEscalation: false
            capabilities:
              drop: ["ALL"]
          ports:
            - name: http
              containerPort: 8080
          env:
            - name: SDG_STORAGE_MODE
              value: "database"
            - name: SDG_META_DB_URL
              value: "jdbc:postgresql://prod-pg.internal:5432/sdg_meta"
            - name: SDG_META_DB_SCHEMA
              value: "sdg_meta"
            - name: SDG_META_DB_MIGRATION_MODE
              value: "validate"               # ZERO DDL at runtime — DBA-managed tables
            - name: SDG_ARTIFACTS_BACKEND
              value: "s3"                     # Stateless multi-replica (use filesystem + RWX PVC if no S3)
            - name: SDG_S3_BUCKET
              value: "company-sdg-artifacts"
            - name: SDG_S3_REGION
              value: "us-east-1"
            - name: SDG_S3_PATH_STYLE
              value: "false"
            - name: SDG_AUTH_MODE
              value: "oidc"
            - name: SDG_OIDC_PROVIDER_NAME
              value: "Microsoft Entra ID"
            - name: SDG_OIDC_ISSUER_URI
              value: "https://login.microsoftonline.com/<TENANT_ID>/v2.0"
            - name: SDG_OIDC_ADMIN_EMAILS
              value: "platform-admin@company.com"
            - name: SDG_CORS_ALLOWED_ORIGINS
              value: "https://sdg.company.com"
            - name: SDG_ALLOW_PROJECT_DELETE
              value: "false"
            - name: SDG_ALLOW_PRIVATE_JDBC_HOSTS
              value: "false"                  # Set true only if targeting internal RFC-1918 DBs
            - name: SDG_ALLOW_MYSQL_LOCAL_INFILE
              value: "false"
            - name: SDG_LOG_FORMAT
              value: "ecs"
            - name: SDG_MAX_CONCURRENT_RUNS
              value: "4"
            - name: SERVER_SERVLET_SESSION_COOKIE_SECURE
              value: "true"
          envFrom:
            - secretRef:
                name: sdg-studio-secrets      # SDG_META_DB_USER, SDG_META_DB_PASSWORD, SDG_OIDC_CLIENT_ID, SDG_OIDC_CLIENT_SECRET, SDG_S3_ACCESS_KEY, SDG_S3_SECRET_KEY, SDG_MASK_SECRET, SDG_ENCRYPTION_KEY, optional SDG_REDIS_URL
          resources:
            requests:
              cpu: "500m"
              memory: "1Gi"
            limits:
              cpu: "2"
              memory: "4Gi"
          volumeMounts:
            - name: ext-drivers
              mountPath: /app/ext-drivers
              readOnly: true
          startupProbe:
            httpGet:
              path: /actuator/health/liveness
              port: http
            periodSeconds: 5
            failureThreshold: 30
          livenessProbe:
            httpGet:
              path: /actuator/health/liveness
              port: http
            periodSeconds: 15
          readinessProbe:
            httpGet:
              path: /actuator/health/readiness
              port: http
            periodSeconds: 10
      volumes:
        - name: ext-drivers
          persistentVolumeClaim:
            claimName: sdg-ext-drivers-ro
            readOnly: true
```

> **Ingress Note:** Configure TLS termination, `X-Forwarded-Proto: https`, `proxy-buffering: off` (for live SSE), and sticky session affinity on `JSESSIONID` (when `replicas > 1` with OIDC BFF cookies). Scrape `/actuator/prometheus` using a Prometheus `authorization` bearer token / `X-SDG-API-Key` belonging to an `APP_ADMIN` service identity.

---

## 12. Security Architecture, Hardening Checklist & Troubleshooting

### Built-In Security Controls Summary (See also [SECURITY.md](https://github.com/cosmicbluedot/sdg-studio/blob/main/SECURITY.md))
* **HTTP Security Headers (`SecurityHeadersFilter`):** Sets `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`, `Referrer-Policy: no-referrer`, `Permissions-Policy: camera=(), microphone=(), geolocation=(), payment=()`, strict `Content-Security-Policy` (`default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data: blob:; font-src 'self' data:; connect-src 'self'; object-src 'none'; base-uri 'self'; frame-ancestors 'none'; form-action 'self'`), `Strict-Transport-Security: max-age=31536000; includeSubDomains` when `request.isSecure()`, and `Cache-Control: no-store, no-cache, must-revalidate` + `Pragma: no-cache` on all `/api/**` routes.
* **JDBC & Outbound SSRF Hardening (`JdbcSecurityValidator`):** Allowlists 10 built-in JDBC prefixes (`postgresql`, `mysql`, `mariadb`, `cockroachdb`, `sqlserver`, `db2`, `oracle`, `clickhouse`, `ch`, `duckdb`) plus validated plugin prefixes matching `^jdbc:[a-z0-9][a-z0-9_-]{1,30}:$`, explicitly denies `jdbc:h2:`, `jdbc:sqlite:`, `jdbc:derby:`, `jdbc:jndi:`, and `file:`, enforces a 2,048-char max URL & rejects control characters, scans **39 dangerous driver/JNDI/RCE/extension tokens** across the raw URL and up to **3 percent-decoded passes** (preserving `+`), enforces DuckDB local-file safety (allowing `jdbc:duckdb:` / `jdbc:duckdb::memory:` everywhere, rejecting file-backed `jdbc:duckdb:<path>` in server mode, and restricting CLI DuckDB paths against traversal/URIs/system paths), unconditionally blocks **7 cloud metadata hosts + AWS IPv6 metadata** (`169.254.169.254`, `169.254.170.2`, `169.254.169.253`, `fd00:ec2::254`, `metadata.google.internal`, `metadata.goog`, `metadata.azure.internal` including hex/decimal IPv4, IPv4-mapped IPv6, multi-host strings, and Oracle TNS descriptors), blocks private/loopback networks when `SDG_ALLOW_PRIVATE_JDBC_HOSTS=false`, and enforces `ProductionGuard` + distinct Source/Target checks. ArchUnit enforces that zero `@RestController` classes call `DriverManager` directly.
* **SQL, SpEL & Upload Sandboxing:** `SqlSafetyGuard` sanitizes `WHERE` subset predicates; SpEL formulas run strictly inside `SimpleEvaluationContext.forReadOnlyDataBinding()`; Liquibase XML parsing sets `FEATURE_SECURE_PROCESSING` and `disallow-doctype-decl=true` with `include` path-jailing and cycle/depth guard (`<= 16`); project ZIP imports enforce Zip-Slip canonicalization, max **500 entries / 50 MB**, and extension allowlists; runtime driver JARs verify PKZip magic bytes and default off (`false`) in **every** auth mode.

### Production Hardening Checklist
- [ ] **`SDG_AUTH_MODE=oidc`** enabled (never `none` or `dev` on shared networks).
- [ ] **HTTPS / TLS** terminated at ingress with `SERVER_SERVLET_SESSION_COOKIE_SECURE=true` (forwarded headers strategy `framework` is enabled by default).
- [ ] **DBA Least-Privilege DB Account:** DML-only runtime user (`SELECT, INSERT, UPDATE, DELETE`) with `SDG_META_DB_MIGRATION_MODE=validate`.
- [ ] **Locked-Down Guardrails:** `SDG_ALLOW_PROJECT_DELETE=false`, `SDG_ALLOW_MYSQL_LOCAL_INFILE=false`, `SDG_ALLOW_DRIVER_UPLOAD=false` (the default in all modes), `SDG_CORS_ALLOWED_ORIGINS` locked to your exact UI origin(s), and `SDG_ALLOW_PRIVATE_JDBC_HOSTS=false` in multi-tenant environments.
- [ ] **Cryptographic Masking, Webhook Encryption & Attestation Keys:** Inject a high-entropy `SDG_MASK_SECRET` (HMAC-SHA256 / FPE masking + signed Compliance Attestations) and `SDG_ENCRYPTION_KEY` (AES-256-GCM at-rest encryption for webhook signing secrets) via Vault (`SDG_VAULT_K8S_ROLE` Kubernetes JWT auth) or Kubernetes Secrets.
- [ ] **Non-Root & Observability:** Run as `USER 10001`, wire `/actuator/health/liveness` & `/actuator/health/readiness`, enable `SDG_LOG_FORMAT=ecs` (or `logstash`), and scrape `/actuator/prometheus` with `ROLE_APP_ADMIN` credentials.
- [ ] **Separation of Duties:** `EDITOR`/`PROJECT_ADMIN` authors saved PII masking policies; automated CI jobs run as `RUNNER` using scoped `sdg_pat_...` tokens.

### Troubleshooting Reference

| Symptom | Root Cause | Resolution |
|---|---|---|
| Startup fails with `Missing or unreadable tables` in `validate` mode | DBA has not applied latest DDL (all 17 tables incl. `sdg_vend_*`, `sdg_idempotency_keys`, `sdg_dist_locks`, `sdg_webhooks`, `sdg_webhook_deliveries`, `sdg_crypto_keys`) or schema mismatch | Export with `--export-meta-ddl <dialect> --schema <schema>`, apply SQL, and verify `SDG_META_DB_SCHEMA`. |
| `403` on MySQL `LOAD DATA LOCAL INFILE` | Disabled server-wide by default (`SDG_ALLOW_MYSQL_LOCAL_INFILE=false`) | Keep default (`JDBC_BATCH_TUNED` auto-fallback) or explicitly opt in with `SDG_ALLOW_MYSQL_LOCAL_INFILE=true`. |
| `403` on webhook creation or private JDBC host | Cloud metadata host (always blocked) or private/RFC-1918 host blocked by `SDG_ALLOW_PRIVATE_JDBC_HOSTS=false` | Point to an allowed target host, or set `SDG_ALLOW_PRIVATE_JDBC_HOSTS=true` only on trusted internal networks. |
| `429 Too Many Requests` with `Retry-After` | Either per-replica concurrency cap (`SDG_MAX_CONCURRENT_RUNS=4`) or caller rate limit (`SDG_RATE_LIMIT_RPM` / `SDG_RATE_LIMIT_VEND_RPM`) exceeded | Wait for `Retry-After` seconds, scale replicas, or tune the respective env vars. |
| `409 Conflict` on `POST .../runs` or `.../vend` | Reused `Idempotency-Key` with a different request payload SHA-256 hash | Generate a fresh `Idempotency-Key` for distinct payloads, or send the identical payload to replay the cached response. |
| `409 Conflict` when saving rules or YAML | Optimistic lock caught a concurrent save (`If-Match` / `expectedVersion`) | Click **`Reload Latest`** to merge cleanly, or **`Overwrite Anyway`** to force-save a new revision. |
| `403 Forbidden` (`PII Separation of Duties`) | A `RUNNER` attempted to omit or weaken a column in a saved PII masking policy | Expected security control (logged to `sdg_audit_log`). Have an `EDITOR` or `PROJECT_ADMIN` update the saved policy if legitimate. |
| `403` uploading JDBC driver JAR | `SDG_ALLOW_DRIVER_UPLOAD` securely defaults to `false` in **every** auth mode | Mount vetted JARs read-only under `/app/ext-drivers:ro` (`-Dloader.path=/app/ext-drivers`) and restart, or explicitly opt in with `SDG_ALLOW_DRIVER_UPLOAD=true` in trusted Dev/QA. |
| OIDC redirect uses `http://` behind reverse proxy or Sign Out auto-relogs | Proxy not forwarding `X-Forwarded-Proto: https`, or missing post-logout redirect URI in IdP | Ensure proxy forwards `X-Forwarded-*` headers (Spring `framework` strategy is on by default) and register `https://<host>/*` as Post-Logout Redirect URI. |
| Permission denied writing `/app/runs` or `/app/output` on container upgrade | Pre-existing volume owned by `root` while container now runs as `USER 10001` | Set `fsGroup: 10001` in Kubernetes or `chown -R 10001:10001` on the mounted volume once. |
| `No suitable driver found` for DB2 / SQL Server / Oracle metadata DB | Proprietary JAR not on boot classpath | Mount JAR into `/app/ext-drivers` (or pass `-Dloader.path=./ext-drivers` bare-metal) and restart. |
