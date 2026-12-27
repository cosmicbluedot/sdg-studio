package dev.sdg.server.api;

import dev.sdg.core.config.DataSourceConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.InMemoryPreviewRunner;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.security.JdbcSecurityValidator;
import dev.sdg.core.view.ViewConstraintCompiler;
import dev.sdg.core.view.ViewSynthesisModels;
import dev.sdg.exporters.TargetSchemaProvisioner;
import dev.sdg.exporters.TargetSchemaProvisioner.ProvisionMode;
import dev.sdg.exporters.TargetSchemaProvisioner.ProvisionOptions;
import dev.sdg.exporters.TargetSchemaProvisioner.ProvisionPlan;
import dev.sdg.exporters.TargetSchemaProvisioner.ProvisionResult;
import dev.sdg.server.SdgProperties;
import dev.sdg.server.WorkspaceService;
import dev.sdg.server.api.StudioFeaturesDtos.*;
import dev.sdg.server.security.AuthorizationService;
import dev.sdg.server.security.Permission;
import dev.sdg.server.security.SdgPrincipal;
import dev.sdg.server.security.ServerSecretService;
import dev.sdg.server.storage.AuditStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Service layer for SDG Studio's live in-memory preview, SQL view-driven synthesis,
 * read-only live view introspection, and guarded target-schema DDL provisioning.
 */
@Service
public class StudioFeaturesService {

    private static final Logger log = LoggerFactory.getLogger(StudioFeaturesService.class);

    private static final int DEFAULT_PREVIEW_ROWS = 25;
    private static final long DEFAULT_PREVIEW_TIMEOUT_MS = 5_000L;
    private static final int DEFAULT_SCENARIO_COUNT = 20;
    private static final int DEFAULT_VIEW_PREVIEW_ROWS = 20;
    private static final int MAX_LIVE_VIEWS = 100;
    private static final int METADATA_QUERY_TIMEOUT_SECONDS = 10;

    private static final String SQL_VIEW_DEF_WITH_SCHEMA =
            "SELECT VIEW_DEFINITION FROM INFORMATION_SCHEMA.VIEWS "
                    + "WHERE LOWER(TABLE_SCHEMA) = ? AND LOWER(TABLE_NAME) = ?";
    private static final String SQL_VIEW_DEF_BY_NAME =
            "SELECT VIEW_DEFINITION FROM INFORMATION_SCHEMA.VIEWS WHERE LOWER(TABLE_NAME) = ?";
    private static final String SQL_VIEW_DEF_ORACLE_SCHEMA =
            "SELECT TEXT FROM ALL_VIEWS WHERE UPPER(OWNER) = UPPER(?) AND UPPER(VIEW_NAME) = UPPER(?)";
    private static final String SQL_VIEW_DEF_ORACLE_USER =
            "SELECT TEXT FROM USER_VIEWS WHERE UPPER(VIEW_NAME) = UPPER(?)";
    private static final String SQL_VIEW_DEF_DB2_LUW_SCHEMA =
            "SELECT TEXT FROM SYSCAT.VIEWS WHERE UPPER(RTRIM(VIEWSCHEMA)) = UPPER(?) AND UPPER(VIEWNAME) = UPPER(?)";
    private static final String SQL_VIEW_DEF_DB2_LUW_NAME =
            "SELECT TEXT FROM SYSCAT.VIEWS WHERE UPPER(VIEWNAME) = UPPER(?)";
    private static final String SQL_VIEW_DEF_DB2_ZOS_SCHEMA =
            "SELECT TEXT FROM SYSIBM.SYSVIEWS WHERE UPPER(RTRIM(CREATOR)) = UPPER(?) AND UPPER(NAME) = UPPER(?)";
    private static final String SQL_VIEW_DEF_DB2_ZOS_NAME =
            "SELECT TEXT FROM SYSIBM.SYSVIEWS WHERE UPPER(NAME) = UPPER(?)";
    private static final String SQL_VIEW_DEF_MSSQL_SCHEMA =
            "SELECT m.definition FROM sys.sql_modules m JOIN sys.views v ON m.object_id = v.object_id "
                    + "JOIN sys.schemas s ON v.schema_id = s.schema_id WHERE LOWER(s.name) = ? AND LOWER(v.name) = ?";
    private static final String SQL_VIEW_DEF_MSSQL_NAME =
            "SELECT m.definition FROM sys.sql_modules m JOIN sys.views v ON m.object_id = v.object_id "
                    + "WHERE LOWER(v.name) = ?";

