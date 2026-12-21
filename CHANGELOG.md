# Changelog

All notable changes to **SDG Studio** are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

## [0.2.2] - 2026-12-21

### Fixed
- **Release Pipeline Reliability:** Decoupled Linux GraalVM native CLI (`native-cli-linux`) from optional macOS runner capacity outages in `release.yml` so GitHub Release publishing with Cosign `.sigstore.json` signatures and SLSA `.intoto.jsonl` provenance never stalls when macOS ARM64 runners are unavailable.

## [0.2.1] - 2026-12-21

### Fixed
- **GraalVM Native CLI Parquet Reflection:** Registered Apache Parquet `BitPacking` classes (`LemireBitPacking*`, `ByteBitPacking*`, `ByteBitPackingForLong*`), `DefaultV1ValuesWriterFactory`/`DefaultV2ValuesWriterFactory`, and `FpeAlgorithm` in `sdg-cli`'s GraalVM `reflect-config.json` so native `sdg generate` exports Parquet cleanly.
- **OpenSSF Scorecard Fuzzing Detection & CI Maven Resilience:** Moved `SecurityGuardsFuzzer` to `sdg-core/src/fuzz/java` (compiled into test sources via `build-helper-maven-plugin`) and added Maven Central HTTP 429 retry/backoff loops to `ci.yml` and `security.yml`.

## [0.2.0] - 2026-12-21

### Added
- **NIST SP 800-38G FF1 Format-Preserving Encryption:** Upgraded `FormatPreservingCipher` / `NistFf1Cipher` to standard AES-FF1 via BouncyCastle (`bcprov-jdk18on:1.87`), verified against all 9 official NIST SP 800-38G CAVP test vectors (AES-128/192/256, radices 10 & 36), while retaining `FpeAlgorithm.LEGACY_FEISTEL` for backward compatibility with existing masked datasets.
- **Real-Database & OIDC Testcontainers Integration Suite (`sdg-it`, `-Pit` profile):** Committed 12 Testcontainers ITs covering real **PostgreSQL 17**, **MySQL 8.4**, **SQL Server 2022**, **Oracle Free 23ai**, **Multi-Replica PostgreSQL Webhook Outbox**, **Keycloak 26.8.2 OIDC**, and **Multi-DB Liquibase migrations + JDBC rollback/reload** (PG + MySQL + Multi-Replica + Keycloak + Liquibase run on every CI PR/push; full 4-database matrix runs nightly in `.github/workflows/real-db-nightly.yml`).
- **Bounded-Heap 10M-Row Scale Proof, JMH Micro-Benchmarks & `@PublicApi`:** Verified 10,000,000 rows across 13 tables in 46.2 MiB peak settled heap under `-Xmx512m` (`StreamingScaleAndMemoryTest`), added `-Pjmh` micro-benchmarks (`CoreJmhBenchmarks`), and annotated 20 core entry points with `@PublicApi`.
- **OpenTelemetry Tracing, Structured Logging & Grafana Dashboard:** Added Spring Boot 4 / Micrometer OTel tracing (`sdg.run`, `sdg.table`, `sdg.export`), `RequestCorrelationFilter` MDC propagation, `SDG_LOG_FORMAT` structured logging, live Prometheus webhook outbox gauges/counters, and an opt-in 18-panel Grafana dashboard ConfigMap in the Helm chart.
- **Property-Based (`jqwik`), Jazzer Fuzzing, Golden Determinism, CLI JSON-Schema & OpenAPI Auth Matrix Tests:** Added `SecurityGuardsFuzzer` + `ParserAndSecurityGuardsFuzzTest` (`jazzer-api`), `GeneratorPropertiesTest`, `GoldenDeterminismAndRoundTripTest`, `ParquetTypeRoundTripTest`, `CliGoldenContractTest` (6 Draft-07 JSON Schemas), `OpenApiAuthorizationMatrixTest`, and `SsrfAndEgressGuardTest`.
- **Hardened TypeScript & Python SDKs:** Added typed error hierarchies, `Retry-After` exponential backoff retries, configurable timeouts, and 21-endpoint OpenAPI parity tests to both `sdg-sdk-ts` and `sdg-sdk-python`.
- **Expanded Frontend Coverage (`84.3%` lines / `72.3%` branches) & 22-Flow WCAG 2.2 AA E2E Suite:** Added 18 UI test suites (45 files, 166 tests; ratcheted Vitest global floors to `82/70/70/80`) and expanded `sdg-e2e/` from 5 to 22 Playwright flows with strict 9-route Light & Dark WCAG 2.2 AA axe-core audits.
- **Supply-Chain, Static Analysis & Docs Site:** Upgraded SpotBugs to `Medium` + `find-sec-bugs:1.14.0`, digest-pinned all base images in `Containerfile` and `docs.yml`, added keyless Cosign container & release-asset signing plus `.intoto.jsonl` SLSA provenance upload in `release.yml`, OpenSSF Scorecard workflow, Helm `values.schema.json` + strict Helm CI validation, executable doc snippet verification (`scripts/verify-doc-snippets.sh`), MkDocs Material site (`mkdocs.yml` + `docs.yml`), 3 task-oriented tutorials under `docs/tutorials/`, STRIDE [Threat Model](docs/THREAT_MODEL.md), and 4 [Architecture Decision Records](docs/adr/).

