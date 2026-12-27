package dev.sdg.core.dialect;

import dev.sdg.core.dialect.DialectDdlGenerator.DdlOptions;
import dev.sdg.core.dialect.DialectDdlGenerator.GeneratedDdlBundle;
import dev.sdg.core.schema.*;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DialectDdlGeneratorTest {

    @Test
    void mapsAllLogicalTypesAcrossAllSevenDialects() {
        TableDef allTypesTable = new TableDef(
                TableId.of("analytics", "all_types"),
                List.of(
                        ColumnDef.builder("id", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("code", LogicalType.CHAR).length(4).nullable(false).build(),
                        ColumnDef.builder("flag_char", LogicalType.CHAR).build(),
                        ColumnDef.builder("title", LogicalType.STRING).length(120).nullable(false).build(),
                        ColumnDef.builder("default_str", LogicalType.STRING).build(),
                        ColumnDef.builder("huge_str", LogicalType.STRING).length(100_000).build(),
                        ColumnDef.builder("bio", LogicalType.CLOB).build(),
                        ColumnDef.builder("qty", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("amount", LogicalType.DECIMAL).precision(12).scale(2).nullable(false).build(),
                        ColumnDef.builder("default_dec", LogicalType.DECIMAL).build(),
                        ColumnDef.builder("huge_dec", LogicalType.DECIMAL).precision(80).scale(10).build(),
                        ColumnDef.builder("ratio", LogicalType.DOUBLE).build(),
                        ColumnDef.builder("active", LogicalType.BOOLEAN).nullable(false).build(),
                        ColumnDef.builder("birth_date", LogicalType.DATE).build(),
                        ColumnDef.builder("start_time", LogicalType.TIME).build(),
                        ColumnDef.builder("created_at", LogicalType.TIMESTAMP).nullable(false).build(),
                        ColumnDef.builder("ext_uuid", LogicalType.UUID).build(),
                        ColumnDef.builder("payload_json", LogicalType.JSON).build(),
                        ColumnDef.builder("payload_xml", LogicalType.XML).build(),
                        ColumnDef.builder("small_bin", LogicalType.BINARY).length(64).build(),
                        ColumnDef.builder("raw_bin", LogicalType.BINARY).build()
                ),
                List.of("id"),
                List.of(),
                List.of(),
                List.of()
        );

        // Indexed PK/UK columns with huge lengths must stay index-safe across every dialect
        TableDef indexedHugeTable = new TableDef(
                TableId.of("analytics", "indexed_keys"),
                List.of(
                        ColumnDef.builder("pk_huge_str", LogicalType.STRING).length(50_000).nullable(false).build(),
                        ColumnDef.builder("uk_clob", LogicalType.CLOB).nullable(false).build(),
                        ColumnDef.builder("uk_huge_bin", LogicalType.BINARY).length(70_000).nullable(false).build(),
                        ColumnDef.builder("uk_small_bin", LogicalType.BINARY).length(1_000).nullable(false).build(),
                        ColumnDef.builder("uk_med_str", LogicalType.STRING).length(600).nullable(false).build()
                ),
                List.of("pk_huge_str"),
                List.of(new UniqueConstraintDef("uq_indexed_keys",
                        List.of("uk_clob", "uk_huge_bin", "uk_small_bin", "uk_med_str"), false)),
                List.of(),
                List.of()
        );

        List<TableDef> tables = List.of(allTypesTable, indexedHugeTable);

        for (DialectType type : DialectType.values()) {
            GeneratedDdlBundle bundle = DialectDdlGenerator.generate(type, tables, DdlOptions.safeAdditive(true));
            assertThat(bundle.dialect()).isEqualTo(type);
            assertThat(bundle.createTableStatements()).hasSize(2);
            String ddl = bundle.createTableStatements().get(0);
            String indexedDdl = bundle.createTableStatements().get(1);

            switch (type) {
                case POSTGRESQL -> {
                    assertThat(ddl)
                            .contains("\"id\" BIGINT NOT NULL")
                            .contains("\"code\" CHAR(4) NOT NULL")
                            .contains("\"flag_char\" CHAR(1)")
                            .contains("\"title\" VARCHAR(120) NOT NULL")
                            .contains("\"default_str\" VARCHAR(255)")
                            .contains("\"huge_str\" TEXT")
                            .contains("\"bio\" TEXT")
                            .contains("\"qty\" INTEGER NOT NULL")
                            .contains("\"amount\" NUMERIC(12, 2) NOT NULL")
                            .contains("\"default_dec\" NUMERIC(18, 2)")
                            .contains("\"huge_dec\" NUMERIC(38, 10)")
                            .contains("\"ratio\" DOUBLE PRECISION")
                            .contains("\"active\" BOOLEAN NOT NULL")
                            .contains("\"birth_date\" DATE")
                            .contains("\"start_time\" TIME")
                            .contains("\"created_at\" TIMESTAMP NOT NULL")
                            .contains("\"ext_uuid\" UUID")
                            .contains("\"payload_json\" JSONB")
                            .contains("\"payload_xml\" XML")
                            .contains("\"small_bin\" BYTEA")
                            .contains("\"raw_bin\" BYTEA");
                    assertThat(indexedDdl).contains("\"pk_huge_str\" VARCHAR(50000) NOT NULL");
                }
                case MYSQL -> {
                    assertThat(ddl)
                            .contains("`id` BIGINT NOT NULL")
                            .contains("`code` CHAR(4) NOT NULL")
                            .contains("`title` VARCHAR(120) NOT NULL")
                            .contains("`huge_str` TEXT")
                            .contains("`bio` LONGTEXT")
                            .contains("`qty` INT NOT NULL")
                            .contains("`amount` DECIMAL(12, 2) NOT NULL")
                            .contains("`huge_dec` DECIMAL(65, 10)")
                            .contains("`ratio` DOUBLE")
                            .contains("`active` BOOLEAN NOT NULL")
                            .contains("`created_at` DATETIME NOT NULL")
                            .contains("`ext_uuid` CHAR(36)")
                            .contains("`payload_json` JSON")
                            .contains("`payload_xml` LONGTEXT")
                            .contains("`small_bin` VARBINARY(64)")
                            .contains("`raw_bin` LONGBLOB")
                            .endsWith(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
                    assertThat(indexedDdl)
                            .contains("`pk_huge_str` VARCHAR(255) NOT NULL")
                            .contains("`uk_clob` VARCHAR(255) NOT NULL")
                            .contains("`uk_huge_bin` VARBINARY(255) NOT NULL")
                            .contains("`uk_small_bin` VARBINARY(255) NOT NULL")
                            .contains("`uk_med_str` VARCHAR(255) NOT NULL");
                }
                case SQL_SERVER -> {
                    assertThat(ddl)
                            .contains("[id] BIGINT NOT NULL")
                            .contains("[code] NCHAR(4) NOT NULL")
                            .contains("[title] NVARCHAR(120) NOT NULL")
                            .contains("[huge_str] NVARCHAR(MAX)")
                            .contains("[bio] NVARCHAR(MAX)")
                            .contains("[qty] INT NOT NULL")
                            .contains("[amount] DECIMAL(12, 2) NOT NULL")
                            .contains("[ratio] FLOAT")
                            .contains("[active] BIT NOT NULL")
                            .contains("[created_at] DATETIME2 NOT NULL")
                            .contains("[ext_uuid] UNIQUEIDENTIFIER")
                            .contains("[payload_json] NVARCHAR(MAX)")
                            .contains("[payload_xml] XML")
                            .contains("[small_bin] VARBINARY(64)")
                            .contains("[raw_bin] VARBINARY(MAX)");
                    assertThat(indexedDdl)
                            .contains("[pk_huge_str] NVARCHAR(450) NOT NULL")
                            .contains("[uk_clob] NVARCHAR(450) NOT NULL")
                            .contains("[uk_huge_bin] VARBINARY(900) NOT NULL")
                            .contains("[uk_small_bin] VARBINARY(900) NOT NULL")
                            .contains("[uk_med_str] NVARCHAR(450) NOT NULL");
                }
                case ORACLE -> {
                    assertThat(ddl)
                            .contains("\"id\" NUMBER(19) NOT NULL")
                            .contains("\"code\" CHAR(4) NOT NULL")
                            .contains("\"title\" VARCHAR2(120) NOT NULL")
                            .contains("\"huge_str\" CLOB")
                            .contains("\"bio\" CLOB")
                            .contains("\"qty\" NUMBER(10) NOT NULL")
                            .contains("\"amount\" NUMBER(12, 2) NOT NULL")
                            .contains("\"ratio\" BINARY_DOUBLE")
                            .contains("\"active\" NUMBER(1) NOT NULL")
                            .contains("\"start_time\" VARCHAR2(16)")
                            .contains("\"created_at\" TIMESTAMP NOT NULL")
                            .contains("\"ext_uuid\" VARCHAR2(36)")
                            .contains("\"payload_json\" CLOB")
                            .contains("\"payload_xml\" XMLTYPE")
                            .contains("\"raw_bin\" BLOB");
                    assertThat(indexedDdl)
                            .contains("\"pk_huge_str\" VARCHAR2(4000) NOT NULL")
                            .contains("\"uk_clob\" VARCHAR2(4000) NOT NULL");
                }
                case DB2_LUW -> {
                    assertThat(ddl)
                            .contains("\"id\" BIGINT NOT NULL")
                            .contains("\"title\" VARCHAR(120) NOT NULL")
                            .contains("\"huge_str\" CLOB")
                            .contains("\"qty\" INTEGER NOT NULL")
                            .contains("\"huge_dec\" DECIMAL(31, 10)")
                            .contains("\"ratio\" DOUBLE")
                            .contains("\"active\" BOOLEAN NOT NULL")
                            .contains("\"ext_uuid\" CHAR(36)")
                            .contains("\"payload_xml\" XML")
                            .contains("\"raw_bin\" BLOB");
                    assertThat(indexedDdl)
                            .contains("\"pk_huge_str\" VARCHAR(255) NOT NULL")
                            .contains("\"uk_clob\" VARCHAR(255) NOT NULL");
                }
                case DB2_ZOS -> {
                    assertThat(ddl)
                            .contains("\"id\" BIGINT NOT NULL")
                            .contains("\"qty\" INTEGER NOT NULL")
                            .contains("\"huge_dec\" DECIMAL(31, 10)")
                            .contains("\"active\" SMALLINT NOT NULL")
                            .contains("\"bio\" CLOB")
                            .contains("\"raw_bin\" BLOB");
                }
                case GENERIC -> {
                    assertThat(ddl)
                            .contains("\"id\" BIGINT NOT NULL")
                            .contains("\"title\" VARCHAR(120) NOT NULL")
                            .contains("\"huge_str\" CLOB")
                            .contains("\"qty\" INTEGER NOT NULL")
                            .contains("\"amount\" DECIMAL(12, 2) NOT NULL")
                            .contains("\"ratio\" DOUBLE PRECISION")
                            .contains("\"active\" BOOLEAN NOT NULL")
                            .contains("\"ext_uuid\" VARCHAR(36)")
                            .contains("\"payload_json\" CLOB")
                            .contains("\"payload_xml\" CLOB")
                            .contains("\"raw_bin\" BLOB");
                    assertThat(indexedDdl)
                            .contains("\"pk_huge_str\" VARCHAR(255) NOT NULL")
                            .contains("\"uk_clob\" VARCHAR(255) NOT NULL");
                }
            }
        }
    }

    @Test
    void generatesReverseOrderDropsAndDeduplicatedNonDefaultSchemasAcrossAllDialects() {
        List<TableDef> tables = List.of(
                simpleTable(TableId.of("public", "pg_default_tbl")),
                simpleTable(TableId.of("dbo", "ms_default_tbl")),
                simpleTable(TableId.of("SYSIBM", "db2_default_tbl")),
                simpleTable(TableId.of("sales", "customers")),
                simpleTable(TableId.of("SALES", "orders")),
                simpleTable(TableId.of("o'brien", "audit")),
                simpleTable(TableId.of("bare_table"))
        );

        GeneratedDdlBundle pg = DialectDdlGenerator.generate(DialectType.POSTGRESQL, tables, DdlOptions.cleanRecreate(true));
        assertThat(pg.dropStatements()).hasSize(7);
        assertThat(pg.dropStatements().getFirst()).isEqualTo("DROP TABLE IF EXISTS \"bare_table\" CASCADE");
        assertThat(pg.dropStatements().getLast()).isEqualTo("DROP TABLE IF EXISTS \"public\".\"pg_default_tbl\" CASCADE");
        assertThat(pg.schemaStatements())
                .doesNotContain("CREATE SCHEMA IF NOT EXISTS \"public\"")
                .contains("CREATE SCHEMA IF NOT EXISTS \"sales\"", "CREATE SCHEMA IF NOT EXISTS \"o'brien\"")
                .hasSize(4); // dbo, SYSIBM, sales (deduped), o'brien

        GeneratedDdlBundle mssql = DialectDdlGenerator.generate(DialectType.SQL_SERVER, tables, DdlOptions.cleanRecreate(true));
        assertThat(mssql.dropStatements().getFirst()).isEqualTo("DROP TABLE IF EXISTS [bare_table]");
        assertThat(mssql.schemaStatements())
                .noneMatch(s -> s.contains("SCHEMA_ID('dbo')"))
                .contains("IF SCHEMA_ID('sales') IS NULL EXEC('CREATE SCHEMA [sales]')")
                .contains("IF SCHEMA_ID('o''brien') IS NULL EXEC('CREATE SCHEMA [o''brien]')");

        GeneratedDdlBundle oracle = DialectDdlGenerator.generate(DialectType.ORACLE, tables, DdlOptions.cleanRecreate(true));
        assertThat(oracle.dropStatements().getFirst()).isEqualTo("DROP TABLE IF EXISTS \"bare_table\" CASCADE CONSTRAINTS");
        assertThat(oracle.schemaStatements()).isEmpty();

        GeneratedDdlBundle db2Luw = DialectDdlGenerator.generate(DialectType.DB2_LUW, tables, DdlOptions.cleanRecreate(true));
        assertThat(db2Luw.dropStatements().getFirst()).isEqualTo("DROP TABLE \"bare_table\"");
        assertThat(db2Luw.schemaStatements())
                .noneMatch(s -> s.contains("\"SYSIBM\""))
                .contains("CREATE SCHEMA \"sales\"");

        GeneratedDdlBundle db2Zos = DialectDdlGenerator.generate(DialectType.DB2_ZOS, tables, DdlOptions.cleanRecreate(true));
        assertThat(db2Zos.dropStatements().getFirst()).isEqualTo("DROP TABLE \"bare_table\"");
        assertThat(db2Zos.schemaStatements()).noneMatch(s -> s.contains("\"SYSIBM\""));

        GeneratedDdlBundle mysql = DialectDdlGenerator.generate(DialectType.MYSQL, tables, DdlOptions.cleanRecreate(false));
        assertThat(mysql.dropStatements().getFirst()).isEqualTo("DROP TABLE IF EXISTS `bare_table`");
        assertThat(mysql.schemaStatements()).contains("CREATE SCHEMA IF NOT EXISTS `sales`");

        GeneratedDdlBundle noExtras = DialectDdlGenerator.generate(
                DialectType.GENERIC, tables, new DdlOptions(false, false, true, false));
        assertThat(noExtras.dropStatements()).isEmpty();
        assertThat(noExtras.schemaStatements()).isEmpty();
    }

    @Test
    void enforcesConstraintsFiltersDialectIncompatibleChecksAndEscapesEmbeddedQuotes() {
        TableId customersId = TableId.of("s\"1", "t\"cust");
        TableId ordersId = TableId.of("s\"1", "t\"ord");

        TableDef customers = new TableDef(
                customersId,
                List.of(
                        ColumnDef.builder("id", LogicalType.BIGINT).nullable(true).build(), // PK must still be NOT NULL
                        ColumnDef.builder("c\"code", LogicalType.STRING).length(32).nullable(false).build()
                ),
                List.of("id"),
                List.of(
                        new UniqueConstraintDef("PK_customers", List.of("id"), true),
                        new UniqueConstraintDef("UQ_dup_pk", List.of("ID"), false),
                        new UniqueConstraintDef("UQ_code", List.of("c\"code"), false)
                ),
                List.of(),
                List.of()
        );

        TableDef orders = new TableDef(
                ordersId,
                List.of(
                        ColumnDef.builder("tenant_id", LogicalType.INTEGER).nullable(true).build(),
                        ColumnDef.builder("order_id", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("customer_id", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("parent_tenant_id", LogicalType.INTEGER).nullable(true).build(),
                        ColumnDef.builder("parent_order_id", LogicalType.BIGINT).nullable(true).build(),
                        ColumnDef.builder("country_id", LogicalType.INTEGER).nullable(true).build(),
                        ColumnDef.builder("ghost_id", LogicalType.INTEGER).nullable(true).build(),
                        ColumnDef.builder("status", LogicalType.STRING).length(20).nullable(false).build(),
                        ColumnDef.builder("amount", LogicalType.DECIMAL).precision(10).scale(2).nullable(false).build()
                ),
                List.of("tenant_id", "order_id"),
                List.of(new UniqueConstraintDef("UQ_ord_pair", List.of("customer_id", "status"), false)),
                List.of(
                        new ForeignKeyDef("fk_ord_cust", ordersId, List.of("customer_id"), customersId, List.of("id"), false),
                        new ForeignKeyDef("fk_ord_self", ordersId, List.of("parent_tenant_id", "parent_order_id"),
                                ordersId, List.of("tenant_id", "order_id"), false),
                        new ForeignKeyDef("fk_ord_ext", ordersId, List.of("country_id"),
                                TableId.of("ref_schema", "countries"), List.of("id"), false),
                        new ForeignKeyDef("fk_ord_ghost", ordersId, List.of("ghost_id"),
                                TableId.of("unqualified_missing"), List.of("id"), false)
                ),
                List.of(
                        new CheckConstraintDef("ck_amt", "amount >= 0", "amount", List.of(), null, null),
                        new CheckConstraintDef("ck_quote_literal", "status IN ('OPEN', 'O''CLOSED', 'a::b')", "status", List.of(), null, null),
                        new CheckConstraintDef("ck_pg_cast", "(status)::character varying = ANY (ARRAY['OPEN'::text])", "status", List.of(), null, null),
                        new CheckConstraintDef("ck_mysql_charset", "`status` = _utf8mb4'OPEN'", "status", List.of(), null, null),
                        new CheckConstraintDef("ck_mssql_bracket", "[amount] > 0", "amount", List.of(), null, null),
                        new CheckConstraintDef("ck_blank", "   ", null, List.of(), null, null),
                        new CheckConstraintDef("ck_semi", "amount > 0; DROP TABLE x", null, List.of(), null, null),
                        new CheckConstraintDef("ck_line_comment", "amount > 0 -- bad", null, List.of(), null, null),
                        new CheckConstraintDef("ck_block_comment", "amount > 0 /* bad */", null, List.of(), null, null),
                        new CheckConstraintDef("ck_nul", "amount > 0\0", null, List.of(), null, null),
                        new CheckConstraintDef("ck_unbalanced_open", "((amount > 0)", null, List.of(), null, null),
                        new CheckConstraintDef("ck_unbalanced_close", "amount > 0)", null, List.of(), null, null),
                        new CheckConstraintDef("ck_unclosed_quote", "status = 'OPEN", null, List.of(), null, null)
                )
        );

        GeneratedDdlBundle pg = DialectDdlGenerator.generate(
                DialectType.POSTGRESQL, List.of(customers, orders), DdlOptions.safeAdditive(true));

        String custDdl = pg.createTableStatements().get(0);
        assertThat(custDdl)
                .contains("\"s\"\"1\".\"t\"\"cust\"")
                .contains("\"id\" BIGINT NOT NULL")
                .contains("\"c\"\"code\" VARCHAR(32) NOT NULL")
                .contains("PRIMARY KEY (\"id\")")
                .contains("CONSTRAINT \"UQ_code\" UNIQUE (\"c\"\"code\")")
                .doesNotContain("PK_customers")
                .doesNotContain("UQ_dup_pk");

        String ordDdl = pg.createTableStatements().get(1);
        assertThat(ordDdl)
                .contains("\"tenant_id\" INTEGER NOT NULL")
                .contains("PRIMARY KEY (\"tenant_id\", \"order_id\")")
                .contains("CONSTRAINT \"UQ_ord_pair\" UNIQUE (\"customer_id\", \"status\")")
                .contains("CONSTRAINT \"ck_amt\" CHECK (amount >= 0)")
                .contains("CONSTRAINT \"ck_quote_literal\" CHECK (status IN ('OPEN', 'O''CLOSED', 'a::b'))")
                .contains("CONSTRAINT \"ck_pg_cast\"")
                .doesNotContain("ck_mysql_charset")
                .doesNotContain("ck_mssql_bracket")
                .doesNotContain("ck_blank")
                .doesNotContain("ck_semi")
                .doesNotContain("ck_line_comment")
                .doesNotContain("ck_block_comment")
                .doesNotContain("ck_nul")
                .doesNotContain("ck_unbalanced_open")
                .doesNotContain("ck_unbalanced_close")
                .doesNotContain("ck_unclosed_quote");

        // Foreign keys: known, self-ref, and schema-qualified external are emitted; unqualified missing is skipped
        assertThat(pg.foreignKeyStatements()).hasSize(3);
        assertThat(pg.foreignKeyStatements().get(0))
                .isEqualTo("ALTER TABLE \"s\"\"1\".\"t\"\"ord\" ADD CONSTRAINT \"fk_ord_cust\" "
                        + "FOREIGN KEY (\"customer_id\") REFERENCES \"s\"\"1\".\"t\"\"cust\" (\"id\")");
        assertThat(pg.foreignKeyStatements().get(1))
                .contains("FOREIGN KEY (\"parent_tenant_id\", \"parent_order_id\")")
                .contains("REFERENCES \"s\"\"1\".\"t\"\"ord\" (\"tenant_id\", \"order_id\")");
        assertThat(pg.foreignKeyStatements().get(2))
                .contains("REFERENCES \"ref_schema\".\"countries\" (\"id\")");

        // On MySQL, Postgres cast is skipped while MySQL charset check is kept
        GeneratedDdlBundle mysql = DialectDdlGenerator.generate(
                DialectType.MYSQL, List.of(customers, orders), DdlOptions.safeAdditive(false));
        assertThat(mysql.createTableStatements().get(1))
                .contains("CONSTRAINT `ck_amt`")
                .contains("CONSTRAINT `ck_quote_literal`")
                .contains("CONSTRAINT `ck_mysql_charset`")
                .doesNotContain("ck_pg_cast")
                .doesNotContain("ck_mssql_bracket");

        // On SQL Server, bracket check is kept while PG/MySQL checks are skipped, and ']' is escaped
        TableDef mssqlEsc = simpleTable(TableId.of("s]1", "t]2"));
        GeneratedDdlBundle mssql = DialectDdlGenerator.generate(
                DialectType.SQL_SERVER, List.of(customers, orders, mssqlEsc), DdlOptions.safeAdditive(true));
        assertThat(mssql.createTableStatements().get(1))
                .contains("CONSTRAINT [ck_mssql_bracket]")
                .doesNotContain("ck_pg_cast")
                .doesNotContain("ck_mysql_charset");
        assertThat(mssql.createTableStatements().get(2)).contains("[s]]1].[t]]2]");

        // Checks disabled explicitly
        GeneratedDdlBundle noChecks = DialectDdlGenerator.generate(
                DialectType.POSTGRESQL, List.of(orders), new DdlOptions(false, false, true, false));
        assertThat(noChecks.createTableStatements().getFirst()).doesNotContain("CHECK (");

        // Bundle ordering & script helpers + null handling
        assertThat(pg.preLoadStatements()).hasSize(pg.schemaStatements().size() + pg.createTableStatements().size());
        assertThat(pg.allStatementsInOrder()).hasSize(pg.preLoadStatements().size() + pg.foreignKeyStatements().size());
        assertThat(pg.toSqlScript()).endsWith(";\n");

        GeneratedDdlBundle empty = DialectDdlGenerator.generate((DialectType) null, null, null);
        assertThat(empty.dialect()).isEqualTo(DialectType.GENERIC);
        assertThat(empty.allStatementsInOrder()).isEmpty();
        assertThat(empty.toSqlScript()).isEmpty();

        GeneratedDdlBundle nullLists = new GeneratedDdlBundle(DialectType.GENERIC, null, null, null, null);
        assertThat(nullLists.allStatementsInOrder()).isEmpty();
    }

    @Test
    void executesGeneratedPostgresqlDdlCleanlyInH2PostgresMode() throws Exception {
        List<TableDef> tables = buildRealisticBillingTables("billing");
        GeneratedDdlBundle bundle = DialectDdlGenerator.generate(
                DialectType.POSTGRESQL, tables, DdlOptions.cleanRecreate(true));

        String url = "jdbc:h2:mem:ddl_pg_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
        try (Connection conn = DriverManager.getConnection(url, "sa", "");
             Statement st = conn.createStatement()) {
            for (String sql : bundle.preLoadStatements()) {
                st.execute(sql);
            }
            st.execute("INSERT INTO \"billing\".\"customers\" (\"id\", \"email\", \"status\", \"active\", \"created_at\") "
                    + "VALUES (1, 'alice@example.com', 'ACTIVE', TRUE, TIMESTAMP '2026-06-15 10:00:00')");
            st.execute("INSERT INTO \"billing\".\"orders\" (\"id\", \"customer_id\", \"order_code\", \"amount\", \"order_date\") "
                    + "VALUES (100, 1, 'ORD-100', 49.95, DATE '2026-06-15')");
            st.execute("INSERT INTO \"billing\".\"order_items\" (\"order_id\", \"line_no\", \"sku\", \"qty\") "
                    + "VALUES (100, 1, 'SKU-1', 2)");

            for (String fkSql : bundle.foreignKeyStatements()) {
                st.execute(fkSql);
            }

            assertThat(tableExists(conn, "billing", "customers")).isTrue();
            assertThat(tableExists(conn, "billing", "orders")).isTrue();
            assertThat(tableExists(conn, "billing", "order_items")).isTrue();
            assertThat(importedKeyCount(conn, "billing", "orders")).isEqualTo(1);
            assertThat(importedKeyCount(conn, "billing", "order_items")).isEqualTo(1);

            // FK constraint is genuinely enforced
            assertThatThrownBy(() -> st.execute(
                    "INSERT INTO \"billing\".\"orders\" (\"id\", \"customer_id\", \"order_code\", \"amount\", \"order_date\") "
                            + "VALUES (101, 9999, 'ORD-101', 10.00, DATE '2026-06-15')"))
                    .isInstanceOf(SQLException.class);

            // Full script is idempotent on clean recreate
            for (String sql : bundle.allStatementsInOrder()) {
                st.execute(sql);
            }
            assertThat(tableExists(conn, "billing", "order_items")).isTrue();
        }
    }

    @Test
    void executesGeneratedMysqlDdlCleanlyInH2MysqlMode() throws Exception {
        List<TableDef> tables = buildRealisticBillingTables("shop");
        GeneratedDdlBundle bundle = DialectDdlGenerator.generate(
                DialectType.MYSQL, tables, DdlOptions.cleanRecreate(true));

        String url = "jdbc:h2:mem:ddl_my_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE;DB_CLOSE_DELAY=-1";
        try (Connection conn = DriverManager.getConnection(url, "sa", "");
             Statement st = conn.createStatement()) {
            for (String sql : bundle.preLoadStatements()) {
                st.execute(sql);
            }
            st.execute("INSERT INTO `shop`.`customers` (`id`, `email`, `status`, `active`, `created_at`) "
                    + "VALUES (1, 'bob@example.com', 'ACTIVE', TRUE, '2026-06-15 10:00:00')");
            st.execute("INSERT INTO `shop`.`orders` (`id`, `customer_id`, `order_code`, `amount`, `order_date`) "
                    + "VALUES (200, 1, 'ORD-200', 89.50, '2026-06-15')");
            st.execute("INSERT INTO `shop`.`order_items` (`order_id`, `line_no`, `sku`, `qty`) "
                    + "VALUES (200, 1, 'SKU-2', 3)");

            for (String fkSql : bundle.foreignKeyStatements()) {
                st.execute(fkSql);
            }

            assertThat(tableExists(conn, "shop", "customers")).isTrue();
            assertThat(tableExists(conn, "shop", "orders")).isTrue();
            assertThat(tableExists(conn, "shop", "order_items")).isTrue();
            assertThat(importedKeyCount(conn, "shop", "orders")).isEqualTo(1);
            assertThat(importedKeyCount(conn, "shop", "order_items")).isEqualTo(1);

            assertThatThrownBy(() -> st.execute(
                    "INSERT INTO `shop`.`orders` (`id`, `customer_id`, `order_code`, `amount`, `order_date`) "
                            + "VALUES (201, 9999, 'ORD-201', 10.00, '2026-06-15')"))
                    .isInstanceOf(SQLException.class);

            for (String sql : bundle.allStatementsInOrder()) {
                st.execute(sql);
            }
            assertThat(tableExists(conn, "shop", "order_items")).isTrue();
        }
    }

    private static TableDef simpleTable(TableId id) {
        return new TableDef(
                id,
                List.of(ColumnDef.builder("id", LogicalType.INTEGER).nullable(false).build()),
                List.of("id"),
                List.of(),
                List.of(),
                List.of()
        );
    }

    private static List<TableDef> buildRealisticBillingTables(String schema) {
        TableId custId = TableId.of(schema, "customers");
        TableId ordId = TableId.of(schema, "orders");
        TableId itemId = TableId.of(schema, "order_items");

        TableDef customers = new TableDef(
                custId,
                List.of(
                        ColumnDef.builder("id", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("parent_id", LogicalType.BIGINT).nullable(true).build(),
                        ColumnDef.builder("email", LogicalType.STRING).length(160).nullable(false).build(),
                        ColumnDef.builder("status", LogicalType.STRING).length(16).nullable(false).build(),
                        ColumnDef.builder("country_code", LogicalType.CHAR).length(2).nullable(true).build(),
                        ColumnDef.builder("active", LogicalType.BOOLEAN).nullable(false).build(),
                        ColumnDef.builder("external_ref", LogicalType.UUID).nullable(true).build(),
                        ColumnDef.builder("notes", LogicalType.STRING).length(30_000).nullable(true).build(),
                        ColumnDef.builder("metadata", LogicalType.JSON).nullable(true).build(),
                        ColumnDef.builder("avatar", LogicalType.BINARY).length(256).nullable(true).build(),
                        ColumnDef.builder("created_at", LogicalType.TIMESTAMP).nullable(false).build()
                ),
                List.of("id"),
                List.of(new UniqueConstraintDef("uq_customers_email", List.of("email"), false)),
                List.of(new ForeignKeyDef("fk_customers_parent", custId, List.of("parent_id"), custId, List.of("id"), false)),
                List.of(new CheckConstraintDef("ck_customers_status", "status IN ('ACTIVE', 'SUSPENDED')", "status", List.of("ACTIVE", "SUSPENDED"), null, null))
        );

        TableDef orders = new TableDef(
                ordId,
                List.of(
                        ColumnDef.builder("id", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("customer_id", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("order_code", LogicalType.STRING).length(40).nullable(false).build(),
                        ColumnDef.builder("amount", LogicalType.DECIMAL).precision(12).scale(2).nullable(false).build(),
                        ColumnDef.builder("tax_rate", LogicalType.DOUBLE).nullable(true).build(),
                        ColumnDef.builder("order_date", LogicalType.DATE).nullable(false).build(),
                        ColumnDef.builder("placed_time", LogicalType.TIME).nullable(true).build(),
                        ColumnDef.builder("memo", LogicalType.CLOB).nullable(true).build()
                ),
                List.of("id"),
                List.of(new UniqueConstraintDef("uq_orders_code", List.of("order_code"), false)),
                List.of(new ForeignKeyDef("fk_orders_customer", ordId, List.of("customer_id"), custId, List.of("id"), false)),
                List.of(new CheckConstraintDef("ck_orders_amount", "amount >= 0", "amount", List.of(), null, null))
        );

        TableDef items = new TableDef(
                itemId,
                List.of(
                        ColumnDef.builder("order_id", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("line_no", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("sku", LogicalType.STRING).length(40).nullable(false).build(),
                        ColumnDef.builder("qty", LogicalType.INTEGER).nullable(false).build()
                ),
                List.of("order_id", "line_no"),
                List.of(),
                List.of(new ForeignKeyDef("fk_items_order", itemId, List.of("order_id"), ordId, List.of("id"), false)),
                List.of(new CheckConstraintDef("ck_items_qty", "qty > 0", "qty", List.of(), null, null))
        );

        return List.of(customers, orders, items);
    }

    private static boolean tableExists(Connection conn, String schema, String table) throws SQLException {
        DatabaseMetaData meta = conn.getMetaData();
        try (ResultSet rs = meta.getTables(null, null, null, new String[]{"TABLE"})) {
            while (rs.next()) {
                String s = rs.getString("TABLE_SCHEM");
                String t = rs.getString("TABLE_NAME");
                if (schema.equalsIgnoreCase(s) && table.equalsIgnoreCase(t)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static int importedKeyCount(Connection conn, String schema, String table) throws SQLException {
        DatabaseMetaData meta = conn.getMetaData();
        String exactSchema = schema;
        String exactTable = table;
        try (ResultSet rs = meta.getTables(null, null, null, new String[]{"TABLE"})) {
            while (rs.next()) {
                String s = rs.getString("TABLE_SCHEM");
                String t = rs.getString("TABLE_NAME");
                if (schema.equalsIgnoreCase(s) && table.equalsIgnoreCase(t)) {
                    exactSchema = s;
                    exactTable = t;
                    break;
                }
            }
        }
        Set<String> fkNames = new HashSet<>();
        try (ResultSet rs = meta.getImportedKeys(null, exactSchema, exactTable)) {
            while (rs.next()) {
                fkNames.add(rs.getString("FK_NAME"));
            }
        }
        return fkNames.size();
    }

    @Test
    void emitsNativeIdentityClausesAcrossEnterpriseDialects() {
        TableDef identityTable = new TableDef(
                TableId.of("erp_core", "tenants"),
                List.of(
                        ColumnDef.builder("tenant_id", LogicalType.BIGINT).nullable(false).identity(true).build(),
                        ColumnDef.builder("code", LogicalType.STRING).length(32).nullable(false).identity(true).build()
                ),
                List.of("tenant_id"), List.of(), List.of(), List.of());

        assertThat(DialectDdlGenerator.generate(DialectType.SQL_SERVER, List.of(identityTable), DdlOptions.safeAdditive(true))
                .createTableStatements().getFirst())
                .contains("[tenant_id] BIGINT IDENTITY(1,1) NOT NULL")
                .doesNotContain("[code] NVARCHAR(32) IDENTITY");

        assertThat(DialectDdlGenerator.generate(DialectType.ORACLE, List.of(identityTable), DdlOptions.safeAdditive(true))
                .createTableStatements().getFirst())
                .contains("\"tenant_id\" NUMBER(19) GENERATED BY DEFAULT AS IDENTITY NOT NULL");

        assertThat(DialectDdlGenerator.generate(DialectType.DB2_LUW, List.of(identityTable), DdlOptions.safeAdditive(true))
                .createTableStatements().getFirst())
                .contains("\"tenant_id\" BIGINT GENERATED BY DEFAULT AS IDENTITY NOT NULL");

        assertThat(DialectDdlGenerator.generate(DialectType.MYSQL, List.of(identityTable), DdlOptions.safeAdditive(true))
                .createTableStatements().getFirst())
                .contains("`tenant_id` BIGINT NOT NULL AUTO_INCREMENT");

        assertThat(DialectDdlGenerator.generate(DialectType.POSTGRESQL, List.of(identityTable), DdlOptions.safeAdditive(true))
                .createTableStatements().getFirst())
                .contains("\"tenant_id\" BIGINT GENERATED BY DEFAULT AS IDENTITY NOT NULL");
    }
}
