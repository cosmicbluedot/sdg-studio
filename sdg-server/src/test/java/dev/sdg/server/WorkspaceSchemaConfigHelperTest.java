package dev.sdg.server;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.server.security.AuthorizationService;
import dev.sdg.server.security.InMemorySecurityRepository;
import dev.sdg.server.storage.FilesystemWorkspaceStore;
import dev.sdg.server.storage.LoggingAuditStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class WorkspaceSchemaConfigHelperTest {

    private static final String FOUR_TABLE_DDL = """
            CREATE TABLE CORE.BRANCH (
                BRANCH_CODE CHAR(4) PRIMARY KEY
            );
            CREATE TABLE CORE.MEMBER (
                MEMBER_ID INT PRIMARY KEY,
                BRANCH_CODE CHAR(4) REFERENCES CORE.BRANCH(BRANCH_CODE)
            );
            CREATE TABLE BILLING.ACCOUNT (
                ACCOUNT_ID INT PRIMARY KEY,
                MEMBER_ID INT REFERENCES CORE.MEMBER(MEMBER_ID)
            );
            CREATE TABLE BILLING.ACCOUNT_AUDIT (
                AUDIT_ID INT PRIMARY KEY,
                ACCOUNT_ID INT
            );
            """;

    @Test
    void buildSchemaResponseReturnsFullEnrichedCatalogWhenProjectTablesScopeIsPinned(@TempDir Path tempDir) throws Exception {
        var parser = new DdlSchemaParser();
        SchemaModel rawSchema = parser.parse(FOUR_TABLE_DDL, DialectType.DB2_ZOS);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setName("banking-db2-zos");
        cfg.setDialect(DialectType.DB2_ZOS);
        cfg.setProjectTables(List.of("CORE.BRANCH", "CORE.MEMBER"));

        ProjectConfig.LogicalForeignKeyConfig logicalFk = new ProjectConfig.LogicalForeignKeyConfig();
        logicalFk.setName("LFK_AUDIT_ACCOUNT");
        logicalFk.setSourceTable("BILLING.ACCOUNT_AUDIT");
        logicalFk.setSourceColumns(List.of("ACCOUNT_ID"));
        logicalFk.setTargetTable("BILLING.ACCOUNT");
        logicalFk.setTargetColumns(List.of("ACCOUNT_ID"));
        cfg.setLogicalForeignKeys(List.of(logicalFk));

        SdgProperties props = new SdgProperties(
                "SDG Studio",
                tempDir.resolve("workspaces").toString(),
                tempDir.resolve("drivers").toString(),
                tempDir.resolve("output").toString(),
                tempDir.resolve("runs").toString(),
                tempDir.resolve("examples").toString(),
                true, false, false, true, List.of(), 4, 120, "filesystem",
                null, new SdgProperties.AuthProperties("none", null), null
        );
        var audit = new LoggingAuditStore();
        var helper = new WorkspaceSchemaConfigHelper(
                new FilesystemWorkspaceStore(props),
                audit,
                new AuthorizationService(props, new InMemorySecurityRepository(), audit),
                new ProjectConfigLoader(),
                parser,
                new DependencyPlanner()
        );

        ApiDtos.SchemaResponse response = helper.buildSchemaResponse("banking-db2-zos", rawSchema, cfg, null);

        // Generation plan must stay strictly scoped to the 2 pinned tables
        assertThat(response.plan().insertOrder())
                .extracting(tp -> tp.table().id().qualifiedName())
                .containsExactly("CORE.BRANCH", "CORE.MEMBER");

        // Full schema catalog must still expose all 4 tables (scoped first, then remaining catalog tables)
        assertThat(response.tables())
                .extracting(t -> t.id().qualifiedName())
                .containsExactly("CORE.BRANCH", "CORE.MEMBER", "BILLING.ACCOUNT", "BILLING.ACCOUNT_AUDIT");

        // Logical FKs on out-of-scope tables must still be enriched on response.tables()
        TableDef auditTable = response.tables().stream()
                .filter(t -> t.id().qualifiedName().equals("BILLING.ACCOUNT_AUDIT"))
                .findFirst()
                .orElseThrow();
        assertThat(auditTable.foreignKeys())
                .anySatisfy(fk -> {
                    assertThat(fk.name()).isEqualTo("LFK_AUDIT_ACCOUNT");
                    assertThat(fk.targetTable().qualifiedName()).isEqualTo("BILLING.ACCOUNT");
                });
    }
}
