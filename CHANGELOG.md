# Changelog

All notable changes to **SDG Studio** are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

## [0.11.0] - 2026-12-27

### Added & Changed
- **Open Dialect/Plugin SPI & Precision `maven-enforcer` (`sdg-core`, `sdg-exporters`, `sdg-cli`, `sdg-server`, `pom.xml`):**
  - Replaced closed enum dispatch with immutable string-backed `DialectId`, `DialectCapabilities`, capability-driven `DatabaseDialect` SPI, and concurrent `DialectRegistry` (preserving `DialectType` and `DialectRegistry.detectFromJdbcUrl("jdbc:mariadb://...") == DialectType.MYSQL` backwards compatibility).
  - Added `@PublicApi` SPI interfaces (`RowSinkProvider`, `BulkWriterProvider`, `PayloadRenderer`, `CustomRuleProvider`, plus `DatabaseDialect`) and Two-Tier `PluginRegistry` (`ServiceLoader` AOT discovery + isolated per-plugin `URLClassLoader` via `--plugins-dir` with canonical `toRealPath()` containment and fail-fast `UnsupportedOperationException` in GraalVM native-image runtimes).
  - Wired SPI hooks across `PayloadTemplateRenderer`, `ColumnRuleConfig` / `GeneratorType.CUSTOM` / `ColumnValueGenerator`, `JdbcBatchExporter`, `CliContext` (`--plugins-dir`), `GenerateCommand` / `CopyMaskCommand` (`--plugin-format`), and `SdgProperties.pluginsDir`.
  - Updated `JdbcSecurityValidator` with dynamic `registerPluginPrefix` (`^jdbc:[a-z0-9][a-z0-9_-]{1,30}:$`), explicit denies (`jdbc:h2:`, `jdbc:sqlite:`, `jdbc:derby:`, `jdbc:jndi:`, `file:`), and DuckDB server-vs-CLI local-file safety checks.
  - Added precision `<bannedDependencies>` in root `pom.xml` banning Jackson 2, Hadoop runtime, Guava, and Netty across compile/runtime/provided while scoping `sdg-exporter-parquet`'s `avro:test` Jackson 2 allowance strictly to test scope.
- **Tier-A Dialects, Complex Types & Schema Parsers (`sdg-core`, `sdg-server`, `sdg-it`):**
  - Added four Tier-A verified dialects (`MariaDbDialect`, `CockroachDbDialect`, `DuckDbDialect`, `ClickHouseDialect`) registered via `META-INF/services/dev.sdg.core.dialect.DatabaseDialect`.
  - Added `ARRAY`, `STRUCT`, and `VECTOR` to `LogicalType` alongside `ColumnTypeSpec` (`Kind { SCALAR, ARRAY, STRUCT, JSONB, VECTOR }`) while preserving `mapSqlType("JSONB") == LogicalType.JSON`, with pre-scan complex-type extraction and JSqlParser normalization in `DdlSchemaParser`, deterministic complex-value generation in `AutoValueGenerator`/`ColumnValueGenerator`/`CompiledColumnPlan`, and DDL/literal support in `DialectDdlGenerator`.
  - Added `DbtManifestSchemaParser` (Jackson 3 `manifest.json` models/seeds/sources and schema tests), `FlywayMigrationSchemaParser` (numerically versioned `V<version>__<desc>.sql` replay), XXE-hardened `LiquibaseChangelogSchemaParser` (XML + YAML changelogs with path-jailed `include` depth/cycle guard), and `SchemaInputDetector` wired across CLI and server workspace ingestion.
- **Pure-Jackson-3 Delta Lake, `parquet.field.id`, `sdg reduce-shards` & `--warehouse-ddl` (`sdg-core`, `sdg-exporter-parquet`, `sdg-exporters`, `sdg-cli`, `sdg-server`):**
  - Added monotonic 1-based `parquet.field.id` (`1..N`) and 3-level `LIST` / `STRUCT` / `VECTOR` / `JSONB` schema mapping in `GeneratedRowWriteSupport`.
  - Implemented pure-Jackson-3 `dev.sdg.exporters.delta` (`DeltaLakeExporter`, `DeltaLogWriter`, `DeltaSchemaMapper`, `DeltaActionModels`) writing `<table_dir>/part-00000-<uuid>.parquet` and `_delta_log/00000000000000000000.json` locally and over `S3MultipartOutputFile` with zero Hadoop runtime or Jackson 2, adding `ExportFormat.DELTA`.
  - Added `sdg reduce-shards` (`ReduceShardsCommand`, `ShardDeltaConsolidator`, `KllSketch`, `MerkleTreeDigest`) verifying contiguous `0..S-1` shards, merging `QualityReport`s and KLL quantile sketches, consolidating per-shard Delta tables (`--delta`), and emitting a signed RFC 8785 JCS SHA-256 `merkle-attestation.json`.
  - Added deterministic `WarehouseDdlGenerator` (`--warehouse-ddl`, `--warehouse-stage`, `--warehouse-uri-prefix`, `--warehouse-iam-role`, and `POST /api/v1/projects/{project}/warehouse-ddl`) for `SNOWFLAKE`, `BIGQUERY`, `DATABRICKS`, and `REDSHIFT`.
- **Zero-Driver Debezium CDC & Document/`_bulk` Projectors (`sdg-core`, `sdg-exporters`, `sdg-cli`, `sdg-server`):**
  - Added `TargetProjectionConfig` (`ProjectConfig.targetProjections`), `ExportFormat` values `CDC_DEBEZIUM`, `DOCUMENT_NDJSON`, and `ELASTICSEARCH_BULK`, and complex-type serialization in `JsonExporter`.
  - Implemented zero-driver `DebeziumCdcRowSink` (`debezium-cdc/<topic>.ndjson` with `op = "c"`, `"u"`, and deterministic seeded `"d"` tombstones) and bounded-memory disk-spilling `RelationalToDocumentProjector` (`documents/<root_table>.ndjson` and `elasticsearch/<index>.bulk.ndjson` + `<index>.mapping.json`), sharing 1:1 FPE pseudonymization in `JdbcCopyAndMaskRunner` / `CopyMaskCommand`.
- **Join-Sketches, Sliced Wasserstein ($SW_2$), Studio Heatmap & WCAG 2.2 AA VPAT (`sdg-core`, `sdg-server`, `sdg-ui`, `docs`):**
  - Added pure-aggregate `JoinSketchProfiler` and `StatisticalProfile.JoinSketchEstimate` on `TableStatProfile` with zCDP budget partitioning (`joinSketchRho` 5%, `cardRho` 12%, `accRho` 83% on non-self-FK tables).
  - Added deterministic $L=64$ `SlicedWassersteinMetric`, `MultivariateFidelityTracker`, `RESERVOIR_CAP = 2048` aligned sampling in `StatisticalFidelityMonitor`, and `AssertionConfig.maxSlicedWasserstein` quality-gate evaluation in `QualityAssertionEvaluator` (CLI exit code `2` on breach; diagnostic pass note when `< 2` numeric columns).
  - Added `<canvas>` `CorrelationHeatmapCanvas` (HiDPI scaled, colorblind-safe Okabe-Ito diverging `#0072B2` Blue / `#D55E00` Vermilion palette, keyboard/pointer `aria-live="polite"` readout, and **Show Accessible Matrix Table** toggle) + `SlicedWassersteinFidelity` display in `RunQualityFidelitySection`, Tier-A/plugin dialect & projection UI controls, OpenAPI 3.1 updates, and formal [WCAG 2.2 AA VPAT 2.5](docs/accessibility-vpat.md) (`docs/accessibility-vpat.md`).
- **Code Hygiene Ratchet (`1 → 0`) & `0.11.0` Version Sync (`sdg-core`, `scripts`):**
  - Extracted `JdbcCatalogMetadataHelper` and `JdbcDependencyResolver` from `JdbcSchemaIntrospector.java` (703 → 418 LOC, replacing hardcoded dialect checks with `DialectCapabilities`), graduating the final file out of `scripts/code-hygiene-baseline.json` (`1 → 0` ratcheted files).
  - Synchronized `0.11.0` across all 19 release manifests (23 version-sync targets), OpenAPI 3.1 JSON, generated TypeScript types, and documentation.

## [0.10.0] - 2026-12-27

