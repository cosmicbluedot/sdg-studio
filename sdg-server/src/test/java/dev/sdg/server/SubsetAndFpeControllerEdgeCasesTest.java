package dev.sdg.server;

import dev.sdg.core.config.FpeColumnConfig;
import dev.sdg.core.config.MaskingConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.SubsetConfig;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.DataMasker;
import dev.sdg.exporters.RelationalSubsetResolver;
import dev.sdg.server.security.AuthorizationService;
import dev.sdg.server.security.InMemorySecurityRepository;
import dev.sdg.server.security.ServerSecretService;
import dev.sdg.server.storage.FilesystemWorkspaceStore;
import dev.sdg.server.storage.LoggingAuditStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SubsetAndFpeControllerEdgeCasesTest {

    @TempDir
    Path tempDir;

    private WorkspaceService workspaceService;
    private SubsetAndFpeController controller;
    private String h2Url;

    @BeforeEach
    void setUp() throws Exception {
        h2Url = "jdbc:h2:mem:sub_edge_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
        try (Connection conn = DriverManager.getConnection(h2Url, "sa", "");
             Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE customers (
                        id INT PRIMARY KEY,
                        name VARCHAR(60) NOT NULL
                    );
                    CREATE TABLE orders (
                        id INT PRIMARY KEY,
                        customer_id INT NOT NULL REFERENCES customers(id),
                        total DECIMAL(10, 2)
                    );
                    """);
            for (int i = 1; i <= 10; i++) {
                st.execute("INSERT INTO customers VALUES (" + i + ", 'Cust " + i + "')");
                st.execute("INSERT INTO orders VALUES (" + (100 + i) + ", " + i + ", " + (25.0 * i) + ")");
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
        controller = new SubsetAndFpeController(workspaceService, stubLiveDb);

        workspaceService.createWorkspace(new ApiDtos.CreateWorkspaceRequest("sub-ws", DialectType.POSTGRESQL, 42L, 10));
        workspaceService.uploadDdl("sub-ws", "schema.sql", """
                CREATE TABLE customers (
                    id INT PRIMARY KEY,
                    name VARCHAR(60) NOT NULL
                );
                CREATE TABLE orders (
                    id INT PRIMARY KEY,
                    customer_id INT NOT NULL REFERENCES customers(id),
                    total DECIMAL(10, 2)
                );
                """, null);
    }

    @Test
    void validatesSubsetPlanAndEstimateInputsAndEstimatesLiveDatabaseAcrossSeedFallbacks() throws Exception {
        // planSubset validation
        assertThatThrownBy(() -> controller.planSubset("sub-ws", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> controller.planSubset("sub-ws",
                new SubsetAndFpeController.SubsetPlanRequest(null, null, null)))
                .isInstanceOf(IllegalArgumentException.class);

        // estimateSubset validation
        assertThatThrownBy(() -> controller.estimateSubset("sub-ws", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> controller.estimateSubset("sub-ws",
                new SubsetAndFpeController.SubsetEstimateRequest(null, null, null, (dev.sdg.core.dialect.DialectId) null, null, null, null, null)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> controller.estimateSubset("sub-ws",
                new SubsetAndFpeController.SubsetEstimateRequest("  ", null, null, (dev.sdg.core.dialect.DialectId) null, null, null, null, null)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> controller.estimateSubset("sub-ws",
                new SubsetAndFpeController.SubsetEstimateRequest("jdbc:postgresql://localhost:5432/db", null, null, (dev.sdg.core.dialect.DialectId) null, null, null, null, null)))
                .isInstanceOf(IllegalArgumentException.class);
        SubsetConfig noAnchor = new SubsetConfig();
        assertThatThrownBy(() -> controller.estimateSubset("sub-ws",
                new SubsetAndFpeController.SubsetEstimateRequest("jdbc:postgresql://localhost:5432/db", null, null, (dev.sdg.core.dialect.DialectId) null, null, null, noAnchor, null)))
                .isInstanceOf(IllegalArgumentException.class);

        // 1. Explicit seed + explicit dialect
        SubsetConfig sub = new SubsetConfig();
        sub.setEnabled(true);
        sub.setAnchorTable("public.orders");
        sub.setMode(SubsetConfig.SampleMode.ROW_COUNT);
        sub.setRowCount(3);
        RelationalSubsetResolver.SubsetEstimate est1 = controller.estimateSubset("sub-ws",
                new SubsetAndFpeController.SubsetEstimateRequest(
                        "jdbc:postgresql://localhost:5432/test", "sa", "",
                        DialectType.POSTGRESQL, null, 77L, sub, null));
        assertThat(est1.totalSelectedRows()).isGreaterThanOrEqualTo(3);

        // 2. req.seed=null -> uses subset.seed; sourceDialect=null -> auto-detected from JDBC URL
        sub.setSeed(88L);
        RelationalSubsetResolver.SubsetEstimate est2 = controller.estimateSubset("sub-ws",
                new SubsetAndFpeController.SubsetEstimateRequest(
                        "jdbc:postgresql://localhost:5432/test", "sa", "",
                        (dev.sdg.core.dialect.DialectId) null, null, null, sub, null));
        assertThat(est2.totalSelectedRows()).isGreaterThanOrEqualTo(3);

        // 3. req.seed=null & subset.seed=null -> falls back to cfg.seed when masking is null
        sub.setSeed(null);
        RelationalSubsetResolver.SubsetEstimate est3 = controller.estimateSubset("sub-ws",
                new SubsetAndFpeController.SubsetEstimateRequest(
                        "jdbc:postgresql://localhost:5432/test", "sa", "",
                        DialectType.POSTGRESQL, null, null, sub, null));
        assertThat(est3.totalSelectedRows()).isGreaterThanOrEqualTo(3);

        // 4. req.seed=null & subset.seed=null & savedMask.seed set -> falls back to savedMask.seed
        ProjectConfig cfg = workspaceService.getConfig("sub-ws");
        MaskingConfig masking = new MaskingConfig();
        masking.setSeed(1234L);
        cfg.setMasking(masking);
        workspaceService.saveConfig("sub-ws", cfg);

        RelationalSubsetResolver.SubsetEstimate est4 = controller.estimateSubset("sub-ws",
                new SubsetAndFpeController.SubsetEstimateRequest(
                        "jdbc:postgresql://localhost:5432/test", "sa", "",
                        DialectType.POSTGRESQL, null, null, sub, null));
        assertThat(est4.totalSelectedRows()).isGreaterThanOrEqualTo(3);

        // 5. savedMask non-null with null seed -> falls back to cfg.seed
        ProjectConfig cfgNoMaskSeed = workspaceService.getConfig("sub-ws");
        cfgNoMaskSeed.getMasking().setSeed(null);
        RelationalSubsetResolver.SubsetEstimate est5 = controller.estimateSubset("sub-ws",
                new SubsetAndFpeController.SubsetEstimateRequest(
                        "jdbc:postgresql://localhost:5432/test", "sa", "",
                        DialectType.POSTGRESQL, null, null, sub, cfgNoMaskSeed));
        assertThat(est5.totalSelectedRows()).isGreaterThanOrEqualTo(3);
    }

    @Test
    void validatesFpePreviewHandlesNonFpeStrategiesNullSamplesCollisionsAndCharClassChecks() throws Exception {
        // Validation errors
        assertThatThrownBy(() -> controller.previewFpe("sub-ws", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> controller.previewFpe("sub-ws",
                new SubsetAndFpeController.FpePreviewRequest(null, null, List.of("abc"), 1L, null)))
                .isInstanceOf(IllegalArgumentException.class);

        // Null samples -> empty rows, fallback to cfg.seed (masking is null)
        SubsetAndFpeController.FpePreviewResponse nullSamples = controller.previewFpe("sub-ws",
                new SubsetAndFpeController.FpePreviewRequest(DataMasker.MaskStrategy.FPE_FORMAT, null, null, null, null));
        assertThat(nullSamples.rows()).isEmpty();
        assertThat(nullSamples.reversible()).isTrue();
        assertThat(nullSamples.collisionFreeInSample()).isTrue();

        // NULLIFY strategy: non-FPE, masked=null, skips null elements cleanly
        SubsetAndFpeController.FpePreviewResponse nullify = controller.previewFpe("sub-ws",
                new SubsetAndFpeController.FpePreviewRequest(
                        DataMasker.MaskStrategy.NULLIFY, null, Arrays.asList(null, "secret-1"), 42L, null));
        assertThat(nullify.reversible()).isFalse();
        assertThat(nullify.effectiveTweak()).isNull();
        assertThat(nullify.rows()).hasSize(1);
        assertThat(nullify.rows().getFirst().masked()).isNull();
        assertThat(nullify.rows().getFirst().formatPreserved()).isFalse();
        assertThat(nullify.rows().getFirst().luhnValid()).isNull();
        assertThat(nullify.rows().getFirst().ibanValid()).isNull();

        // CONSTANT strategy: distinct inputs collide to "REDACTED"; length and charClass mismatches fail formatPreserved
        SubsetAndFpeController.FpePreviewResponse redacted = controller.previewFpe("sub-ws",
                new SubsetAndFpeController.FpePreviewRequest(
                        DataMasker.MaskStrategy.CONSTANT, null,
                        List.of("hello", "hello", "world", "12345678"), 42L, null));
        assertThat(redacted.reversible()).isFalse();
        assertThat(redacted.collisionFreeInSample()).isFalse();
        assertThat(redacted.rows()).allSatisfy(r -> assertThat(r.formatPreserved()).isFalse());

        // SSN strategy produces "9XX-XX-XXXX" (length 11): input "123/45/6789" has same length and digits
        // but differing punctuation ('/' vs '-'), exercising charClass(ca) == 0 && ca != cb
        SubsetAndFpeController.FpePreviewResponse punctMismatch = controller.previewFpe("sub-ws",
                new SubsetAndFpeController.FpePreviewRequest(
                        DataMasker.MaskStrategy.SSN, null,
                        List.of("123/45/6789"), 42L, null));
        assertThat(punctMismatch.rows()).hasSize(1);
        assertThat(punctMismatch.rows().getFirst().formatPreserved()).isFalse();

        // FPE_FORMAT with mixed uppercase, lowercase, digits, and punctuation + savedMask.seed fallback
        ProjectConfig cfg = workspaceService.getConfig("sub-ws");
        MaskingConfig masking = new MaskingConfig();
        masking.setSeed(999L);
        cfg.setMasking(masking);
        workspaceService.saveConfig("sub-ws", cfg);

        SubsetAndFpeController.FpePreviewResponse mixedFpe = controller.previewFpe("sub-ws",
                new SubsetAndFpeController.FpePreviewRequest(
                        DataMasker.MaskStrategy.FPE_FORMAT,
                        new FpeColumnConfig(),
                        List.of("AbC-123_z!", "AbC-123_z!"),
                        null,
                        "secret"));
        assertThat(mixedFpe.reversible()).isTrue();
        assertThat(mixedFpe.collisionFreeInSample()).isTrue();
        assertThat(mixedFpe.rows()).hasSize(2);
        assertThat(mixedFpe.rows().getFirst().formatPreserved()).isTrue();
        assertThat(mixedFpe.rows().getFirst().roundTripOk()).isTrue();

        // savedMask non-null with null seed falls back to cfg.seed
        cfg.getMasking().setSeed(null);
        workspaceService.saveConfig("sub-ws", cfg);
        SubsetAndFpeController.FpePreviewResponse noMaskSeedFpe = controller.previewFpe("sub-ws",
                new SubsetAndFpeController.FpePreviewRequest(
                        DataMasker.MaskStrategy.FPE_FORMAT, null, List.of("Xy9-0aZ"), null, null));
        assertThat(noMaskSeedFpe.rows().getFirst().roundTripOk()).isTrue();
    }
}
