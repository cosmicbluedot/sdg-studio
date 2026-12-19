# Changelog

All notable changes to **SDG Studio** are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [1.0.0] - 2026-12-19

Initial production release of **SDG Studio** (Apache License 2.0) — a container-first, constraint-aware synthetic data generator, Copy & Mask engine, and test-data vending platform for enterprise relational databases.

### Added

#### Core Relational Generation Engine & Multi-Database Dialects
- **Pluggable Dialect SPI** with first-class support for **IBM DB2 z/OS**, **IBM DB2 LUW**, **Microsoft SQL Server**, **PostgreSQL**, **MySQL**, and **Oracle** (including DB2 z/OS tablespaces, `CCSID EBCDIC`, `GENERATED ALWAYS AS IDENTITY`, `SYSTEM_TIME` temporal columns, and SQL Server `PERSISTED` computed columns).
- **DDL & Live JDBC Schema Introspection** with topological dependency planning, circular FK deferred updates, parallel DAG wave execution, columnar parent-row pools, selective parent-column projection, and automatic pool eviction (measured up to 180K rows/s relational generation).
- **Multi-Format Exporters & Native Bulk Loaders**: Direct JDBC (`APPEND` and `CLEAN_AND_LOAD` with chunked commits and live identity capture), **PostgreSQL `COPY FROM STDIN`** (66K+ rows/s end-to-end), tuned JDBC batch, server-gated in-memory MySQL `LOAD DATA LOCAL INFILE`, offline native bulk-loader scripts, SQL scripts, CSV (FastCSV), JSON, NDJSON, and pure Java 25 NIO **Apache Parquet**.
- **Table Modes**: `GENERATE`, `SKIP`, `EXISTING_DB` (real lookup key reuse), and `SEED_FILE` (CSV reference tables).

#### Cross-Table Business Invariants & 3-Layer Column Rule Engine
- **15 Typed Column Generators**: `PATTERN`, `REGEX`, `SEQUENCE`, `STRING`, `CODE_SET`, `RANGE`, `RELATIVE_DATE`, `LEGACY_DATE`, `PAYLOAD` (JSON/XML templates), `FAKER` (Datafaker 3), multi-branch `CONDITIONAL` (`cases[]`), `WEIGHTED_MIX` (`variants[]`), sandboxed SpEL `COMPUTED`, and `CONSTANT`, plus reusable column templates, correlated column groups, named QA personas, and edge-case boundary injection.
- **Constructive Cross-Table Business Rules (`O(N)` / `O(N log k)`)**:
  - `parentCardinalityRules` (parent-conditioned child counts and subtype routing)
  - `lifecycleChain` (monotonic event histories and per-parent role slot caps)
  - `stateMachine` (weighted Markov workflows with `#parent`/`#step` guards, `maxVisitsPerState`, and Mon–Fri date snapping)
  - `scopedForeignKeys` (owner/tenant-partitioned diamond FKs with zero cross-tenant leaks)
  - `nonOverlappingRanges` (min-heap conflict-free intervals, contiguous rate windows, capacity limits, and blackout dates)
  - `siblingSplits` (exact 100.00% / `#parent['total']` partitioning and double-entry `DEBIT == CREDIT` balance)
  - `exclusiveGroups`, `logicalUniqueKeys`, `rowInvariants`, `selfRefHierarchy`, cascading parent rollups, regulatory check-digit IDs (IBAN mod-97, NPI, VIN, CUSIP, ISIN, Luhn, ABA, SSN), and declarative `invariants` proved in `QualityReport`.

#### Statistical Modeling, Zero-PII Profiling & Format-Preserving Encryption
- **Univariate & Multivariate Statistical Modeling**: Empirical quantiles, zero-inflated distributions, Gaussian and Student-*t* copulas, seasonal date weights, lag-1 time-series drift, conditional categorical dependencies, what-if sliders, and live Statistical Fidelity telemetry.
- **Air-Gapped Zero-PII Profiler**: Extracts distribution profiles (`profile.json`) from live databases or CSVs with zero raw rows, optional differential privacy (ε), and *k*-anonymity bucket suppression.
- **Format-Preserving Encryption (FPE)**: Bijective, deterministic FPE masking (`FPE_FORMAT`, `FPE_CREDIT_CARD`, `FPE_SSN`, `FPE_IBAN`, `FPE_INTEGER`) running at 205K–397K ops/s.

#### Copy & Mask, Smart Subsetting & Safety Guardrails
- **Copy & Mask Engine**: Read-only source enforcement, keyed `HMAC-SHA256` deterministic PII masking, pre-flight dry-run preview strip, automated zero-PII-leak migration audits, Production Host Guard, and Source == Target overwrite protection.
- **Smart Relational Subsetting**: Anchor-table percentage, row-count, or `SqlSafetyGuard`-sanitized `WHERE` filtering with upward/downward zero-orphan closure.
- **Surgical Run Rollback**: Gzipped primary-key rollback manifests (`*.manifest.jsonl.gz`) for safe cleanup of JDBC-loaded runs.