### Added & Changed
- **50 TB Dual-Mode Subsetting (`sdg-core`, `sdg-exporters`):**
  - Added `SubsetExecutionMode` (`AUTO`, `TEMP_TABLE`, `OUT_OF_CORE`), `spillThresholdKeys`, and `useCatalogRowEstimates` to `SubsetConfig`, along with dialect-specific `catalogRowEstimateQuery()` implementations in `DatabaseDialect` and `DialectRegistry` so row-count estimation uses catalog statistics before falling back to `SELECT COUNT(*)`.
  - Implemented zero-dependency `Roaring64Bitmap` (48-bit unsigned prefixes + unsigned `char[]`/`long[1024]` containers with signed-`BIGINT`-safe key handling) and type-tagged `SpillableKeySet` / `ResolvedSubset` (`AutoCloseable`) under `dev.sdg.exporters.subset`.
  - Split `RelationalSubsetResolver` into `TempTableSubsetExecutor` (dialect-native session temp tables for PostgreSQL, MySQL, SQL Server `#`, DB2 `SESSION.*`, Oracle `ORA$PTT_*`, and H2) and `StandbyReplicaDetector`, falling back automatically to keyset-cursor `OUT_OF_CORE` resolution on read-only standbys or missing temp DDL privileges without calling `setReadOnly(true)` prematurely.
- **Resumable Checkpointed & Incremental Delta Copy & Mask (`sdg-exporters`, `sdg-cli`, `sdg-server`):**
  - Replaced unbounded heap key sets and `fileBuffer` row accumulation in `JdbcCopyAndMaskRunner` and `CopyMaskTableCopier` with `SpillableKeySet`, per-table isolated `StreamingRowSink` instances, configurable `queryTimeoutSeconds`, and extracted `CopyMaskPreflightPlanner` and `WatermarkDeltaPlanner`.
  - Added `CopyMaskCheckpointStore`, `FileCheckpointStore` (atomic temp-file + `ATOMIC_MOVE`), `JdbcCopyCheckpointStore` (`sdg_copy_checkpoints`), cross-dialect lexicographical composite-PK keyset `--resume` / `--resume-run-id`, `WatermarkSpec` (`--incremental-column`, `--since`, including `AUTO` from completed checkpoints), and idempotent `JdbcUpsertSupport` (including all-PK junction table `DO NOTHING` / `WHEN NOT MATCHED` handling).
  - Extracted `ChunkedTargetCleaner` and `JdbcBatchSqlHelper` from `JdbcBatchExporter` to delete `CLEAN_AND_LOAD` targets in committed chunks across all supported dialects while preserving nullable self-referencing FK nulling.
- **Pure-Java SigV4 Multipart S3 Streaming & Parquet `OutputFile` (`sdg-core`, `sdg-exporter-parquet`, `sdg-server`):**
  - Extended `AwsSigV4Signer` with pre-computed SHA-256 / `UNSIGNED-PAYLOAD` chunk signing and `presignQuery(...)` for `rds-iam:` auth tokens, and added `S3MultipartClient` + XXE-hardened `S3XmlHelper` using `java.net.http.HttpClient` and SSRF host validation via `JdbcSecurityValidator`.
  - Replaced `Files.readAllBytes` in `S3ArtifactStore` with `FileChannel` streaming multipart uploads and prefix deletion (`deleteObjectsByPrefix`), and added `S3MultipartOutputFile` in `sdg-exporter-parquet` (deferring `createMultipartUpload` until the first chunk fills, single-`putObject` for small/empty Parquet files, and `abortMultipartUpload` on failure).
- **KMS/Vault Key Providers, Keyring Rotation & Dynamic DB Credentials (`sdg-core`, `sdg-server`, `sdg-cli`):**
  - Added `KeyProvider.unwrapDataKey`, `JdbcDataKeyHelper`, `VaultTransitKeyProvider` (Transit sign/verify/datakey/decrypt), `AwsKmsKeyProvider` (separate `signingKeyId` and `dataKeyId`), and `KeyProviderFactory` wired into `SecurityConfig`.
  - Added multi-key `SecretCipher.fromKeyring` (`SDG_SECRET_KEYRING`) keeping `"local-aes256-v1"` as the default active `kid` while retaining retired keys for envelope decryption.
  - Added `DynamicDbCredentialClient` resolving `rds-iam:<region>/<dbUser>@<host>:<port>` and `vault-db:<mount>/creds/<role>` with TTL caching, SSRF host checks, and error-message redaction.
- **Enterprise Governance: Four-Eyes Approvals, Hash-Chained SIEM Audit, Retention GC & Concurrency Quotas (`sdg-server`, `sdg-cli`, `sdg-ui`, `charts/sdg-studio`):**
  - Added Liquibase changelog `010-v010-enterprise-ops.yaml` (and `MetaSchemaDdlExporter` registration for `sdg_copy_checkpoints`), adding `APPROVAL_PENDING` and `REJECTED` run states, `RunApprovalController` (`/api/v1/runs/{runId}/approve`, `/reject`, `/api/v1/approvals/pending`), `RunApprovalService`, `DeferredRunPayloadCodec` (encrypting inline passwords before DB storage), strict `userId` + `email`/`triggeredBy` four-eyes separation checks, and full `FilesystemRunStore` parity.
  - Added fail-closed SHA-256 hash-chained audit logging (`AuditChainHasher`, `AuditSiemFormatter`, `JdbcAuditStore`, `AdminOpsController`) with periodic `KeyProvider` checkpoints and `/api/admin/audit/verify` + `/api/admin/audit/export?format=ocsf|cef|json`.
  - Added `ArtifactRetentionService` (`/api/admin/retention/gc`, `/status`) across `FilesystemArtifactStore` and `S3ArtifactStore`, `RunQuotaService` / `QuotaExceededException` (`429 Too Many Requests` + `Retry-After`) under `DistributedLockStore("run_quota_check")`, and `sdg support-bundle` (`SupportBundleCommand`, `SupportBundleScrubber`, `SupportBundleService`, `/api/admin/support-bundle`).
  - Added `RunApprovalBanner`, `CopyMaskResumeOptions`, lazy-loaded `AdminOpsTab` (`AdminOpsCards`), Helm `kms`/`audit`/`retention`/`quotas`/`approval` configuration, GraalVM `reflect-config.json` entries, and `v10-ops-approval-and-resume.spec.ts` Playwright E2E coverage.
- **Code Hygiene Ratchet (`4 → 1`) & `0.10.0` Version Sync (`sdg-exporters`, `scripts`):**
  - Graduated `RelationalSubsetResolver.java`, `JdbcCopyAndMaskRunner.java`, and `JdbcBatchExporter.java` below the 550-LOC ceiling, tightening `scripts/code-hygiene-baseline.json` from `4` down to `1` entry (`JdbcSchemaIntrospector.java` deferred to `v0.11.0`).
  - Synchronized `0.10.0` across all 19 release manifests (23 version-sync targets), OpenAPI 3.1 JSON, and generated TypeScript types.

## [0.9.0] - 2026-12-26

### Added & Changed
- **Air-Gapped DuckDB-WASM Browser Profiler & Ad-Hoc SQL Workbench (`sdg-server`, `sdg-ui`):**
  - Added SPA-scoped `Content-Security-Policy` (`'wasm-unsafe-eval'` and `worker-src 'self'` strictly on SPA/asset routes, omitted from `/api/**`, `/oauth2/**`, `/login/**`, and non-SPA paths) in `SecurityHeadersFilter`, `application/wasm` gzip compression in `application.yml`, `HEAD` and `Range`/`Content-Range`/`Accept-Ranges` CORS exposure in `WebConfig`, and zero `COOP`/`COEP` or `SharedArrayBuffer` headers.
  - Added RBAC-enforced `HEAD` and RFC 9110 `206 Partial Content` byte-range streaming (with deterministic `relPath`-hashed `ETag`, strong `If-Range` comparison, `416` overflow/bounds handling, and `toRealPath()` containment) on `/api/v1/runs/{runId}/files/**` in `ProjectArtifactDownloadHelper` and `FilesystemArtifactStore`, plus a dedicated `range:` token-bucket rate limiter (`sdg.rate-limit.range-requests-per-minute`, default `1800` rpm) in `RateLimitFilter` and `SdgProperties`.
  - Bundled `@duckdb/duckdb-wasm` (`duckdb-eh.wasm` + `duckdb-browser-eh.worker.js` via Vite `?url` emits with zero `.wasm` blobs committed to git and zero `blob:` or CDN bundle fetches) in a sandboxed Worker (`autoinstall_known_extensions=false`, `autoload_known_extensions=false`, `enable_external_access=false`, `memory_limit='512MB'`, 15-second query watchdog, 2-minute idle termination, 200-row paged cursors) backed by a 64 MB in-Worker LRU `rangeBlockCache` with 1 MB coalescing block reads.
  - Ported bit-identical WebCrypto CKS20 Discrete Gaussian sampling, `JointExpQuantiles` PAVA, and `ZcdpBudgetLedger` to `browserCks20` and `browserProfiler` for 0-byte-upload browser CSV/Parquet profiling (`CLIENT_SELF_ATTESTED_ZCDP` / `NON_DP_SUMMARY` import), and added the lazy-loaded CodeMirror SQL `SqlWorkbenchDrawer` with `"Promote Metric to Quality Gate"` mapping directly to `AssertionConfig` and `ROW_PREDICATE` rules.
