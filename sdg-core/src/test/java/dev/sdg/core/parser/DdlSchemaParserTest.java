package dev.sdg.core.parser;

import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.schema.*;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class DdlSchemaParserTest {

    private final DdlSchemaParser parser = new DdlSchemaParser();

    @Test
    void parsesDb2ZosSampleWorkspaceDdl() throws Exception {
        Path ddl = Path.of("../examples/banking-db2-zos/schema.sql");
        SchemaModel schema = parser.parseFiles(List.of(ddl), DialectType.DB2_ZOS);

        assertThat(schema.tableCount()).isEqualTo(4);

        TableDef branch = schema.requireTable(TableId.of("CORE", "BRANCH"));
        assertThat(branch.primaryKeyColumns()).containsExactly("BRANCH_CODE");
        assertThat(branch.foreignKeys()).hasSize(1);
        assertThat(branch.foreignKeys().getFirst().isSelfReference()).isTrue();
        assertThat(branch.checkConstraintsForColumn("REGION_CODE"))
                .singleElement()
                .satisfies(ck -> assertThat(ck.allowedValues()).containsExactly("NE", "SE", "MW", "SW", "WE"));

        TableDef member = schema.requireTable(TableId.of("CORE", "MEMBER"));
        assertThat(member.isCompositePrimaryKey()).isTrue();
        assertThat(member.primaryKeyColumns()).containsExactly("TENANT_ID", "MEMBER_ID");
        assertThat(member.findColumn("SYS_START")).get().satisfies(c -> assertThat(c.temporal()).isTrue());
        assertThat(member.findColumn("SYS_END")).get().satisfies(c -> assertThat(c.temporal()).isTrue());
        assertThat(member.findColumn("TRANS_ID")).get().satisfies(c -> assertThat(c.temporal()).isTrue());
        assertThat(member.generatableColumns()).extracting(ColumnDef::name)
                .doesNotContain("SYS_START", "SYS_END", "TRANS_ID");
        assertThat(member.checkConstraintsForColumn("RISK_SCORE"))
                .singleElement()
                .satisfies(ck -> {
                    assertThat(ck.minValue()).isEqualByComparingTo("300");
                    assertThat(ck.maxValue()).isEqualByComparingTo("850");
                });

        TableDef account = schema.requireTable(TableId.of("BILLING", "ACCOUNT"));
        assertThat(account.findColumn("ACCOUNT_SEQ")).get().satisfies(c -> assertThat(c.identity()).isTrue());
        assertThat(account.foreignKeys()).singleElement().satisfies(fk -> {
            assertThat(fk.isComposite()).isTrue();
            assertThat(fk.targetTable()).isEqualTo(TableId.of("CORE", "MEMBER"));
            assertThat(fk.sourceColumns()).containsExactly("TENANT_ID", "MEMBER_ID");
            assertThat(fk.targetColumns()).containsExactly("TENANT_ID", "MEMBER_ID");
        });
    }

    @Test
    void parsesSqlServerSampleWorkspaceDdl() throws Exception {
        Path ddl = Path.of("../examples/orders-sqlserver/schema.sql");
        SchemaModel schema = parser.parseFiles(List.of(ddl), DialectType.SQL_SERVER);

        assertThat(schema.tableCount()).isEqualTo(3);

        TableDef customer = schema.requireTable(TableId.of("dbo", "Customer"));
        assertThat(customer.findColumn("CustomerId")).get().satisfies(c -> assertThat(c.identity()).isTrue());
        assertThat(customer.checkConstraintsForColumn("Status"))
                .singleElement()
                .satisfies(ck -> assertThat(ck.allowedValues()).containsExactly("ACTIVE", "INACTIVE", "SUSPENDED"));

        TableDef order = schema.requireTable(TableId.of("dbo", "SalesOrder"));
        assertThat(order.findColumn("LineTotal")).get().satisfies(c -> assertThat(c.computed()).isTrue());
        assertThat(order.generatableColumns()).extracting(ColumnDef::name).doesNotContain("LineTotal");
        assertThat(order.foreignKeys()).hasSize(2);
    }

    @Test
    void parsesPostgresAlterTableAndUniqueIndex() {
        String ddl = """
                CREATE TABLE app.users (
                    user_id BIGSERIAL PRIMARY KEY,
                    email VARCHAR(100) NOT NULL
                );
                CREATE TABLE app.sessions (
                    session_id UUID PRIMARY KEY,
                    user_id BIGINT NOT NULL
                );
                ALTER TABLE app.sessions
                    ADD CONSTRAINT fk_sess_user FOREIGN KEY (user_id) REFERENCES app.users (user_id);
                CREATE UNIQUE INDEX idx_users_email ON app.users (email);
                """;
        SchemaModel schema = parser.parse(ddl, DialectType.POSTGRESQL);
        TableDef users = schema.requireTable(TableId.of("app", "users"));
        assertThat(users.uniqueConstraints()).hasSize(2); // PK + unique index
        TableDef sessions = schema.requireTable(TableId.of("app", "sessions"));
        assertThat(sessions.foreignKeys()).hasSize(1);
        assertThat(sessions.foreignKeys().getFirst().targetTable()).isEqualTo(TableId.of("app", "users"));
    }

    @Test
    void parsesOracleAndMysqlDialects() {
        String oracleDdl = """
                CREATE TABLE HR.EMP (
                    EMP_ID NUMBER(10) GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    EMP_CODE VARCHAR2(10 BYTE) NOT NULL
                ) TABLESPACE USERS PCTFREE 10 LOGGING;
                """;
        SchemaModel oracleSchema = parser.parse(oracleDdl, DialectType.ORACLE);
        TableDef emp = oracleSchema.requireTable(TableId.of("HR", "EMP"));
        assertThat(emp.findColumn("EMP_ID")).get().satisfies(c -> assertThat(c.identity()).isTrue());
        assertThat(emp.findColumn("EMP_CODE")).get().satisfies(c -> assertThat(c.length()).isEqualTo(10));

        String mysqlDdl = """
                CREATE TABLE `orders` (
                    `id` BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
                    `code` VARCHAR(12) NOT NULL UNIQUE
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
                """;
        SchemaModel mysqlSchema = parser.parse(mysqlDdl, DialectType.MYSQL);
        TableDef orders = mysqlSchema.requireTable(TableId.of("orders"));
        assertThat(orders.findColumn("id")).get().satisfies(c -> assertThat(c.identity()).isTrue());
    }

    @Test
    void parsesNullableAndDialectSpecificCheckConstraints() {
        CheckConstraintDef db2Nullable = CheckConstraintParser.parse(
                "CHK_EMP_DATES", "TERM_DATE IS NULL OR TERM_DATE >= HIRE_DATE");
        assertThat(db2Nullable.columnName()).isEqualTo("TERM_DATE");
        assertThat(db2Nullable.comparedColumn()).isEqualTo("HIRE_DATE");
        assertThat(db2Nullable.comparisonOp()).isEqualTo(">=");

        CheckConstraintDef mssqlOr = CheckConstraintParser.parse(
                "CHK_STATUS", "([Status]='ACTIVE' OR [Status]='CLOSED')");
        assertThat(mssqlOr.columnName()).isEqualTo("Status");
        assertThat(mssqlOr.allowedValues()).containsExactly("ACTIVE", "CLOSED");

        CheckConstraintDef pgAny = CheckConstraintParser.parse(
                "CHK_TIER", "((tier)::text = ANY ((ARRAY['GOLD'::character varying, 'SILVER'::character varying])::text[]))");
        assertThat(pgAny.columnName()).isEqualTo("tier");
        assertThat(pgAny.allowedValues()).containsExactly("GOLD", "SILVER");
    }
}