### Fixed
- **Streaming RFC-4180 `SeedFileLoader` (FastCSV):** Replaced `Files.readAllLines` + `.trim()` with streaming FastCSV parsing—eliminating whitespace truncation data loss and multi-line CSV corruption while keeping memory bounded.
- **MySQL UTF-8, SQL Server Unicode & Oracle Date Literals:** Emitted `SET NAMES utf8mb4;` in MySQL SQL scripts, `N'...'` prefixes for SQL Server `NVARCHAR`/non-ASCII literals, and ANSI `DATE`/`TIMESTAMP` literals for Oracle.
- **WCAG 2.2 AA & UI Date Regex Fixes:** Fixed 5 accessibility issues (`aria-label`s, 24px minimum target sizes, keyboard-focusable `ScrollArea`) and fixed dynamic date offset regex precedence (`min`/`minutes` before `m`) in `datePreview.ts`.
- **SpotBugs `Medium` / `find-sec-bugs` Hardening & SPDX License:** Switched idempotency hash comparisons to constant-time `MessageDigest.isEqual`, made CLI progress timestamps atomic, made `SdgPrincipal` `Serializable`, and aligned `LICENSE` to verbatim SPDX Apache-2.0 (`+ NOTICE`).

## [0.1.0] - 2026-12-21

Clean `0.1.0` early-release SemVer baseline with critical security hardening, MySQL SQL-script injection fix, atomic SQL transactions, release supply-chain attestations, static analysis (`maven-enforcer`, SpotBugs, `mvnw`), honest full-UI coverage, and completion of backend/frontend modularization.

> **Versioning note:** Early prototype tags (`v1.0.0`–`v1.1.0`) were superseded by a one-time SemVer reset to **`0.1.0`** to honestly reflect SDG Studio's early maturity prior to a stable `1.0.0` freeze. Going forward, all published tags are strictly monotonic and immutable.