- **Serverless `LocalSliceVendor` & Offline CLI Vending (`sdg-core`, `sdg-exporters`, `sdg-server`, `sdg-cli`):**
  - Added stateless, zero-JDBC `LocalSliceVendor` with warm `ProjectSnapshot` caching keyed by `(workspaceDir, configSha256, schemaHash)`, `LocalSliceFormatter` for in-memory SQL/CSV rendering, and `VendingExecutionHelper` delegation on the server.
  - Updated `sdg vend` (`VendCommand`) with optional `-p/--project` in local offline mode (defaulting to `./sdg-project.yaml` via `LocalSliceVendor` when `SDG_URL` and `--server-url` are unset) and extended GraalVM `reflect-config.json` and `NativeReflectConfigCoverageTest` for all new DTOs.
- **`stdio`-Jailed `sdg mcp`, Studio `⌘K /rule` Compiler & `sdg diff --fix` (`sdg-core`, `sdg-server`, `sdg-cli`, `sdg-ui`, `action.yml`):**
  - Added deterministic `RuleNlCompiler` in `sdg-core` grounding natural-language rule prompts against `SchemaModel` and `ProjectConfigRuleValidator` (with zero LLM calls during runtime row generation, and optional SSRF-guarded `SDG_RULE_COMPILER_ENDPOINT` assist in `StudioFeaturesService`).
  - Added `sdg mcp` (`McpCommand`) running a `stdio`-jailed JSON-RPC 2.0 server (`System.out` redirected to `System.err`, 4 MB line cap, notification ignore, `McpWorkspaceJail` validating both CLI paths and config-embedded `ddlFiles`, zero JDBC, zero `.env`/`SecretResolver` access) exposing four allowlisted tools: `inspect_schema`, `compile_rule`, `validate`, and `vend_slice`.
  - Added `POST /api/v1/projects/{project}/rules/compile` (`StudioFeaturesV1Controller`, `RuleCompileHelper`) and `⌘K /rule` NL-to-YAML compilation in `CommandPaletteModal` opening `RuleCompileDiffModal` for side-by-side Visual summary and line-by-line YAML diff review before applying to draft config.
  - Added `sdg diff --fix`, `--write`, and `--patch-out` backed by `SchemaDriftHealer`, and added `auto-pr`, `auto-pr-branch`, `auto-pr-base`, `fix-applied`, and `fix-pr-url` to `action.yml` running before `exit "$GATE_EXIT"` with branch validation and fork `403` fallback.
- **Unified Test Packages & OIDC Trusted Publishing Readiness (`sdg-junit5`, `sdg-spring-boot-starter`, `sdg-test-ts`, `pytest-sdg`, `.github/workflows`):**
  - Added zero-Spring `sdg-junit5` (`@SdgSlice`, `SdgSliceExtension`, `VendingLease`, `SdgSliceData`, `SdgAssertions`), dual-mode `@sdg-studio/test` (`vendSlice`, `createPlaywrightSdgFixture`, `useSdgSlice`, `expectSdgSliceValid`), and `pytest-sdg` (`sdg` / `sdg_slice` fixture, `@pytest.mark.sdg`, `assert_sdg_slice`) defaulting to offline local vending and switching to server checkout/release when `SDG_URL` is set, plus optional `projectFile` local fallback in `SdgVendExtension`.
  - Isolated Maven Central publishing plugins into the opt-in `-Ppublish` profile in `pom.xml` and added `.github/workflows/publish-packages.yml` for npm OIDC provenance, PyPI Trusted Publishing, and Maven Central dry-run and tag-gated verification.
- **Code Hygiene Ratchet (`8 → 4`) & `0.9.0` Version Sync (`sdg-core`, `sdg-server`, `sdg-sdk-ts`, `scripts`):**
  - Extracted `SchemaDriftHealer.java` from `SchemaDriftAnalyzer.java`, `WebhookDeliveryDispatcher.java` from `WebhookService.java`, `WorkspaceArchiveHelper.java` and `WorkspaceMirrorSync.java` from `JdbcWorkspaceStore.java`, and split `sdg-sdk-ts/src/index.ts` into `errors.ts`, `types.ts`, `webhook.ts`, `client.ts`, and `index.ts` using ESM `.js` specifiers.
  - Added `sdg-junit5/src/main/java`, `sdg-test-ts/src`, and `pytest-sdg/pytest_sdg` to `scripts/code-hygiene-baseline.json`, ratcheting `ratchetBaseline` from `8` down to `4` entries (`0` UI files remaining), and updated `scripts/check-version-sync.mjs` to enforce `0.9.0` across all 19 release manifests (23 targets).

## [0.8.0] - 2026-12-26

### Added & Changed
- **Counter-Based PRNG, `lineageUid` Multi-Shard Determinism & C2 Fast-Path Split (`sdg-core`):**
  - Replaced sequential stateful PRNG calls on the generation hot path with zero-allocation `CounterRng` (SplitMix64 + Stafford Mix13), `ReseedableCounterRandom` for Datafaker, and constant `TableExecutionContext.RETRY_STRIDE`, eliminating `RandomGenerator` interface megamorphism in `UnivariateDistribution`, `CompiledColumnPlan`, and `ConditionalGaussianCopula`.
  - Propagated deterministic 64-bit `long lineageUid` values across `ParentRowPool`, `ColumnarRowPool`, `VirtualSequencePool`, `RowAssignment`, `RowAssignmentStream`, `RowAssignmentPlanner`, and `TableCopulaRuntime.computeParentEntitySeed`, preserving `S=1 == S=N` parity for `COMPONENT` and `FACT_RANGE` runs and bit-exact root/per-parent subtrees for `ROOT_RANGE` runs.
  - Split `RowGenerationPipeline` into a `<200B` bytecode `generateStatelessRow` fast path (`featureMask == 0L`, pre-filtered `nonFkCompiledCols`) and an active-stage `RowStage[]` dispatcher (`RowStageExecutor`), added `pickedParentOrdinal` indexing with unboxed `long` minor-unit state arithmetic in `LedgerAccumulatorEngine` and `SiblingSplitPlanner`, and added `PoolMemoryEstimator` plus four `ShardPlanner` pre-flight guards (`UNIQUE` FD validation on sharded tables, single-root diamond lineage checks, stateful/`dagEdges` partition alignment, and the `2 GB` replicated pool RAM cap).
