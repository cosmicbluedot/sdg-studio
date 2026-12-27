package dev.sdg.server.api;

import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.config.GeneratorType;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.server.ApiDtos;
import dev.sdg.server.WorkspaceService;
import dev.sdg.server.jobs.GenerationOrchestrator;
import dev.sdg.server.security.DevPersonaFilter;
import dev.sdg.server.security.ProjectRole;
import dev.sdg.server.security.SecurityRepository;
import dev.sdg.server.storage.RunRecord;
import dev.sdg.server.storage.RunStore;
import dev.sdg.exporters.BulkLoadMode;
import dev.sdg.exporters.ExportFormat;
import dev.sdg.exporters.JdbcBatchExporter;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.DriverPropertyInfo;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * End-to-end MockMvc + real in-memory H2 integration tests for SDG Studio's v0.3.0 REST APIs:
 * live in-memory preview, SQL view-driven synthesis, live DB view introspection, guarded target
 * schema DDL provisioning (with RBAC, SSRF, protected-host, token confirmation, and audit trail),
 * and Direct JDBC auto-provisioning with deferred foreign-key enforcement.
 */
@SpringBootTest
@AutoConfigureMockMvc
class StudioFeaturesV1ControllerTest {

    private static final String PROJECT = "studio-demo";
    private static final String ADMIN = "admin@sdg.local";
    private static final String EDITOR = "dev@sdg.local";
    private static final String RUNNER = "qa@sdg.local";
    private static final String VIEWER = "auditor@sdg.local";

    private static final String DEMO_DDL = """
            CREATE TABLE studio_app.customers (
                id BIGINT PRIMARY KEY,
                email VARCHAR(120) NOT NULL,
                tier VARCHAR(16) NOT NULL CHECK (tier IN ('STANDARD', 'VIP', 'PLATINUM'))
            );
            CREATE TABLE studio_app.orders (
                id BIGINT PRIMARY KEY,
                customer_id BIGINT NOT NULL REFERENCES studio_app.customers(id),
                status VARCHAR(16) NOT NULL CHECK (status IN ('PENDING', 'PAID', 'CANCELLED')),
                amount DECIMAL(10, 2) NOT NULL CHECK (amount >= 10)
            );
            """;

    private static final String VIP_ORDERS_VIEW_SQL = """
            CREATE VIEW studio_app.v_vip_orders AS
            SELECT c.id, c.email, o.id AS order_id, o.amount
            FROM studio_app.customers c
            JOIN studio_app.orders o ON o.customer_id = c.id
            WHERE c.tier = 'VIP'
              AND o.status = 'PAID'
              AND o.amount >= 500
            """;

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static H2StudioBridgeDriver bridgeDriver;

    @TempDir
    static Path tempRoot;

    @BeforeAll
    static void registerDriverAndSecrets() throws Exception {
        Driver h2 = DriverManager.getDriver("jdbc:h2:mem:probe");
        bridgeDriver = new H2StudioBridgeDriver(h2);
        DriverManager.registerDriver(bridgeDriver);

        Path secretsDir = tempRoot.resolve("secrets");
        Files.createDirectories(secretsDir);
        Files.writeString(secretsDir.resolve("h2_pass"), "");
    }

    @AfterAll
    static void deregisterDriver() throws SQLException {
        if (bridgeDriver != null) {
            DriverManager.deregisterDriver(bridgeDriver);
            bridgeDriver = null;
        }
    }

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("sdg.storage-mode", () -> "filesystem");
        registry.add("sdg.auth.mode", () -> "dev");
        registry.add("sdg.allow-private-jdbc-hosts", () -> "true");
        registry.add("sdg.secrets.allow-file-refs", () -> "true");
        registry.add("sdg.secrets.files-base-dir", () -> tempRoot.resolve("secrets").toString());
        registry.add("sdg.workspaces-dir", () -> tempRoot.resolve("workspaces").toString());
        registry.add("sdg.output-dir", () -> tempRoot.resolve("output").toString());
        registry.add("sdg.runs-dir", () -> tempRoot.resolve("runs").toString());
        registry.add("sdg.drivers-dir", () -> tempRoot.resolve("drivers").toString());
        registry.add("sdg.examples-dir", () -> Path.of("../examples").toAbsolutePath().normalize().toString());
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    SecurityRepository securityRepo;

    @Autowired
    WorkspaceService workspaceService;

    @Autowired
    GenerationOrchestrator orchestrator;

    @Autowired
    RunStore runStore;

    @Autowired
    StudioFeaturesService studioFeaturesService;

    private static boolean projectInitialized;