    private static final Set<String> SYSTEM_SCHEMAS_UPPER = Set.of(
            "INFORMATION_SCHEMA", "PG_CATALOG", "PG_TOAST", "SYS", "SYSTEM", "MYSQL",
            "PERFORMANCE_SCHEMA", "SYSCAT", "SYSIBM", "SYSIBMADM", "SYSSTAT", "SYSTOOLS", "SQLJ", "NULLID",
            "XDB", "CTXSYS", "MDSYS", "ORDDATA", "ORDSYS", "OUTLN", "DBSNMP", "DVSYS", "LBACSYS",
            "WMSYS", "OJVMSYS", "GSMADMIN_INTERNAL", "AUDSYS", "ANONYMOUS", "APPQOSSYS", "GGSYS"
    );

    private final WorkspaceService workspaceService;
    private final AuthorizationService authz;
    private final ServerSecretService secrets;
    private final AuditStore auditStore;
    private final SdgProperties props;
    private final InMemoryPreviewRunner previewRunner = new InMemoryPreviewRunner();
    private final ViewConstraintCompiler viewCompiler = new ViewConstraintCompiler();
    private final DependencyPlanner dependencyPlanner = new DependencyPlanner();
    private final RuleCompileHelper ruleCompileHelper = new RuleCompileHelper();

    public StudioFeaturesService(
            WorkspaceService workspaceService, AuthorizationService authz,
            ServerSecretService secrets, AuditStore auditStore, SdgProperties props
    ) {
        this.workspaceService = workspaceService;
        this.authz = authz;
        this.secrets = secrets;
        this.auditStore = auditStore;
        this.props = props;
    }

    /** Executes a bounded, deterministic, zero-JDBC in-memory preview for a project. */
    public InMemoryPreviewRunner.PreviewResult preview(String project, PreviewRequest req) throws IOException {
        ProjectConfig draft = req != null ? req.draftConfig() : null;
        WorkspaceService.WorkspaceContext ctx = workspaceService.loadWorkspaceContext(
                project, draft, Permission.PROJECT_READ);
        int rows = (req != null && req.rows() != null) ? req.rows() : DEFAULT_PREVIEW_ROWS;
        InMemoryPreviewRunner.PreviewOptions opts = new InMemoryPreviewRunner.PreviewOptions(
                req != null ? req.focusTable() : null, req != null ? req.seed() : null,
                rows, DEFAULT_PREVIEW_TIMEOUT_MS,
                req != null ? req.subsetTables() : List.of(),
                req != null && Boolean.TRUE.equals(req.includeChildTables()));
        Path wsDir = workspaceService.resolveWorkspaceDir(ctx.safeName());
        return previewRunner.preview(ctx.schema(), ctx.effectiveConfig(), opts, wsDir);
    }

    /** Executes a single-table sub-50 ms Before -> After micro-preview diff. */
    public InMemoryPreviewRunner.MicroPreviewResult microPreview(
            String project, MicroPreviewRequest req
    ) throws IOException {
        if (req == null || req.focusTable() == null || req.focusTable().isBlank()) {
            throw new IllegalArgumentException("focusTable must not be blank");
        }
        WorkspaceService.WorkspaceContext ctx = workspaceService.loadWorkspaceContext(
                project, req.draftConfig(), Permission.PROJECT_READ);
        int rows = req.rows() != null ? req.rows() : 5;
        boolean includeBaseline = req.includeSavedBaseline() == null || req.includeSavedBaseline();
        InMemoryPreviewRunner.MicroPreviewOptions opts = new InMemoryPreviewRunner.MicroPreviewOptions(
                req.focusTable(), req.tableConfigOverride(), includeBaseline,
                req.seed(), rows, DEFAULT_PREVIEW_TIMEOUT_MS);
        Path wsDir = workspaceService.resolveWorkspaceDir(ctx.safeName());
        return previewRunner.microPreview(ctx.schema(), ctx.effectiveConfig(), opts, wsDir);
    }