- **15 Constructive Universal Invariants (`schemaVersion: "0.8"`, `sdg-core`, `sdg-exporters`, `sdg-exporter-parquet`):**
  - Upgraded `ProjectConfig.CURRENT_SCHEMA_VERSION` to `"0.8"` (preserving backward compatibility with `"0.5"` and `"0.6"` configs via `ProjectConfigMigrator`), updated `sdg-project.schema.json` and GraalVM `reflect-config.json`, and added:
    1. Temporal FK containment with dynamic `RANGE` bounds (`Mode.RANGE_DATE_DYNAMIC_BOUNDS`, `COALESCE(...)`, `9999-12-31` open-end clamping, and `NonOverlappingRangeConfig.maxEndDateExpression`).
    2. `RunningBalance` `stateAccumulators` (`LedgerAccumulatorConfig` / `LedgerAccumulatorEngine`) with constructive delta sign-flip/clamping, unboxed `long` minor-unit indexing, and `BigDecimal`/composite-key fallback.
    3. Dotted `m`-hop `ScopedForeignKeyConfig` paths (`MultiHopPathResolver`, `ParentProjectionAnalyzer`, `ScopedForeignKeyIndex`) and PostgreSQL `EXCLUDE USING gist` extraction (`ExclusionConstraintExtractor`, `ExclusionConstraintDef` on `TableDef`, `DdlSchemaParser`, `SmartRuleSuggester`).
    4. 40-country `LOCALE_IDENTITY` and `GLOBAL_ADDRESS` correlated groups (`LocaleIdentityCatalog`, `CorrelatedGroupGenerator`) with ISO-7064 mod-97 IBAN generation and non-IBAN country handling.
    5. Conditional `when` top-down `SiblingSplitConfig` (`SiblingSplitApplier`) and `FX_BALANCED_PAIRS` exact minor-unit FX partitioning with constructive rate micro-adjustment.
    6. `GeneratorType.TIERED_BRACKET` (`ColumnPlanCompiler` `Mode.TIERED_BRACKET`, `ColumnValueGenerator`, and topological dependency ordering in `TableGenerationPlanner`).
    7. 2.4 KB `ProjectConfig.holidayCalendar` epoch-day bitset (`HolidayCalendarBitset`) with `SEASONAL_CACHE` fingerprint isolation across all `businessDaysOnly` generators and planners.
    8. Outer-loop `ChaosInjectorRowSink` (`ChaosConfig`, Vitter geometric skip-counter, parallel component fork/merge, `QualityReport.chaosManifest`, `BAD_DATE_FORMAT` string resilience in `ParquetExporter`/`GeneratedRowWriteSupport` and `SqlScriptExporter`/`DatabaseDialect`, and `JdbcChaosGuard`).
    9. `{{#repeat split=...}}` payload line splitting in `PayloadTemplateRenderer` backed by `SiblingSplitPlanner.partitionExact`.
    10. Acyclic `dagEdges` (`DagEdgeConfig`, `DagEdgeEnforcer` with retry-safe `previewForRow`/`commit`, scoped to `COMPONENT`/unsharded execution).
    11. Soft-delete cascades (`SmartRuleSuggester`, `COALESCE(parent.deleted_at, TODAY)`, and 1-column conditional `NullGroupConfig` support in `BusinessRuleConflictValidator` and `NullGroupEnforcer`).
    12. Weighted and tenant-scoped polymorphic FKs (`PolymorphicForeignKeyConfig` `weights`/`matchColumn`/`localColumn`, `PolymorphicFkIndex`, and pre-populated `discriminatorColumn` execution).
    13. `O(1)` truncated-copula `colA <= colB` bounds (`LinkedColumnsConfig.orderConstraints`, `CheckConstraintDef` inequality inference, topological ordering, discrete step `Delta`, Student-*t* `tScale` bounding, and cycle rejection in `StatisticalConflictValidator`).
    14. Auto-fitted Student-*t* tail degrees of freedom (`tailDegreesOfFreedom` on `CorrelationEstimate`, `TailDependenceEstimator` / `MultivariateDependencyEstimator` with DP `rho` budget splitting, and `ProfileMultivariateApplier`).
    15. Five composable Domain YAML Packs (`BANKING_LEDGER`, `HEALTHCARE_CLAIMS`, `INSURANCE_POLICY`, `RETAIL_INVENTORY`, `TELCO_CDR`) via `DomainPackRegistry` and `DomainPackApplier`.
- **Domain Packs CLI, Platform API v1 & Studio Invariant UX (`sdg-cli`, `sdg-server`, `sdg-ui`):**
  - Added `sdg init --pack <PACK_ID>` (`InitCommand`) and `sdg apply-pack` (`ApplyPackCommand`), plus `GET /api/v1/packs` and `POST /api/v1/projects/{project}/packs/apply` (`DomainPackV1Controller`) and opt-in `chaosConfig` run overrides on `GenerateRequest` with full RBAC enforcement (`OpenApiAuthorizationMatrixTest`).
  - Added `DomainPackPickerDrawer`, `HolidayCalendarSection`, `ChaosControlsBand`, `ChaosManifestCard`, `TieredBracketControls`, `StateAccumulatorsEditor`, `DagEdgesEditor`, `PolymorphicFkEditor`, `LOCALE_IDENTITY` presets, and updated `SiblingSplitsAccordion` and `NonOverlappingIntervalsAccordion` while keeping all new and edited UI modules within the 550-LOC hygiene ceiling.
- **Code Hygiene Ratchet (`13 → 8`) & `0.8.0` Version Sync (`scripts`):**
  - Graduated `RowAssignmentPlanner.java`, `ProfileApplier.java`, `ConstraintsAndHierarchyAccordions.tsx`, `SplitsAndIntervalsAccordions.tsx`, and `StateMachineRuleAccordion.tsx` out of `scripts/code-hygiene-baseline.json` (`13 → 8` entries, leaving `0` UI ratcheted files remaining) and synchronized all 16 release manifests to `0.8.0`.

## [0.7.0] - 2026-12-26

### Added & Changed
- **Fast CI & Build-Once Container Assembly (`Containerfile`, `.github/workflows/*.yml`):**
  - Extracted shared hardened `cli-base` and `server-base` runtime stages in `Containerfile` and added `cli-prebuilt` and `server-prebuilt` targets so PR container checks and `release.yml` multi-arch builds assemble directly from verified JARs without recompiling Java or Node under BuildKit or QEMU.
  - Enabled parallel Maven reactor builds (`-T 1C`), uploaded `sdg-runtime-jars` once per CI run, path-filtered PR full-Containerfile builds and `trivy-container` scans via exact PR `base...head` diffs, cached `sdg-e2e/node_modules` strictly by lockfile hash, and tightened server readiness polling to `0.5s` intervals.
- **Sub-50 ms Micro-Diff & Clickable Violation / FK-Lineage Debugger (`sdg-core`, `sdg-server`, `sdg-ui`):**
  - Added `POST /api/v1/projects/{project}/preview/micro` (`MicroPreviewRequest` / `MicroPreviewResult`) backed by `PreviewConfigCloner` (shallow subgraph copy of `focusTable` and its transitive FK ancestors with zero full-config YAML round-trips) and post-sink `PreviewViolationInspector` (evaluating `rowInvariants`, project `invariants`, and `assertions` over bounded raw typed rows in `BoundedPreviewSink` with zero branches added to `RowGenerationPipeline.generateSingleRow`).
  - Added `useMicroPreview` (250 ms debounce, `AbortController`) and `ColumnMicroDiffStrip` rendering a 5-row `Before → After` diff with changed-column highlighting and latency badges inside `ColumnInspectorPanel`.
  - Added `PreviewViolationBar` inside `LivePreviewDrawer` with interactive violation triggers that focus the offending table, mark failing cells (`aria-invalid="true"`), highlight matching Parent ↔ Child FK rows in `Parent → Child Flow`, and jump directly to the rule editor.
- **Server-Side Bounded Parquet Preview (`sdg-exporter-parquet`, `sdg-server`, `sdg-ui`):**
  - Added pure-JDK `ByteRangeSource` and `ParquetPreviewReader` in `sdg-exporter-parquet` plus `ArtifactStore.statArtifact` (including SigV4 `HEAD` in `S3ArtifactStore`), `RunArtifactAccessHelper`, and `GET /api/v1/runs/{runId}/parquet-preview?file=...&limit=100` (clamped `1..200`, validating `PAR1` header/footer magic bytes).
  - Enabled the `Inspect` action for `.parquet` artifacts in `RunDownloadsPanel` to display row count, row group count, compression codec, logical schema, and virtualized sample rows in `ArtifactPreviewModal`.
- **Zero-Dependency Virtualization & Calm Table Studio (`sdg-ui`):**
  - Added `useVirtualRows` (~75 LOC, zero external dependencies) and wired it into `TableScopePicker`, `RunQualityReport`, `RunQualityCopyMaskSection`, `ColumnLedgerTable`, `CopyMaskStep2PiiPolicy`, `ErRelationshipsTable`, and `PreviewDataTable` (preserving native `<table>` semantics, adding `aria-rowcount`/`aria-colcount`, 2D arrow-key roving cell focus, `Cmd/Ctrl+C` active-cell copy, and click-time CSV/JSON serialization).
  - Replaced always-visible empty table capability tabs in `TableAdvancedTabs` with a `+ Capability ▾` menu, retired `SamplePreviewCard.tsx`, deleted dead `RulePatternCatalog.tsx` and the dead `RuleWizardModal` `<Modal>` wrapper, and added a 1-click `Raw SpEL` toggle in `VisualConditionBuilder`.