### Security Fixes
- **Fixed MySQL SQL-Script Escaping (SQL Injection):** Overrode `MySqlDialect.formatSqlLiteral` to escape backslashes (`\\`), single quotes (`''`), NUL (`\0`), CR/LF, and Ctrl-Z (`\Z`), and stripped raw NUL bytes in ANSI/PostgreSQL string literals. Verified with real MySQL 8.4 & PostgreSQL 19 SQL-script round-trip execution tests.
- **Fixed Identifier Quote Escaping:** Escaped embedded delimiter characters in `DatabaseDialect.quoteIdentifier` (`"` → `""`), `MySqlDialect` (`` ` `` → `` `` ``), and `SqlServerDialect` (`]` → `]]`).
- **Secure-by-Default Server Binding & Startup Guard:** Defaulted bare-metal `server.address` to `127.0.0.1`, added `SecurityStartupGuard` (refusing to start in `SDG_AUTH_MODE=none` or `dev` on non-loopback interfaces unless `SDG_ALLOW_INSECURE=true` is explicitly set), disabled `SDG_ALLOW_DRIVER_UPLOAD` by default in **all** auth modes (opt-in only), and bound all `compose.yaml` ports strictly to `127.0.0.1`.
- **Hardened CI & Release Supply Chain:** Enforced least-privilege per-job `permissions:` across all workflows, pinned all GitHub Actions by full commit SHA, removed `-DskipTests` from `release.yml` (runs full `mvn -B verify`), enforced `exit-code: "1"` Trivy `CRITICAL` gates (pre-push and on pushed multi-arch digests), restricted `:latest` to non-prerelease SemVer tags, and added keyless Sigstore provenance & CycloneDX SBOM attestations (`actions/attest-build-provenance`, `actions/attest-sbom`).

### Added & Changed
- **Atomic Dialect Transactions in `SqlScriptExporter`:** Emits proper dialect transaction wrappers (`BEGIN;` / `START TRANSACTION;` / `BEGIN TRANSACTION;`) paired 1-to-1 with `COMMIT;` / `COMMIT TRANSACTION;` across single-transaction and chunked-commit exports (eliminating PostgreSQL *"there is no transaction in progress"* warnings).
- **Static Analysis & Build Enforcement:** Added `maven-enforcer-plugin` (Java 25 + Maven 3.9+), `spotbugs-maven-plugin` (`4.10.5.0`, `verify` phase), and script-only Maven Wrapper (`./mvnw`).
- **Honest Full-UI Coverage & Final Modularization:** Expanded `sdg-ui/vitest.config.ts` to measure and gate coverage across all UI source files including `src/components/**` (keeping the strict 90%/80%/90% floor on `src/api/`, `src/hooks/`, `src/utils/`), and decomposed the 6 remaining large files (`InvariantEvaluator.java`, `JdbcSecurityRepository.java`, `DataVendingTab.tsx`, `TableAdvancedTabs.tsx`, `ZeroPiiProfilerModal.tsx`, `ProjectSettingsView.tsx`).
- **Brand & Ops Hygiene:** Unified `BrandMark` and all favicons onto the single pure-SVG Topological `S`-Graph emblem, fixed `benchmarks/run-scale-benchmark.sh` for macOS Bash 3.2 (and guarded doc overwrites behind `--write-docs`), expanded `SECURITY.md` with full vulnerability reporting SLAs, and documented demo login & container DB credentials across `README.md`, `docs/USER_GUIDE.md`, and `docs/SETUP_AND_OPERATIONS_GUIDE.md`.

## [1.1.0] - 2026-12-20 *(historical pre-reset tag)*

Durable webhook delivery outbox, full OpenAPI 3.1 platform coverage, major architectural modularization across backend and frontend, security edge hardening, 95.1% Java / 99.6% UI logic test coverage with strict CI Line+Branch gates, and BuildKit GHA layer caching.

### Added
- **Persistent Webhook Delivery Outbox & Log:** Added portable Liquibase changelog `007-webhook-deliveries.yaml` (`sdg_webhook_deliveries`), durable outbox persistence with CAS visibility leases in `JdbcWebhookStore` and `FilesystemWebhookStore`, restart-safe scheduled backoff retries (`WebhookService.processPendingDeliveries`), and `GET /api/v1/projects/{project}/webhooks/{webhookId}/deliveries`.
- **Full OpenAPI 3.1 Platform Spec (`PlatformOpenApiBuilder` + `PlatformOpenApiSchemas`):** Expanded from 29 paths / 26 schemas to **74 paths / 85 operations / 37 strongly-typed schemas** (typing `/config`, `/schema`, `/revisions`, `/attestation`, and `WebhookDeliveryView`, plus documenting Profiler, Stats & Validation, Subset & FPE, Workspace/DDL, and Auth/Admin routes) with auto-synced TypeScript client types.
- **Enforced Per-Module & Per-Package Coverage Gates:**
  - Enforced strict Line + Branch `jacoco:check` thresholds across all 6 Maven modules (`sdg-core` 94%/76%, `sdg-spring-boot-starter` 95%/85%, `sdg-cli` 92%/74%, `sdg-exporter-parquet` 90%/90%, `sdg-exporters` 90%/76%, `sdg-server` 87%/62%) plus 10 package-level rules in `sdg-core/pom.xml` (`dev.sdg.core.security` 93%/90%).
  - Added optional Java 25-compatible **PITest 1.31.0 (`-Pmutation`)** mutation-testing profile targeting `dev.sdg.core.security.*` and `FormatPreservingCipher`.
  - Wired `@vitest/coverage-v8` in `sdg-ui` (`npm run test:coverage` in CI) enforcing 90% lines / 80% branches / 90% functions on `src/api/`, `src/hooks/`, and `src/utils/`.

### Security & Bug Fixes
- **Bounded SpEL Compilation & Hardened SQL/Vault Guards:** Capped `SpelExpressionEvaluator` cache at 1,024 entries + enforced `FORBIDDEN_SPEL` and 4,096-char cap at compile time; hardened `SqlSafetyGuard` against MySQL `\'` backslash escapes, PostgreSQL `$$` dollar-quoting, MySQL `#` comments, and `SELECT` subqueries; rejected percent-encoded traversal (`%`), query fragments (`?`), backslashes, and control characters in Vault paths in `SecretReferenceResolver`.
- **Core Engine Bug Fixes:**
  - Fixed `DynamicDateParser` regex alternation so minute offsets (`+15min`, `-1440min`) are not shadowed by `m` (months).
  - Fixed `SeedFileLoader.loadCsv` so coerced `null` CSV cells (`NULL` / empty) remain SQL `null` instead of reverting to raw strings via `Optional.map(...).orElse(...)`.
  - Fixed `PrivacyReleaseSupport.privatizeCounts` comparator to safely handle null map values without throwing NPE.

### Changed
- **Architecture & Maintainability Modularization:** Decomposed `StatisticalAccumulator` (982 → 209 LOC), `WorkspaceService` (987 → 333 LOC), `VendingService` (960 → 346 LOC), `SecurityController` (913 → 211 LOC across 3 focused `@RestController`s + `SecurityDtos`), and `App.tsx` (936 → 391 LOC with all 11 React Query hooks in `useProjectQueries.ts` wired).
- **Strict Frontend Lint & TypeScript:** Promoted Biome correctness (`noExplicitAny`, `noUnusedImports`, `noUnusedVariables`, `useExhaustiveDependencies`, `useConst`) and `a11y/*` rules to `"error"` and enabled `noUnusedLocals`/`noUnusedParameters` in `tsconfig.json` (0 errors, 0 warnings across 142 files).
- **CI Reliability & Speed:** Added shared BuildKit GitHub Actions layer caching (`cache-from/to: type=gha,scope=sdg-ci`) in `ci.yml` and `security.yml` plus throttled 3-attempt Maven retry backoff in `Containerfile` to eliminate Maven Central `429` flakes; removed orphaned `SKILL.md`, stale `sdg-ui/e2e/smoke.spec.ts`, and 14 unreferenced PNGs, and updated `CONTRIBUTING.md`.
- **Test Suite Expansion:** Raised total Java coverage from 73.0%/51.3% → **95.1% line / 77.0% branch** (`sdg-core` 97.5%/79.7%, `sdg-server` 91.2%/66.3% including live OIDC BFF mock IdP & Liquibase H2 store parity), UI Vitest to **85 tests** (**99.6% logic lines / 89.4% branches**), and TypeScript/Python SDKs to **100%** coverage.

## [1.0.1] - 2026-12-19

Security hardening, zero-CVE container images, Spring Boot 4.2.0 maintenance updates, and release pipeline polish.

### Security
- **Zero Container OS CVEs (Trivy):** Added `apk upgrade --no-cache` to both Alpine runtime stages (`cli` and `server`) in `Containerfile`, upgrading `openssl`, `libssl3`, `libcrypto3`, `busybox`, `ssl_client`, `libexpat`, and `zlib`.
- **Zero Dependabot Alerts (npm dev-deps):** Upgraded `vitest` to `4.1.12` (patching `@vitest/mocker` & `tinypool` `2.1.2+`) and `@playwright/test` + CI Playwright container to `1.66.1` (`mcr.microsoft.com/playwright:v1.66.1-noble`).
- **Zero Java Dependency CVEs (Trivy):** Pinned `org.xerial.snappy:snappy-java` to `1.1.10.12`.
- **Kubernetes Pod Security Standards (Restricted):** Enabled `readOnlyRootFilesystem: true` with `emptyDir` scratch mounts (`/tmp`, `/app/workspaces`, `/app/drivers`, `/app/output`, `/app/runs`) in the `charts/sdg-studio` Helm chart.
- **CodeQL SAST Remediation (31 alerts resolved):**
  - Eliminated ReDoS and regex injection across `DialectRegistry`, `ProjectConfig` (iterative linear glob matcher), `DynamicDateParser`, `VendingService`, and `@sdg-studio/sdk`.
  - Enforced canonical `normalize().startsWith(base)` path confinement across `WorkspaceService`, `DriverManagementService`, and `FilesystemWorkspaceStore`.
  - Replaced logout JSON string building with Jackson `JsonMapper` and strict `X-Forwarded-Proto`/`Host` validation in `SecurityConfig`; added `Secure` flag to dev-switcher cookies in `SecurityController`.
  - Clamped integer arithmetic in `ColumnRuleConflictValidator`, sanitized CR/LF in JDBC log statements, removed secret-derived endpoint logging in `RunEventBroadcaster`, and escaped backslashes before quotes in UI expression builders.

### Changed
- Upgraded Spring Boot to `4.2.0`, FastCSV `4.4.1`, Apache Avro `1.12.2`, Hadoop Client API `3.5.0`, ArchUnit `1.5.1`, JaCoCo `0.8.16`, CycloneDX `2.9.3`, Maven Shade `3.6.2`, GraalVM `native-maven-plugin` `0.11.5`, `@axe-core/playwright` `4.14.1`, and UI patch dependencies.
- Fixed `.github/workflows/release.yml` `publish` job to download explicit release artifacts (skipping Buildx `.dockerbuild` metadata zips) and generate full `SHA256SUMS.txt` across JARs, GraalVM native binaries, and the packaged Helm chart.
- Upgraded all GitHub Actions workflows to Node 24-native major tags (zero deprecation annotations) and tuned `.github/dependabot.yml` to group minor/patch updates while staying on Java 25 LTS & Node 26 LTS.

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

[Unreleased]: https://github.com/cosmicbluedot/sdg-studio/compare/v0.2.2...HEAD
[0.2.2]: https://github.com/cosmicbluedot/sdg-studio/compare/v0.2.1...v0.2.2
[0.2.1]: https://github.com/cosmicbluedot/sdg-studio/compare/v0.2.0...v0.2.1
[0.2.0]: https://github.com/cosmicbluedot/sdg-studio/compare/v0.1.0...v0.2.0
[0.1.0]: https://github.com/cosmicbluedot/sdg-studio/releases/tag/v0.1.0