    /** Computes dry-run horizontal shard allocations and a Helm {@code shardedJob} snippet. */
    public ShardPlanResponse planShards(String project, PlanShardsRequest req) throws IOException {
        ProjectConfig draft = req != null ? req.draftConfig() : null;
        WorkspaceService.WorkspaceContext ctx = workspaceService.loadWorkspaceContext(
                project, draft, Permission.PROJECT_READ);
        return ShardPlanHelper.plan(ctx.schema(), ctx.effectiveConfig(), req, dependencyPlanner);
    }

    /** Compiles a natural-language rule prompt into a schema-grounded YAML patch and validated draft config. */
    public CompileRuleResponse compileRule(String project, CompileRuleRequest req) throws IOException {
        return compileRule(project, req, null);
    }

    CompileRuleResponse compileRule(String project, CompileRuleRequest req, String endpointOverride) throws IOException {
        if (req == null || req.prompt() == null || req.prompt().isBlank()) {
            throw new IllegalArgumentException("prompt must not be blank");
        }
        WorkspaceService.WorkspaceContext ctx = workspaceService.loadWorkspaceContext(
                project, req.draftConfig(), Permission.PROJECT_READ);
        return ruleCompileHelper.compile(ctx.schema(), ctx.effectiveConfig(), req, props, endpointOverride);
    }

    /** Analyzes a SQL view/SELECT definition and compiles non-destructive synthesis rules + preview rows. */
    public ViewAnalyzeResponse analyzeView(String project, ViewAnalyzeRequest req) throws IOException {
        if (req == null || req.viewSql() == null || req.viewSql().isBlank()) {
            throw new IllegalArgumentException("viewSql must not be blank");
        }
        WorkspaceService.WorkspaceContext ctx = workspaceService.loadWorkspaceContext(
                project, req.draftConfig(), Permission.PROJECT_READ);
        ViewSynthesisModels.ApplyMode mode = parseApplyMode(req.applyMode());
        long effectiveSeed = req.seed() != null ? req.seed() : ctx.effectiveConfig().getSeed();
        int scenarioCount = req.scenarioCount() != null ? req.scenarioCount() : DEFAULT_SCENARIO_COUNT;
        int previewRows = req.previewRows() != null ? req.previewRows() : DEFAULT_VIEW_PREVIEW_ROWS;
        ViewSynthesisModels.ViewSynthesisOptions opts = new ViewSynthesisModels.ViewSynthesisOptions(
                mode, req.scenarioName(), scenarioCount, previewRows, effectiveSeed);
        return ViewAnalyzeResponse.fromPlan(
                viewCompiler.compile(req.viewSql(), ctx.schema(), ctx.effectiveConfig(), opts));
    }