- **Accessible ER `Graph | Table` View, Keyboard Navigation & Shard Plan Preview (`sdg-server`, `sdg-ui`):**
  - Added a `Graph | Table` view switcher in `ErToolbar` backed by `ErRelationshipsTable`, roving-tabindex keyboard navigation (`Arrows`, `E` to cycle incident FKs with `aria-live="polite"` announcements, `Enter` to inspect) in `useErCanvasState` / `ErDiagram`, and automatic schema super-node collapse when more than 150 tables are visible.
  - Added `POST /api/v1/projects/{project}/runs/plan-shards` (`ShardPlanHelper`) and `ShardPlanControlsBand` / lazy-loaded `ShardPlanPreviewModal` inside `RunLauncherCard` with a pure-SVG squarified Shard Balance Treemap, per-shard row/skew breakdown, and copyable Helm `shardedJob` YAML.
- **Coalesced SSE Progress, 32-Bin Histograms & JWKS Trust Summary (`sdg-core`, `sdg-server`, `sdg-ui`):**
  - Added `estimatedTargetRows`, `completedTables`, and `totalTables` to `RunRecord`, `RunStatusResponse`, and `RunEventBroadcaster`, paired with leading/trailing-edge `<= 4 Hz` throttling in `useRunStream` and a `120×24px` `rows/s` `<canvas>` sparkline in `RunDetailInspectorCard`.
  - Extended `ColumnFidelity` with 32-bin target/observed histogram density (`ColumnFidelityTrackers`) and `CategoricalFidelity` with top-12 category shares, rendered as pure-SVG charts (`FidelityHistogramPanel`) with data-table toggles alongside `TrustSummaryStrip` (exact raw-JSON key-sorted canonicalization in `canonicalJson.ts` and 1-click JWKS signature verification).
- **WCAG 2.2 AA Fixes & Code Hygiene Ratchet (`19 → 13`):**
  - Replaced remaining mouse-only `<Badge onClick>` and `<Table.Tr onClick>` interactions across studio, runs, rules, ER inspector, and admin portal components with semantic `<Button>` and `<UnstyledButton>` controls, and added an accessible P10/Median/P90 summary strip to `CurvePreviewChart`.
  - Graduated `CurvePreviewChart.tsx`, `StatisticalRangeEditor.tsx`, `RuleWizardModal.tsx`, `ColumnRulesEditor.tsx`, `ColumnGeneratorControls.tsx`, and `AdvancedStatsRulesEditors.tsx` out of `scripts/code-hygiene-baseline.json` (`19 → 13` entries), leaving zero ratcheted UI files outside the three `rules/*` accordions scheduled for `v0.8.0`.

## [0.6.0] - 2026-12-26

### Security
- **Attestation & Profile Import Trust Boundary (`R1.1`):**
  - Clamped untrusted HTTP client imports on `POST /api/v1/projects/{name}/profile/import` and `POST /api/v1/projects/{project}/profile/attestation` (`StatisticalProfile.clampUntrustedImport`) so client payloads can never retain or escalate to `SERVER_ENFORCED_ZCDP` or be co-signed with the server's signing key.
  - Added explicit `CLIENT_SELF_ATTESTED_ZCDP` classification handling in `ComplianceAttestationService.classifyProfileProtection` and unsigned (`"signed": false`) certificate/Markdown/HTML rendering for unverified or client-attested imports.
  - Added `ES256` (`EC` / `P-256` via `EcdsaP256KeySupport`) signing and verification dispatch alongside `EdDSA` (`OKP` / `Ed25519`), enforcing JWK `alg`/`kty`/`crv` binding to prevent algorithm confusion.
- **Multi-Replica Kubernetes JWKS Ring (`R1.2`):**
  - Added `sdg_crypto_keys` (`008-crypto-keys.yaml`, bringing the metadata schema to 17 tables) and `JdbcKeyProvider` coordinated via `sdg_dist_locks` and `SecretCipher` AES-256-GCM encryption so multi-replica deployments share a single active signing key and retired `verify-only` JWKS keys.
  - Fixed `LocalEd25519KeyProvider.persistPemBundle` and `parsePemBundle` to retain retired `verify-only` public keys across rotations and restarts and persist before mutating in-memory state.
- **Zero-PII Profiler DP Post-Processing & Laplace Cleanup (`R1.3`):**
  - Eliminated unnoised raw-sum moments inside `SERVER_ENFORCED_ZCDP` profiles for `CardinalityEstimate` (`mean`, `variance`, `dispersion` via CKS20 Discrete Gaussian histogram post-processing in `ZeroPiiJdbcProfiler`) and `TimeSeriesEstimate` (`meanDelta`, `shockStdDev` derived from `JointExpQuantiles` post-processing in `MultivariateDependencyEstimator`).
  - Moved `isotonicNonDecreasing` into `JointExpQuantiles` and removed `DifferentialPrivacy.java` and its public float64 Laplace methods.
- **Fail-Closed Copy & Mask PII Policy Gate & KeyProvider Attestations (`#50`):**
  - Added fail-closed Copy & Mask PII policy reporting (`POST /api/v1/projects/{project}/copy-mask/policy-report`), `KeyProvider` Ed25519/JWKS attestations, and the CKS20 zCDP privacy ledger.

### Added & Changed
- **Studio Surface Grammar, Compound ER-DAG Graph & Workbench Redesign (`#55`, `#59`, `#60`):**
  - Introduced the 5-primitive Studio Surface Grammar kit (`StudioDrawer`, unified Save/Undo/Diff bar, Day-0 onboarding, `RunLauncher` execution parity, and Copy & Mask PII Matrix).
  - Rebuilt Schema into a 2-tab ledger (`Project Scope` and `All Tables` returning full schema catalogs when scoped), unified Rules & Gates into a 3-tab workbench with an in-place 2-pane table rules drawer across `Schema`, `Graph`, and `Rules & Gates`, and upgraded Copy & Mask to a 2-tab workbench with a full-width launch bar.
  - Added compound ER-DAG graph layout with collapsible schema groups, star-hub portal pills, and Canvas2D edge rendering for large schemas, and refreshed user guide screenshots.
- **Schema `0.6`, Draft 2020-12 JSON Schema Sync, Datafaker Expansion & Bounded Preview Streaming (`#49`, `#51`, `#56`, `#57`):**
  - Modularized config validation, Copy & Mask orchestration, CLI, and studio views (`#49`).
  - Added `schemaVersion: "0.6"`, Draft 2020-12 `sdg-project.schema.json` sync, OpenAPI execution parity options (`workers`, `parquetCompression`, `parquetLogicalTypes`, `noManifest`), and the CLI benchmark regression gate (`#51`).
  - Expanded the Datafaker catalog to 95 providers and flattened Templates & Quality Gates UX (`#57`), and fixed bounded artifact preview streaming, media types, and GB size formatting (`#56`).
- **S3 `N+1` Elimination & HTTP `Range` Artifact Previews (`R1.4`):**
  - Added `exported_files_json` (`009-runs-exported-files.yaml`) to `sdg_runs` and dialect-portable `JdbcRunStore` pagination (`findPage`, `countRuns`, `countRunsByWorkspace`) with RBAC-aware cursor pagination (`GenerationJobService.listRunsPage`) so run listings fire zero S3 `ListObjectsV2` calls.
  - Added `ArtifactStore.openArtifactRange` and HTTP `Range: bytes=0-N` reads in `S3ArtifactStore` for bounded `?maxBytes=` artifact previews.
- **Dependency Updates (`#52`, `#53`, `#54`):**
  - Bumped TypeScript in `sdg-sdk-ts` (`5.9.3 -> 7.1.2`), UI dependencies, and Maven minor/patch dependencies.
- **Code Hygiene Ratchet & Version Sync Guard:**
  - Graduated `TableCopulaRuntime.java` (extracted `TableCopulaMetadataHelper.java`) and `ruleOverviewSummaries.ts` (extracted `ruleOverviewSummaryHelpers.ts`), ratcheting `scripts/code-hygiene-baseline.json` from `21` to `19` entries.
  - Added zero-dependency `scripts/check-version-sync.mjs` and unit tests wired into `ci.yml` and `release.yml` to enforce lockstep versions across all 16 release manifests.

## [0.5.0] - 2026-12-24

