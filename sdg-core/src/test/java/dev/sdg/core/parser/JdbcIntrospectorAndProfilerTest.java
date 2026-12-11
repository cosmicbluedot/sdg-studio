package dev.sdg.core.parser;

import dev.sdg.core.config.GeneratorType;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class JdbcIntrospectorAndProfilerTest {

    @Test
    void introspectsLiveSchemaAndProfilesAggregateStatisticsWithoutReadingPii() throws Exception {
        String url = "jdbc:h2:mem:sdg_test_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        try (Connection conn = DriverManager.getConnection(url, "sa", "");
             Statement st = conn.createStatement()) {

            st.execute("CREATE SCHEMA CORE");
            st.execute("""
                    CREATE TABLE CORE.MEMBER (
                        TENANT_ID VARCHAR(3) NOT NULL,
                        MEMBER_ID VARCHAR(9) NOT NULL,
                        STATUS VARCHAR(10) NOT NULL,
                        SCORE INT,
                        PRIMARY KEY (TENANT_ID, MEMBER_ID)
                    )
                    """);
            st.execute("""
                    CREATE TABLE CORE.ACCOUNT (
                        ACCT_ID BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                        TENANT_ID VARCHAR(3) NOT NULL,
                        MEMBER_ID VARCHAR(9) NOT NULL,
                        FOREIGN KEY (TENANT_ID, MEMBER_ID) REFERENCES CORE.MEMBER (TENANT_ID, MEMBER_ID)
                    )
                    """);

            st.execute("INSERT INTO CORE.MEMBER VALUES ('T01','100000001','ACTIVE',720)");
            st.execute("INSERT INTO CORE.MEMBER VALUES ('T01','100000002','ACTIVE',680)");
            st.execute("INSERT INTO CORE.MEMBER VALUES ('T01','100000003','ACTIVE',NULL)");
            st.execute("INSERT INTO CORE.MEMBER VALUES ('T02','100000004','CLOSED',510)");

            JdbcSchemaIntrospector introspector = new JdbcSchemaIntrospector();
            SchemaModel schema = introspector.introspect(conn, DialectType.GENERIC, List.of("CORE"));

            TableDef member = schema.requireTable(TableId.of("CORE", "MEMBER"));
            assertThat(member.primaryKeyColumns()).containsExactly("TENANT_ID", "MEMBER_ID");

            TableDef account = schema.requireTable(TableId.of("CORE", "ACCOUNT"));
            assertThat(account.findColumn("ACCT_ID")).get().satisfies(c -> assertThat(c.identity()).isTrue());
            assertThat(account.foreignKeys()).singleElement().satisfies(fk -> {
                assertThat(fk.isComposite()).isTrue();
                assertThat(fk.targetTable()).isEqualTo(TableId.of("CORE", "MEMBER"));
            });

            DatabaseProfiler profiler = new DatabaseProfiler();
            Map<TableId, DatabaseProfiler.TableProfile> profiles = profiler.profileSchema(conn, schema);

            DatabaseProfiler.TableProfile memberProfile = profiles.get(TableId.of("CORE", "MEMBER"));
            assertThat(memberProfile.rowCount()).isEqualTo(4);
            assertThat(memberProfile.columns().get("STATUS").weightedValues())
                    .containsEntry("ACTIVE", 75)
                    .containsEntry("CLOSED", 25);
            assertThat(memberProfile.columns().get("SCORE").nullRate()).isEqualTo(0.25);

            ProjectConfig cfg = new ProjectConfig();
            new ProjectConfigLoader().applyProfileSuggestions(cfg, schema, profiles);
            assertThat(cfg.resolveColumnRule(TableId.of("CORE", "MEMBER"), "STATUS"))
                    .get().satisfies(r -> assertThat(r.getType()).isEqualTo(GeneratorType.CODE_SET));
            assertThat(cfg.resolveColumnRule(TableId.of("CORE", "MEMBER"), "SCORE"))
                    .get().satisfies(r -> {
                        assertThat(r.getType()).isEqualTo(GeneratorType.RANGE);
                        assertThat(r.getNullRate()).isEqualTo(0.25);
                    });
        }
    }
}