    /** Lists read-only database views and fetches their definitions when metadata permissions allow. */
    public LiveViewsIntrospectResponse introspectLiveViews(
            String project, LiveViewsIntrospectRequest req
    ) throws SQLException {
        if (req == null || req.jdbcUrl() == null || req.jdbcUrl().isBlank()) {
            throw new IllegalArgumentException("jdbcUrl must not be blank");
        }
        String safeProject = WorkspaceService.sanitizeWorkspaceName(project);
        authz.requirePermission(safeProject, Permission.PROJECT_READ);

        String resolvedUrl = secrets.resolve(req.jdbcUrl());
        JdbcSecurityValidator.validateJdbcUrl(resolvedUrl, props.isPrivateJdbcHostsAllowed());
        String resolvedUser = secrets.resolve(req.username());
        String resolvedPass = resolvePassword(req.password(), req.passwordRef());
        DialectType explicitDialect = parseOptionalDialect(req.dialect());
        DialectType dialect = explicitDialect != null ? explicitDialect : DialectRegistry.detectFromJdbcUrl(resolvedUrl);
        String filter = (req.schemaFilter() == null || req.schemaFilter().isBlank()) ? null : req.schemaFilter().trim();

        List<LiveViewInfo> views = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        try (Connection conn = openConnection(resolvedUrl, resolvedUser, resolvedPass, true)) {
            DatabaseMetaData meta = conn.getMetaData();
            String catalog = (dialect == DialectType.MYSQL && filter != null) ? filter : null;
            String schemaPattern = (dialect != DialectType.MYSQL && filter != null) ? filter : null;
            boolean defWarned = false;
            boolean truncated = false;
            try (ResultSet rs = meta.getTables(catalog, schemaPattern, "%", new String[]{"VIEW"})) {
                while (rs.next()) {
                    String viewSchema = extractViewSchema(rs, dialect);
                    String viewName = rs.getString("TABLE_NAME");
                    if (viewName == null || viewName.isBlank() || !matchesSchemaFilter(viewSchema, filter)) continue;
                    if (views.size() >= MAX_LIVE_VIEWS) {
                        truncated = true;
                        break;
                    }
                    String definitionSql = null;
                    try {
                        definitionSql = lookupViewDefinition(conn, dialect, viewSchema, viewName);
                    } catch (SQLException ex) {
                        if (!defWarned) {
                            defWarned = true;
                            warnings.add("View definition SQL unavailable for one or more views due to database metadata restrictions.");
                            log.debug("View definition metadata lookup skipped: {}", ex.getClass().getSimpleName());
                        }
                    }
                    String qualified = (viewSchema != null && !viewSchema.isBlank())
                            ? viewSchema + "." + viewName : viewName;
                    views.add(new LiveViewInfo(viewSchema, viewName, qualified, definitionSql));
                }
            }
            if (truncated) {
                warnings.add("View listing truncated at " + MAX_LIVE_VIEWS
                        + " views; specify schemaFilter to inspect a specific schema.");
            }
        }
        return new LiveViewsIntrospectResponse(views, warnings);
    }

    /** Produces a read-only target-schema DDL provisioning plan against a live database. */
    public ProvisionPlan planTargetSchema(
            String project, TargetSchemaPlanRequest req
    ) throws IOException, SQLException {
        if (req == null || req.jdbcUrl() == null || req.jdbcUrl().isBlank()) {
            throw new IllegalArgumentException("jdbcUrl must not be blank");
        }
        WorkspaceService.WorkspaceContext ctx = workspaceService.loadWorkspaceContext(
                project, null, Permission.RUN_EXECUTE);

        String resolvedUrl = secrets.resolve(req.jdbcUrl());
        JdbcSecurityValidator.validateJdbcUrl(resolvedUrl, props.isPrivateJdbcHostsAllowed());
        String resolvedUser = secrets.resolve(req.username());
        String resolvedPass = resolvePassword(req.password(), req.passwordRef());

        ProvisionMode mode = parseProvisionMode(req.mode());
        ProvisionOptions opts = new ProvisionOptions(
                mode,
                req.deferForeignKeys() == null || req.deferForeignKeys(),
                req.includeCheckConstraints() == null || req.includeCheckConstraints(),
                Boolean.TRUE.equals(req.allowProtectedHost()),
                false, null, ctx.effectiveConfig().getProtectedHostPatterns());
        DialectType dialect = resolveTargetDialect(req.dialect(), req.dataSourceId(), ctx.effectiveConfig(), resolvedUrl);
        List<TableDef> scopedTables = resolveScopedTables(
                ctx.schema(), ctx.effectiveConfig(), req.dataSourceId(), req.subsetTables(), req.includeChildTables());

        try (Connection conn = openConnection(resolvedUrl, resolvedUser, resolvedPass, true)) {
            return TargetSchemaProvisioner.plan(conn, dialect, scopedTables, opts, resolvedUrl);
        }
    }

