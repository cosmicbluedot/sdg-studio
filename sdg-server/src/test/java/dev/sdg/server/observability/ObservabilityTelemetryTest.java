package dev.sdg.server.observability;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import dev.sdg.exporters.BulkLoadMode;
import dev.sdg.exporters.ExportFormat;
import dev.sdg.server.ApiDtos;
import dev.sdg.server.DriverManagementService;
import dev.sdg.server.LiveDatabaseService;
import dev.sdg.server.RequestIdFilter;
import dev.sdg.server.SdgProperties;
import dev.sdg.server.WorkspaceService;
import dev.sdg.server.jobs.GenerationOrchestrator;
import dev.sdg.server.jobs.RunEventBroadcaster;
import dev.sdg.server.security.AuthorizationService;
import dev.sdg.server.security.InMemorySecurityRepository;
import dev.sdg.server.security.ServerSecretService;
import dev.sdg.server.storage.FilesystemArtifactStore;
import dev.sdg.server.storage.FilesystemRunStore;
import dev.sdg.server.storage.FilesystemWorkspaceStore;
import dev.sdg.server.storage.LoggingAuditStore;
import dev.sdg.server.storage.RunRecord;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.tck.TestObservationRegistry;
import io.micrometer.observation.tck.TestObservationRegistryAssert;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ObservabilityTelemetryTest {

    @AfterEach
    void cleanMdc() {
        MDC.clear();
    }

    // -------------------------------------------------------------------------
    // RequestCorrelationFilter / RequestIdFilter tests
    // -------------------------------------------------------------------------

    @Test
    void populatesAndCleansUpMdcForProjectAndRunPathsAndSanitizesRequestId() throws Exception {
        RequestCorrelationFilter filter = new RequestCorrelationFilter();

        // 1. Valid inbound X-Request-Id + project path + X-SDG-Run-Id header
        MockHttpServletRequest req1 = new MockHttpServletRequest("POST", "/api/v1/projects/billing_prod/runs");
        req1.addHeader(RequestIdFilter.HEADER_NAME, "  trace-req.01_ab  ");
        req1.addHeader(RequestCorrelationFilter.HEADER_RUN_ID, "run-2026-0001");
        MockHttpServletResponse res1 = new MockHttpServletResponse();

        AtomicReference<Map<String, String>> observedMdc1 = new AtomicReference<>();
        filter.doFilter(req1, res1, (request, response) -> observedMdc1.set(MDC.getCopyOfContextMap()));

        assertThat(res1.getHeader(RequestIdFilter.HEADER_NAME)).isEqualTo("trace-req.01_ab");
        assertThat(req1.getAttribute(RequestIdFilter.REQUEST_ID_ATTR)).isEqualTo("trace-req.01_ab");
        assertThat(observedMdc1.get())
                .containsEntry(RequestIdFilter.MDC_KEY, "trace-req.01_ab")
                .containsEntry(RequestCorrelationFilter.MDC_PROJECT_KEY, "billing_prod")
                .containsEntry(RequestCorrelationFilter.MDC_RUN_ID_KEY, "run-2026-0001");
        assertThat(MDC.getCopyOfContextMap()).isNullOrEmpty();

        // 2. Unsafe inbound X-Request-Id rejected + run path extracted + unsafe project header ignored
        MockHttpServletRequest req2 = new MockHttpServletRequest("GET", "/api/v1/runs/run-xyz-99/events");
        req2.addHeader(RequestIdFilter.HEADER_NAME, "bad\r\nheader <script>");
        req2.addHeader(RequestCorrelationFilter.HEADER_PROJECT, "bad project!");
        MockHttpServletResponse res2 = new MockHttpServletResponse();

        AtomicReference<Map<String, String>> observedMdc2 = new AtomicReference<>();
        filter.doFilter(req2, res2, (request, response) -> observedMdc2.set(MDC.getCopyOfContextMap()));

        String generatedId = res2.getHeader(RequestIdFilter.HEADER_NAME);
        assertThat(generatedId).startsWith("req_").hasSize(24);
        assertThat(observedMdc2.get())
                .containsEntry(RequestIdFilter.MDC_KEY, generatedId)
                .containsEntry(RequestCorrelationFilter.MDC_RUN_ID_KEY, "run-xyz-99")
                .doesNotContainKey(RequestCorrelationFilter.MDC_PROJECT_KEY);
        assertThat(MDC.getCopyOfContextMap()).isNullOrEmpty();

        // 3. Special non-project subroute (/api/v1/projects/import-zip) does not bind "import-zip" as project
        MockHttpServletRequest req3 = new MockHttpServletRequest("POST", "/api/v1/projects/import-zip");
        MockHttpServletResponse res3 = new MockHttpServletResponse();
        AtomicReference<Map<String, String>> observedMdc3 = new AtomicReference<>();
        filter.doFilter(req3, res3, (request, response) -> observedMdc3.set(MDC.getCopyOfContextMap()));

        assertThat(observedMdc3.get())
                .containsKey(RequestIdFilter.MDC_KEY)
                .doesNotContainKey(RequestCorrelationFilter.MDC_PROJECT_KEY);
        assertThat(MDC.getCopyOfContextMap()).isNullOrEmpty();

        // 4. Base RequestIdFilter also delegates cleanly when instantiated directly
        RequestIdFilter baseFilter = new RequestIdFilter();
        MockHttpServletRequest req4 = new MockHttpServletRequest("GET", "/actuator/health");
        MockHttpServletResponse res4 = new MockHttpServletResponse();
        AtomicReference<String> observedBaseId = new AtomicReference<>();
        baseFilter.doFilter(req4, res4, (request, response) -> observedBaseId.set(MDC.get(RequestIdFilter.MDC_KEY)));
        assertThat(observedBaseId.get()).startsWith("req_");
        assertThat(MDC.get(RequestIdFilter.MDC_KEY)).isNull();
    }

    @Test
    void cleansUpMdcEvenWhenDownstreamFilterThrows() {
        RequestCorrelationFilter filter = new RequestCorrelationFilter();
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/projects/orders/schema");
        req.addHeader(RequestIdFilter.HEADER_NAME, "err-trace-1");
        req.addHeader(RequestCorrelationFilter.HEADER_RUN_ID, "run-err-1");
        MockHttpServletResponse res = new MockHttpServletResponse();

        FilterChain throwingChain = (request, response) -> {
            assertThat(MDC.get(RequestIdFilter.MDC_KEY)).isEqualTo("err-trace-1");
            assertThat(MDC.get(RequestCorrelationFilter.MDC_PROJECT_KEY)).isEqualTo("orders");
            assertThat(MDC.get(RequestCorrelationFilter.MDC_RUN_ID_KEY)).isEqualTo("run-err-1");
            throw new ServletException("boom");
        };

        assertThatThrownBy(() -> filter.doFilter(req, res, throwingChain))
                .isInstanceOf(ServletException.class)
                .hasMessage("boom");

        assertThat(MDC.get(RequestIdFilter.MDC_KEY)).isNull();
        assertThat(MDC.get(RequestCorrelationFilter.MDC_PROJECT_KEY)).isNull();
        assertThat(MDC.get(RequestCorrelationFilter.MDC_RUN_ID_KEY)).isNull();
    }

    @Test
    void handlesMalformedPercentEncodingAndNullUriSafely() {
        assertThat(RequestCorrelationFilter.extractPathGroup(
                java.util.regex.Pattern.compile("^/api/v1/projects/([^/]+)$"), "/api/v1/projects/%ZZbad"))
                .isNull();
        assertThat(RequestCorrelationFilter.extractPathGroup(
                java.util.regex.Pattern.compile("^/api/v1/projects/([^/]+)$"), null))
                .isNull();
        assertThat(RequestCorrelationFilter.sanitizeToken(null)).isNull();
        assertThat(RequestCorrelationFilter.sanitizeToken("   ")).isNull();
        assertThat(RequestCorrelationFilter.resolveCorrelationValue(null, "proj-hdr")).isEqualTo("proj-hdr");
    }

    // -------------------------------------------------------------------------
    // RunTelemetry & Micrometer Observation tests
    // -------------------------------------------------------------------------

    @Test
    void recordsRunTableAndExportObservationsAndManagesMdcContext(@TempDir Path tempDir) throws Exception {
        TestObservationRegistry registry = TestObservationRegistry.create();
        RunTelemetry telemetry = new RunTelemetry(registry);

        RunRecord record = new RunRecord("run-obs-1", "ecommerce", List.of(ExportFormat.CSV, ExportFormat.SQL), tempDir);
        record.setStatus("COMPLETED");
        record.rowsEmitted().set(12L);

        MDC.put(RequestCorrelationFilter.MDC_PROJECT_KEY, "outer-project");
        AtomicReference<String> innerProject = new AtomicReference<>();
        AtomicReference<String> innerRunId = new AtomicReference<>();

        telemetry.observeRun(record, DialectType.POSTGRESQL, record.formats(), () -> {
            innerProject.set(MDC.get(RequestCorrelationFilter.MDC_PROJECT_KEY));
            innerRunId.set(MDC.get(RequestCorrelationFilter.MDC_RUN_ID_KEY));

            TableDef table = new TableDef(
                    TableId.of("shop", "orders"),
                    List.of(ColumnDef.builder("id", LogicalType.INTEGER).nullable(false).build()),
                    List.of("id"), List.of(), List.of(), List.of()
            );
            RowSink tableSink = telemetry.tableObservationSink(record, DialectType.POSTGRESQL, record.formats());
            tableSink.onTableStart(table, TableMode.GENERATE);
            tableSink.onRow(new GeneratedRow(table.id(), 0, Map.of("id", 1), null));
            tableSink.onRow(new GeneratedRow(table.id(), 1, Map.of("id", 2), null));
            tableSink.onTableEnd(table, 2L);
            if (tableSink instanceof AutoCloseable ac) {
                try {
                    ac.close();
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }

            try {
                telemetry.observeExport(record, DialectType.POSTGRESQL, record.formats(), () -> {
                    // simulated artifact publishing
                });
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });

        // Outer MDC value restored and runId removed
        assertThat(innerProject.get()).isEqualTo("ecommerce");
        assertThat(innerRunId.get()).isEqualTo("run-obs-1");
        assertThat(MDC.get(RequestCorrelationFilter.MDC_PROJECT_KEY)).isEqualTo("outer-project");
        assertThat(MDC.get(RequestCorrelationFilter.MDC_RUN_ID_KEY)).isNull();

        TestObservationRegistryAssert.assertThat(registry)
                .hasObservationWithNameEqualTo(RunTelemetry.OBS_RUN)
                .that()
                .hasBeenStarted()
                .hasBeenStopped()
                .hasLowCardinalityKeyValue(RunTelemetry.TAG_PROJECT, "ecommerce")
                .hasLowCardinalityKeyValue(RunTelemetry.TAG_DIALECT, "POSTGRESQL")
                .hasLowCardinalityKeyValue(RunTelemetry.TAG_FORMAT, "CSV,SQL")
                .hasLowCardinalityKeyValue(RunTelemetry.TAG_STATUS, "COMPLETED")
                .hasHighCardinalityKeyValue(RunTelemetry.ATTR_RUN_ID, "run-obs-1")
                .hasHighCardinalityKeyValue(RunTelemetry.ATTR_ROWS, "12");

        TestObservationRegistryAssert.assertThat(registry)
                .hasObservationWithNameEqualTo(RunTelemetry.OBS_TABLE)
                .that()
                .hasBeenStarted()
                .hasBeenStopped()
                .hasLowCardinalityKeyValue(RunTelemetry.TAG_PROJECT, "ecommerce")
                .hasLowCardinalityKeyValue(RunTelemetry.TAG_DIALECT, "POSTGRESQL")
                .hasLowCardinalityKeyValue(RunTelemetry.TAG_FORMAT, "CSV,SQL")
                .hasLowCardinalityKeyValue(RunTelemetry.TAG_STATUS, "COMPLETED")
                .hasHighCardinalityKeyValue(RunTelemetry.ATTR_TABLE, "shop.orders")
                .hasHighCardinalityKeyValue(RunTelemetry.ATTR_TABLE_MODE, "GENERATE")
                .hasHighCardinalityKeyValue(RunTelemetry.ATTR_ROWS, "2");

        TestObservationRegistryAssert.assertThat(registry)
                .hasObservationWithNameEqualTo(RunTelemetry.OBS_EXPORT)
                .that()
                .hasBeenStarted()
                .hasBeenStopped()
                .hasLowCardinalityKeyValue(RunTelemetry.TAG_STATUS, "COMPLETED");
    }

    @Test
    void recordsErrorAndAbortedStatusesOnFailureAndMidTableCancellation(@TempDir Path tempDir) throws Exception {
        TestObservationRegistry registry = TestObservationRegistry.create();
        RunTelemetry telemetry = new RunTelemetry(registry);
        RunRecord record = new RunRecord("run-err-2", " ", List.of(), tempDir);

        assertThatThrownBy(() -> telemetry.observeRun(record, (dev.sdg.core.dialect.DialectId) null, null, () -> {
            throw new IllegalStateException("run exploded");
        })).isInstanceOf(IllegalStateException.class);

        TestObservationRegistryAssert.assertThat(registry)
                .hasObservationWithNameEqualTo(RunTelemetry.OBS_RUN)
                .that()
                .hasBeenStopped()
                .hasLowCardinalityKeyValue(RunTelemetry.TAG_PROJECT, "unknown")
                .hasLowCardinalityKeyValue(RunTelemetry.TAG_DIALECT, "UNKNOWN")
                .hasLowCardinalityKeyValue(RunTelemetry.TAG_FORMAT, "NONE")
                .hasLowCardinalityKeyValue(RunTelemetry.TAG_STATUS, "FAILED")
                .hasError();

        // Export failure marks sdg.export as FAILED
        assertThatThrownBy(() -> telemetry.observeExport(record, DialectType.MYSQL, List.of(ExportFormat.JSON), () -> {
            throw new RuntimeException("disk full");
        })).isInstanceOf(RuntimeException.class);

        TestObservationRegistryAssert.assertThat(registry)
                .hasObservationWithNameEqualTo(RunTelemetry.OBS_EXPORT)
                .that()
                .hasBeenStopped()
                .hasLowCardinalityKeyValue(RunTelemetry.TAG_STATUS, "FAILED")
                .hasError();

        // Mid-table abort via close() closes scope and stops observation with status=ABORTED
        TableDef table = new TableDef(
                TableId.of(null, "events"),
                List.of(ColumnDef.builder("id", LogicalType.INTEGER).nullable(false).build()),
                List.of("id"), List.of(), List.of(), List.of()
        );
        RowSink sink = telemetry.tableObservationSink(record, DialectType.GENERIC, List.of(ExportFormat.CSV));
        sink.onTableStart(table, null);
        ((AutoCloseable) sink).close();

        TestObservationRegistryAssert.assertThat(registry)
                .hasObservationWithNameEqualTo(RunTelemetry.OBS_TABLE)
                .that()
                .hasBeenStopped()
                .hasLowCardinalityKeyValue(RunTelemetry.TAG_STATUS, "ABORTED")
                .hasHighCardinalityKeyValue(RunTelemetry.ATTR_TABLE_MODE, "UNKNOWN");

        // Null-safe constructors & noop fallback
        assertThat(RunTelemetry.noop()).isNotNull();
        assertThat(new RunTelemetry((ObservationRegistry) null)).isNotNull();
        assertThat(new RunTelemetry((org.springframework.beans.factory.ObjectProvider<ObservationRegistry>) null)).isNotNull();
    }

    @Test
    void wiresRunTelemetryIntoGenerationOrchestratorEndToEnd(@TempDir Path tempDir) throws Exception {
        SdgProperties props = new SdgProperties(
                "SDG Telemetry Test",
                tempDir.resolve("workspaces").toString(),
                tempDir.resolve("drivers").toString(),
                tempDir.resolve("output").toString(),
                tempDir.resolve("runs").toString(),
                tempDir.resolve("examples").toString(),
                true, false, false, true, List.of(), 4, 120, "filesystem",
                null, new SdgProperties.AuthProperties("none", null), null
        );
        FilesystemWorkspaceStore wsStore = new FilesystemWorkspaceStore(props);
        FilesystemArtifactStore artifactStore = new FilesystemArtifactStore(props);
        FilesystemRunStore runStore = new FilesystemRunStore(artifactStore);
        LoggingAuditStore auditStore = new LoggingAuditStore();
        InMemorySecurityRepository secRepo = new InMemorySecurityRepository();
        AuthorizationService authz = new AuthorizationService(props, secRepo, auditStore);
        ServerSecretService secrets = new ServerSecretService(props);
        WorkspaceService workspaceService = new WorkspaceService(
                props, wsStore, auditStore, secRepo, authz,
                new LiveDatabaseService(secrets), new DriverManagementService(props), _ -> {}
        );
        RunEventBroadcaster broadcaster = new RunEventBroadcaster(null, runStore, _ -> {}, props, secrets);
        TestObservationRegistry registry = TestObservationRegistry.create();
        RunTelemetry telemetry = new RunTelemetry(registry);
        GenerationOrchestrator orchestrator = new GenerationOrchestrator(
                workspaceService, runStore, broadcaster, props, secrets, telemetry
        );

        try {
            workspaceService.createWorkspace(new ApiDtos.CreateWorkspaceRequest("obs-ws", DialectType.POSTGRESQL, 7L, 3));
            workspaceService.uploadDdl("obs-ws", "schema.sql", """
                    CREATE TABLE accounts (id INT PRIMARY KEY, label VARCHAR(40) NOT NULL);
                    CREATE TABLE ledger (entry_id INT PRIMARY KEY, acct_id INT NOT NULL REFERENCES accounts(id));
                    """, null);

            List<ExportFormat> formats = List.of(ExportFormat.CSV, ExportFormat.SQL);
            RunRecord record = new RunRecord("run-orch-obs-1", "obs-ws", formats, runStore.allocateOutputDir("obs-ws", "run-orch-obs-1"));
            runStore.register(record);
            ProjectConfig cfg = workspaceService.getConfig("obs-ws");
            ApiDtos.GenerateRequest req = new ApiDtos.GenerateRequest(
                    formats, null, null, null, null, null, false,
                    false, null, null, null, null, BulkLoadMode.AUTO, false, false
            );

            orchestrator.execute(record, cfg, req);

            assertThat(record.status()).isEqualTo("COMPLETED");
            assertThat(record.rowsEmitted().get()).isEqualTo(6L);

            TestObservationRegistryAssert.assertThat(registry)
                    .hasObservationWithNameEqualTo(RunTelemetry.OBS_RUN)
                    .that()
                    .hasLowCardinalityKeyValue(RunTelemetry.TAG_PROJECT, "obs-ws")
                    .hasLowCardinalityKeyValue(RunTelemetry.TAG_DIALECT, "POSTGRESQL")
                    .hasLowCardinalityKeyValue(RunTelemetry.TAG_FORMAT, "CSV,SQL")
                    .hasLowCardinalityKeyValue(RunTelemetry.TAG_STATUS, "COMPLETED");

            TestObservationRegistryAssert.assertThat(registry)
                    .hasNumberOfObservationsWithNameEqualTo(RunTelemetry.OBS_TABLE, 2);

            TestObservationRegistryAssert.assertThat(registry)
                    .hasObservationWithNameEqualTo(RunTelemetry.OBS_EXPORT)
                    .that()
                    .hasLowCardinalityKeyValue(RunTelemetry.TAG_STATUS, "COMPLETED");
        } finally {
            broadcaster.shutdown();
        }
    }
}