### Added
- **Zero-Avro Direct Apache Parquet Writer & Streaming Exporters (`sdg-exporter-parquet`, `sdg-exporters`):**
  - Replaced `AvroParquetWriter` with a direct zero-Avro `GeneratedRowWriteSupport` + pure-Java `PureJavaCodecFactory` (`UNCOMPRESSED`, `SNAPPY`, `GZIP`, `ZSTD` via JDK + `aircompressor`, zero Avro/Jackson 2/`commons-compress` runtime bloat) and added `--parquet-compression` and `--parquet-logical-types` (native `DECIMAL`/`DATE`/`TIME`/`TIMESTAMP` logical types for Snowflake, BigQuery, DuckDB, and Spark).
  - Added `DeferredUpdateBatcher` + `RowSink.flush()` for batched cyclic-FK deferred updates (4.75× faster live PostgreSQL 19 `PG_COPY` loads with 0 FK errors), reused Jackson 3 NDJSON `JsonGenerator` and CSV row buffers, raised SnakeYAML code-point limit to 64 MB for 3,000–10,000-table configs, added `--no-manifest` for high-volume bulk loads, and registered GraalVM `PGConnection` reflection config.
- **Zero-Allocation Core Pipeline & C2 Mechanical Sympathy (`sdg-core`):**
  - Added `TableColumnLayout`, `IndexedRow`, `FrozenIndexedRow`, `CompiledColumnPlan`, `ColumnPlanCompiler`, `TableExecutionContext`, ordinal-indexed `FastSpelCompiler`, and cached `TableId` (with Jackson 3 `@JsonCreator`/`@JsonProperty` parity), slashing 3,000-table / 5.63M-row `-Xmx512m` runtime from `80.1 s` to `10.4 s` (`541,556 rows/s`, −41% heap).
- **Multi-Core Component Parallelism, `VirtualSequencePool` & 10K-Table / 100M-Row Scale (`sdg-core`, `sdg-cli`):**
  - Added `--workers` (`ComponentParallelExecutor`) for deterministic parallel execution of disjoint schema components (verified bit-for-bit SHA-256 identical between 1 and 4 workers), O(1)-memory `VirtualSequencePool` for monotonic PK sequences, and streaming `RowAssignmentStream` — scaling to **10,000 tables / 666 broken cycles / 10.71M rows in `8.83 s` (`1,213,288 rows/s`, 356 MB heap)** and **100,000,000 relational rows in `72.87 s` (`1,372,232 rows/s`) within `-Xmx512m`**.
- **Stateless Horizontal Sharding & Kubernetes `batch/v1` Indexed Job (`ShardPlanner`, Helm Chart):**
  - Added zero-coordinator horizontal sharding (`COMPONENT` LPT bin-packing, `FACT_RANGE` striped slicing, `ROOT_RANGE` modular-stride partitioning, and two-phase `REPLICATED`/`SHARDED` modes) via `--shard-index` (auto-reading `JOB_COMPLETION_INDEX`), `--shard-count`, `--shard-mode`, `--shard-root`, and `--shard-phase`, plus an opt-in `shardedJob` Kubernetes `Indexed` Job template (`charts/sdg-studio/templates/sharded-job.yaml`).
- **3,000-Table Enterprise Chaos Benchmark Harness (`sdg-core`, `sdg-cli`):**
  - Added reproducible multi-thousand-table chaos benchmark suite (700 invariants, cyclic FKs, multi-dialect stress) and O(1)-per-pod planning optimizations (`docs/BENCHMARKS.md`).
- **OpenSSF Best Practices Passing Badge:** Earned and published the OpenSSF Best Practices Passing badge (`bestpractices.dev/projects/18615`).

### Fixed & Changed
- **Multi-Database Dialect, Scoping, View & UI Run Hardening:** Hardened DB2 LUW, SQL Server, Oracle, PostgreSQL, and MySQL dialect edge cases, project table scoping, SQL view synthesis, and UI run execution flows (`#41`).
- **Toolchain & Supply-Chain Upgrades:** Upgraded Vite 8, Vitest 5, Biome 2.6, TypeScript 7.1, `@xyflow/react` 13.1, and migrated SBOM attestation to `actions/attest`.

## [0.4.0] - 2026-12-22