    /** Enforces RBAC + SSRF + protected-host + destructive confirmation gates, applies DDL, and records audit event. */
    public ProvisionResult applyTargetSchema(
            String project, TargetSchemaApplyRequest req
    ) throws IOException, SQLException {
        if (req == null || req.jdbcUrl() == null || req.jdbcUrl().isBlank()) {
            throw new IllegalArgumentException("jdbcUrl must not be blank");
        }
        ProvisionMode mode = parseProvisionMode(req.mode());
        Permission required = mode == ProvisionMode.CLEAN_RECREATE ? Permission.PROJECT_EDIT : Permission.RUN_EXECUTE;
        WorkspaceService.WorkspaceContext ctx = workspaceService.loadWorkspaceContext(project, null, required);

        String resolvedUrl = secrets.resolve(req.jdbcUrl());
        String resolvedUser = secrets.resolve(req.username());
        String resolvedPass = resolvePassword(req.password(), req.passwordRef());
        boolean applyFksNow = req.applyForeignKeysNow() == null || req.applyForeignKeysNow();

        ProvisionOptions opts = new ProvisionOptions(
                mode,
                req.deferForeignKeys() == null || req.deferForeignKeys(),
                req.includeCheckConstraints() == null || req.includeCheckConstraints(),
                Boolean.TRUE.equals(req.allowProtectedHost()),
                Boolean.TRUE.equals(req.confirmDestructiveRecreate()),
                req.confirmTargetToken(),
                ctx.effectiveConfig().getProtectedHostPatterns());
        TargetSchemaProvisioner.validateSafetyGates(resolvedUrl, opts, props.isPrivateJdbcHostsAllowed());

        DialectType dialect = resolveTargetDialect(req.dialect(), req.dataSourceId(), ctx.effectiveConfig(), resolvedUrl);
        List<TableDef> scopedTables = resolveScopedTables(
                ctx.schema(), ctx.effectiveConfig(), req.dataSourceId(), req.subsetTables(), req.includeChildTables());

        ProvisionResult result;
        try (Connection conn = openConnection(resolvedUrl, resolvedUser, resolvedPass, false)) {
            ProvisionPlan plan = TargetSchemaProvisioner.plan(conn, dialect, scopedTables, opts, resolvedUrl);
            result = TargetSchemaProvisioner.apply(
                    conn, plan, opts, resolvedUrl, props.isPrivateJdbcHostsAllowed(), applyFksNow);
        }
        recordProvisionAudit(ctx.safeName(), req.dataSourceId(), result);
        return result;
    }

    /** Additive pre-load helper creating missing schemas/tables with deferred FKs prior to Direct JDBC load. */
    public ProvisionPlan provisionMissingTablesBeforeLoad(
            Connection conn, DialectType dialect, List<TableDef> tables,
            ProjectConfig cfg, String jdbcUrl, boolean allowProtectedHost
    ) throws SQLException {
        return provisionMissingTablesBeforeLoad(
                conn, dialect, tables, cfg, jdbcUrl, allowProtectedHost, props.isPrivateJdbcHostsAllowed());
    }

    /** Static pre-load helper for orchestrators holding {@link SdgProperties}. */
    public static ProvisionPlan provisionMissingTablesBeforeLoad(
            Connection conn, DialectType dialect, List<TableDef> tables,
            ProjectConfig cfg, String jdbcUrl, boolean allowProtectedHost, boolean allowPrivateHosts
    ) throws SQLException {
        List<String> protectedPatterns = cfg != null ? cfg.getProtectedHostPatterns() : null;
        ProvisionOptions opts = new ProvisionOptions(
                ProvisionMode.CREATE_MISSING, true, true, allowProtectedHost, false, null, protectedPatterns);
        TargetSchemaProvisioner.validateSafetyGates(jdbcUrl, opts, allowPrivateHosts);
        ProvisionPlan plan = TargetSchemaProvisioner.plan(conn, dialect, tables, opts, jdbcUrl);
        if (plan.hasPendingChanges()) {
            TargetSchemaProvisioner.apply(conn, plan, opts, jdbcUrl, allowPrivateHosts, false);
        }
        return plan;
    }

    private void recordProvisionAudit(String safeProject, String dataSourceId, ProvisionResult result) {
        SdgPrincipal caller = authz.currentPrincipal();
        String targetEnv = (dataSourceId != null && !dataSourceId.isBlank())
                ? dataSourceId.trim()
                : result.dialect().name();
        Map<String, Object> auditMeta = new LinkedHashMap<>();
        auditMeta.put("mode", result.mode().name());
        auditMeta.put("dialect", result.dialect().name());
        auditMeta.put("schemasCreated", result.schemasCreated());
        auditMeta.put("tablesDropped", result.tablesDropped());
        auditMeta.put("tablesCreated", result.tablesCreated());
        auditMeta.put("foreignKeysAdded", result.foreignKeysAdded());
        auditMeta.put("tablesSkippedExisting", result.tablesSkippedExisting());
        auditStore.record(
                caller.userId(), caller.email(), "SCHEMA_PROVISIONED",
                safeProject, targetEnv, auditMeta);
    }

