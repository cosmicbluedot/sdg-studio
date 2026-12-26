package dev.sdg.server.compliance;

import dev.sdg.core.config.FpeColumnConfig;
import dev.sdg.core.config.MaskingConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.SubsetConfig;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.DataMasker;
import dev.sdg.core.generator.QualityReport;
import dev.sdg.core.profiler.StatisticalProfile;
import dev.sdg.core.security.LocalEd25519KeyProvider;
import dev.sdg.core.stats.ZcdpBudgetLedger;
import dev.sdg.exporters.ExportFormat;
import dev.sdg.server.ApiDtos;
import dev.sdg.server.DriverManagementService;
import dev.sdg.server.GenerationJobService;
import dev.sdg.server.LiveDatabaseService;
import dev.sdg.server.SdgProperties;
import dev.sdg.server.WorkspaceService;
import dev.sdg.server.jobs.CopyMaskOrchestrator;
import dev.sdg.server.jobs.GenerationOrchestrator;
import dev.sdg.server.jobs.RunEventBroadcaster;
import dev.sdg.server.security.AuthorizationService;
import dev.sdg.server.security.InMemorySecurityRepository;
import dev.sdg.server.security.ServerSecretService;
import dev.sdg.server.storage.ContentHashing;
import dev.sdg.server.storage.FilesystemArtifactStore;
import dev.sdg.server.storage.FilesystemIdempotencyStore;
import dev.sdg.server.storage.FilesystemRunStore;
import dev.sdg.server.storage.FilesystemWorkspaceStore;
import dev.sdg.server.storage.LoggingAuditStore;
import dev.sdg.server.storage.RunRecord;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ApplicationEventPublisher;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ComplianceAttestationServiceTest {

    @TempDir
    Path tempDir;

    private final JsonMapper canonicalMapper = JsonMapper.builder()
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
            .build();

    private SdgProperties props;
    private FilesystemWorkspaceStore wsStore;
    private FilesystemArtifactStore artifactStore;
    private FilesystemRunStore runStore;
    private LoggingAuditStore auditStore;
    private InMemorySecurityRepository secRepo;
    private AuthorizationService authz;
    private ServerSecretService secrets;
    private LiveDatabaseService liveDb;
    private DriverManagementService driverMgmt;
    private ApplicationEventPublisher eventPublisher;
    private WorkspaceService workspaceService;
    private RunEventBroadcaster broadcaster;
    private GenerationOrchestrator generationOrchestrator;
    private CopyMaskOrchestrator copyMaskOrchestrator;
    private FilesystemIdempotencyStore idempotencyStore;
    private GenerationJobService jobService;
    private LocalEd25519KeyProvider keyProvider;
    private ComplianceAttestationService attestationService;

    @BeforeEach
    void setUp() throws Exception {
        props = new SdgProperties("SDG Studio", tempDir.resolve("workspaces").toString(),
                tempDir.resolve("drivers").toString(), tempDir.resolve("output").toString(),
                tempDir.resolve("runs").toString(), tempDir.resolve("examples").toString(),
                true, true, false, true, List.of(), 4, 120, "filesystem",
                null, new SdgProperties.AuthProperties("none", null), null);
        wsStore = new FilesystemWorkspaceStore(props);
        artifactStore = new FilesystemArtifactStore(props);
        runStore = new FilesystemRunStore(artifactStore);
        auditStore = new LoggingAuditStore();
        secRepo = new InMemorySecurityRepository();
        authz = new AuthorizationService(props, secRepo, auditStore);
        secrets = new ServerSecretService(props);
        liveDb = new LiveDatabaseService(secrets);
        driverMgmt = new DriverManagementService(props);
        eventPublisher = event -> {};

        workspaceService = new WorkspaceService(
                props, wsStore, auditStore, secRepo, authz, liveDb, driverMgmt, eventPublisher);
        broadcaster = new RunEventBroadcaster(null, runStore, eventPublisher, props, secrets);
        generationOrchestrator = new GenerationOrchestrator(workspaceService, runStore, broadcaster, props, secrets);
        copyMaskOrchestrator = new CopyMaskOrchestrator(workspaceService, runStore, broadcaster, props, secrets);
        idempotencyStore = new FilesystemIdempotencyStore(artifactStore);
        jobService = new GenerationJobService(
                workspaceService, runStore, auditStore, idempotencyStore, authz,
                broadcaster, generationOrchestrator, copyMaskOrchestrator, props, new SimpleMeterRegistry());
        keyProvider = LocalEd25519KeyProvider.ephemeral();
        attestationService = new ComplianceAttestationService(jobService, workspaceService, keyProvider);

        workspaceService.createWorkspace(
                new ApiDtos.CreateWorkspaceRequest("compliance-proj", DialectType.POSTGRESQL, 42L, 10));
    }

    @AfterEach
    void tearDown() {
        if (broadcaster != null) broadcaster.shutdown();
    }

    @Test
    @SuppressWarnings("unchecked")
    void buildsAndRendersSyntheticGenerationRunAttestation() throws Exception {
        Instant started = Instant.parse("2026-06-01T10:00:00Z");
        Instant finished = Instant.parse("2026-06-01T10:00:05Z");
        RunRecord record = new RunRecord("run-synth-01", "compliance-proj",
                List.of(ExportFormat.SQL, ExportFormat.CSV),
                runStore.allocateOutputDir("compliance-proj", "run-synth-01"), started);
        record.setTriggeredBy("qa-pipeline");
        record.setStatus("COMPLETED");
        record.setFinishedAt(finished);
        record.rowsEmitted().set(250L);
        record.setQualityReport(new QualityReport(
                "compliance-proj", 12345L, started, 5000L, 250L, 50.0, true, List.of(),
                List.of(new QualityReport.AssertionResult("min-rows", "users", true, "250 >= 10")), true));
        runStore.register(record);

        Map<String, Object> cert = attestationService.buildRunAttestation("run-synth-01");

        assertThat(cert.get("attestationId")).isEqualTo("att_run_run-synth-01");
        assertThat(cert.get("schemaVersion")).isEqualTo(2);
        assertThat(cert.get("kind")).isEqualTo("RUN_EXECUTION");
        assertThat(cert.get("protectionClassification"))
                .isEqualTo(ComplianceAttestationService.CLASSIFICATION_SYNTHETIC_GENERATED);
        assertThat(cert.get("project")).isEqualTo("compliance-proj");
        assertThat(cert.get("runId")).isEqualTo("run-synth-01");
        assertThat(cert.get("status")).isEqualTo("COMPLETED");
        assertThat(cert.get("triggeredBy")).isEqualTo("qa-pipeline");
        assertThat(cert.get("startedAt")).isEqualTo(started.toString());
        assertThat(cert.get("finishedAt")).isEqualTo(finished.toString());
        assertThat((List<String>) cert.get("formats")).containsExactly("SQL", "CSV");
        assertThat(cert.get("rowsEmitted")).isEqualTo(250L);
        assertThat(cert.get("seed")).isEqualTo(12345L);
        assertThat(cert.get("durationMs")).isEqualTo(5000L);
        assertThat(cert.get("allAssertionsPassed")).isEqualTo(true);
        assertThat(cert.get("assertionCount")).isEqualTo(1);
        assertThat(cert.get("piiLeakChecksFailed")).isEqualTo(0L);
        assertThat((List<?>) cert.get("maskedColumns")).isEmpty();
        assertThat((List<?>) cert.get("configuredMaskingPolicies")).isEmpty();
        verifyCanonicalIntegrityAndSignature(cert);

        String md = attestationService.toMarkdown(cert);
        assertThat(md)
                .contains("# SDG Studio PII Compliance Attestation", "`att_run_run-synth-01`", "`run-synth-01`",
                        "`SYNTHETIC_GENERATED`", "`12345`", "All Quality Assertions Passed:** `true`",
                        "PII Leak Checks Failed:** `0`", "## Integrity Verification",
                        "Algorithm:** `EdDSA`", "JWKS Path:** `/.well-known/jwks.json`")
                .doesNotContain("Total Values Masked", "## Privacy Safeguards", "## Configured Masking / FPE Policies");

        String html = attestationService.toHtml(cert);
        assertThat(html)
                .contains("<!doctype html>", "PII Compliance Attestation Certificate", "run-synth-01",
                        "SYNTHETIC_GENERATED", "12345", "Assertions Passed", "Integrity (EdDSA)", "SHA-256: ")
                .doesNotContain("Values Masked");
    }

    @Test
    @SuppressWarnings("unchecked")
    void buildsAndRendersCopyMaskRunAttestationWithFpePoliciesAndZeroSecrets() throws Exception {
        ProjectConfig cfg = workspaceService.getConfig("compliance-proj");
        MaskingConfig masking = new MaskingConfig();
        masking.setFkMode(MaskingConfig.FkHandlingMode.FK_COHERENT);

        Map<String, Map<String, DataMasker.MaskStrategy>> tableMasks = new LinkedHashMap<>();
        Map<String, DataMasker.MaskStrategy> customerCols = new LinkedHashMap<>();
        customerCols.put("email", DataMasker.MaskStrategy.EMAIL);
        customerCols.put("ssn", DataMasker.MaskStrategy.FPE_SSN);
        tableMasks.put("customers", customerCols);
        tableMasks.put("payments", Map.of("card_number", DataMasker.MaskStrategy.FPE_CREDIT_CARD));
        masking.setTables(tableMasks);

        Map<String, Map<String, FpeColumnConfig>> fpeOpts = new LinkedHashMap<>();
        fpeOpts.put("customers", Map.of("ssn", new FpeColumnConfig()));
        fpeOpts.put("payments", Map.of("card_number", FpeColumnConfig.of("card-bin-domain", 6, 4)));
        masking.setFpeOptions(fpeOpts);

        SubsetConfig subset = new SubsetConfig();
        subset.setEnabled(true);
        subset.setAnchorTable("customers");
        subset.setMode(SubsetConfig.SampleMode.PERCENT);
        subset.setPercent(25.0);
        masking.setSubset(subset);
        cfg.setMasking(masking);
        workspaceService.saveConfig("compliance-proj", cfg);

        Instant started = Instant.parse("2026-06-02T09:00:00Z");
        RunRecord record = new RunRecord("mask-run-01", "compliance-proj", List.of(ExportFormat.JDBC),
                runStore.allocateOutputDir("compliance-proj", "mask-run-01"), started);
        record.setTriggeredBy("release-engineer@corp.local");
        record.setStatus("COMPLETED");
        record.setFinishedAt(Instant.parse("2026-06-02T09:01:30Z"));
        record.rowsEmitted().set(400L);
        record.setCopyMaskAudit(new ApiDtos.CopyMaskAudit(
                400L, 1200L, 0L, 90_000L, 4.44, 4, MaskingConfig.FkHandlingMode.FK_COHERENT,
                Map.of("customers", 150L, "payments", 250L),
                List.of("customers.email", "customers.ssn", "payments.card_number"), List.of(), null));
        runStore.register(record);

        Map<String, Object> cert = attestationService.buildRunAttestation("mask-run-01");

        assertThat(cert.get("protectionClassification"))
                .isEqualTo(ComplianceAttestationService.CLASSIFICATION_PSEUDONYMIZED_REVERSIBLE_FPE);
        assertThat(cert.get("totalRowsCopied")).isEqualTo(400L);
        assertThat(cert.get("totalValuesMasked")).isEqualTo(1200L);
        assertThat(cert.get("piiLeakChecksFailed")).isEqualTo(0L);
        assertThat(cert.get("fkMode")).isEqualTo("FK_COHERENT");
        assertThat((List<String>) cert.get("maskedColumns"))
                .containsExactly("customers.email", "customers.ssn", "payments.card_number");
        assertThat((Map<String, Long>) cert.get("rowsByTable"))
                .containsEntry("customers", 150L).containsEntry("payments", 250L);

        List<Map<String, Object>> policies = (List<Map<String, Object>>) cert.get("configuredMaskingPolicies");
        assertThat(policies).hasSize(3);
        Map<String, Object> cardPolicy = policies.stream()
                .filter(p -> "card_number".equals(p.get("column"))).findFirst().orElseThrow();
        assertThat(cardPolicy)
                .containsEntry("table", "payments")
                .containsEntry("strategy", "FPE_CREDIT_CARD")
                .containsEntry("fpeTweak", "card-bin-domain")
                .containsEntry("preservePrefix", 6)
                .containsEntry("preserveSuffix", 4);
        Map<String, Object> ssnPolicy = policies.stream()
                .filter(p -> "ssn".equals(p.get("column"))).findFirst().orElseThrow();
        assertThat(ssnPolicy)
                .containsEntry("strategy", "FPE_SSN")
                .doesNotContainKeys("fpeTweak", "preservePrefix", "preserveSuffix");
        verifyCanonicalIntegrityAndSignature(cert);

        assertThat(attestationService.toMarkdown(cert))
                .contains("PSEUDONYMIZED_REVERSIBLE_FPE", "Total Values Masked:** 1200",
                        "## Configured Masking / FPE Policies (Zero Secrets)",
                        "| `payments` | `card_number` | `FPE_CREDIT_CARD` | `card-bin-domain` |",
                        "| `customers` | `email` | `EMAIL` | — |");
        assertThat(attestationService.toHtml(cert))
                .contains("Values Masked", "1200", "mask-run-01", "PSEUDONYMIZED_REVERSIBLE_FPE");
    }

    @Test
    @SuppressWarnings("unchecked")
    void buildsAndRendersZeroPiiStatisticalProfileAttestation() throws Exception {
        StatisticalProfile.PrivacySettings privacy = new StatisticalProfile.PrivacySettings(true, 1.25, 12, 20, 4000, true, 99L);
        StatisticalProfile.ColumnStatProfile suppressedEmail = new StatisticalProfile.ColumnStatProfile(
                "email", "STRING", 1000L, 0.01, 995L, null, null, null, null, null, null, null, null,
                Map.of("alice@example.com", 10L), null, null, null, null, null, "EMAIL", true);
        assertThat(suppressedEmail.categoryCounts()).isNull();

        StatisticalProfile.TableStatProfile usersTable = new StatisticalProfile.TableStatProfile(
                "users", 1000L, 1000L, List.of(suppressedEmail), List.of(), List.of(), List.of(), List.of(), List.of());
        StatisticalProfile.PiiFinding finding = new StatisticalProfile.PiiFinding(
                "users", "email", DataMasker.MaskStrategy.EMAIL, "CONTACT", "HIGH",
                0.98, "NAME_AND_REGEX", "Matches RFC-5322 email pattern", "faker", "internet.emailAddress");
        StatisticalProfile profile = new StatisticalProfile(
                1, Instant.now().toString(), "JDBC", "POSTGRESQL", privacy, List.of(usersTable),
                List.of(finding), List.of("Zero raw values"),
                StatisticalProfile.PrivacyProfileEnvelope.serverEnforcedZcdp(ZcdpBudgetLedger.fromEpsilon(1.25).receipt()));

        Map<String, Object> cert = attestationService.buildProfileAttestation("compliance-proj", profile);
        assertThat(cert.get("schemaVersion")).isEqualTo(2);
        assertThat(cert.get("kind")).isEqualTo("ZERO_PII_PROFILE");
        assertThat(cert.get("protectionClassification"))
                .isEqualTo(ComplianceAttestationService.CLASSIFICATION_ANONYMIZED_ZCDP_PROFILE);
        assertThat(String.valueOf(cert.get("attestationId"))).startsWith("att_prof_");
        assertThat(cert.get("sourceKind")).isEqualTo("JDBC");
        assertThat(cert.get("dialect")).isEqualTo("POSTGRESQL");
        assertThat(cert.get("tablesProfiled")).isEqualTo(1);
        assertThat(cert.get("rawRowsRetained")).isEqualTo(0);

        assertThat((Map<String, Object>) cert.get("privacy"))
                .containsEntry("differentialPrivacyEnabled", true).containsEntry("epsilon", 1.25)
                .containsEntry("kAnonymityThreshold", 12).containsEntry("maxSampleRowsPerTable", 4000)
                .containsEntry("suppressPiiHistograms", true).containsEntry("seed", 99L)
                .containsEntry("trustTier", "SERVER_ENFORCED_ZCDP");
        List<Map<String, Object>> findings = (List<Map<String, Object>>) cert.get("piiFindings");
        assertThat(findings).hasSize(1);
        assertThat(findings.get(0))
                .containsEntry("table", "users").containsEntry("column", "email")
                .containsEntry("category", "CONTACT").containsEntry("confidence", 0.98)
                .containsEntry("suggestedMaskStrategy", "EMAIL");
        verifyCanonicalIntegrityAndSignature(cert);

        assertThat(attestationService.toMarkdown(cert))
                .contains("## Privacy Safeguards", "Differential Privacy Enabled:** `true`",
                        "Epsilon (ε):** `1.25`", "k-Anonymity Threshold:** `12`",
                        "PII Histograms Suppressed:** `true`", "Raw Rows Retained:** `0`")
                .doesNotContain("Run ID");
        assertThat(attestationService.toHtml(cert))
                .contains("Differential Privacy", "Epsilon", "1.25", "k-Anonymity Threshold", "12", "Raw Rows Retained")
                .doesNotContain("alice@example.com");
    }

    @Test
    @SuppressWarnings("unchecked")
    void fallsBackToDefaultPrivacySettingsWhenStatisticalProfileIsNull() throws Exception {
        Map<String, Object> cert = attestationService.buildProfileAttestation("compliance-proj", null);

        assertThat(cert.get("sourceKind")).isEqualTo("UNKNOWN");
        assertThat(cert.get("dialect")).isEqualTo("UNKNOWN");
        assertThat(cert.get("tablesProfiled")).isEqualTo(0);
        assertThat(cert.get("protectionClassification"))
                .isEqualTo(ComplianceAttestationService.CLASSIFICATION_UNVERIFIED_CLIENT_IMPORT);
        assertThat((List<?>) cert.get("piiFindings")).isEmpty();
        assertThat(((Map<String, Object>) cert.get("privacy")).get("epsilon")).isNull();
        assertUnsignedIntegrity(cert);

        assertThat(attestationService.toMarkdown(cert))
                .contains("Differential Privacy Enabled:** `false`", "Status:** `Not server-signed`",
                        "- **Notice:** Unverified client import; not co-signed by server key.")
                .doesNotContain("Epsilon (ε)", "## Integrity Verification\n\n- **Algorithm:");
        assertThat(attestationService.toHtml(cert))
                .contains("Differential Privacy", "Integrity (Not server-signed)", "Notice: Unverified client import")
                .doesNotContain("Epsilon");
    }

    @Test
    void classifiesClientSelfAttestedAndLegacyProfilesWithoutServerCoSigning() throws Exception {
        StatisticalProfile.PrivacySettings validDp = new StatisticalProfile.PrivacySettings(
                true, 1.5, 10, 25, 5000, true, 42L);
        ZcdpBudgetLedger.ZcdpReceipt receipt = ZcdpBudgetLedger.fromEpsilon(1.5).receipt();
        StatisticalProfile.PrivacyProfileEnvelope selfEnv = new StatisticalProfile.PrivacyProfileEnvelope(
                StatisticalProfile.PrivacyTrustTier.CLIENT_SELF_ATTESTED_ZCDP, receipt, null);

        // Legacy null envelope & WASM-spoofed server envelope -> UNVERIFIED_CLIENT_IMPORT (unsigned)
        for (StatisticalProfile p : List.of(
                new StatisticalProfile(1, Instant.now().toString(), "JDBC", "POSTGRESQL", validDp, List.of(), List.of(), List.of(), null),
                new StatisticalProfile(1, Instant.now().toString(), "BROWSER_WASM", "POSTGRESQL", validDp, List.of(), List.of(), List.of(),
                        StatisticalProfile.PrivacyProfileEnvelope.serverEnforcedZcdp(receipt)),
                new StatisticalProfile(1, Instant.now().toString(), "BROWSER_WASM", "DUCKDB",
                        new StatisticalProfile.PrivacySettings(true, 1.5, 1, 25, 5000, true, 42L),
                        List.of(), List.of(), List.of(), selfEnv))) {
            Map<String, Object> cert = attestationService.buildProfileAttestation("compliance-proj", p);
            assertThat(cert.get("protectionClassification"))
                    .isEqualTo(ComplianceAttestationService.CLASSIFICATION_UNVERIFIED_CLIENT_IMPORT);
            assertUnsignedIntegrity(cert);
        }

        // Valid CLIENT_SELF_ATTESTED_ZCDP -> CLIENT_SELF_ATTESTED_ZCDP (unsigned)
        StatisticalProfile selfAttested = new StatisticalProfile(
                1, Instant.now().toString(), "BROWSER_WASM", "DUCKDB",
                validDp, List.of(), List.of(), List.of(), selfEnv);
        Map<String, Object> selfCert = attestationService.buildProfileAttestation("compliance-proj", selfAttested);
        assertThat(selfCert.get("protectionClassification"))
                .isEqualTo(ComplianceAttestationService.CLASSIFICATION_CLIENT_SELF_ATTESTED_ZCDP);
        assertThat(String.valueOf(selfCert.get("protectionPostureNotice")))
                .contains("outside the server trust boundary", "not co-signed by the server");
        assertUnsignedIntegrity(selfCert);
        assertThat(attestationService.toMarkdown(selfCert)).contains("Status:** `Not server-signed`");
        assertThat(attestationService.toHtml(selfCert)).contains("Integrity (Not server-signed)");
    }

    @Test
    void throwsNoSuchElementWhenRunOrProjectIsMissing() {
        assertThatThrownBy(() -> attestationService.buildRunAttestation("run-missing-999"))
                .isInstanceOf(NoSuchElementException.class)
                .hasMessageContaining("run-missing-999");
        assertThatThrownBy(() -> attestationService.buildProfileAttestation("missing-project", null))
                .isInstanceOf(NoSuchElementException.class);
    }

    @Test
    void buildsAttestationForInProgressRunAfterWorkspaceDeletion() throws Exception {
        workspaceService.createWorkspace(new ApiDtos.CreateWorkspaceRequest("ephemeral-ws", DialectType.GENERIC, 7L, 5));
        RunRecord active = new RunRecord("run-in-progress", "ephemeral-ws", List.of(ExportFormat.JSON),
                runStore.allocateOutputDir("ephemeral-ws", "run-in-progress"));
        active.setStatus("RUNNING");
        runStore.register(active);
        workspaceService.deleteWorkspace("ephemeral-ws");

        Map<String, Object> cert = attestationService.buildRunAttestation("run-in-progress");
        assertThat(cert.get("status")).isEqualTo("RUNNING");
        assertThat(cert.get("finishedAt")).isNull();
        assertThat(cert).doesNotContainKeys("seed", "allAssertionsPassed", "totalValuesMasked");
        assertThat((List<?>) cert.get("configuredMaskingPolicies")).isEmpty();
        verifyCanonicalIntegrityAndSignature(cert);

        assertThat(attestationService.toMarkdown(cert))
                .contains("Status:** `RUNNING`")
                .doesNotContain("Deterministic Seed", "All Quality Assertions Passed");
        assertThat(attestationService.toHtml(cert)).contains("RUNNING").doesNotContain("Seed");
    }

    @Test
    @SuppressWarnings("unchecked")
    void handlesNullFieldsInRunStatusDtoAndMaskingConfigGracefully() throws Exception {
        ApiDtos.RunStatusResponse sparseRun = new ApiDtos.RunStatusResponse(
                "run-sparse", "sparse-proj", null, "COMPLETED",
                null, null, null, null, 0L, false,
                List.of(), List.of(), List.of(), null, Map.of(),
                new ApiDtos.CopyMaskAudit(10L, 2L, 0L, 50L, 200.0, 1, null, null, null, List.of(), null),
                null, null);

        ProjectConfig dirtyMaskCfg = new ProjectConfig();
        MaskingConfig masking = new MaskingConfig();
        Map<String, Map<String, DataMasker.MaskStrategy>> tablesWithNulls = new LinkedHashMap<>();
        tablesWithNulls.put("null_table", null);
        Map<String, DataMasker.MaskStrategy> colMapWithNull = new LinkedHashMap<>();
        colMapWithNull.put("skipped_col", null);
        colMapWithNull.put("kept_col", DataMasker.MaskStrategy.TEXT_REDACT);
        tablesWithNulls.put("orders", colMapWithNull);
        masking.setTables(tablesWithNulls);
        masking.setFpeOptions(null);
        dirtyMaskCfg.setMasking(masking);

        GenerationJobService stubJobs = new GenerationJobService(
                workspaceService, runStore, auditStore, idempotencyStore, authz,
                broadcaster, generationOrchestrator, copyMaskOrchestrator, props, new SimpleMeterRegistry()) {
            @Override
            public ApiDtos.RunStatusResponse getRun(String runId) { return sparseRun; }
        };
        WorkspaceService stubWs = new WorkspaceService(
                props, wsStore, auditStore, secRepo, authz, liveDb, driverMgmt, eventPublisher) {
            @Override
            public ProjectConfig getConfig(String name) { return "null-cfg".equals(name) ? null : dirtyMaskCfg; }
        };
        ComplianceAttestationService serviceWithDirtyCfg = new ComplianceAttestationService(stubJobs, stubWs);
        Map<String, Object> cert = serviceWithDirtyCfg.buildRunAttestation("run-sparse");

        assertThat(cert.get("triggeredBy")).isEqualTo("unknown");
        assertThat(cert.get("startedAt")).isNull();
        assertThat(cert.get("finishedAt")).isNull();
        assertThat((List<?>) cert.get("formats")).isEmpty();
        assertThat(cert.get("fkMode")).isNull();
        assertThat((List<?>) cert.get("maskedColumns")).isEmpty();
        assertThat((Map<?, ?>) cert.get("rowsByTable")).isEmpty();
        assertThat(cert.get("protectionClassification"))
                .isEqualTo(ComplianceAttestationService.CLASSIFICATION_PSEUDONYMIZED_HMAC);
        List<Map<String, Object>> policies = (List<Map<String, Object>>) cert.get("configuredMaskingPolicies");
        assertThat(policies).hasSize(1);
        assertThat(policies.get(0)).containsEntry("table", "orders").containsEntry("column", "kept_col");

        WorkspaceService nullCfgWs = new WorkspaceService(
                props, wsStore, auditStore, secRepo, authz, liveDb, driverMgmt, eventPublisher) {
            @Override
            public ProjectConfig getConfig(String name) throws IOException { return null; }
        };
        Map<String, Object> nullCfgCert = new ComplianceAttestationService(stubJobs, nullCfgWs)
                .buildRunAttestation("run-sparse");
        assertThat((List<?>) nullCfgCert.get("configuredMaskingPolicies")).isEmpty();
    }

    @Test
    void escapesUntrustedHtmlAndRendersAsymmetricIntegrityFields() {
        Map<String, Object> untrusted = new LinkedHashMap<>();
        untrusted.put("attestationId", "att_<script>alert('id')</script>");
        untrusted.put("kind", "RUN_EXECUTION");
        untrusted.put("project", "proj\" onmouseover=\"evil()&<>");
        untrusted.put("generatedAt", null);
        untrusted.put("runId", "run_<img src=x onerror=alert(1)>");
        untrusted.put("status", "COMPLETED");
        untrusted.put("triggeredBy", "<b>mallory</b> & 'eve'");
        untrusted.put("rowsEmitted", 10);
        untrusted.put("seed", 77L);
        untrusted.put("allAssertionsPassed", false);
        untrusted.put("totalValuesMasked", 5L);
        untrusted.put("configuredMaskingPolicies", List.of());

        Map<String, Object> integrity = new LinkedHashMap<>();
        integrity.put("algorithm", "EdDSA");
        integrity.put("kid", "kid_<tag>&val");
        integrity.put("canonicalSha256", "deadbeef".repeat(8));
        integrity.put("signature", "sig_<script>&1");
        integrity.put("jwksPath", "/.well-known/jwks.json");
        untrusted.put("integrity", integrity);

        String html = attestationService.toHtml(untrusted);
        assertThat(html)
                .doesNotContain("<script>", "<img ", "<b>mallory</b>")
                .contains("&lt;script&gt;alert(&#39;id&#39;)&lt;/script&gt;",
                        "proj&quot; onmouseover=&quot;evil()&amp;&lt;&gt;",
                        "&lt;b&gt;mallory&lt;/b&gt; &amp; &#39;eve&#39;",
                        "Integrity (EdDSA)",
                        "Key ID: kid_&lt;tag&gt;&amp;val",
                        "Signature: sig_&lt;script&gt;&amp;1",
                        "JWKS: /.well-known/jwks.json",
                        "<code>&mdash;</code>");

        assertThat(attestationService.toMarkdown(untrusted))
                .contains("Algorithm:** `EdDSA`", "Key ID (kid):** `kid_<tag>&val`",
                        "Signature:** `sig_<script>&1`", "JWKS Path:** `/.well-known/jwks.json`")
                .doesNotContain("## Configured Masking / FPE Policies");
    }

    @Test
    void rendersBareCertificateWithoutIntegrityOrRunMetadata() {
        Map<String, Object> bareCert = Map.of(
                "attestationId", "att_bare", "kind", "CUSTOM",
                "project", "p", "generatedAt", "2026-06-01T00:00:00Z");

        assertThat(attestationService.toMarkdown(bareCert))
                .contains("`att_bare`")
                .doesNotContain("## Integrity Verification", "## Privacy Safeguards");
        assertThat(attestationService.toHtml(bareCert))
                .contains("att_bare", "Integrity (&mdash;)")
                .doesNotContain("Signature:");
    }

    @SuppressWarnings("unchecked")
    private void verifyCanonicalIntegrityAndSignature(Map<String, Object> sealedCert) {
        Map<String, Object> integrity = (Map<String, Object>) sealedCert.get("integrity");
        assertThat(integrity).isNotNull();
        assertThat(integrity.get("algorithm")).isEqualTo("EdDSA");
        assertThat(integrity.get("kid")).isEqualTo(keyProvider.activeSigningKey("compliance-attestation").kid());
        assertThat(integrity.get("jwksPath")).isEqualTo("/.well-known/jwks.json");
        assertThat((String) integrity.get("signature")).isNotBlank();

        String recordedSha = (String) integrity.get("canonicalSha256");
        assertThat(recordedSha).hasSize(64).matches("[0-9a-f]{64}");

        Map<String, Object> bodyWithoutIntegrity = new LinkedHashMap<>(sealedCert);
        bodyWithoutIntegrity.remove("integrity");
        assertThat(recordedSha).isEqualTo(ContentHashing.sha256Hex(canonicalMapper.writeValueAsString(bodyWithoutIntegrity)));
        assertThat(attestationService.verifyAttestation(sealedCert)).isTrue();
    }

    @SuppressWarnings("unchecked")
    private void assertUnsignedIntegrity(Map<String, Object> cert) {
        Map<String, Object> integrity = (Map<String, Object>) cert.get("integrity");
        assertThat(integrity).isNotNull()
                .containsEntry("signed", false)
                .containsEntry("notice", "Unverified client import; not co-signed by server key.")
                .doesNotContainKeys("algorithm", "kid", "signature");
        String recordedSha = (String) integrity.get("canonicalSha256");
        assertThat(recordedSha).hasSize(64).matches("[0-9a-f]{64}");
        Map<String, Object> bodyWithoutIntegrity = new LinkedHashMap<>(cert);
        bodyWithoutIntegrity.remove("integrity");
        assertThat(recordedSha).isEqualTo(ContentHashing.sha256Hex(canonicalMapper.writeValueAsString(bodyWithoutIntegrity)));
        assertThat(attestationService.verifyAttestation(cert)).isFalse();
    }
}