### Added
- **Unified Live Data Preview (`Tabs` & `Parent → Child Flow` + Run Slice Support):**
  - Extended `InMemoryPreviewRunner` and `POST /api/v1/projects/{project}/preview/live` (OpenAPI 3.1 + generated TypeScript types) with optional `subsetTables` and `includeChildTables` parameters so Run **Custom Slices** preview in exact topological insert order alongside unsaved drafts.
  - Added a **`Tabs` | `Parent → Child Flow`** layout switcher (remembering the user's preferred layout) to `LivePreviewDrawer` and consolidated onto a single context-aware top-bar **Live Preview** button (automatically inheriting the active **Column Rules** focus table or **Runs** seed + **Custom Slice**, while retiring `ConnectedGraphPreviewModal` and duplicate section preview buttons).
- **Enterprise-Scale 3,000-Table Schema Explorer & Dual-Pane Bulk Scope Manager:**
  - Replaced the 2-tab Schema explorer with dedicated **`Project Scope`**, **`All Tables`** (paginated `15 / 25 / 50 / 100` per page, auto-switching to `List` view above 24 tables), and **`Logical & Cross-DB Mappings`** tabs, adding schema filtering, wildcard search (`BILLING.*`), inline **`+ Scope` / `✓ In Scope`** buttons on every row and card, bulk row checkboxes, and an $O(N + M)$ `resolveProjectScope` optimization.
  - Replaced the flat `<MultiSelect>` scope dropdown with a lazy-loaded **Dual-Pane Catalog & Bulk Paste Scope Manager** (`ProjectScopeModal`) featuring paginated 50/page catalog browsing, wildcard/schema/data-source filters, live **Auto FK Parent** resolution, and bulk-paste matching.
- **2-Mode SQL View Synthesis Modal (`Paste SQL Definition` vs `Import View from Live DB`):**
  - Separated `ViewSynthesisModal` into an explicit 2-mode input switcher so Live DB mode hides the empty SQL textarea until a view is fetched and chosen from a searchable, scrollable view catalog with Data Source presets and an optional **Edit SQL manually** transition.
- **High-Contrast Project Page Headers (`ProjectNamePill`):**
  - Replaced plain em-dash headers on **Settings & Access**, **Generate Data**, and **Copy & Mask Migration** with a shared accessible indigo-tinted monospace **Project Name Pill** (`> 11:1` Light & Dark contrast), graduating both `AdminProjectsTab.tsx` and `RunPanel.tsx` out of the code-hygiene ratchet (`34 → 32` ratcheted files).

### Fixed
- **Project Settings & Admin Portal Audit Log Clipping and Pagination Stability:**
  - Fixed the clipped unscrollable `<ScrollArea mah={420}>` bug in **Settings → Audit Log** (`ProjectAuditTab`), expanding fetch capacity to 500 events and adding search, category filtering, anchored pagination (`10 / 15 / 25 / 50`), and a click-to-inspect **Audit Event Details** modal.
  - Stabilized all paginated **Admin Portal** tables (`Global Audit Log`, `All Projects`, `Teams & Groups`, `Users & App Admins`) with `table-layout: fixed`, sticky headers, single-line ellipsis truncation keeping full text in the DOM, anchored pagination footers with selectable page sizes (`15 / 25 / 50`), and accessible `aria-label` pagination controls (resolving axe-core WCAG 2.2 AA findings).
- **Containerfile Local SpotBugs Build:** Added missing `COPY spotbugs-exclude.xml ./` to the `java-builder` stage of `Containerfile` so local `podman build` / `podman compose up --build` executes SpotBugs cleanly without `--build-arg SKIP_CONTAINER_TESTS=true`.

## [0.3.0] - 2026-12-22

### Added
- **Live 25-Row In-Memory Preview (`InMemoryPreviewRunner` & `LivePreviewDrawer`):**
  - Added bounded, cooperative-timeout (`<= 5s`) in-memory synthetic preview engine (`POST /api/v1/projects/{project}/preview/live`) that previews unsaved draft edits, focuses on a single table + FK parent closure or all project tables, safely synthesizes placeholder keys for `EXISTING_DB` tables without hitting external databases, and reports rule highlights, assertions, and invariant violations.
  - Added lazy-loaded dockable bottom/right **Live Preview Drawer** accessible from the header, table studio breadcrumb bar, and Command Palette with sticky keyboard-accessible headers, seed shuffle, 10/25/50 row counts, debounced auto-refresh, and Copy JSON/CSV.
- **Target Schema DDL Provisioning (`DialectDdlGenerator` & `TargetSchemaProvisioner`):**
  - Added pure multi-dialect DDL generator covering all 7 `DialectType`s (`POSTGRESQL`, `MYSQL`, `SQL_SERVER`, `ORACLE`, `DB2_LUW`, `DB2_ZOS`, `GENERIC`) and all 15 `LogicalType`s with identifier quoting, deferred `ALTER TABLE ... ADD CONSTRAINT ... FOREIGN KEY` support, and reverse-DAG drops.
  - Added read-only `plan` (`POST /api/v1/projects/{project}/target-schema/plan`) and guarded `apply` (`POST /api/v1/projects/{project}/target-schema/apply`) supporting safe additive `CREATE_MISSING` (default — creates missing schemas/tables, warns on column drift, never drops/alters existing tables) plus opt-in destructive `CLEAN_RECREATE` (RBAC-restricted to `EDITOR+`, requiring explicit confirmation checkbox + typed target database token + protected-host guard + `SCHEMA_PROVISIONED` audit logging).
  - Integrated **Target Schema Provisioning Modal** directly into Direct DB (JDBC) runs (including opt-in `provisionMissingTables` auto-create with deferred FKs in `GenerationOrchestrator`) and Copy & Mask Step 3 Dry-Run, verified against real PostgreSQL 17 and MySQL 8.4 Testcontainers (`TargetProvisionAndViewSynthesisIT`).
- **SQL View-Driven Data Synthesis (`SqlViewAnalyzer`, `ViewConstraintCompiler`, & `ViewSynthesisModal`):**
  - Added JSqlParser 5.4 AST analyzer supporting `CREATE [OR REPLACE] [MATERIALIZED] VIEW ... AS SELECT ...`, bare `SELECT`, non-recursive `WITH` CTEs, `INNER`/`LEFT`/`RIGHT`/`FULL` joins, anti-join detection (`LEFT JOIN ... WHERE child.col IS NULL`), `WHERE` filters (`=`, `!=`, `IN`, `NOT IN`, comparisons, `BETWEEN`, `IS [NOT] NULL`, `LIKE`, relative dates, cross-column invariants, collapsed `OR`), and `GROUP BY`/`HAVING COUNT`/`SUM` with explicit `ENFORCED` / `APPROXIMATED` / `UNSUPPORTED_MANUAL` diagnostics.
  - Compiles transparent overlays via `POST /api/v1/projects/{project}/views/analyze` (plus read-only live DB view listing at `/views/introspect-live`) with **Apply to Project Rules** or **Save as Named Scenario** (preserving base rules) and live projected view output simulation, verified in real H2, PostgreSQL 17, and MySQL 8.4 SQL execution tests.
- **Code Hygiene CI Ratchet:** Added zero-dependency `scripts/check-code-hygiene.mjs` + `scripts/code-hygiene-baseline.json` (with monotonic `--tighten` mode and 6 unit tests) enforcing a 550-LOC ceiling on new source files, locking existing large files against growth, and enforcing scoped, commented `<Match>` blocks in `spotbugs-exclude.xml`.

## [0.2.3] - 2026-12-21

### Security
- **Tomcat Critical CVE Fix (Spring Boot `4.2.1`):** Upgraded `spring-boot-starter-parent` from `4.2.0` to `4.2.1` (bringing `org.apache.tomcat.embed:tomcat-embed-core:11.0.30`), resolving Dependabot critical alert `#7`.
- **CodeQL Remediation (4 Alerts Resolved):**
  - Enabled SPA Cookie CSRF protection (`CookieCsrfTokenRepository` + `CsrfTokenRequestAttributeHandler`) across all authentication modes (`none`, `dev`, and `oidc`), eliminating `.csrf(AbstractHttpConfigurer::disable)` in `SecurityConfig` while keeping stateless API-key/Bearer and cookie-less local CLI requests working seamlessly.
  - Removed the user-controlled prefix bypass condition before `securityRepo.authenticateApiToken(...)` in `ApiTokenAuthenticationFilter`.
  - Removed all credential/pointer persistence derived from `.password` in `sdg-ui/src/components/runs/runTargetStorage.ts` so run target passwords and secret references live strictly in React component memory.
- **Trivy Helm IaC Hardening (4 Alerts Resolved):** Added explicit `namespace: {{ .Release.Namespace }}` across Helm chart templates (`KSV-0110`) and scoped `.trivyignore.yaml` for verified non-secret ConfigMap keys and official `ghcr.io` image references (`0` Trivy misconfigurations).
- **Tightened SpotBugs Static Analysis:** Removed global suppressions for `NP_NULL_ON_SOME_PATH_FROM_RETURN_VALUE`, `DE_MIGHT_IGNORE`, and `REC_CATCH_EXCEPTION` from `spotbugs-exclude.xml` and resolved all 52 findings directly in code across all 6 Maven modules (`0` SpotBugs findings).

### Added & Changed
- **Higher Backend & Top-Level UI Test Coverage:** Added focused behavior tests for `GlobalExceptionHandler` (`97.2%` branch), `ProfilerController` (`95.8%` branch), `SubsetAndFpeController` (`93.5%` branch), and `SecurityConfig` SPA CSRF + `ApiTokenAuthenticationFilter` (`100%` branch), lifting `sdg-server` branch coverage to **`70.75%`** (line **`92.70%`**) and ratcheting `sdg-server/pom.xml` branch floor from `0.62` → `0.68`; expanded `AppWorkspace.test.tsx` covering routing, RBAC banners, modals, theme toggle, Admin Portal, and Command Palette.
- **Live GitHub Pages Documentation & Release Actions:** Added SHA-pinned `actions/configure-pages`, `actions/upload-pages-artifact`, and `actions/deploy-pages` to `.github/workflows/docs.yml` publishing the MkDocs Material site to https://cosmicbluedot.github.io/sdg-studio/, and updated `release.yml` attestation/release actions (`attest-build-provenance v4.2.2`, `attest-sbom v4.1.0`, `action-gh-release v3.0.6`).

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

Initial open-source SemVer baseline of **SDG Studio** (Apache License 2.0) — a container-first, constraint-aware synthetic data generator, Copy & Mask engine, and test-data vending platform for enterprise relational databases.

### Added

#### Core Relational Generation Engine & Multi-Database Dialects
- **Pluggable Dialect SPI** with first-class support for **IBM DB2 z/OS**, **IBM DB2 LUW**, **Microsoft SQL Server**, **PostgreSQL**, **MySQL**, and **Oracle** (including DB2 z/OS tablespaces, `CCSID EBCDIC`, `GENERATED ALWAYS AS IDENTITY`, `SYSTEM_TIME` temporal columns, and SQL Server `PERSISTED` computed columns).
- **DDL & Live JDBC Schema Introspection** with topological dependency planning, circular FK deferred updates, parallel DAG wave execution, columnar parent-row pools, selective parent-column projection, and automatic pool eviction.
- **Multi-Format Exporters & Native Bulk Loaders:** Direct JDBC (`APPEND` and `CLEAN_AND_LOAD` with chunked commits and live identity capture), **PostgreSQL `COPY FROM STDIN`**, tuned JDBC batch, server-gated in-memory MySQL `LOAD DATA LOCAL INFILE`, offline native bulk-loader scripts, atomic dialect-wrapped SQL scripts (`BEGIN`/`START TRANSACTION`/`BEGIN TRANSACTION` paired 1-to-1 with `COMMIT`), CSV (FastCSV), JSON, NDJSON, and pure Java 25 NIO **Apache Parquet**.
- **Table Modes:** `GENERATE`, `SKIP`, `EXISTING_DB` (real lookup key reuse), and `SEED_FILE` (CSV reference tables).

#### Cross-Table Business Invariants & 3-Layer Column Rule Engine
- **15 Typed Column Generators:** `AUTO`, `PATTERN`, `REGEX`, `SEQUENCE`, `STRING`, `CODE_SET`, `RANGE`, `RELATIVE_DATE`, `LEGACY_DATE`, `PAYLOAD` (JSON/XML templates), `FAKER` (Datafaker 3), multi-branch `CONDITIONAL` (`cases[]`), `WEIGHTED_MIX` (`variants[]`), sandboxed SpEL `COMPUTED`, and `CONSTANT`, plus reusable column templates, correlated column groups, named QA personas, and edge-case boundary injection.
- **12 Constructive Cross-Table Business Rules (`O(N)` / `O(N log k)`):** `parentCardinalityRules`, `lifecycleChain`, `stateMachine`, `scopedForeignKeys`, `nonOverlappingRanges`, `siblingSplits`, `exclusiveGroups`, `logicalUniqueKeys`, `rowInvariants`, `selfRefHierarchy`, cascading `parentRollups`, regulatory check-digit IDs (IBAN mod-97, NPI, VIN, CUSIP, ISIN, Luhn, ABA, SSN), and declarative `invariants` verified in `QualityReport`.

#### Statistical Modeling, Zero-PII Profiling & Copy & Mask
- **Univariate & Multivariate Statistical Modeling:** Parametric & empirical quantiles, zero-inflated distributions, Gaussian and Student-*t* copulas (with nearest-PSD repair), seasonal date weights, lag-1 AR(1) time-series drift, conditional categorical dependencies, what-if sliders, and live Statistical Fidelity telemetry.
- **Air-Gapped Zero-PII Profiler:** Extracts distribution profiles (`profile.json`) from live databases or CSVs with zero raw rows, optional differential privacy (ε), and *k*-anonymity bucket suppression.
- **Copy & Mask, Smart Subsetting & Surgical Rollback:** Read-only source enforcement, keyed `HMAC-SHA256` & bijective FPE deterministic PII masking, anchor-based relational subsetting (`PERCENT`, `ROW_COUNT`, or `SqlSafetyGuard`-sanitized `WHERE` with upward/downward closure), pre-flight dry-run preview strip, automated zero-PII-leak migration audits, Production Host Guard, Source == Target overwrite protection, and gzipped primary-key rollback manifests (`*.manifest.jsonl.gz`).

#### Platform API v1, Data Vending, Durable Webhooks & Official Tooling
- **Unified Platform API v1** (`/api/v1/projects/**` and `/api/v1/runs/**`, **74 paths / 85 operations / 37 typed schemas**) with OpenAPI 3.1 (`/api/v1/openapi.json`), air-gap-safe zero-JS API Explorer (`/api/v1/docs`), auto-synced TypeScript client types, RFC 9457 `ProblemDetail` (`422` redacted validation errors), cursor pagination, persistent `Idempotency-Key`, token-bucket rate limiting, and cooperative cross-replica run cancellation.
- **Test Data Vending & TTL-Leased Pools:** Stateless vending plus pre-warmed scenario pools with atomic `SELECT ... FOR UPDATE SKIP LOCKED` / optimistic CAS checkout, lease renewal, release, and automatic expiry rollback sweeps coordinated via `sdg_dist_locks`.
- **Durable Outbound HMAC-SHA256 Webhooks:** Liquibase-backed delivery outbox (`sdg_webhook_deliveries`, changelog `007`) with CAS visibility leases, restart-safe exponential-backoff retries, delivery log inspection (`GET .../webhooks/{webhookId}/deliveries`), SSRF validation (`HttpClient.Redirect.NEVER`), and **AES-256-GCM envelope encryption at rest** (`SDG_ENCRYPTION_KEY`).
- **PII Compliance Attestations:** Signed SHA-256 / HMAC-SHA256 (`SDG_MASK_SECRET`) certificates in JSON, Markdown, and print-friendly HTML.
- **Official Clients & Tooling:** Zero-dependency TypeScript SDK (`@sdg-studio/sdk`), Python SDK (`sdg-studio-client`), Spring Boot 4 Starter (`@SdgSeed` / `@SdgVend`), and IDE JSON Schema (`sdg-project.schema.json`).

#### Enterprise Auth, Storage, Secrets, Web Studio & Operations
- **Enterprise OIDC BFF SSO & RBAC:** Server-side OIDC termination (Entra ID, Keycloak, Okta, Google Workspace) with zero browser-exposed OIDC tokens, RP-initiated logout, scoped CI/CD PATs (`sdg_pat_*`), internal DB teams (`sdg_teams`), 12-permission RBAC, and PII Separation of Duties.
- **DBA-Governed Metadata Database & S3 Artifacts:** 16 ANSI-portable tables across 7 Liquibase changelogs (`PostgreSQL`, `SQL Server`, `DB2`, `Oracle`, `MySQL`, `H2`) with offline SQL export (`--export-meta-ddl`), zero-DDL `SDG_META_DB_MIGRATION_MODE=validate`, pure-Java AWS SigV4 S3 artifact backend, server-side named secret references (`env:`, `file:`, `vault:` with K8s JWT auth, `aws-sm:`), and cross-replica SSE (PostgreSQL `LISTEN/NOTIFY` + Redis/Valkey RESP2 Pub/Sub).
- **Visual Web Studio & Brand System:** React 19 + Mantine 8 + CodeMirror 6 + React Flow SPA with Schema Hub, Rules Hub, live Test & Preview Rows, interactive ER Diagram, Copy & Mask studio, Platform Admin Portal, pure-SVG Topological `S`-Graph emblem (`BrandMark`), Light & Dark themes, and enforced bundle budgets (`<= 40 kB` entry / `<= 260 kB` eager gzip).
- **CLI, GraalVM Native Image, Helm Chart & GitHub Action:** Picocli CLI (`sdg`), GraalVM 25 native binaries (`16 ms` cold start), hardened non-root `USER 10001` / `readOnlyRootFilesystem: true` Kubernetes Helm chart (`charts/sdg-studio`), composite GitHub Action (`action.yml`), and reproducible benchmark harness (`sdg benchmark`).

### Security & Quality Hardening
- **SQL Script & Identifier Escaping:** Dialect-exact string literal escaping (including MySQL `\\`, `''`, `\0`, CR/LF, `\Z` and ANSI/PG NUL stripping) and embedded identifier delimiter escaping (`"`, `` ` ``, `]`).
- **Secure-by-Default Binding & Startup Guard:** Bare-metal `server.address` defaults to `127.0.0.1`; `SecurityStartupGuard` refuses unauthenticated (`none`/`dev`) non-loopback startup unless `SDG_ALLOW_INSECURE=true`; `SDG_ALLOW_DRIVER_UPLOAD` defaults to `false` in every auth mode; all `compose.yaml` ports bind to `127.0.0.1`.
- **Sandboxed SpEL, SQL & Vault Guards:** Bounded 1,024-entry SpEL compilation cache inside `SimpleEvaluationContext.forReadOnlyDataBinding()`; `SqlSafetyGuard` blocks `\'`, `$$`, `#`, and `SELECT` subqueries; `SecretReferenceResolver` confines `file:` via `toRealPath()`, allowlists `env:` prefixes, and rejects encoded traversal/query tokens in Vault paths.
- **Static Analysis, Coverage & Supply-Chain Gates:** `maven-enforcer-plugin`, `spotbugs-maven-plugin`, script-only Maven Wrapper (`./mvnw`), ArchUnit bytecode boundary rules, per-module & per-package JaCoCo Line+Branch gates, optional PITest mutation profile (`-Pmutation`), strict Biome & TypeScript checks, full-UI Vitest coverage, least-privilege SHA-pinned GitHub Actions, Trivy `CRITICAL` image gates, CodeQL SAST, CycloneDX SBOMs, and keyless Sigstore provenance & SBOM attestations.

[Unreleased]: https://github.com/cosmicbluedot/sdg-studio/compare/v0.11.0...HEAD
[0.11.0]: https://github.com/cosmicbluedot/sdg-studio/compare/v0.10.0...v0.11.0
[0.10.0]: https://github.com/cosmicbluedot/sdg-studio/compare/v0.9.0...v0.10.0
[0.9.0]: https://github.com/cosmicbluedot/sdg-studio/compare/v0.8.0...v0.9.0
[0.8.0]: https://github.com/cosmicbluedot/sdg-studio/compare/v0.7.0...v0.8.0
[0.7.0]: https://github.com/cosmicbluedot/sdg-studio/compare/v0.6.0...v0.7.0
[0.6.0]: https://github.com/cosmicbluedot/sdg-studio/compare/v0.5.0...v0.6.0
[0.5.0]: https://github.com/cosmicbluedot/sdg-studio/compare/v0.4.0...v0.5.0
[0.4.0]: https://github.com/cosmicbluedot/sdg-studio/compare/v0.3.0...v0.4.0
[0.3.0]: https://github.com/cosmicbluedot/sdg-studio/compare/v0.2.3...v0.3.0
[0.2.3]: https://github.com/cosmicbluedot/sdg-studio/compare/v0.2.2...v0.2.3
[0.2.2]: https://github.com/cosmicbluedot/sdg-studio/compare/v0.2.1...v0.2.2
[0.2.1]: https://github.com/cosmicbluedot/sdg-studio/compare/v0.2.0...v0.2.1
[0.2.0]: https://github.com/cosmicbluedot/sdg-studio/compare/v0.1.0...v0.2.0
[0.1.0]: https://github.com/cosmicbluedot/sdg-studio/releases/tag/v0.1.0