    private List<TableDef> resolveScopedTables(
            SchemaModel schema, ProjectConfig cfg, String dataSourceId,
            List<String> subsetTables, Boolean includeChildTables
    ) {
        if (schema == null || schema.tableCount() == 0) {
            throw new IllegalArgumentException("Project schema contains no tables to provision");
        }
        ProjectConfig planCfg = new ProjectConfig();
        planCfg.setDialect(cfg.getDialect());
        planCfg.setLogicalForeignKeys(cfg.getLogicalForeignKeys());
        planCfg.setTables(cfg.getTables());
        planCfg.setProjectTables(cfg.getProjectTables());

        List<String> effectiveSubset = selectEffectiveSubset(subsetTables, cfg);
        boolean isProjectScopeDefault = (subsetTables == null || subsetTables.isEmpty())
                && (cfg.getSubsetTables() == null || cfg.getSubsetTables().isEmpty());
        if (!effectiveSubset.isEmpty() && !isProjectScopeDefault) {
            planCfg.setSubsetTables(effectiveSubset);
            planCfg.setIncludeChildTables(includeChildTables != null ? includeChildTables : cfg.isIncludeChildTables());
        }
        GenerationPlan genPlan = dependencyPlanner.plan(schema, planCfg);
        String dsFilter = (dataSourceId == null || dataSourceId.isBlank()) ? null : dataSourceId.trim();
        List<TableDef> ordered = new ArrayList<>(genPlan.insertOrder().size());
        for (TablePlan tp : genPlan.insertOrder()) {
            if (dsFilter == null || matchesDataSource(tp.table(), dsFilter)) {
                ordered.add(tp.table());
            }
        }
        if (ordered.isEmpty()) {
            throw new IllegalArgumentException("No tables matched the requested target-schema scope");
        }
        return ordered;
    }

    private static List<String> selectEffectiveSubset(List<String> requestSubset, ProjectConfig cfg) {
        if (requestSubset != null && !requestSubset.isEmpty()) return List.copyOf(requestSubset);
        if (cfg.getSubsetTables() != null && !cfg.getSubsetTables().isEmpty()) return List.copyOf(cfg.getSubsetTables());
        if (cfg.getProjectTables() != null && !cfg.getProjectTables().isEmpty()) return List.copyOf(cfg.getProjectTables());
        return List.of();
    }

    private static boolean matchesDataSource(TableDef table, String dsFilter) {
        String tableDs = table.id().dataSource();
        if (tableDs == null || tableDs.isBlank()) {
            return "default".equalsIgnoreCase(dsFilter) || "primary".equalsIgnoreCase(dsFilter);
        }
        return tableDs.equalsIgnoreCase(dsFilter);
    }

    private static DialectType resolveTargetDialect(
            String requestedDialect, String dataSourceId, ProjectConfig cfg, String resolvedUrl
    ) {
        DialectType explicit = parseOptionalDialect(requestedDialect);
        if (explicit != null) return explicit;
        if (dataSourceId != null && !dataSourceId.isBlank()) {
            DataSourceConfig ds = cfg.findDataSource(dataSourceId.trim()).orElse(null);
            if (ds != null && ds.getDialect() != null) return ds.getDialect();
        }
        if (cfg.getDialect() != null && cfg.getDialect() != DialectType.GENERIC) return cfg.getDialect();
        return DialectRegistry.detectFromJdbcUrl(resolvedUrl);
    }

    private String resolvePassword(String rawPassword, String passwordRef) {
        return (passwordRef != null && !passwordRef.isBlank())
                ? secrets.resolve(passwordRef.trim()) : secrets.resolve(rawPassword);
    }

    private static Connection openConnection(String url, String user, String pass, boolean readOnly) throws SQLException {
        Connection conn = DriverManager.getConnection(url, user, pass);
        if (readOnly) {
            try {
                conn.setReadOnly(true);
            } catch (SQLException ex) {
                log.debug("Target JDBC driver ignored read-only hint: {}", ex.getClass().getSimpleName());
            }
        }
        return conn;
    }