    @BeforeEach
    void ensureDemoProject() throws Exception {
        if (projectInitialized) return;
        mvc.perform(post("/api/v1/projects")
                        .header(DevPersonaFilter.HEADER_NAME, ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + PROJECT + "\",\"dialect\":\"POSTGRESQL\",\"seed\":42,\"defaultRows\":8}"))
                .andExpect(status().isCreated());
        mvc.perform(post("/api/v1/projects/" + PROJECT + "/ddls/text?filename=schema.sql")
                        .header(DevPersonaFilter.HEADER_NAME, ADMIN)
                        .contentType(MediaType.TEXT_PLAIN)
                        .content(DEMO_DDL))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tables.length()").value(2));

        securityRepo.upsertMembership(PROJECT, SecurityRepository.PrincipalType.GROUP,
                "sdg-editors", ProjectRole.EDITOR, "test");
        securityRepo.upsertMembership(PROJECT, SecurityRepository.PrincipalType.GROUP,
                "sdg-qa-runners", ProjectRole.RUNNER, "test");
        securityRepo.upsertMembership(PROJECT, SecurityRepository.PrincipalType.GROUP,
                "sdg-auditors", ProjectRole.VIEWER, "test");
        projectInitialized = true;
    }

    @Test
    void livePreviewSupportsSavedDraftFocusDeterminismAndViewerRbac() throws Exception {
        // 1. VIEWER is allowed and default saved-config preview returns both tables + highlights
        String first = mvc.perform(post("/api/v1/projects/" + PROJECT + "/preview/live")
                        .header(DevPersonaFilter.HEADER_NAME, VIEWER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"seed\":777,\"rows\":6}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.seed").value(777))
                .andExpect(jsonPath("$.timedOut").value(false))
                .andExpect(jsonPath("$.tables.length()").value(2))
                .andExpect(jsonPath("$.tables[0].rows.length()").value(6))
                .andExpect(jsonPath("$.tables[0].columnHighlights.length()", greaterThan(0)))
                .andReturn().getResponse().getContentAsString();

        // 2. Deterministic replay with same seed returns identical table rows
        String second = mvc.perform(post("/api/v1/projects/" + PROJECT + "/preview/live")
                        .header(DevPersonaFilter.HEADER_NAME, VIEWER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"seed\":777,\"rows\":6}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(MAPPER.readTree(first).get("tables")).isEqualTo(MAPPER.readTree(second).get("tables"));

        // 3. Unsaved draftConfig override takes effect without mutating saved project config
        ProjectConfig draft = new ProjectConfig();
        draft.setDialect(DialectType.POSTGRESQL);
        draft.setSeed(101L);
        draft.setDefaultRows(4);
        TableConfig custCfg = new TableConfig();
        ColumnRuleConfig tierRule = new ColumnRuleConfig();
        tierRule.setType(GeneratorType.CONSTANT);
        tierRule.setConstantValue("PLATINUM");
        custCfg.getColumns().put("tier", tierRule);
        draft.getTables().put("studio_app.customers", custCfg);

        Map<String, Object> draftReq = Map.of(
                "draftConfig", draft,
                "focusTable", "studio_app.customers",
                "rows", 4
        );
        mvc.perform(post("/api/v1/projects/" + PROJECT + "/preview/live")
                        .header(DevPersonaFilter.HEADER_NAME, VIEWER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsString(draftReq)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tables.length()").value(1))
                .andExpect(jsonPath("$.tables[0].table").value("studio_app.customers"))
                .andExpect(jsonPath("$.tables[0].rows.length()").value(4))
                .andExpect(jsonPath("$.tables[0].rows[0].tier").value("PLATINUM"));

        // 4. Null request body uses defaults; unknown focus table returns 400
        mvc.perform(post("/api/v1/projects/" + PROJECT + "/preview/live")
                        .header(DevPersonaFilter.HEADER_NAME, VIEWER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tables.length()").value(2));

        mvc.perform(post("/api/v1/projects/" + PROJECT + "/preview/live")
                        .header(DevPersonaFilter.HEADER_NAME, VIEWER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"focusTable\":\"studio_app.does_not_exist\"}"))
                .andExpect(status().isBadRequest());

        // 5. Explicit subsetTables + includeChildTables slices preview in topological Parent -> Child order
        mvc.perform(post("/api/v1/projects/" + PROJECT + "/preview/live")
                        .header(DevPersonaFilter.HEADER_NAME, VIEWER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"subsetTables\":[\"studio_app.customers\"],\"includeChildTables\":true,\"rows\":3,\"seed\":99}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tables.length()").value(2))
                .andExpect(jsonPath("$.tables[0].table").value("studio_app.customers"))
                .andExpect(jsonPath("$.tables[1].table").value("studio_app.orders"));

        mvc.perform(post("/api/v1/projects/" + PROJECT + "/preview/live")
                        .header(DevPersonaFilter.HEADER_NAME, VIEWER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"subsetTables\":[\"studio_app.missing_tbl\"],\"rows\":3}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void analyzeViewSupportsMergeAndScenarioModesAndRejectsDestructiveSql() throws Exception {
        // 1. MERGE_PROJECT_RULES mode (VIEWER allowed)
        String mergeBody = mvc.perform(post("/api/v1/projects/" + PROJECT + "/views/analyze")
                        .header(DevPersonaFilter.HEADER_NAME, VIEWER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsString(Map.of(
                                "viewSql", VIP_ORDERS_VIEW_SQL,
                                "applyMode", "MERGE_PROJECT_RULES",
                                "previewRows", 10,
                                "seed", 42
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.viewName").value("studio_app.v_vip_orders"))
                .andExpect(jsonPath("$.applyMode").value("MERGE_PROJECT_RULES"))
                .andExpect(jsonPath("$.baseTables", hasItem("studio_app.customers")))
                .andExpect(jsonPath("$.baseTables", hasItem("studio_app.orders")))
                .andExpect(jsonPath("$.joins.length()").value(1))
                .andExpect(jsonPath("$.projections.length()").value(4))
                .andExpect(jsonPath("$.predicates.length()", greaterThan(0)))
                .andExpect(jsonPath("$.appliedRuleSummaries.length()", greaterThan(0)))
                .andExpect(jsonPath("$.matchedRows", greaterThan(0)))
                .andExpect(jsonPath("$.previewViewRows.length()", greaterThan(0)))
                .andReturn().getResponse().getContentAsString();

        JsonNode mergeJson = MAPPER.readTree(mergeBody);
        for (JsonNode row : mergeJson.get("previewViewRows")) {
            assertThat(row.get("amount").decimalValue().doubleValue()).isGreaterThanOrEqualTo(500.0);
        }

        // 2. SAVE_SCENARIO mode
        mvc.perform(post("/api/v1/projects/" + PROJECT + "/views/analyze")
                        .header(DevPersonaFilter.HEADER_NAME, VIEWER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsString(Map.of(
                                "viewSql", VIP_ORDERS_VIEW_SQL,
                                "applyMode", "SAVE_SCENARIO",
                                "scenarioName", "vip_paid_orders",
                                "scenarioCount", 12,
                                "previewRows", 8
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.applyMode").value("SAVE_SCENARIO"))
                .andExpect(jsonPath("$.compiledConfig.tables['studio_app.orders'].scenarios[0].name")
                        .value("vip_paid_orders"));

        // 3. Rejects DROP TABLE with 400 Bad Request, invalid applyMode with 400, blank SQL with 422
        mvc.perform(post("/api/v1/projects/" + PROJECT + "/views/analyze")
                        .header(DevPersonaFilter.HEADER_NAME, VIEWER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"viewSql\":\"DROP TABLE studio_app.orders\"}"))
                .andExpect(status().isBadRequest());

        mvc.perform(post("/api/v1/projects/" + PROJECT + "/views/analyze")
                        .header(DevPersonaFilter.HEADER_NAME, VIEWER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsString(Map.of(
                                "viewSql", VIP_ORDERS_VIEW_SQL,
                                "applyMode", "INVALID_MODE"
                        ))))
                .andExpect(status().isBadRequest());

        mvc.perform(post("/api/v1/projects/" + PROJECT + "/views/analyze")
                        .header(DevPersonaFilter.HEADER_NAME, VIEWER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"viewSql\":\"   \"}"))
                .andExpect(status().isUnprocessableContent());
    }

    @Test
    void introspectLiveViewsListsRealH2ViewsAndBlocksSsrfMetadataUrls() throws Exception {
        String dbName = freshDbName("views");
        String jdbcUrl = H2StudioBridgeDriver.PREFIX + dbName;
        try (Connection conn = DriverManager.getConnection(jdbcUrl, "sa", "");
             Statement st = conn.createStatement()) {
            st.execute("CREATE SCHEMA studio_app");
            st.execute("CREATE TABLE studio_app.customers (id BIGINT PRIMARY KEY, email VARCHAR(120), tier VARCHAR(16))");
            st.execute("CREATE TABLE studio_app.orders (id BIGINT PRIMARY KEY, customer_id BIGINT, status VARCHAR(16), amount DECIMAL(10,2))");
            st.execute(VIP_ORDERS_VIEW_SQL);
        }

        // 1. Filtered introspection using file: secret passwordRef
        String introBody = mvc.perform(post("/api/v1/projects/" + PROJECT + "/views/introspect-live")
                        .header(DevPersonaFilter.HEADER_NAME, VIEWER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsString(Map.of(
                                "jdbcUrl", jdbcUrl,
                                "username", "sa",
                                "passwordRef", "file:h2_pass",
                                "schemaFilter", "studio_app",
                                "dialect", "POSTGRESQL"
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.views.length()").value(1))
                .andExpect(jsonPath("$.views[0].name").value("v_vip_orders"))
                .andExpect(jsonPath("$.views[0].qualifiedName").value("studio_app.v_vip_orders"))
                .andExpect(jsonPath("$.views[0].definitionSql", containsString("customers")))
                .andReturn().getResponse().getContentAsString();

        // 1b. Round-trip introspected definitionSql directly into /views/analyze
        String liveDefSql = MAPPER.readTree(introBody).get("views").get(0).get("definitionSql").asString();
        mvc.perform(post("/api/v1/projects/" + PROJECT + "/views/analyze")
                        .header(DevPersonaFilter.HEADER_NAME, VIEWER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsString(Map.of("viewSql", liveDefSql, "previewRows", 5))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.baseTables", hasItem("studio_app.customers")))
                .andExpect(jsonPath("$.baseTables", hasItem("studio_app.orders")));

        // 2. Unfiltered introspection includes user view and excludes INFORMATION_SCHEMA system views
        mvc.perform(post("/api/v1/projects/" + PROJECT + "/views/introspect-live")
                        .header(DevPersonaFilter.HEADER_NAME, VIEWER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsString(Map.of(
                                "jdbcUrl", jdbcUrl,
                                "username", "sa",
                                "password", ""
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.views[*].name", hasItem("v_vip_orders")))
                .andExpect(jsonPath("$.views[*].schema", not(hasItem("INFORMATION_SCHEMA"))));

        // 3. SSRF cloud metadata URL and disallowed JDBC scheme are rejected with 403 Forbidden
        mvc.perform(post("/api/v1/projects/" + PROJECT + "/views/introspect-live")
                        .header(DevPersonaFilter.HEADER_NAME, VIEWER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jdbcUrl\":\"jdbc:postgresql://169.254.169.254:5432/db\",\"username\":\"u\"}"))
                .andExpect(status().isForbidden());

        mvc.perform(post("/api/v1/projects/" + PROJECT + "/views/introspect-live")
                        .header(DevPersonaFilter.HEADER_NAME, VIEWER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jdbcUrl\":\"jdbc:h2:mem:blocked\",\"username\":\"sa\"}"))
                .andExpect(status().isForbidden());
    }

    @Test
    void targetSchemaPlanAndApplyEnforceRbacIdempotencyProtectedHostAndAuditTrail() throws Exception {
        String dbName = freshDbName("prov");
        String jdbcUrl = H2StudioBridgeDriver.PREFIX + dbName;

        Map<String, Object> planBody = Map.of(
                "jdbcUrl", jdbcUrl,
                "username", "sa",
                "passwordRef", "file:h2_pass",
                "dialect", "POSTGRESQL",
                "mode", "CREATE_MISSING",
                "deferForeignKeys", true
        );

        // 1. VIEWER denied on both /plan and /apply
        mvc.perform(post("/api/v1/projects/" + PROJECT + "/target-schema/plan")
                        .header(DevPersonaFilter.HEADER_NAME, VIEWER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsString(planBody)))
                .andExpect(status().isForbidden());

        mvc.perform(post("/api/v1/projects/" + PROJECT + "/target-schema/apply")
                        .header(DevPersonaFilter.HEADER_NAME, VIEWER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsString(planBody)))
                .andExpect(status().isForbidden());

        // 2. RUNNER plans CREATE_MISSING on empty DB -> 2 MISSING tables, 1 schema, 1 FK
        mvc.perform(post("/api/v1/projects/" + PROJECT + "/target-schema/plan")
                        .header(DevPersonaFilter.HEADER_NAME, RUNNER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsString(planBody)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mode").value("CREATE_MISSING"))
                .andExpect(jsonPath("$.destructive").value(false))
                .andExpect(jsonPath("$.targetDatabaseToken").value(dbName))
                .andExpect(jsonPath("$.schemaStatements.length()").value(1))
                .andExpect(jsonPath("$.createTableStatements.length()").value(2))
                .andExpect(jsonPath("$.foreignKeyStatements.length()").value(1))
                .andExpect(jsonPath("$.tables[0].status").value("MISSING"));

        // 3. RUNNER applies CREATE_MISSING -> creates schema, 2 tables, and 1 FK
        mvc.perform(post("/api/v1/projects/" + PROJECT + "/target-schema/apply")
                        .header(DevPersonaFilter.HEADER_NAME, RUNNER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsString(planBody)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.schemasCreated").value(1))
                .andExpect(jsonPath("$.tablesCreated").value(2))
                .andExpect(jsonPath("$.foreignKeysAdded").value(1))
                .andExpect(jsonPath("$.tablesDropped").value(0));

        // 4. Re-plan is 100% idempotent (zero pending DDL statements)
        mvc.perform(post("/api/v1/projects/" + PROJECT + "/target-schema/plan")
                        .header(DevPersonaFilter.HEADER_NAME, RUNNER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsString(planBody)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.schemaStatements.length()").value(0))
                .andExpect(jsonPath("$.createTableStatements.length()").value(0))
                .andExpect(jsonPath("$.foreignKeyStatements.length()").value(0))
                .andExpect(jsonPath("$.tables[0].status").value("EXISTS_COMPATIBLE"));

        // 5. Audit log records SCHEMA_PROVISIONED
        mvc.perform(get("/api/v1/projects/" + PROJECT + "/audit?limit=10")
                        .header(DevPersonaFilter.HEADER_NAME, ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[*].action", hasItem("SCHEMA_PROVISIONED")));

        // 6. CLEAN_RECREATE RBAC & safety gates
        Map<String, Object> cleanNoConfirm = new LinkedHashMap<>(planBody);
        cleanNoConfirm.put("mode", "CLEAN_RECREATE");
        cleanNoConfirm.put("confirmDestructiveRecreate", false);

        // 6a. RUNNER denied 403 on CLEAN_RECREATE (requires PROJECT_EDIT)
        mvc.perform(post("/api/v1/projects/" + PROJECT + "/target-schema/apply")
                        .header(DevPersonaFilter.HEADER_NAME, RUNNER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsString(cleanNoConfirm)))
                .andExpect(status().isForbidden());

        // 6b. EDITOR refused 400 without confirmDestructiveRecreate=true
        mvc.perform(post("/api/v1/projects/" + PROJECT + "/target-schema/apply")
                        .header(DevPersonaFilter.HEADER_NAME, EDITOR)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsString(cleanNoConfirm)))
                .andExpect(status().isBadRequest());

        // 6c. EDITOR refused 400 with mismatched confirmTargetToken
        Map<String, Object> cleanWrongToken = new LinkedHashMap<>(cleanNoConfirm);
        cleanWrongToken.put("confirmDestructiveRecreate", true);
        cleanWrongToken.put("confirmTargetToken", "wrong_db_token");
        mvc.perform(post("/api/v1/projects/" + PROJECT + "/target-schema/apply")
                        .header(DevPersonaFilter.HEADER_NAME, EDITOR)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsString(cleanWrongToken)))
                .andExpect(status().isBadRequest());

        // 6d. Protected prod-patterned URL refused 403 without allowProtectedHost=true
        Map<String, Object> prodUrlReq = new LinkedHashMap<>(cleanWrongToken);
        prodUrlReq.put("jdbcUrl", "jdbc:postgresql://prod-db.internal:5432/orders_db");
        prodUrlReq.put("confirmTargetToken", "orders_db");
        prodUrlReq.put("allowProtectedHost", false);
        mvc.perform(post("/api/v1/projects/" + PROJECT + "/target-schema/apply")
                        .header(DevPersonaFilter.HEADER_NAME, EDITOR)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsString(prodUrlReq)))
                .andExpect(status().isForbidden());

        // 6e. EDITOR succeeds with matching token + confirmation + subset scope + deferred FK toggle
        Map<String, Object> cleanDeferredFks = new LinkedHashMap<>(cleanNoConfirm);
        cleanDeferredFks.put("confirmDestructiveRecreate", true);
        cleanDeferredFks.put("confirmTargetToken", dbName);
        cleanDeferredFks.put("dataSourceId", "default");
        cleanDeferredFks.put("subsetTables", List.of("studio_app.orders"));
        cleanDeferredFks.put("includeChildTables", false);
        cleanDeferredFks.put("applyForeignKeysNow", false);
        mvc.perform(post("/api/v1/projects/" + PROJECT + "/target-schema/apply")
                        .header(DevPersonaFilter.HEADER_NAME, EDITOR)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsString(cleanDeferredFks)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mode").value("CLEAN_RECREATE"))
                .andExpect(jsonPath("$.tablesDropped").value(2))
                .andExpect(jsonPath("$.tablesCreated").value(2))
                .andExpect(jsonPath("$.foreignKeysAdded").value(0));

        // 6f. Apply again with applyForeignKeysNow=true adds FKs cleanly
        Map<String, Object> cleanConfirmed = new LinkedHashMap<>(cleanDeferredFks);
        cleanConfirmed.put("applyForeignKeysNow", true);
        mvc.perform(post("/api/v1/projects/" + PROJECT + "/target-schema/apply")
                        .header(DevPersonaFilter.HEADER_NAME, EDITOR)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsString(cleanConfirmed)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mode").value("CLEAN_RECREATE"))
                .andExpect(jsonPath("$.tablesDropped").value(2))
                .andExpect(jsonPath("$.tablesCreated").value(2))
                .andExpect(jsonPath("$.foreignKeysAdded").value(1));

        // 6g. Unmatched dataSourceId, invalid mode, and unsupported dialect rejected with 400
        mvc.perform(post("/api/v1/projects/" + PROJECT + "/target-schema/plan")
                        .header(DevPersonaFilter.HEADER_NAME, EDITOR)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jdbcUrl\":\"" + jdbcUrl + "\",\"dataSourceId\":\"nonexistent_ds\"}"))
                .andExpect(status().isBadRequest());

        mvc.perform(post("/api/v1/projects/" + PROJECT + "/target-schema/plan")
                        .header(DevPersonaFilter.HEADER_NAME, EDITOR)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jdbcUrl\":\"" + jdbcUrl + "\",\"mode\":\"DROP_ALL\"}"))
                .andExpect(status().isBadRequest());

        mvc.perform(post("/api/v1/projects/" + PROJECT + "/target-schema/plan")
                        .header(DevPersonaFilter.HEADER_NAME, EDITOR)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jdbcUrl\":\"" + jdbcUrl + "\",\"dialect\":\"NO_SUCH_DIALECT\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void directJdbcRunWithProvisionMissingTablesLoadsRowsAndEnforcesDeferredForeignKeys() throws Exception {
        // 1. Single-target Direct JDBC run via REST API into brand-new empty H2 DB
        String singleDb = freshDbName("run_single");
        String singleUrl = H2StudioBridgeDriver.PREFIX + singleDb;

        String runJson = mvc.perform(post("/api/v1/projects/" + PROJECT + "/runs")
                        .header(DevPersonaFilter.HEADER_NAME, RUNNER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsString(Map.of(
                                "formats", List.of("JDBC"),
                                "jdbcUrl", singleUrl,
                                "username", "sa",
                                "password", "",
                                "loadMode", "APPEND",
                                "provisionMissingTables", true
                        ))))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString();
        String runId = MAPPER.readTree(runJson).get("runId").asString();

        JsonNode finalRun = awaitRunTerminal(runId);
        assertThat(finalRun.get("status").asString())
                .as("Run error: %s", finalRun.get("error"))
                .isEqualTo("COMPLETED");
        assertThat(finalRun.get("postLoadCounts").get("studio_app.customers").asLong()).isEqualTo(8L);
        assertThat(finalRun.get("postLoadCounts").get("studio_app.orders").asLong()).isEqualTo(8L);

        // Verify rows exist in target DB AND deferred FK constraint rejects orphan child inserts
        try (Connection conn = DriverManager.getConnection(singleUrl, "sa", "");
             Statement st = conn.createStatement()) {
            assertThat(queryCount(st, "SELECT COUNT(*) FROM studio_app.customers")).isEqualTo(8L);
            assertThat(queryCount(st, "SELECT COUNT(*) FROM studio_app.orders")).isEqualTo(8L);
            assertThatThrownBy(() -> st.execute(
                    "INSERT INTO studio_app.orders (id, customer_id, status, amount) "
                            + "VALUES (999999, 888888, 'PAID', 500.00)"))
                    .as("Deferred foreign key must be enforced after run completes")
                    .isInstanceOf(SQLException.class);
        }

        // 2. Multi-target JdbcTargetSpec.provisionMissingTables = true via GenerationOrchestrator
        String multiDb = freshDbName("run_multi");
        String multiUrl = H2StudioBridgeDriver.PREFIX + multiDb;
        ProjectConfig cfg = new ProjectConfig();
        cfg.setName(PROJECT);
        cfg.setDialect(DialectType.POSTGRESQL);
        cfg.setDefaultRows(5);
        cfg.setDdlFiles(List.of("ddl/schema.sql"));

        ApiDtos.JdbcTargetSpec spec = new ApiDtos.JdbcTargetSpec(
                multiUrl, "sa", "", JdbcBatchExporter.LoadMode.APPEND,
                false, BulkLoadMode.JDBC_BATCH, false, true);
        ApiDtos.GenerateRequest multiReq = new ApiDtos.GenerateRequest(
                List.of(ExportFormat.JDBC), 17L, null, null, null, null, false,
                false, null, Map.of("default", spec), null, null, BulkLoadMode.JDBC_BATCH,
                false, false, false);
        RunRecord multiRec = new RunRecord(
                "run-prov-multi-" + UUID.randomUUID().toString().substring(0, 8),
                PROJECT, List.of(ExportFormat.JDBC),
                runStore.allocateOutputDir(PROJECT, "prov-multi"));
        runStore.register(multiRec);
        orchestrator.execute(multiRec, cfg, multiReq);
        assertThat(multiRec.status()).isEqualTo("COMPLETED");

        // Verify instance helper on StudioFeaturesService is idempotent against already-provisioned DB
        var schema = workspaceService.resolveSchema(PROJECT, cfg);
        try (Connection conn = DriverManager.getConnection(multiUrl, "sa", "")) {
            var replan = studioFeaturesService.provisionMissingTablesBeforeLoad(
                    conn, DialectType.POSTGRESQL, schema.allTables(), cfg, multiUrl, false);
            assertThat(replan.hasPendingChanges()).isFalse();
        }

        // Verify null-request guards on service methods
        assertThatThrownBy(() -> studioFeaturesService.analyzeView(PROJECT, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> studioFeaturesService.introspectLiveViews(PROJECT, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> studioFeaturesService.planTargetSchema(PROJECT, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> studioFeaturesService.applyTargetSchema(PROJECT, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private JsonNode awaitRunTerminal(String runId) throws Exception {
        for (int i = 0; i < 150; i++) {
            String poll = mvc.perform(get("/api/v1/runs/" + runId)
                            .header(DevPersonaFilter.HEADER_NAME, RUNNER))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            JsonNode node = MAPPER.readTree(poll);
            String st = node.get("status").asString();
            if ("COMPLETED".equals(st) || "FAILED".equals(st) || "CANCELLED".equals(st)) {
                return node;
            }
            Thread.sleep(50L);
        }
        throw new AssertionError("Timed out waiting for run " + runId);
    }

    private static long queryCount(Statement st, String sql) throws SQLException {
        try (ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getLong(1) : 0L;
        }
    }

    @Test
    void resolvesDialectNativeViewDefinitionCatalogQueries() {
        assertThat(StudioFeaturesService.resolveViewDefinitionQuery(dev.sdg.core.dialect.DialectType.ORACLE, true))
                .contains("ALL_VIEWS");
        assertThat(StudioFeaturesService.resolveViewDefinitionQuery(dev.sdg.core.dialect.DialectType.ORACLE, false))
                .contains("USER_VIEWS");
        assertThat(StudioFeaturesService.resolveViewDefinitionQuery(dev.sdg.core.dialect.DialectType.DB2_LUW, true))
                .contains("SYSCAT.VIEWS");
        assertThat(StudioFeaturesService.resolveViewDefinitionQuery(dev.sdg.core.dialect.DialectType.DB2_ZOS, true))
                .contains("SYSIBM.SYSVIEWS");
        assertThat(StudioFeaturesService.resolveViewDefinitionQuery(dev.sdg.core.dialect.DialectType.SQL_SERVER, true))
                .contains("sys.sql_modules");
        assertThat(StudioFeaturesService.resolveViewDefinitionQuery(dev.sdg.core.dialect.DialectType.POSTGRESQL, true))
                .contains("INFORMATION_SCHEMA.VIEWS");
    }

    @Test
    void executesMicroPreviewShardPlanningAcrossModesAndParquetRangePreview() throws Exception {
        // 1. Micro-preview Before -> After diff
        String microBody = """
                {
                  "focusTable": "studio_app.orders",
                  "rows": 3,
                  "seed": 77,
                  "includeSavedBaseline": true,
                  "tableConfigOverride": {
                    "columns": {
                      "status": { "type": "CONSTANT", "constantValue": "CANCELLED" }
                    }
                  }
                }
                """;
        mvc.perform(post("/api/v1/projects/" + PROJECT + "/preview/micro")
                        .header(DevPersonaFilter.HEADER_NAME, VIEWER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(microBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.focusTable").value("studio_app.orders"))
                .andExpect(jsonPath("$.changedColumns", hasItem("status")))
                .andExpect(jsonPath("$.beforeRows.length()").value(3))
                .andExpect(jsonPath("$.afterRows.length()").value(3))
                .andExpect(jsonPath("$.afterRows[0].status").value("CANCELLED"));

        // 2. Plan-shards COMPONENT & FACT_RANGE & ROOT_RANGE & 0-row safety guard
        mvc.perform(post("/api/v1/projects/" + PROJECT + "/runs/plan-shards")
                        .header(DevPersonaFilter.HEADER_NAME, VIEWER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mode\":\"COMPONENT\",\"shardCount\":2}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mode").value("COMPONENT"))
                .andExpect(jsonPath("$.shardCount").value(2))
                .andExpect(jsonPath("$.helmValuesYaml", containsString("shardedJob:")))
                .andExpect(jsonPath("$.totalEstimatedRows", greaterThan(0)));

        mvc.perform(post("/api/v1/projects/" + PROJECT + "/runs/plan-shards")
                        .header(DevPersonaFilter.HEADER_NAME, VIEWER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mode\":\"FACT_RANGE\",\"shardCount\":4,\"phase\":\"SHARDED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mode").value("FACT_RANGE"))
                .andExpect(jsonPath("$.shards.length()").value(4));

        mvc.perform(post("/api/v1/projects/" + PROJECT + "/runs/plan-shards")
                        .header(DevPersonaFilter.HEADER_NAME, VIEWER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mode\":\"ROOT_RANGE\",\"shardCount\":3,\"rootTable\":\"studio_app.customers\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mode").value("ROOT_RANGE"))
                .andExpect(jsonPath("$.totalEstimatedRows", greaterThan(0)));

        mvc.perform(post("/api/v1/projects/" + PROJECT + "/runs/plan-shards")
                        .header(DevPersonaFilter.HEADER_NAME, VIEWER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mode\":\"COMPONENT\",\"shardCount\":256}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.shardCount").value(256))
                .andExpect(jsonPath("$.shards.length()").value(256));

        mvc.perform(post("/api/v1/projects/" + PROJECT + "/runs/plan-shards")
                        .header(DevPersonaFilter.HEADER_NAME, VIEWER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mode\":\"COMPONENT\",\"shardCount\":2,\"draftConfig\":{\"defaultRows\":0}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalEstimatedRows").value(0))
                .andExpect(jsonPath("$.skewRatio").value(1.0));

        // 3. Parquet range preview + error cases (400 non-parquet, 400 corrupt PAR1, 404 missing)
        String runStartResp = mvc.perform(post("/api/v1/projects/" + PROJECT + "/runs")
                        .header(DevPersonaFilter.HEADER_NAME, RUNNER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"formats\":[\"PARQUET\"]}"))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString();
        String runId = MAPPER.readTree(runStartResp).get("runId").asString();
        String parquetFile = null;
        long deadline = System.currentTimeMillis() + 15_000L;
        while (System.currentTimeMillis() < deadline) {
            String poll = mvc.perform(get("/api/v1/runs/" + runId)
                            .header(DevPersonaFilter.HEADER_NAME, VIEWER))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            JsonNode node = MAPPER.readTree(poll);
            if ("COMPLETED".equals(node.get("status").asString())) {
                for (JsonNode fn : node.path("exportedFiles")) {
                    if (fn.asString().endsWith(".parquet")) {
                        parquetFile = fn.asString();
                        break;
                    }
                }
                break;
            }
            Thread.sleep(40L);
        }
        assertThat(parquetFile).isNotBlank();
        mvc.perform(get("/api/v1/runs/" + runId + "/parquet-preview")
                        .header(DevPersonaFilter.HEADER_NAME, VIEWER)
                        .param("file", parquetFile)
                        .param("limit", "3"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.runId").value(runId))
                .andExpect(jsonPath("$.totalRows", greaterThan(0)))
                .andExpect(jsonPath("$.rowGroupCount", greaterThan(0)))
                .andExpect(jsonPath("$.rows.length()").value(3));

        Files.writeString(runStore.findById(runId).orElseThrow().outputDir().resolve("corrupt.parquet"), "NOT_PARQUET_CONTENT");
        mvc.perform(get("/api/v1/runs/" + runId + "/parquet-preview")
                        .header(DevPersonaFilter.HEADER_NAME, VIEWER)
                        .param("file", "corrupt.parquet"))
                .andExpect(status().isBadRequest());

        Files.writeString(runStore.findById(runId).orElseThrow().outputDir().resolve("corrupt_magic.parquet"), "PAR1_CORRUPT_PAR1");
        mvc.perform(get("/api/v1/runs/" + runId + "/parquet-preview")
                        .header(DevPersonaFilter.HEADER_NAME, VIEWER)
                        .param("file", "corrupt_magic.parquet"))
                .andExpect(status().isBadRequest());

        mvc.perform(get("/api/v1/runs/" + runId + "/parquet-preview")
                        .header(DevPersonaFilter.HEADER_NAME, VIEWER)
                        .param("file", "not_parquet.csv"))
                .andExpect(status().isBadRequest());

        mvc.perform(get("/api/v1/runs/" + runId + "/parquet-preview")
                        .header(DevPersonaFilter.HEADER_NAME, VIEWER)
                        .param("file", "missing.parquet"))
                .andExpect(status().isNotFound());
    }

    @Test
    void compilesNaturalLanguageRulePromptGroundedInProjectSchema() throws Exception {
        mvc.perform(post("/api/v1/projects/" + PROJECT + "/rules/compile")
                        .header(DevPersonaFilter.HEADER_NAME, VIEWER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"prompt\":\"amount must be between 10 and 500\",\"tableHint\":\"studio_app.orders\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.matched").value(true))
                .andExpect(jsonPath("$.patchYaml").isString())
                .andExpect(jsonPath("$.candidateYaml").isString());
    }

    private static String freshDbName(String tag) {
        return "h2studio_" + tag + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    private static final class H2StudioBridgeDriver implements Driver {
        static final String PREFIX = "jdbc:db2://127.0.0.1:50000/";
        private final Driver h2Driver;

        H2StudioBridgeDriver(Driver h2Driver) {
            this.h2Driver = h2Driver;
        }

        @Override
        public Connection connect(String url, Properties info) throws SQLException {
            if (!acceptsURL(url)) return null;
            String rest = url.substring(PREFIX.length());
            int cut = rest.length();
            for (char sep : new char[]{'?', ';', ':'}) {
                int idx = rest.indexOf(sep);
                if (idx >= 0 && idx < cut) cut = idx;
            }
            String dbName = rest.substring(0, cut);
            return h2Driver.connect(
                    "jdbc:h2:mem:" + dbName + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
                    info);
        }

        @Override
        public boolean acceptsURL(String url) {
            return url != null && url.startsWith(PREFIX + "h2studio_");
        }

        @Override
        public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) {
            return new DriverPropertyInfo[0];
        }

        @Override
        public int getMajorVersion() { return 1; }

        @Override
        public int getMinorVersion() { return 0; }

        @Override
        public boolean jdbcCompliant() { return false; }

        @Override
        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            throw new SQLFeatureNotSupportedException();
        }
    }
}
