package dev.sdg.exporters;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.SubsetConfig;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.planner.CompositeKey;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RelationalSubsetResolverTest {

    private static final String SUBSET_DDL = """
            CREATE TABLE REGIONS (
                CODE VARCHAR(10) PRIMARY KEY,
                NAME VARCHAR(40) NOT NULL
            );
            CREATE TABLE LOOKUP_SITES (
                ID INT PRIMARY KEY,
                REGION_CODE VARCHAR(10) NOT NULL REFERENCES REGIONS(CODE)
            );
            CREATE TABLE TENANT_ENTITIES (
                TENANT_ID INT NOT NULL,
                ENTITY_DATE DATE NOT NULL,
                UPDATED_AT TIMESTAMP NOT NULL,
                EXT_CODE VARCHAR(20) NOT NULL UNIQUE,
                PRIMARY KEY (TENANT_ID, ENTITY_DATE),
                UNIQUE (ENTITY_DATE, TENANT_ID)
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
            CREATE TABLE GRAND_CHILDREN (
                ID INT PRIMARY KEY,
                CHILD_ID INT NOT NULL REFERENCES PERMUTED_CHILDREN(ID)
            );
            CREATE TABLE NO_PK_TAGS (
                CHILD_ID INT NOT NULL REFERENCES PERMUTED_CHILDREN(ID),
                TAG VARCHAR(20)
            );
            CREATE TABLE ORG_NODES (
                ID INT PRIMARY KEY,
                PARENT_ID INT REFERENCES ORG_NODES(ID),
                LABEL VARCHAR(30)
            );
            CREATE TABLE NO_PK_STANDALONE (
                X INT,
                Y VARCHAR(20)
            );
            """;

    private final SchemaModel baseSchema = new DdlSchemaParser().parse(SUBSET_DDL, DialectType.GENERIC);
    private final RelationalSubsetResolver resolver = new RelationalSubsetResolver();

    private static Connection openSeededSubsetDb(String prefix) throws SQLException {
        String url = "jdbc:h2:mem:" + prefix + "_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1";
        Connection conn = DriverManager.getConnection(url, "sa", "");
        try (Statement st = conn.createStatement()) {
            st.execute(SUBSET_DDL);
            st.execute("INSERT INTO REGIONS VALUES ('NA', 'North America'), ('EU', 'Europe'), ('AP', 'Asia')");
            st.execute("INSERT INTO LOOKUP_SITES VALUES (1, 'NA'), (2, 'EU')");

            for (int i = 1; i <= 6; i++) {
                st.execute("INSERT INTO TENANT_ENTITIES VALUES (" + i + ", DATE '2026-01-0" + i
                        + "', TIMESTAMP '2026-01-0" + i + " 12:00:00', 'EXT-" + i + "')");
                st.execute("INSERT INTO PERMUTED_CHILDREN VALUES (" + (i * 10 + 1) + ", DATE '2026-01-0" + i + "', " + i + ")");
                st.execute("INSERT INTO PERMUTED_CHILDREN VALUES (" + (i * 10 + 2) + ", DATE '2026-01-0" + i + "', " + i + ")");
                st.execute("INSERT INTO UNIQUE_REF_CHILDREN VALUES (" + i + ", 'EXT-" + i + "')");
                st.execute("INSERT INTO GRAND_CHILDREN VALUES (" + (i * 100 + 1) + ", " + (i * 10 + 1) + ")");
                st.execute("INSERT INTO NO_PK_TAGS VALUES (" + (i * 10 + 1) + ", 'tag-" + i + "')");
            }

            st.execute("INSERT INTO ORG_NODES VALUES (1, NULL, 'ceo')");
            st.execute("INSERT INTO ORG_NODES VALUES (2, 1, 'vp')");
            st.execute("INSERT INTO ORG_NODES VALUES (3, 2, 'mgr')");
            st.execute("INSERT INTO ORG_NODES VALUES (10, NULL, 'cycA')");
            st.execute("INSERT INTO ORG_NODES VALUES (11, 10, 'cycB')");
            st.execute("UPDATE ORG_NODES SET PARENT_ID = 11 WHERE ID = 10");
        }
        return conn;
    }

    @Test
    void resolvesPercentSubsetWithAnchorCapFullCopyUpwardPullPermutedAndUniqueFksAndNoPk() throws Exception {
        try (Connection conn = openSeededSubsetDb("subset_pct")) {
            SubsetConfig cfg = new SubsetConfig();
            cfg.setEnabled(true);
            cfg.setAnchorTable("TENANT_ENTITIES");
            cfg.setMode(SubsetConfig.SampleMode.PERCENT);
            cfg.setPercent(100.0);
            cfg.setMaxAnchorRows(3);
            cfg.setMaxChildrenPerParent(1);
            cfg.setMaxDownwardDepth(2);
            cfg.setMaxRowsPerTable(50);
            cfg.setFullCopyTables(List.of("LOOKUP_SITES"));
            cfg.setExcludedTables(List.of("NO_PK_STANDALONE"));
            cfg.setSeed(77L);

            RelationalSubsetResolver.ResolvedSubset res = resolver.resolve(
                    conn, DialectType.GENERIC, baseSchema, new ProjectConfig(), cfg, null, 42L);

            assertThat(res.selectedRowCounts().get("TENANT_ENTITIES")).isEqualTo(3L);
            assertThat(res.truncatedTables()).contains("TENANT_ENTITIES");
            assertThat(res.selectedRowCounts().get("PERMUTED_CHILDREN")).isEqualTo(3L);
            assertThat(res.selectedRowCounts().get("UNIQUE_REF_CHILDREN")).isEqualTo(3L);
            assertThat(res.selectedRowCounts().get("REGIONS")).isEqualTo(2L);
            assertThat(res.noPkTables()).contains(TableId.of("NO_PK_TAGS"));
            assertThat(res.selectedRowCounts().get("NO_PK_TAGS")).isEqualTo(-1L);

            RelationalSubsetResolver.SubsetEstimate est = res.toEstimate();
            assertThat(est.anchorTable()).isEqualTo("TENANT_ENTITIES");
            assertThat(est.mode()).isEqualTo(SubsetConfig.SampleMode.PERCENT);
            assertThat(est.truncatedTables()).contains("TENANT_ENTITIES");
            assertThat(est.warnings()).anyMatch(w -> w.contains("maxRowsPerTable"));
        }
    }

    @Test
    void flagsUpwardParentTruncationAndDisablesZeroOrphanGuarantee() throws Exception {
        try (Connection conn = openSeededSubsetDb("subset_upcap")) {
            SubsetConfig cfg = new SubsetConfig();
            cfg.setEnabled(true);
            cfg.setAnchorTable("UNIQUE_REF_CHILDREN");
            cfg.setMode(SubsetConfig.SampleMode.ROW_COUNT);
            cfg.setRowCount(4);
            cfg.setMaxRowsPerTable(2);

            RelationalSubsetResolver.ResolvedSubset res = resolver.resolve(
                    conn, DialectType.GENERIC, baseSchema, new ProjectConfig(), cfg, null, 42L);

            assertThat(res.selectedRowCounts().get("UNIQUE_REF_CHILDREN")).isEqualTo(4L);
            assertThat(res.selectedRowCounts().get("TENANT_ENTITIES")).isEqualTo(2L);
            assertThat(res.zeroOrphanGuaranteed()).isFalse();
            assertThat(res.truncatedTables()).contains("TENANT_ENTITIES");
        }
    }

    @Test
    void truncatesDownwardChildrenWhenMaxRowsPerTableExceeded() throws Exception {
        try (Connection conn = openSeededSubsetDb("subset_downcap")) {
            SubsetConfig cfg = new SubsetConfig();
            cfg.setEnabled(true);
            cfg.setAnchorTable("TENANT_ENTITIES");
            cfg.setMode(SubsetConfig.SampleMode.ROW_COUNT);
            cfg.setRowCount(5);
            cfg.setMaxRowsPerTable(2);

            RelationalSubsetResolver.ResolvedSubset res = resolver.resolve(
                    conn, DialectType.GENERIC, baseSchema, new ProjectConfig(), cfg, null, 42L);

            assertThat(res.truncatedTables()).contains("PERMUTED_CHILDREN");
        }
    }

    @Test
    void warnsOnEmptyWhereOnlyAnchorAndRespectsZeroDownwardDepth() throws Exception {
        try (Connection conn = openSeededSubsetDb("subset_empty_depth0")) {
            SubsetConfig emptyWhere = new SubsetConfig();
            emptyWhere.setEnabled(true);
            emptyWhere.setAnchorTable("TENANT_ENTITIES");
            emptyWhere.setMode(SubsetConfig.SampleMode.WHERE_ONLY);
            emptyWhere.setWhereClause("TENANT_ID = 99999");

            RelationalSubsetResolver.ResolvedSubset emptyRes = resolver.resolve(
                    conn, DialectType.GENERIC, baseSchema, new ProjectConfig(), emptyWhere, null, 42L);
            assertThat(emptyRes.warnings()).anyMatch(w -> w.contains("matched 0 rows") && w.contains("WHERE"));

            SubsetConfig depthZero = new SubsetConfig();
            depthZero.setEnabled(true);
            depthZero.setAnchorTable("TENANT_ENTITIES");
            depthZero.setMode(SubsetConfig.SampleMode.ROW_COUNT);
            depthZero.setRowCount(1);
            depthZero.setMaxDownwardDepth(0);

            RelationalSubsetResolver.ResolvedSubset depthRes = resolver.resolve(
                    conn, DialectType.GENERIC, baseSchema, new ProjectConfig(), depthZero, null, 42L);
            assertThat(depthRes.selectedRowCounts().get("TENANT_ENTITIES")).isEqualTo(1L);
        }
    }

    @Test
    void ordersSelfReferencingAncestorsRootFirstAndWarnsOnDataCycle() throws Exception {
        try (Connection conn = openSeededSubsetDb("subset_selfref")) {
            SubsetConfig cfg = new SubsetConfig();
            cfg.setEnabled(true);
            cfg.setAnchorTable("ORG_NODES");
            cfg.setMode(SubsetConfig.SampleMode.WHERE_ONLY);
            cfg.setWhereClause("ID IN (3, 10)");
            cfg.setIncludeSelfRefAncestors(true);

            RelationalSubsetResolver.ResolvedSubset res = resolver.resolve(
                    conn, DialectType.GENERIC, baseSchema, new ProjectConfig(), cfg, null, 42L);

            List<Object> orderedIds = res.selectedKeys().get(TableId.of("ORG_NODES")).stream()
                    .map(k -> k.rawValues().getFirst())
                    .toList();
            assertThat(orderedIds).containsExactlyInAnyOrder(1, 2, 3, 10, 11);
            assertThat(orderedIds.indexOf(1)).isLessThan(orderedIds.indexOf(2));
            assertThat(orderedIds.indexOf(2)).isLessThan(orderedIds.indexOf(3));
            assertThat(res.warnings()).anyMatch(w -> w.contains("Self-referencing data cycle detected"));
        }
    }

    @Test
    void bindsTimestampKeysInForEachKeyBatchHandlesEmptyKeysAndRejectsMissingColumn() throws Exception {
        try (Connection conn = openSeededSubsetDb("subset_keybatch")) {
            TableDef teTable = baseSchema.findTable("TENANT_ENTITIES").orElseThrow();
            List<ColumnDef> tsCol = RelationalSubsetResolver.resolveColumnDefs(teTable, List.of("UPDATED_AT"));
            List<Object> matched = new ArrayList<>();
            RelationalSubsetResolver.forEachKeyBatch(
                    conn, DialectRegistry.get(DialectType.GENERIC), teTable, tsCol,
                    List.of(CompositeKey.of(List.of(LocalDateTime.of(2026, 1, 1, 12, 0, 0)))),
                    "SELECT \"TENANT_ID\" FROM \"TENANT_ENTITIES\"", null,
                    rs -> matched.add(rs.getInt(1)));
            assertThat(matched).containsExactly(1);

            RelationalSubsetResolver.forEachKeyBatch(
                    conn, DialectRegistry.get(DialectType.GENERIC), teTable, tsCol,
                    List.of(), "SELECT \"TENANT_ID\" FROM \"TENANT_ENTITIES\"", null, rs -> {});

            assertThatThrownBy(() -> RelationalSubsetResolver.resolveColumnDefs(teTable, List.of("MISSING_COL")))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void filtersByDataSourcePrefixAndRejectsAnchorTableWithoutPrimaryKey() throws Exception {
        try (Connection conn = openSeededSubsetDb("subset_ds")) {
            SchemaModel multiDs = SchemaModel.merge(DialectType.GENERIC, Map.of(
                    "ds1", baseSchema,
                    "ds2", new SchemaModel(DialectType.GENERIC, List.of(
                            new TableDef(TableId.of("OTHER_TBL"),
                                    List.of(ColumnDef.builder("ID", LogicalType.INTEGER).nullable(false).build()),
                                    List.of("ID"), List.of(), List.of(), List.of())))
            ));
            SubsetConfig dsCfg = new SubsetConfig();
            dsCfg.setEnabled(true);
            dsCfg.setAnchorTable("ds1::REGIONS");
            dsCfg.setMode(SubsetConfig.SampleMode.ROW_COUNT);
            dsCfg.setRowCount(1);

            RelationalSubsetResolver.ResolvedSubset resDs = resolver.resolve(
                    conn, null, multiDs, new ProjectConfig(), dsCfg, "ds1", 42L);
            assertThat(resDs.selectedRowCounts()).containsKey("ds1::REGIONS");

            SubsetConfig noPkAnchor = new SubsetConfig();
            noPkAnchor.setEnabled(true);
            noPkAnchor.setAnchorTable("NO_PK_STANDALONE");
            assertThatThrownBy(() -> resolver.resolve(conn, DialectType.GENERIC, baseSchema, new ProjectConfig(), noPkAnchor, null, 42L))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("PRIMARY KEY");
        }
    }
}