    private static String extractViewSchema(ResultSet rs, DialectType dialect) throws SQLException {
        String schem = rs.getString("TABLE_SCHEM");
        if (schem != null && !schem.isBlank()) return schem;
        if (dialect == DialectType.MYSQL) {
            String cat = rs.getString("TABLE_CAT");
            if (cat != null && !cat.isBlank()) return cat;
        }
        return null;
    }

    private static boolean matchesSchemaFilter(String viewSchema, String filter) {
        if (filter != null) return viewSchema != null && filter.equalsIgnoreCase(viewSchema);
        return viewSchema == null || !SYSTEM_SCHEMAS_UPPER.contains(viewSchema.toUpperCase(Locale.ROOT));
    }

    static String resolveViewDefinitionQuery(DialectType dialect, boolean hasSchema) {
        return switch (dialect == null ? DialectType.GENERIC : dialect) {
            case ORACLE -> hasSchema ? SQL_VIEW_DEF_ORACLE_SCHEMA : SQL_VIEW_DEF_ORACLE_USER;
            case DB2_LUW -> hasSchema ? SQL_VIEW_DEF_DB2_LUW_SCHEMA : SQL_VIEW_DEF_DB2_LUW_NAME;
            case DB2_ZOS -> hasSchema ? SQL_VIEW_DEF_DB2_ZOS_SCHEMA : SQL_VIEW_DEF_DB2_ZOS_NAME;
            case SQL_SERVER -> hasSchema ? SQL_VIEW_DEF_MSSQL_SCHEMA : SQL_VIEW_DEF_MSSQL_NAME;
            case POSTGRESQL, MYSQL, GENERIC -> hasSchema ? SQL_VIEW_DEF_WITH_SCHEMA : SQL_VIEW_DEF_BY_NAME;
        };
    }

    private static String lookupViewDefinition(
            Connection conn, DialectType dialect, String viewSchema, String viewName
    ) throws SQLException {
        boolean hasSchema = viewSchema != null && !viewSchema.isBlank();
        String sql = resolveViewDefinitionQuery(dialect, hasSchema);
        String fallbackSql = hasSchema ? SQL_VIEW_DEF_WITH_SCHEMA : SQL_VIEW_DEF_BY_NAME;
        try {
            return querySingleViewDefinition(conn, sql, hasSchema, viewSchema, viewName);
        } catch (SQLException ex) {
            if (!sql.equals(fallbackSql)) {
                return querySingleViewDefinition(conn, fallbackSql, hasSchema, viewSchema, viewName);
            }
            throw ex;
        }
    }

    private static String querySingleViewDefinition(
            Connection conn, String sql, boolean hasSchema, String viewSchema, String viewName
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setQueryTimeout(METADATA_QUERY_TIMEOUT_SECONDS);
            if (hasSchema) {
                ps.setString(1, viewSchema.toLowerCase(Locale.ROOT));
                ps.setString(2, viewName.toLowerCase(Locale.ROOT));
            } else {
                ps.setString(1, viewName.toLowerCase(Locale.ROOT));
            }
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    String def = rs.getString(1);
                    return (def == null || def.isBlank()) ? null : def.trim();
                }
            }
        }
        return null;
    }

    private static ViewSynthesisModels.ApplyMode parseApplyMode(String raw) {
        if (raw == null || raw.isBlank()) return ViewSynthesisModels.ApplyMode.MERGE_PROJECT_RULES;
        try {
            return ViewSynthesisModels.ApplyMode.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Invalid applyMode; expected MERGE_PROJECT_RULES or SAVE_SCENARIO.");
        }
    }

    private static ProvisionMode parseProvisionMode(String raw) {
        if (raw == null || raw.isBlank()) return ProvisionMode.CREATE_MISSING;
        try {
            return ProvisionMode.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Invalid mode; expected CREATE_MISSING or CLEAN_RECREATE.");
        }
    }

    private static DialectType parseOptionalDialect(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return DialectType.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Unsupported SQL dialect value.");
        }
    }
}
