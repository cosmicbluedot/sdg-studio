package dev.sdg.server;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.profiler.ProfileApplier;
import dev.sdg.core.profiler.StatisticalProfile;
import dev.sdg.core.stats.ZcdpBudgetLedger;
import dev.sdg.server.security.AuthorizationService;
import dev.sdg.server.security.InMemorySecurityRepository;
import dev.sdg.server.security.ServerSecretService;
import dev.sdg.server.storage.FilesystemWorkspaceStore;
import dev.sdg.server.storage.LoggingAuditStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProfilerControllerEdgeCasesTest {

    @TempDir
    Path tempDir;

    private WorkspaceService workspaceService;
    private ProfilerController controller;
    private String h2Url;

    @BeforeEach
    void setUp() throws Exception {
        h2Url = "jdbc:h2:mem:prof_edge_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
        try (Connection conn = DriverManager.getConnection(h2Url, "sa", "");
             Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE customers (
                        id INT PRIMARY KEY,
                        email VARCHAR(120),
                        tier VARCHAR(20) NOT NULL,
                        spend DECIMAL(10, 2)
                    )
                    """);
            for (int i = 1; i <= 15; i++) {
                st.execute("INSERT INTO customers VALUES (" + i + ", 'u" + i + "@example.com', '"
                        + (i % 2 == 0 ? "PRO" : "FREE") + "', " + (10.5 * i) + ")");
            }
        }

        SdgProperties props = new SdgProperties(
                "SDG Test",
                tempDir.resolve("workspaces").toString(),
                tempDir.resolve("drivers").toString(),
                tempDir.resolve("output").toString(),
                tempDir.resolve("runs").toString(),
                tempDir.resolve("examples").toString(),
                true, false, false, true, List.of(), 2, 60, "filesystem",
                null, new SdgProperties.AuthProperties("none", null), null
        );
        FilesystemWorkspaceStore wsStore = new FilesystemWorkspaceStore(props);
        LoggingAuditStore auditStore = new LoggingAuditStore();
        InMemorySecurityRepository secRepo = new InMemorySecurityRepository();
        AuthorizationService authz = new AuthorizationService(props, secRepo, auditStore);
        ServerSecretService secretService = new ServerSecretService(props);
        DriverManagementService driverService = new DriverManagementService(props);

        LiveDatabaseService stubLiveDb = new LiveDatabaseService(secretService) {
            @Override
            public Connection openValidatedConnection(String jdbcUrl, String username, String password) throws SQLException {
                return DriverManager.getConnection(h2Url, "sa", "");
            }
        };

        workspaceService = new WorkspaceService(
                props, wsStore, auditStore, secRepo, authz, stubLiveDb, driverService, null);
        controller = new ProfilerController(workspaceService, stubLiveDb);

        workspaceService.createWorkspace(new ApiDtos.CreateWorkspaceRequest("empty-ws", DialectType.POSTGRESQL, 42L, 10));
        workspaceService.createWorkspace(new ApiDtos.CreateWorkspaceRequest("ddl-ws", DialectType.POSTGRESQL, 42L, 10));
        workspaceService.uploadDdl("ddl-ws", "schema.sql", """
                CREATE TABLE customers (
                    id INT PRIMARY KEY,
                    email VARCHAR(120),
                    tier VARCHAR(20) NOT NULL,
                    spend DECIMAL(10, 2)
                );
                """, null);
    }

    @Test
    void rejectsInvalidJdbcProfileRequestsAndProfilesLiveDatabaseWithAndWithoutSave() throws Exception {
        // Validation errors
        assertThatThrownBy(() -> controller.profileJdbc("ddl-ws", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> controller.profileJdbc("ddl-ws",
                new ProfilerController.JdbcProfileRequest(null, null, null, null, false)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> controller.profileJdbc("ddl-ws",
                new ProfilerController.JdbcProfileRequest(
                        new ApiDtos.DbConnectionRequest(null, null, null, (dev.sdg.core.dialect.DialectId) null, null, null, null),
                        null, null, null, false)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> controller.profileJdbc("ddl-ws",
                new ProfilerController.JdbcProfileRequest(
                        new ApiDtos.DbConnectionRequest("   ", null, null, (dev.sdg.core.dialect.DialectId) null, null, null, null),
                        null, null, null, false)))
                .isInstanceOf(IllegalArgumentException.class);

        // 1. Empty workspace schema -> falls back to introspected schema, auto-detects dialect, default privacy, save=false
        ProfilerController.ProfileResponse draftRes = controller.profileJdbc("empty-ws",
                new ProfilerController.JdbcProfileRequest(
                        new ApiDtos.DbConnectionRequest("jdbc:postgresql://localhost:5432/test", "sa", "",
                                (dev.sdg.core.dialect.DialectId) null, List.of("public"), null, List.of("customers")),
                        null, null, null, false));
        assertThat(draftRes.saved()).isFalse();
        assertThat(draftRes.profile().tables()).isNotEmpty();

        // 2. Existing DDL workspace + explicit dialect + explicit privacy + save=true persists updated config
        int versionBefore = workspaceService.getVersion("ddl-ws");
        ProfilerController.ProfileResponse savedRes = controller.profileJdbc("ddl-ws",
                new ProfilerController.JdbcProfileRequest(
                        new ApiDtos.DbConnectionRequest("jdbc:postgresql://localhost:5432/test", "sa", "",
                                DialectType.POSTGRESQL, List.of("public"), "   ", List.of("customers")),
                        StatisticalProfile.PrivacySettings.defaults(),
                        ProfileApplier.ApplyOptions.defaults(),
                        null, true));
        assertThat(savedRes.saved()).isTrue();
        assertThat(workspaceService.getVersion("ddl-ws")).isGreaterThan(versionBefore);

        // 3. Multi-datasource workspace tags introspected schema with dataSourceId
        workspaceService.addDataSource("ddl-ws", new ApiDtos.AddDataSourceRequest("crm", "CRM DB", DialectType.POSTGRESQL));
        ProfilerController.ProfileResponse dsRes = controller.profileJdbc("ddl-ws",
                new ProfilerController.JdbcProfileRequest(
                        new ApiDtos.DbConnectionRequest("jdbc:postgresql://localhost:5432/test", "sa", "",
                                DialectType.POSTGRESQL, List.of("public"), "crm", List.of("customers")),
                        null, null, null, false));
        assertThat(dsRes.saved()).isFalse();
        assertThat(dsRes.profile().tables()).isNotEmpty();
    }

    @Test
    void handlesCsvUploadValidationOverridesEmptyFilesAndStreamCloseFailure() throws Exception {
        // Null / empty file list
        assertThatThrownBy(() -> controller.profileCsv("ddl-ws", null, null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> controller.profileCsv("ddl-ws", List.of(), null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class);

        // Only empty or null entries in files list -> "Uploaded CSV file(s) are empty"
        MockMultipartFile emptyFile = new MockMultipartFile("files", "customers.csv", "text/csv", new byte[0]);
        assertThatThrownBy(() -> controller.profileCsv("ddl-ws", Arrays.asList(null, emptyFile), null, "   ", "   ", "   "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("empty");

        // Single file with table override, configJson, optionsJson, null privacyJson
        String csvData = "id,email,tier,spend\n1,a@ex.com,PRO,10.0\n2,b@ex.com,FREE,20.0\n";
        MockMultipartFile csvFile = new MockMultipartFile(
                "files", "arbitrary.csv", "text/csv", csvData.getBytes(StandardCharsets.UTF_8));
        String configJson = "{\"name\":\"ddl-ws\",\"dialect\":\"POSTGRESQL\",\"seed\":99,\"defaultRows\":5}";
        String optionsJson = "{\"applyCurves\":true,\"applyCategories\":true,\"applyNullRates\":true,\"applySeasonality\":false,\"applyCorrelations\":false,\"applyNullGroups\":false,\"applyCardinalities\":false,\"applyCategoricalDeps\":false,\"applyTimeSeries\":false,\"applyAutoPii\":true,\"applyMaskingPolicy\":false,\"overwriteExisting\":false}";

        ProfilerController.ProfileResponse singleOverrideRes = controller.profileCsv(
                "ddl-ws", List.of(csvFile), "customers", null, optionsJson, configJson);
        assertThat(singleOverrideRes.saved()).isFalse();
        assertThat(singleOverrideRes.profile().tables()).hasSize(1);

        // Multiple files (one empty skipped + one valid) with table param ignored because files.size() > 1,
        // plus InputStream whose close() throws IOException is handled without failing response
        MultipartFile closeFailingCsv = new MockMultipartFile(
                "files", "customers.csv", "text/csv", csvData.getBytes(StandardCharsets.UTF_8)) {
            @Override
            public InputStream getInputStream() {
                return new ByteArrayInputStream(csvData.getBytes(StandardCharsets.UTF_8)) {
                    @Override
                    public void close() throws IOException {
                        throw new IOException("Simulated stream close error");
                    }
                };
            }
        };
        ProfilerController.ProfileResponse multiRes = controller.profileCsv(
                "ddl-ws", List.of(emptyFile, closeFailingCsv), "ignored-table-name", null, null, null);
        assertThat(multiRes.profile().tables()).hasSize(1);
    }

    @Test
    void handlesImportPiiApplyAndDriftEdgeCases() throws Exception {
        // importProfile validation
        assertThatThrownBy(() -> controller.importProfile("ddl-ws", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> controller.importProfile("ddl-ws",
                new ProfilerController.ImportProfileRequest(null, null, null)))
                .isInstanceOf(IllegalArgumentException.class);

        // applyPii validation & flag combinations (applyGenerationRules=null defaults to true; false skips gen rules)
        assertThatThrownBy(() -> controller.applyPii("ddl-ws", null))
                .isInstanceOf(IllegalArgumentException.class);
        var findings = controller.scanPii("ddl-ws").findings();
        ProfilerController.AutoPiiResponse defaultFlags = controller.applyPii("ddl-ws",
                new ProfilerController.ApplyPiiRequest(null, findings, null, null, null));
        assertThat(defaultFlags.generationRulesAdded()).isGreaterThanOrEqualTo(1);
        assertThat(defaultFlags.maskingRulesAdded()).isZero();

        ProfilerController.AutoPiiResponse maskOnly = controller.applyPii("ddl-ws",
                new ProfilerController.ApplyPiiRequest(new ProjectConfig(), findings, false, true, true));
        assertThat(maskOnly.generationRulesAdded()).isZero();
        assertThat(maskOnly.maskingRulesAdded()).isGreaterThanOrEqualTo(1);

        // driftImpact with null request or null diff returns empty list
        assertThat(controller.driftImpact("ddl-ws", null)).isEmpty();
        assertThat(controller.driftImpact("ddl-ws", new ProfilerController.DriftImpactRequest(null, null))).isEmpty();

        // driftHeal with null request body heals saved config directly
        assertThat(controller.driftHeal("ddl-ws", null).healedConfig()).isNotNull();
    }

    @Test
    void clampsUntrustedProfileTrustTiersOnImport() throws Exception {
        StatisticalProfile.PrivacySettings validDp = new StatisticalProfile.PrivacySettings(
                true, 1.5, 5, 25, 1000, true, 42L);
        ZcdpBudgetLedger.ZcdpReceipt receipt = ZcdpBudgetLedger.fromEpsilon(1.5).receipt();

        // 1. Spoofed SERVER_ENFORCED_ZCDP -> clamped to UNVERIFIED_CLIENT_IMPORT (receipt preserved)
        StatisticalProfile spoofedServer = new StatisticalProfile(
                1, Instant.now().toString(), "JDBC", "POSTGRESQL", validDp, List.of(), List.of(), List.of(),
                StatisticalProfile.PrivacyProfileEnvelope.serverEnforcedZcdp(receipt));
        ProfilerController.ProfileResponse spoofRes = controller.importProfile(
                "ddl-ws", new ProfilerController.ImportProfileRequest(spoofedServer, null, null));
        assertThat(spoofRes.profile().privacyEnvelope().trustTier())
                .isEqualTo(StatisticalProfile.PrivacyTrustTier.UNVERIFIED_CLIENT_IMPORT);
        assertThat(spoofRes.profile().privacyEnvelope().zcdpReceipt()).isEqualTo(receipt);

        // 2. Valid CLIENT_SELF_ATTESTED_ZCDP -> preserved
        StatisticalProfile validClient = new StatisticalProfile(
                1, Instant.now().toString(), "BROWSER_WASM", "DUCKDB", validDp, List.of(), List.of(), List.of(),
                new StatisticalProfile.PrivacyProfileEnvelope(
                        StatisticalProfile.PrivacyTrustTier.CLIENT_SELF_ATTESTED_ZCDP, receipt, null));
        ProfilerController.ProfileResponse validClientRes = controller.importProfile(
                "ddl-ws", new ProfilerController.ImportProfileRequest(validClient, null, null));
        assertThat(validClientRes.profile().privacyEnvelope().trustTier())
                .isEqualTo(StatisticalProfile.PrivacyTrustTier.CLIENT_SELF_ATTESTED_ZCDP);

        // 3. Invalid CLIENT_SELF_ATTESTED_ZCDP (k < 2, k <= 0, or invalid epsilon 0/-1/NaN/Infinity/null) -> UNVERIFIED_CLIENT_IMPORT
        StatisticalProfile.PrivacyProfileEnvelope selfEnv = new StatisticalProfile.PrivacyProfileEnvelope(
                StatisticalProfile.PrivacyTrustTier.CLIENT_SELF_ATTESTED_ZCDP, null, null);
        for (StatisticalProfile.PrivacySettings badPrivacy : List.of(
                new StatisticalProfile.PrivacySettings(true, 1.5, 1, 25, 1000, true, 42L),
                new StatisticalProfile.PrivacySettings(true, 1.5, 0, 25, 1000, true, 42L),
                new StatisticalProfile.PrivacySettings(true, 1.5, -5, 25, 1000, true, 42L),
                new StatisticalProfile.PrivacySettings(true, 0.0, 5, 25, 1000, true, 42L),
                new StatisticalProfile.PrivacySettings(true, -1.0, 5, 25, 1000, true, 42L),
                new StatisticalProfile.PrivacySettings(true, Double.NaN, 5, 25, 1000, true, 42L),
                new StatisticalProfile.PrivacySettings(true, Double.POSITIVE_INFINITY, 5, 25, 1000, true, 42L),
                new StatisticalProfile.PrivacySettings(true, null, 5, 25, 1000, true, 42L)
        )) {
            StatisticalProfile weakClient = new StatisticalProfile(
                    1, Instant.now().toString(), "BROWSER_WASM", "DUCKDB",
                    badPrivacy, List.of(), List.of(), List.of(), selfEnv);
            ProfilerController.ProfileResponse weakRes = controller.importProfile(
                    "ddl-ws", new ProfilerController.ImportProfileRequest(weakClient, null, null));
            assertThat(weakRes.profile().privacyEnvelope().trustTier())
                    .isEqualTo(StatisticalProfile.PrivacyTrustTier.UNVERIFIED_CLIENT_IMPORT);
        }

        // 4. Null envelope with non-DP settings -> clamped to NON_DP_SUMMARY
        StatisticalProfile legacyNoDp = new StatisticalProfile(
                1, Instant.now().toString(), "CSV", "POSTGRESQL",
                StatisticalProfile.PrivacySettings.defaults(), List.of(), List.of(), List.of(), null);
        ProfilerController.ProfileResponse legacyRes = controller.importProfile(
                "ddl-ws", new ProfilerController.ImportProfileRequest(legacyNoDp, null, null));
        assertThat(legacyRes.profile().privacyEnvelope().trustTier())
                .isEqualTo(StatisticalProfile.PrivacyTrustTier.NON_DP_SUMMARY);
    }
}
