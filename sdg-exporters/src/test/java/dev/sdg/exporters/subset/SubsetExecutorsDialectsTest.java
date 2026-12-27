package dev.sdg.exporters.subset;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.SubsetConfig;
import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.planner.CompositeKey;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableId;
import dev.sdg.exporters.RelationalSubsetResolver;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SubsetExecutorsDialectsTest {

    @Test
    void tempTableSqlHelperFormatsAllDialectsTypesAndCleanupPaths() throws Exception {
        List<ColumnDef> allTypeCols = List.of(
                ColumnDef.builder("C_INT", LogicalType.INTEGER).nullable(false).build(),
                ColumnDef.builder("C_BIG", LogicalType.BIGINT).nullable(false).build(),
                ColumnDef.builder("C_DEC", LogicalType.DECIMAL).precision(12).scale(2).nullable(false).build(),
                ColumnDef.builder("C_DBL", LogicalType.DOUBLE).nullable(false).build(),
                ColumnDef.builder("C_BOOL", LogicalType.BOOLEAN).nullable(false).build(),
                ColumnDef.builder("C_DATE", LogicalType.DATE).nullable(false).build(),
                ColumnDef.builder("C_TIME", LogicalType.TIME).nullable(false).build(),
                ColumnDef.builder("C_TS", LogicalType.TIMESTAMP).nullable(false).build(),
                ColumnDef.builder("C_UUID", LogicalType.UUID).nullable(false).build(),
                ColumnDef.builder("C_STR", LogicalType.STRING).length(40).nullable(false).build(),
                ColumnDef.builder("C_STR_DEF", LogicalType.STRING).nullable(false).build()
        );

        List<String> executedSql = new ArrayList<>();
        Connection proxyConn = recordingConnection(executedSql, false, true);

        for (DialectType dt : DialectType.values()) {
            DatabaseDialect dialect = DialectRegistry.get(dt);
            List<String> created = new ArrayList<>();
            String tname = TempTableSqlHelper.createTempTable(proxyConn, dialect, "RUN-1!", 0, allTypeCols, created);
            assertThat(tname).isNotBlank();
            assertThat(created).hasSize(1);
            TempTableSqlHelper.cleanupTempTables(proxyConn, dialect, created, true);
        }

        assertThat(executedSql).anyMatch(s -> s.startsWith("DECLARE GLOBAL TEMPORARY TABLE SESSION."));
        assertThat(executedSql).anyMatch(s -> s.startsWith("CREATE PRIVATE TEMPORARY TABLE "));
        assertThat(executedSql).anyMatch(s -> s.startsWith("CREATE TEMP TABLE "));
        assertThat(executedSql).anyMatch(s -> s.startsWith("CREATE TEMPORARY TABLE "));
        assertThat(executedSql).anyMatch(s -> s.contains("#sdg_sub_"));
        assertThat(executedSql).anyMatch(s -> s.startsWith("DROP TABLE IF EXISTS "));
        assertThat(executedSql).anyMatch(s -> s.startsWith("DROP TABLE ") && !s.contains("IF EXISTS"));

        assertThat(TempTableSqlHelper.sanitizeIdentifier("", 20)).isEqualTo("sdg_sub_t");
        assertThat(TempTableSqlHelper.notNullPredicate(
                DialectRegistry.get(DialectType.GENERIC), "a", List.of("K1", "K2")))
                .contains("a.\"K1\" IS NOT NULL AND a.\"K2\" IS NOT NULL");
        assertThat(TempTableSqlHelper.notExistsPredicate(
                DialectRegistry.get(DialectType.GENERIC), "s", "T_TMP", "t", List.of("K1")))
                .contains("NOT EXISTS (SELECT 1 FROM T_TMP t WHERE");

        Connection failingDropConn = recordingConnection(executedSql, true, false);
        TempTableSqlHelper.cleanupTempTables(failingDropConn, DialectRegistry.get(DialectType.POSTGRESQL),
                new ArrayList<>(List.of("tmp_a")), true);
    }

    @Test
    void standbyReplicaDetectorHandlesErrorsAndStandbySqlExceptions() {
        Connection errConn = (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
                (p, m, a) -> {
                    if ("isReadOnly".equals(m.getName())) return false;
                    if ("createStatement".equals(m.getName())) throw new SQLException("permission denied", "42501");
                    return null;
                });
        assertThat(StandbyReplicaDetector.isReadOnlyOrStandby(errConn, DialectType.POSTGRESQL)).isFalse();
        assertThat(StandbyReplicaDetector.isReadOnlyOrStandby(errConn, DialectType.GENERIC)).isFalse();

        Connection roConn = (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
                (p, m, a) -> "isReadOnly".equals(m.getName()) ? true : null);
        assertThat(StandbyReplicaDetector.isReadOnlyOrStandby(roConn, DialectType.GENERIC)).isTrue();
        assertThat(StandbyReplicaDetector.isReadOnlyOrStandby(null, DialectType.GENERIC)).isFalse();

        assertThat(StandbyReplicaDetector.isTempTablePermissionOrStandbyError(null)).isFalse();
        assertThat(StandbyReplicaDetector.isTempTablePermissionOrStandbyError(
                new SQLException("cannot execute in a read-only transaction", "25006"))).isTrue();
        assertThat(StandbyReplicaDetector.isTempTablePermissionOrStandbyError(
                new SQLException("no user temporary tablespace", "42000", -286))).isTrue();
        assertThat(StandbyReplicaDetector.isTempTablePermissionOrStandbyError(
                new SQLException("ORA-01031: insufficient privileges", "42000", 1031))).isTrue();
        assertThat(StandbyReplicaDetector.isTempTablePermissionOrStandbyError(
                new SQLException("ER_CANT_REOPEN_TABLE: Can't reopen table", "HY000", 1137))).isTrue();
        assertThat(StandbyReplicaDetector.isTempTablePermissionOrStandbyError(
                new SQLException("connection reset", "08006"))).isFalse();
    }

    @Test
    void outOfCoreResolverHandlesZeroDepthSelfRefAndNoPkWarnings() throws Exception {
        String ddl = """
                CREATE TABLE ORG (ID INT PRIMARY KEY, PARENT_ID INT, FOREIGN KEY (PARENT_ID) REFERENCES ORG(ID));
                CREATE TABLE NOPK_LOG (ORG_ID INT REFERENCES ORG(ID), MSG VARCHAR(50));
                """;
        SchemaModel schema = new DdlSchemaParser().parse(ddl, DialectType.GENERIC);
        String url = "jdbc:h2:mem:ooc_cov_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1";
        try (Connection conn = DriverManager.getConnection(url, "sa", ""); Statement st = conn.createStatement()) {
            st.execute(ddl);
            st.execute("INSERT INTO ORG VALUES (1, NULL), (2, 1), (3, 2)");
            st.execute("INSERT INTO NOPK_LOG VALUES (3, 'a')");

            SubsetConfig oocSelfRef = new SubsetConfig();
            oocSelfRef.setEnabled(true);
            oocSelfRef.setAnchorTable("ORG");
            oocSelfRef.setMode(SubsetConfig.SampleMode.ROW_COUNT);
            oocSelfRef.setRowCount(1);
            oocSelfRef.setWhereClause("ID = 3");
            oocSelfRef.setIncludeDownward(true);
            oocSelfRef.setIncludeUpward(true);
            oocSelfRef.setIncludeSelfRefAncestors(true);
            oocSelfRef.setMaxDownwardDepth(1);
            oocSelfRef.setExecutionMode(SubsetConfig.SubsetExecutionMode.OUT_OF_CORE);
            oocSelfRef.setSpillThresholdKeys(50);

            RelationalSubsetResolver resolver = new RelationalSubsetResolver();
            try (RelationalSubsetResolver.ResolvedSubset res = resolver.resolve(
                    conn, DialectType.GENERIC, schema, new ProjectConfig(), oocSelfRef, null, 42L)) {
                assertThat(res.selectedKeys().get(TableId.of("ORG"))).hasSize(3);
                assertThat(res.noPkTables()).contains(TableId.of("NOPK_LOG"));
                assertThat(res.warnings()).anyMatch(w -> w.contains("PRIMARY KEY"));
            }
        }
    }

    @Test
    void taggedKeyCodecRoundTripsMixedTypesAndRejectsInvalidTags() {
        CompositeKey mixed = CompositeKey.of(List.of(1L, "hi", new BigDecimal("1.25"), LocalDate.of(2026, 1, 1)));
        byte[] encoded = TaggedKeyCodec.encodeKey(mixed);
        assertThat(TaggedKeyCodec.decodeKey(encoded)).isEqualTo(mixed);
        encoded[4] = (byte) 99;
        assertThatThrownBy(() -> TaggedKeyCodec.decodeKey(encoded))
                .isInstanceOf(java.io.UncheckedIOException.class);
    }

    @Test
    void sqlServerTempTableSubsetUsesTopInsteadOfUnorderedOffsetFetch() throws Exception {
        DatabaseDialect mssql = DialectRegistry.get(DialectType.SQL_SERVER);
        assertThat(SubsetSqlSupport.applyLimit(mssql, "SELECT [ID] FROM [DBO].[PARENTS]", 50))
                .isEqualTo("SELECT TOP (50) [ID] FROM [DBO].[PARENTS]");
        assertThat(SubsetSqlSupport.applyLimit(mssql, "SELECT DISTINCT [c].[ID] FROM [DBO].[CHILDREN] c", 25))
                .isEqualTo("SELECT DISTINCT TOP (25) [c].[ID] FROM [DBO].[CHILDREN] c");

        String ddl = """
                CREATE TABLE PARENTS (ID INT PRIMARY KEY);
                CREATE TABLE CHILDREN (ID INT PRIMARY KEY, PARENT_ID INT REFERENCES PARENTS(ID));
                """;
        SchemaModel schema = new DdlSchemaParser().parse(ddl, DialectType.SQL_SERVER);
        List<String> executedSql = new ArrayList<>();
        Connection rec = recordingSqlServerTempConnection(executedSql);
        SubsetConfig cfg = new SubsetConfig();
        cfg.setEnabled(true);
        cfg.setAnchorTable("PARENTS");
        cfg.setMode(SubsetConfig.SampleMode.ROW_COUNT);
        cfg.setRowCount(2);
        cfg.setMaxRowsPerTable(3);
        cfg.setUseCatalogRowEstimates(false);
        cfg.setExecutionMode(SubsetConfig.SubsetExecutionMode.TEMP_TABLE);

        // Anchor count=100_000 (> SMALL_ANCHOR_DETERMINISTIC_LIMIT) triggers direct INSERT INTO ... SELECT with limit
        try (RelationalSubsetResolver.ResolvedSubset res = new RelationalSubsetResolver().resolve(
                rec, DialectType.SQL_SERVER, schema, new ProjectConfig(), cfg, null, 7L)) {
            assertThat(res.selectedRowCounts().get("dbo.PARENTS")).isPositive();
        }
        assertThat(executedSql).anyMatch(s -> s.contains("SELECT TOP (2)"));
        assertThat(executedSql).anyMatch(s -> s.contains("SELECT DISTINCT TOP (3)"));
        for (String sql : executedSql) {
            if (sql.contains("OFFSET")) {
                assertThat(sql).as("T-SQL OFFSET requires ORDER BY: %s", sql).contains("ORDER BY");
            }
        }
    }

    private static Connection recordingSqlServerTempConnection(List<String> executedSql) {
        Statement st = (Statement) Proxy.newProxyInstance(
                Statement.class.getClassLoader(), new Class<?>[]{Statement.class},
                (p, m, a) -> switch (m.getName()) {
                    case "execute" -> { executedSql.add((String) a[0]); yield true; }
                    case "executeUpdate" -> { executedSql.add((String) a[0]); yield 1; }
                    case "executeQuery" -> {
                        String q = (String) a[0];
                        executedSql.add(q);
                        int[] row = {0};
                        yield (ResultSet) Proxy.newProxyInstance(
                                ResultSet.class.getClassLoader(), new Class<?>[]{ResultSet.class},
                                (rp, rm, ra) -> switch (rm.getName()) {
                                    case "next" -> q.startsWith("SELECT COUNT") ? (row[0]++ == 0) : (row[0]++ == 0 && !q.contains("DATABASEPROPERTYEX"));
                                    case "getLong" -> q.contains("#sdg_sub_") ? 1L : 100_000L;
                                    case "getObject" -> 1;
                                    case "getInt" -> 1;
                                    case "getString" -> "READ_WRITE";
                                    default -> null;
                                });
                    }
                    case "close" -> null;
                    default -> null;
                });
        PreparedStatement ps = (PreparedStatement) Proxy.newProxyInstance(
                PreparedStatement.class.getClassLoader(), new Class<?>[]{PreparedStatement.class},
                (p, m, a) -> switch (m.getName()) {
                    case "executeQuery" -> (ResultSet) Proxy.newProxyInstance(
                            ResultSet.class.getClassLoader(), new Class<?>[]{ResultSet.class},
                            (rp, rm, ra) -> "next".equals(rm.getName()) ? false : null);
                    case "close" -> null;
                    default -> null;
                });
        var md = (java.sql.DatabaseMetaData) Proxy.newProxyInstance(
                java.sql.DatabaseMetaData.class.getClassLoader(), new Class<?>[]{java.sql.DatabaseMetaData.class},
                (p, m, a) -> "getDatabaseProductName".equals(m.getName()) ? "Microsoft SQL Server" : null);
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
                (p, m, a) -> switch (m.getName()) {
                    case "createStatement" -> st;
                    case "prepareStatement" -> ps;
                    case "getMetaData" -> md;
                    case "getAutoCommit" -> true;
                    case "isReadOnly" -> false;
                    default -> null;
                });
    }

    private static Connection recordingConnection(List<String> executedSql, boolean failExecute, boolean autoCommit) {
        Statement st = (Statement) Proxy.newProxyInstance(
                Statement.class.getClassLoader(), new Class<?>[]{Statement.class},
                (p, m, a) -> switch (m.getName()) {
                    case "execute" -> {
                        if (failExecute) throw new SQLException("boom", "42000");
                        executedSql.add((String) a[0]);
                        yield true;
                    }
                    case "executeQuery" -> (ResultSet) Proxy.newProxyInstance(
                            ResultSet.class.getClassLoader(), new Class<?>[]{ResultSet.class},
                            (rp, rm, ra) -> "next".equals(rm.getName()) ? false : null);
                    case "close" -> null;
                    default -> null;
                });
        PreparedStatement ps = (PreparedStatement) Proxy.newProxyInstance(
                PreparedStatement.class.getClassLoader(), new Class<?>[]{PreparedStatement.class},
                (p, m, a) -> switch (m.getName()) {
                    case "executeBatch" -> new int[0];
                    case "close" -> null;
                    default -> null;
                });
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
                (p, m, a) -> switch (m.getName()) {
                    case "createStatement" -> st;
                    case "prepareStatement" -> ps;
                    case "getAutoCommit" -> autoCommit;
                    case "isReadOnly" -> false;
                    case "rollback" -> {
                        if (failExecute) throw new SQLException("rollback failed");
                        yield null;
                    }
                    default -> null;
                });
    }
}
