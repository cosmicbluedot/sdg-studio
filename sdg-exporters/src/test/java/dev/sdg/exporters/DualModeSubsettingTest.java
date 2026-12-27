package dev.sdg.exporters;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.SubsetConfig;
import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import dev.sdg.exporters.subset.StandbyReplicaDetector;
import dev.sdg.exporters.subset.SubsetSqlSupport;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.sql.*;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class DualModeSubsettingTest {

    private static final String DDL = """
            CREATE TABLE PARENTS (
                ID INT PRIMARY KEY,
                NAME VARCHAR(40) NOT NULL
            );
            CREATE TABLE CHILDREN (
                ID INT PRIMARY KEY,
                PARENT_ID INT NOT NULL REFERENCES PARENTS(ID),
                TAG VARCHAR(40) NOT NULL
            );
            """;

    private static Connection openSeededDb() throws SQLException {
        String url = "jdbc:h2:mem:dual_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1";
        Connection conn = DriverManager.getConnection(url, "sa", "");
        try (Statement st = conn.createStatement()) {
            st.execute(DDL);
            for (int p = 1; p <= 20; p++) {
                st.execute("INSERT INTO PARENTS VALUES (" + p + ", 'Parent-" + p + "')");
                st.execute("INSERT INTO CHILDREN VALUES (" + (p * 10 + 1) + ", " + p + ", 'A')");
                st.execute("INSERT INTO CHILDREN VALUES (" + (p * 10 + 2) + ", " + p + ", 'B')");
            }
        }
        return conn;
    }

    @Test
    void standbyReplicaDetectorFlagsReadOnlyAndDialectTempTablePermissionErrors() throws Exception {
        try (Connection conn = openSeededDb()) {
            assertThat(StandbyReplicaDetector.isReadOnlyOrStandby(conn, DialectType.GENERIC)).isFalse();
            Connection roProxy = readOnlyConnectionProxy(conn);
            assertThat(StandbyReplicaDetector.isReadOnlyOrStandby(roProxy, DialectType.POSTGRESQL)).isTrue();
        }

        assertThat(StandbyReplicaDetector.isTempTablePermissionOrStandbyError(
                new SQLException("read-only transaction", "25006"))).isTrue();
        assertThat(StandbyReplicaDetector.isTempTablePermissionOrStandbyError(
                new SQLException("permission denied", "42501"))).isTrue();
        assertThat(StandbyReplicaDetector.isTempTablePermissionOrStandbyError(
                new SQLException("no USER TEMPORARY tablespace", "57011", -286))).isTrue();
        assertThat(StandbyReplicaDetector.isTempTablePermissionOrStandbyError(
                new SQLException("ORA-01031: insufficient privileges", "42000", 1031))).isTrue();
        assertThat(StandbyReplicaDetector.isTempTablePermissionOrStandbyError(
                new SQLException("Can't reopen table", "HY000", 1137))).isTrue();
        assertThat(StandbyReplicaDetector.isTempTablePermissionOrStandbyError(
                new SQLException("syntax error", "42000", 99999))).isFalse();
    }

    @Test
    void autoModeFallsBackToOutOfCoreOnReadOnlyStandbyAndTempDdlErrorsAndClosesSpillResources() throws Exception {
        SchemaModel schema = new DdlSchemaParser().parse(DDL, DialectType.GENERIC);
        try (Connection conn = openSeededDb()) {
            SubsetConfig cfg = new SubsetConfig();
            cfg.setEnabled(true);
            cfg.setAnchorTable("PARENTS");
            cfg.setMode(SubsetConfig.SampleMode.ROW_COUNT);
            cfg.setRowCount(5);
            cfg.setExecutionMode(SubsetConfig.SubsetExecutionMode.AUTO);

            // 1. Read-only standby proxy triggers OUT_OF_CORE fallback automatically
            Connection roConn = readOnlyConnectionProxy(conn);
            try (RelationalSubsetResolver.ResolvedSubset roRes = new RelationalSubsetResolver().resolve(
                    roConn, DialectType.GENERIC, schema, new ProjectConfig(), cfg, null, 42L)) {
                assertThat(roRes.selectedRowCounts().get("PARENTS")).isEqualTo(5L);
                assertThat(roRes.selectedRowCounts().get("CHILDREN")).isEqualTo(10L);
                assertThat(roRes.warnings()).anyMatch(w -> w.contains("OUT_OF_CORE"));
            }

            // 2. Temp DDL permission error triggers OUT_OF_CORE fallback automatically
            Connection denyTempConn = denyTempDdlConnectionProxy(conn);
            try (RelationalSubsetResolver.ResolvedSubset fallbackRes = new RelationalSubsetResolver().resolve(
                    denyTempConn, DialectType.GENERIC, schema, new ProjectConfig(), cfg, null, 42L)) {
                assertThat(fallbackRes.selectedRowCounts().get("PARENTS")).isEqualTo(5L);
                assertThat(fallbackRes.warnings()).anyMatch(w -> w.contains("OUT_OF_CORE"));
            }

            // 3. Explicit TEMP_TABLE mode resolves cleanly on writable connection without calling setReadOnly(true)
            cfg.setExecutionMode(SubsetConfig.SubsetExecutionMode.TEMP_TABLE);
            try (RelationalSubsetResolver.ResolvedSubset tempRes = new RelationalSubsetResolver().resolve(
                    conn, DialectType.GENERIC, schema, new ProjectConfig(), cfg, null, 42L)) {
                assertThat(tempRes.selectedRowCounts().get("PARENTS")).isEqualTo(5L);
                assertThat(tempRes.selectedRowCounts().get("CHILDREN")).isEqualTo(10L);
                assertThat(conn.isReadOnly()).isFalse();
            }
        }
    }

    @Test
    void outOfCoreModeResolvesRichMultiTableClosureSelfRefsFullCopyCapsAndPermutedFks() throws Exception {
        String richDdl = """
                CREATE TABLE REGIONS (CODE VARCHAR(10) PRIMARY KEY, NAME VARCHAR(40) NOT NULL);
                CREATE TABLE LOOKUP_SITES (ID INT PRIMARY KEY, REGION_CODE VARCHAR(10) NOT NULL REFERENCES REGIONS(CODE));
                CREATE TABLE TENANT_ENTITIES (
                    TENANT_ID INT NOT NULL,
                    ENTITY_DATE DATE NOT NULL,
                    EXT_CODE VARCHAR(20) NOT NULL UNIQUE,
                    PRIMARY KEY (TENANT_ID, ENTITY_DATE)
                );
                CREATE TABLE PERMUTED_CHILDREN (
                    ID INT PRIMARY KEY,
                    E_DATE DATE NOT NULL,
                    T_ID INT NOT NULL,
                    FOREIGN KEY (E_DATE, T_ID) REFERENCES TENANT_ENTITIES(ENTITY_DATE, TENANT_ID)
                );
                CREATE TABLE UNIQUE_REF_CHILDREN (
                    ID INT PRIMARY KEY,
                    EXT_CODE VARCHAR(20) NOT NULL REFERENCES TENANT_ENTITIES(EXT_CODE)
                );
                CREATE TABLE ORG_NODES (
                    ID INT PRIMARY KEY,
                    PARENT_ID INT REFERENCES ORG_NODES(ID)
                );
                """;
        SchemaModel richSchema = new DdlSchemaParser().parse(richDdl, DialectType.GENERIC);
        String url = "jdbc:h2:mem:ooc_rich_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1";
        try (Connection conn = DriverManager.getConnection(url, "sa", "")) {
            try (Statement st = conn.createStatement()) {
                st.execute(richDdl);
                st.execute("INSERT INTO REGIONS VALUES ('NA', 'North'), ('EU', 'Europe')");
                st.execute("INSERT INTO LOOKUP_SITES VALUES (1, 'NA')");
                for (int i = 1; i <= 5; i++) {
                    st.execute("INSERT INTO TENANT_ENTITIES VALUES (" + i + ", DATE '2026-01-0" + i + "', 'EXT-" + i + "')");
                    st.execute("INSERT INTO PERMUTED_CHILDREN VALUES (" + (i * 10 + 1) + ", DATE '2026-01-0" + i + "', " + i + ")");
                    st.execute("INSERT INTO PERMUTED_CHILDREN VALUES (" + (i * 10 + 2) + ", DATE '2026-01-0" + i + "', " + i + ")");
                    st.execute("INSERT INTO UNIQUE_REF_CHILDREN VALUES (" + i + ", 'EXT-" + i + "')");
                }
                st.execute("INSERT INTO ORG_NODES VALUES (1, NULL), (2, 1), (3, 2)");
            }

            SubsetConfig cfg = new SubsetConfig();
            cfg.setEnabled(true);
            cfg.setAnchorTable("TENANT_ENTITIES");
            cfg.setMode(SubsetConfig.SampleMode.PERCENT);
            cfg.setPercent(100.0);
            cfg.setMaxAnchorRows(3);
            cfg.setMaxChildrenPerParent(1);
            cfg.setMaxDownwardDepth(2);
            cfg.setMaxRowsPerTable(2);
            cfg.setFullCopyTables(java.util.List.of("LOOKUP_SITES"));
            cfg.setExecutionMode(SubsetConfig.SubsetExecutionMode.OUT_OF_CORE);
            cfg.setSpillThresholdKeys(2);

            try (RelationalSubsetResolver.ResolvedSubset res = new RelationalSubsetResolver().resolve(
                    conn, DialectType.GENERIC, richSchema, new ProjectConfig(), cfg, null, 42L)) {
                assertThat(res.selectedRowCounts().get("TENANT_ENTITIES")).isEqualTo(3L);
                assertThat(res.selectedRowCounts().get("REGIONS")).isEqualTo(1L);
                assertThat(res.truncatedTables()).contains("TENANT_ENTITIES", "PERMUTED_CHILDREN");
            }

            // Upward truncation + self-ref ancestors in OUT_OF_CORE mode
            SubsetConfig upCfg = new SubsetConfig();
            upCfg.setEnabled(true);
            upCfg.setAnchorTable("UNIQUE_REF_CHILDREN");
            upCfg.setMode(SubsetConfig.SampleMode.ROW_COUNT);
            upCfg.setRowCount(4);
            upCfg.setMaxRowsPerTable(2);
            upCfg.setExecutionMode(SubsetConfig.SubsetExecutionMode.OUT_OF_CORE);
            try (RelationalSubsetResolver.ResolvedSubset upRes = new RelationalSubsetResolver().resolve(
                    conn, DialectType.GENERIC, richSchema, new ProjectConfig(), upCfg, null, 42L)) {
                assertThat(upRes.zeroOrphanGuaranteed()).isFalse();
            }

            SubsetConfig emptyCfg = new SubsetConfig();
            emptyCfg.setEnabled(true);
            emptyCfg.setAnchorTable("ORG_NODES");
            emptyCfg.setMode(SubsetConfig.SampleMode.WHERE_ONLY);
            emptyCfg.setWhereClause("ID = 9999");
            emptyCfg.setExecutionMode(SubsetConfig.SubsetExecutionMode.OUT_OF_CORE);
            try (RelationalSubsetResolver.ResolvedSubset emptyRes = new RelationalSubsetResolver().resolve(
                    conn, DialectType.GENERIC, richSchema, new ProjectConfig(), emptyCfg, null, 42L)) {
                assertThat(emptyRes.warnings()).anyMatch(w -> w.contains("matched 0 rows"));
            }
        }
    }

    @Test
    void catalogRowEstimateSkipsCountStarWhenStatsAvailableAndFallsBackWhenNegative() throws Exception {
        try (Connection conn = openSeededDb(); Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE MOCK_STATS (SCH VARCHAR(40), TBL VARCHAR(40), EST BIGINT)");
            st.execute("INSERT INTO MOCK_STATS VALUES ('PUBLIC', 'PARENTS', 123456)");
            st.execute("INSERT INTO MOCK_STATS VALUES ('PUBLIC', 'CHILDREN', -1)");

            DatabaseDialect mockCatalogDialect = new DatabaseDialect() {
                @Override public DialectType type() { return DialectType.GENERIC; }
                @Override public String defaultSchema() { return "PUBLIC"; }
                @Override public Optional<String> catalogRowEstimateQuery() {
                    return Optional.of("SELECT EST FROM MOCK_STATS WHERE SCH = UPPER(?) AND TBL = UPPER(?)");
                }
            };

            TableDef parents = new TableDef(TableId.of("PARENTS"), java.util.List.of(), java.util.List.of(),
                    java.util.List.of(), java.util.List.of(), java.util.List.of());
            TableDef children = new TableDef(TableId.of("CHILDREN"), java.util.List.of(), java.util.List.of(),
                    java.util.List.of(), java.util.List.of(), java.util.List.of());

            // Uses catalog estimate (123456) instead of COUNT(*) (20)
            assertThat(SubsetSqlSupport.estimateTableRows(conn, mockCatalogDialect, parents, true)).isEqualTo(123456L);
            // Negative (-1) catalog estimate falls back to exact COUNT(*) (40)
            assertThat(SubsetSqlSupport.estimateTableRows(conn, mockCatalogDialect, children, true)).isEqualTo(40L);
            // Disabled catalog estimates falls back to exact COUNT(*) (20)
            assertThat(SubsetSqlSupport.estimateTableRows(conn, mockCatalogDialect, parents, false)).isEqualTo(20L);
        }
    }

    private static Connection readOnlyConnectionProxy(Connection delegate) {
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    if ("isReadOnly".equals(method.getName())) return true;
                    if ("close".equals(method.getName())) return null;
                    return method.invoke(delegate, args);
                });
    }

    private static Connection denyTempDdlConnectionProxy(Connection delegate) {
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    if ("isReadOnly".equals(method.getName())) return false;
                    if ("close".equals(method.getName())) return null;
                    if ("createStatement".equals(method.getName())) {
                        Statement realSt = (Statement) method.invoke(delegate, args);
                        return Proxy.newProxyInstance(
                                Statement.class.getClassLoader(),
                                new Class<?>[]{Statement.class},
                                (sp, sm, sa) -> {
                                    if ("execute".equals(sm.getName()) && sa != null && sa.length > 0
                                            && String.valueOf(sa[0]).toUpperCase().contains("TEMPORARY TABLE")) {
                                        throw new SQLException("permission denied to create temp table", "42501");
                                    }
                                    return sm.invoke(realSt, sa);
                                });
                    }
                    return method.invoke(delegate, args);
                });
    }
}