#### Platform API v1, Data Vending, Webhooks & Official SDKs
- **Unified Platform API v1** (`/api/v1/projects/**` and `/api/v1/runs/**`, 37 endpoints) with OpenAPI 3.1 (`/api/v1/openapi.json`), air-gap-safe zero-JS API Explorer (`/api/v1/docs`), RFC 9457 `ProblemDetail` (`422` redacted validation errors), cursor pagination, persistent `Idempotency-Key`, token-bucket rate limiting, and cooperative cross-replica run cancellation.
- **Test Data Vending & TTL-Leased Pools**: Stateless vending plus pre-warmed scenario pools with atomic `SELECT ... FOR UPDATE SKIP LOCKED` / optimistic CAS checkout, lease renewal, release, and automatic expiry rollback sweeps coordinated via `sdg_dist_locks`.
- **Outbound HMAC-SHA256 Webhooks**: `run.completed`, `run.failed`, `schema.drift_detected`, and `lease.expired_pending_rollback` events with SSRF validation, exponential-backoff retries, and **AES-256-GCM envelope encryption at rest** (`SDG_ENCRYPTION_KEY`).
- **PII Compliance Attestations**: Signed SHA-256 / HMAC-SHA256 (`SDG_MASK_SECRET`) certificates in JSON, Markdown, and print-friendly HTML.
- **Official Clients & Tooling**: Zero-dependency **TypeScript SDK** (`@sdg-studio/sdk`), **Python SDK** (`sdg-studio-client`), **Spring Boot 4 Starter** (`@SdgSeed` / `@SdgVend` JUnit 5 extensions), and IDE YAML JSON Schema (`sdg-project.schema.json`).

#### Enterprise Auth, Storage, Secrets & Multi-Replica Scale
- **Enterprise OIDC BFF SSO & RBAC**: Server-side OIDC termination (Microsoft Entra ID, Keycloak, Okta, Google Workspace) with zero browser-exposed OIDC tokens, RP-initiated logout, scoped CI/CD PATs (`sdg_pat_*`), internal DB teams (`sdg_teams`), 12-permission RBAC, and PII Separation of Duties.
- **DBA-Governed Metadata Database**: 15 ANSI-portable tables across 6 Liquibase changelogs (`PostgreSQL`, `SQL Server`, `DB2`, `Oracle`, `MySQL`, `H2`) with offline SQL export (`--export-meta-ddl`) and zero-DDL `SDG_META_DB_MIGRATION_MODE=validate`.
- **Pluggable S3-Compatible Artifact Storage**: Pure-Java AWS SigV4 backend for AWS S3, MinIO, Cloudflare R2, and GCS S3-interop enabling fully stateless multi-replica pods.
- **Server-Side Named Secret References**: `env:` (prefix-allowlisted), `file:` (Kubernetes CSI confined under `/run/secrets`), `vault:` (HashiCorp Vault KV v2 with static token or **Kubernetes ServiceAccount JWT auth** via `SDG_VAULT_K8S_ROLE`), and `aws-sm:` (AWS Secrets Manager SigV4).
- **Cross-Replica Live SSE**: Native PostgreSQL `LISTEN/NOTIFY` plus zero-dependency **Redis / Valkey RESP2 Pub/Sub** (`SDG_REDIS_URL`) for Oracle, DB2, SQL Server, and MySQL deployments.

#### Visual Web Studio, Brand Identity & Accessibility
- **React 19 + Mantine 8 + CodeMirror 6 + React Flow Studio**: Schema Hub, Rules Hub with plain-English pattern cards and example popovers, live Test & Preview Rows, interactive ER Diagram, Copy & Mask workspace, and Platform Admin Portal.
- **2-Tier SDG Studio Brand System**: Crisp vector navbar mark & SVG favicon paired with high-detail hero logo (`sdg-logo.png`) across Light and Dark modes.
- **WCAG 2.1 AA Verified**: Automated Playwright + `axe-core` Light and Dark theme audits, RTL component test suite, and enforced frontend bundle budgets (`<= 40 kB` entry gzip, `<= 260 kB` eager gzip).

#### CLI, GraalVM Native Image, Kubernetes & CI/CD Distribution
- **Picocli CLI (`sdg`)**: `init`, `doctor`, `inspect`, `validate --fix`, `diff --fail-on-breaking`, `plan`, `profile`, `apply-profile`, `generate`, `copy-mask`, `rollback`, `vend`, `checkout`, `release`, `benchmark`, and shell completion.
- **GraalVM 25 Native CLI Binaries** (`sdg-linux-amd64`, `sdg-darwin-arm64`) with 16 ms cold start and reflection coverage verification.
- **Production Kubernetes Helm Chart (`charts/sdg-studio`)**: Non-root `USER 10001`, OIDC, DBA `validate` mode, S3 artifacts, Vault K8s / IRSA / AWS Secrets Manager, Redis SSE relay, external read-only JDBC drivers, HPA, PDB, Ingress, and Prometheus `ServiceMonitor`.
- **Reusable GitHub Action (`action.yml`)**: Composite CI gate for DDL schema drift (`diff --fail-on-breaking`), rule validation (`validate`), deterministic generation with quality assertions (`generate`), and rich `$GITHUB_STEP_SUMMARY` reports.
- **Multi-Arch Release Pipeline**: Automated `linux/amd64` + `linux/arm64` `ghcr.io` container images (`sdg-server`, `sdg-cli`), OCI Helm chart publishing, CycloneDX SBOM, Trivy scans, and CodeQL SAST.
