package dev.sdg.core.dialect;

import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableId;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DatabaseDialectsTest {

    // ---------------------------------------------------------------------
    // DialectRegistry
    // ---------------------------------------------------------------------

    @Test
    void dialectRegistryResolvesAllTypesAndRejectsNullRegistration() {
        for (DialectType type : DialectType.values()) {
            DatabaseDialect dialect = DialectRegistry.get(type);
            assertThat(dialect).isNotNull();
            assertThat(dialect.type()).isEqualTo(type);
        }
        assertThat(DialectRegistry.get((DialectType) null).type()).isEqualTo(DialectType.GENERIC);
        assertThat(DialectRegistry.get((DialectId) null).dialectId()).isEqualTo(DialectId.GENERIC);
        assertThat(DialectRegistry.get((String) null).dialectId()).isEqualTo(DialectId.GENERIC);
        assertThatThrownBy(() -> DialectRegistry.register(null))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void dialectRegistryDetectsDialectFromJdbcUrls() {
        assertThat(DialectRegistry.detectFromJdbcUrl(null)).isEqualTo(DialectType.GENERIC);
        assertThat(DialectRegistry.detectFromJdbcUrl("jdbc:db2://host:50000/SAMPLE")).isEqualTo(DialectType.DB2_LUW);
        assertThat(DialectRegistry.detectFromJdbcUrl("jdbc:sqlserver://host:1433;databaseName=app")).isEqualTo(DialectType.SQL_SERVER);
        assertThat(DialectRegistry.detectFromJdbcUrl("jdbc:postgresql://host:5432/app")).isEqualTo(DialectType.POSTGRESQL);
        assertThat(DialectRegistry.detectFromJdbcUrl("jdbc:mysql://host:3306/app")).isEqualTo(DialectType.MYSQL);
        assertThat(DialectRegistry.detectFromJdbcUrl("jdbc:mariadb://host:3306/app")).isEqualTo(DialectType.MYSQL);
        assertThat(DialectRegistry.detectFromJdbcUrl("jdbc:oracle:thin:@host:1521/ORCL")).isEqualTo(DialectType.ORACLE);
        assertThat(DialectRegistry.detectFromJdbcUrl("jdbc:h2:mem:test")).isEqualTo(DialectType.GENERIC);
    }

    // ---------------------------------------------------------------------
    // Generic / Default DatabaseDialect Behavior
    // ---------------------------------------------------------------------

    @Test
    void genericDialectMapsTextNumericAndBooleanSqlTypes() {
        DatabaseDialect generic = DialectRegistry.get(DialectType.GENERIC);

        assertThat(generic.mapSqlType(null)).isEqualTo(LogicalType.STRING);

        assertThat(generic.mapSqlType("CHAR")).isEqualTo(LogicalType.CHAR);
        assertThat(generic.mapSqlType("CHARACTER")).isEqualTo(LogicalType.CHAR);
        assertThat(generic.mapSqlType("BPCHAR")).isEqualTo(LogicalType.CHAR);
        assertThat(generic.mapSqlType("NCHAR")).isEqualTo(LogicalType.CHAR);
        assertThat(generic.mapSqlType("GRAPHIC")).isEqualTo(LogicalType.CHAR);

        assertThat(generic.mapSqlType("VARCHAR")).isEqualTo(LogicalType.STRING);
        assertThat(generic.mapSqlType("VARCHAR2")).isEqualTo(LogicalType.STRING);
        assertThat(generic.mapSqlType("CHARACTER VARYING")).isEqualTo(LogicalType.STRING);
        assertThat(generic.mapSqlType("TEXT")).isEqualTo(LogicalType.STRING);
        assertThat(generic.mapSqlType("ENUM")).isEqualTo(LogicalType.STRING);
        assertThat(generic.mapSqlType("SET")).isEqualTo(LogicalType.STRING);

        assertThat(generic.mapSqlType("CLOB")).isEqualTo(LogicalType.CLOB);
        assertThat(generic.mapSqlType("NCLOB")).isEqualTo(LogicalType.CLOB);
        assertThat(generic.mapSqlType("LONGTEXT")).isEqualTo(LogicalType.CLOB);
        assertThat(generic.mapSqlType("MEDIUMTEXT")).isEqualTo(LogicalType.CLOB);
        assertThat(generic.mapSqlType("DBCLOB")).isEqualTo(LogicalType.CLOB);

        assertThat(generic.mapSqlType("INT")).isEqualTo(LogicalType.INTEGER);
        assertThat(generic.mapSqlType("SMALLINT")).isEqualTo(LogicalType.INTEGER);
        assertThat(generic.mapSqlType("SERIAL")).isEqualTo(LogicalType.INTEGER);
        assertThat(generic.mapSqlType("INT2")).isEqualTo(LogicalType.INTEGER);

        assertThat(generic.mapSqlType("BIGINT")).isEqualTo(LogicalType.BIGINT);
        assertThat(generic.mapSqlType("BIGSERIAL")).isEqualTo(LogicalType.BIGINT);

        assertThat(generic.mapSqlType("DECIMAL")).isEqualTo(LogicalType.DECIMAL);
        assertThat(generic.mapSqlType("NUMBER")).isEqualTo(LogicalType.DECIMAL);
        assertThat(generic.mapSqlType("MONEY")).isEqualTo(LogicalType.DECIMAL);

        assertThat(generic.mapSqlType("FLOAT")).isEqualTo(LogicalType.DOUBLE);
        assertThat(generic.mapSqlType("DOUBLE PRECISION")).isEqualTo(LogicalType.DOUBLE);
        assertThat(generic.mapSqlType("REAL")).isEqualTo(LogicalType.DOUBLE);
        assertThat(generic.mapSqlType("BINARY_DOUBLE")).isEqualTo(LogicalType.DOUBLE);

        assertThat(generic.mapSqlType("BOOL")).isEqualTo(LogicalType.BOOLEAN);
        assertThat(generic.mapSqlType("BOOLEAN")).isEqualTo(LogicalType.BOOLEAN);
        assertThat(generic.mapSqlType("BIT")).isEqualTo(LogicalType.BOOLEAN);
    }

    @Test
    void genericDialectMapsTemporalStructuredBinaryAndPrefixFallbackSqlTypes() {
        DatabaseDialect generic = DialectRegistry.get(DialectType.GENERIC);

        assertThat(generic.mapSqlType("DATE")).isEqualTo(LogicalType.DATE);
        assertThat(generic.mapSqlType("TIME")).isEqualTo(LogicalType.TIME);
        assertThat(generic.mapSqlType("TIME WITH TIME ZONE")).isEqualTo(LogicalType.TIME);

        assertThat(generic.mapSqlType("TIMESTAMP")).isEqualTo(LogicalType.TIMESTAMP);
        assertThat(generic.mapSqlType("TIMESTMP")).isEqualTo(LogicalType.TIMESTAMP);
        assertThat(generic.mapSqlType("DATETIME2")).isEqualTo(LogicalType.TIMESTAMP);
        assertThat(generic.mapSqlType("DATETIMEOFFSET")).isEqualTo(LogicalType.TIMESTAMP);

        assertThat(generic.mapSqlType("UUID")).isEqualTo(LogicalType.UUID);
        assertThat(generic.mapSqlType("UNIQUEIDENTIFIER")).isEqualTo(LogicalType.UUID);

        assertThat(generic.mapSqlType("JSON")).isEqualTo(LogicalType.JSON);
        assertThat(generic.mapSqlType("JSONB")).isEqualTo(LogicalType.JSON);

        assertThat(generic.mapSqlType("XML")).isEqualTo(LogicalType.XML);
        assertThat(generic.mapSqlType("XMLTYPE")).isEqualTo(LogicalType.XML);

        assertThat(generic.mapSqlType("BINARY")).isEqualTo(LogicalType.BINARY);
        assertThat(generic.mapSqlType("VARBINARY")).isEqualTo(LogicalType.BINARY);
        assertThat(generic.mapSqlType("BLOB")).isEqualTo(LogicalType.BINARY);
        assertThat(generic.mapSqlType("BYTEA")).isEqualTo(LogicalType.BINARY);
        assertThat(generic.mapSqlType("RAW")).isEqualTo(LogicalType.BINARY);

        assertThat(generic.mapSqlType("TIMESTAMP(6) WITH LOCAL TIME ZONE")).isEqualTo(LogicalType.TIMESTAMP);
        assertThat(generic.mapSqlType("TIME(3)")).isEqualTo(LogicalType.TIME);
        assertThat(generic.mapSqlType("VARCHAR(100)")).isEqualTo(LogicalType.STRING);
        assertThat(generic.mapSqlType("NVARCHAR(50)")).isEqualTo(LogicalType.STRING);
        assertThat(generic.mapSqlType("CHAR(10)")).isEqualTo(LogicalType.CHAR);
        assertThat(generic.mapSqlType("NCHAR(10)")).isEqualTo(LogicalType.CHAR);
        assertThat(generic.mapSqlType("BPCHAR(10)")).isEqualTo(LogicalType.CHAR);
        assertThat(generic.mapSqlType("DEC(10,2)")).isEqualTo(LogicalType.DECIMAL);
        assertThat(generic.mapSqlType("NUMERIC(12,4)")).isEqualTo(LogicalType.DECIMAL);
        assertThat(generic.mapSqlType("CITEXT")).isEqualTo(LogicalType.STRING);
    }

    @Test
    void genericDialectFormatsSqlLiteralsQuotesTableNamesAndReturnsEmptyCatalogQueries() {
        ColumnDef col = ColumnDef.builder("val", LogicalType.STRING).build();
        DatabaseDialect generic = DialectRegistry.get(DialectType.GENERIC);

        assertThat(generic.formatSqlLiteral(null, col)).isEqualTo("NULL");
        assertThat(generic.formatSqlLiteral(Boolean.TRUE, col)).isEqualTo("TRUE");
        assertThat(generic.formatSqlLiteral(Boolean.FALSE, col)).isEqualTo("FALSE");
        assertThat(generic.formatSqlLiteral(42, col)).isEqualTo("42");
        assertThat(generic.formatSqlLiteral(9_876_543_210L, col)).isEqualTo("9876543210");
        assertThat(generic.formatSqlLiteral(new BigDecimal("1E+4"), col)).isEqualTo("10000");
        assertThat(generic.formatSqlLiteral(3.14159, col)).isEqualTo("3.14159");
        assertThat(generic.formatSqlLiteral(LocalDate.of(2026, 6, 15), col)).isEqualTo("'2026-06-15'");
        assertThat(generic.formatSqlLiteral(LocalTime.of(9, 5, 30), col)).isEqualTo("'09:05:30'");
        assertThat(generic.formatSqlLiteral(LocalDateTime.of(2026, 6, 15, 9, 5, 30), col))
                .isEqualTo("'2026-06-15 09:05:30'");
        assertThat(generic.formatSqlLiteral("O'Reilly", col)).isEqualTo("'O''Reilly'");

        assertThat(generic.formatTableName(TableId.of("orders"))).isEqualTo("\"orders\"");
        assertThat(generic.formatTableName(TableId.of("sales", "orders"))).isEqualTo("\"sales\".\"orders\"");
        assertThat(generic.defaultSchema()).isNull();
        assertThat(generic.preprocessDdl(null)).isEmpty();
        assertThat(generic.preprocessDdl("CREATE TABLE t (id INT);")).isEqualTo("CREATE TABLE t (id INT);");
        assertThat(generic.catalogCheckConstraintQuery()).isEmpty();
        assertThat(generic.catalogEnumQuery()).isEmpty();
        assertThat(generic.catalogSystemMaintainedColumnsQuery()).isEmpty();
        assertThat(generic.catalogHistoryTablesQuery()).isEmpty();
        assertThat(generic.catalogRowEstimateQuery()).isEmpty();
    }

    @Test
    void vendorDialectsExposeCatalogRowEstimateQueries() {
        assertThat(DialectRegistry.get(DialectType.POSTGRESQL).catalogRowEstimateQuery())
                .hasValueSatisfying(s -> assertThat(s).contains("pg_class").contains("reltuples"));
        assertThat(DialectRegistry.get(DialectType.MYSQL).catalogRowEstimateQuery())
                .hasValueSatisfying(s -> assertThat(s).contains("information_schema.TABLES").contains("TABLE_ROWS"));
        assertThat(DialectRegistry.get(DialectType.SQL_SERVER).catalogRowEstimateQuery())
                .hasValueSatisfying(s -> assertThat(s).contains("sys.partitions").contains("p.rows"));
        assertThat(DialectRegistry.get(DialectType.ORACLE).catalogRowEstimateQuery())
                .hasValueSatisfying(s -> assertThat(s).contains("ALL_TABLES").contains("NUM_ROWS"));
        assertThat(DialectRegistry.get(DialectType.DB2_LUW).catalogRowEstimateQuery())
                .hasValueSatisfying(s -> assertThat(s).contains("SYSCAT.TABLES").contains("CARD"));
        assertThat(DialectRegistry.get(DialectType.DB2_ZOS).catalogRowEstimateQuery())
                .hasValueSatisfying(s -> assertThat(s).contains("SYSIBM.SYSTABLES").contains("CARDF"));
    }

    // ---------------------------------------------------------------------
    // Vendor Dialects
    // ---------------------------------------------------------------------

    @Test
    void db2ZosDialectPreprocessesDdlFormatsBooleansAndExposesCatalogQueries() {
        DatabaseDialect db2Zos = DialectRegistry.get(DialectType.DB2_ZOS);

        assertThat(db2Zos.defaultSchema()).isNull();
        assertThat(db2Zos.formatBooleanLiteral(true)).isEqualTo("1");
        assertThat(db2Zos.formatBooleanLiteral(false)).isEqualTo("0");
        assertThat(db2Zos.preprocessDdl(null)).isEmpty();

        String zosDdl = """
                CREATE TABLE CORE.MEMBER (
                    ID BIGINT GENERATED ALWAYS AS IDENTITY (START WITH 1, INCREMENT BY 1),
                    RAW_KEY CHAR(16) FOR BIT DATA,
                    CREATED_TS TIMESTAMP(6) WITH DEFAULT CURRENT TIMESTAMP,
                    STATUS CHAR(1) WITH DEFAULT 'A',
                    SYS_START TIMESTAMP(12) NOT NULL GENERATED ALWAYS AS ROW BEGIN,
                    SYS_END TIMESTAMP(12) NOT NULL GENERATED ALWAYS AS ROW END,
                    TRANS_ID TIMESTAMP(12) GENERATED ALWAYS AS TRANSACTION START ID,
                    PERIOD SYSTEM_TIME (SYS_START, SYS_END)
                ) IN DB01.TS01 CCSID EBCDIC AUDIT NONE DATA CAPTURE CHANGES;
                """;
        String zosClean = db2Zos.preprocessDdl(zosDdl);
        assertThat(zosClean)
                .doesNotContain("GENERATED ALWAYS AS IDENTITY")
                .doesNotContain("FOR BIT DATA")
                .doesNotContain("PERIOD SYSTEM_TIME")
                .doesNotContain("CCSID EBCDIC")
                .contains("DEFAULT CURRENT_TIMESTAMP")
                .contains("DEFAULT 'A'");

        assertThat(db2Zos.catalogCheckConstraintQuery()).hasValueSatisfying(s -> assertThat(s).contains("SYSIBM.SYSCHECKS"));
        assertThat(db2Zos.catalogSystemMaintainedColumnsQuery()).hasValueSatisfying(s -> assertThat(s).contains("SYSIBM.SYSCOLUMNS"));
        assertThat(db2Zos.catalogEnumQuery()).isEmpty();
        assertThat(db2Zos.catalogHistoryTablesQuery()).isEmpty();
    }

    @Test
    void db2LuwDialectPreprocessesDdlFormatsBooleansAndExposesCatalogQueries() {
        DatabaseDialect db2Luw = DialectRegistry.get(DialectType.DB2_LUW);

        assertThat(db2Luw.formatBooleanLiteral(true)).isEqualTo("TRUE");
        assertThat(db2Luw.formatBooleanLiteral(false)).isEqualTo("FALSE");
        assertThat(db2Luw.preprocessDdl(null)).isEmpty();
        assertThat(db2Luw.preprocessDdl("CREATE TABLE T (ID INT) ORGANIZE BY ROW COMPRESS YES;"))
                .doesNotContain("ORGANIZE BY ROW");

        assertThat(db2Luw.catalogCheckConstraintQuery()).hasValueSatisfying(s -> assertThat(s).contains("SYSCAT.CHECKS"));
        assertThat(db2Luw.catalogSystemMaintainedColumnsQuery()).hasValueSatisfying(s -> assertThat(s).contains("SYSCAT.COLUMNS"));
        assertThat(db2Luw.catalogHistoryTablesQuery()).hasValueSatisfying(s -> assertThat(s).contains("SYSCAT.TABLES"));
    }

    @Test
    void sqlServerDialectQuotesIdentifiersPreprocessesDdlAndExposesCatalogQueries() {
        DatabaseDialect mssql = DialectRegistry.get(DialectType.SQL_SERVER);

        assertThat(mssql.defaultSchema()).isEqualTo("dbo");
        assertThat(mssql.quoteIdentifier("Order")).isEqualTo("[Order]");
        assertThat(mssql.formatTableName(TableId.of("dbo", "Orders"))).isEqualTo("[dbo].[Orders]");
        assertThat(mssql.formatTableName(TableId.of("Orders"))).isEqualTo("[Orders]");
        assertThat(mssql.formatBooleanLiteral(true)).isEqualTo("1");
        assertThat(mssql.formatBooleanLiteral(false)).isEqualTo("0");
        assertThat(mssql.preprocessDdl(null)).isEmpty();

        String mssqlDdl = """
                CREATE TABLE [dbo].[Orders] (
                    [Id] INT IDENTITY(1,1) NOT NULL,
                    [Notes] NVARCHAR(MAX) NULL,
                    [CreatedAt] DATETIME2(7) CONSTRAINT [DF_Orders_Created] DEFAULT GETDATE(),
                    [FullLabel] AS ([Notes] + '!') PERSISTED NOT NULL,
                    CONSTRAINT [PK_Orders] PRIMARY KEY CLUSTERED ([Id])
                ) ON [PRIMARY] TEXTIMAGE_ON [PRIMARY]
                GO
                """;
        String mssqlClean = mssql.preprocessDdl(mssqlDdl);
        assertThat(mssqlClean)
                .contains("\"dbo\".\"Orders\"")
                .contains("NVARCHAR(4000)")
                .contains("TIMESTAMP")
                .doesNotContain("IDENTITY(1,1)")
                .doesNotContain("CLUSTERED")
                .doesNotContain("ON [PRIMARY]")
                .contains(";");

        assertThat(mssql.catalogCheckConstraintQuery()).hasValueSatisfying(s -> assertThat(s).contains("sys.check_constraints"));
        assertThat(mssql.catalogSystemMaintainedColumnsQuery()).hasValueSatisfying(s -> assertThat(s).contains("generated_always_type"));
        assertThat(mssql.catalogHistoryTablesQuery()).hasValueSatisfying(s -> assertThat(s).contains("temporal_type = 1"));
    }

    @Test
    void postgresDialectQuotesIdentifiersPreprocessesDdlAndExposesCatalogQueries() {
        DatabaseDialect pg = DialectRegistry.get(DialectType.POSTGRESQL);

        assertThat(pg.defaultSchema()).isEqualTo("public");
        assertThat(pg.quoteIdentifier("users")).isEqualTo("\"users\"");
        assertThat(pg.formatBooleanLiteral(true)).isEqualTo("TRUE");
        assertThat(pg.preprocessDdl(null)).isEmpty();

        String pgClean = pg.preprocessDdl("""
                CREATE TABLE public.items (
                    id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
                    total NUMERIC GENERATED ALWAYS AS (qty * price) STORED
                );
                """);
        assertThat(pgClean)
                .doesNotContain("GENERATED BY DEFAULT AS IDENTITY")
                .doesNotContain("GENERATED ALWAYS AS");

        assertThat(pg.catalogCheckConstraintQuery()).hasValueSatisfying(s -> assertThat(s).contains("information_schema.check_constraints"));
        assertThat(pg.catalogEnumQuery()).hasValueSatisfying(s -> assertThat(s).contains("pg_enum"));
    }

    @Test
    void mysqlDialectQuotesIdentifiersPreprocessesDdlAndExposesCatalogQueries() {
        DatabaseDialect mysql = DialectRegistry.get(DialectType.MYSQL);

        assertThat(mysql.quoteIdentifier("orders")).isEqualTo("`orders`");
        assertThat(mysql.formatTableName(TableId.of("shop", "orders"))).isEqualTo("`shop`.`orders`");
        assertThat(mysql.preprocessDdl(null)).isEmpty();

        String mysqlClean = mysql.preprocessDdl(
                "CREATE TABLE orders (id INT, total INT GENERATED ALWAYS AS (qty * price) VIRTUAL);");
        assertThat(mysqlClean)
                .doesNotContain("GENERATED ALWAYS AS")
                .doesNotContain("VIRTUAL");

        assertThat(mysql.catalogCheckConstraintQuery()).hasValueSatisfying(s -> assertThat(s).contains("information_schema.check_constraints"));
        assertThat(mysql.catalogEnumQuery()).hasValueSatisfying(s -> assertThat(s).contains("DATA_TYPE = 'enum'"));
    }

    @Test
    void oracleDialectFormatsBooleansPreprocessesDdlAndExposesCatalogQueries() {
        DatabaseDialect oracle = DialectRegistry.get(DialectType.ORACLE);

        assertThat(oracle.formatBooleanLiteral(true)).isEqualTo("1");
        assertThat(oracle.formatBooleanLiteral(false)).isEqualTo("0");
        assertThat(oracle.formatDateLiteral(LocalDate.of(2025, 3, 15))).isEqualTo("DATE '2025-03-15'");
        assertThat(oracle.formatTimestampLiteral(LocalDateTime.of(2025, 3, 15, 10, 20, 30)))
                .isEqualTo("TIMESTAMP '2025-03-15 10:20:30'");
        assertThat(oracle.preprocessDdl(null)).isEmpty();

        String oracleDdl = """
                CREATE TABLE HR.EMP (
                    ID NUMBER GENERATED BY DEFAULT ON NULL AS IDENTITY PRIMARY KEY,
                    CODE VARCHAR2(20 CHAR) NOT NULL,
                    FLAG VARCHAR2(4 BYTE) CONSTRAINT CHK_F CHECK (FLAG IN ('Y','N')) ENABLE NOVALIDATE
                ) TABLESPACE USERS PCTFREE 10 LOGGING;
                """;
        String oracleClean = oracle.preprocessDdl(oracleDdl);
        assertThat(oracleClean)
                .contains("VARCHAR2(20)")
                .contains("VARCHAR2(4)")
                .doesNotContain("GENERATED BY DEFAULT ON NULL AS IDENTITY")
                .doesNotContain("ENABLE NOVALIDATE")
                .doesNotContain("TABLESPACE USERS");

        assertThat(oracle.catalogCheckConstraintQuery()).hasValueSatisfying(s -> assertThat(s)
                .contains("ALL_CONSTRAINTS")
                .contains("SEARCH_CONDITION_VC IS NOT NULL")
                .doesNotContain("GENERATED = 'USER NAME'"));
    }

    // ---------------------------------------------------------------------
    // Security: Identifier Quote Escaping & String Literal SQLi Hardening
    // ---------------------------------------------------------------------

    @Test
    void quoteIdentifierEscapesEmbeddedQuotesAcrossAllDialects() {
        DatabaseDialect pg = DialectRegistry.get(DialectType.POSTGRESQL);
        assertThat(pg.quoteIdentifier("bad\"col")).isEqualTo("\"bad\"\"col\"");
        assertThat(pg.formatTableName(TableId.of("s\"1", "t\"2"))).isEqualTo("\"s\"\"1\".\"t\"\"2\"");

        DatabaseDialect mysql = DialectRegistry.get(DialectType.MYSQL);
        assertThat(mysql.quoteIdentifier("bad`col")).isEqualTo("`bad``col`");
        assertThat(mysql.formatTableName(TableId.of("s`1", "t`2"))).isEqualTo("`s``1`.`t``2`");

        DatabaseDialect mssql = DialectRegistry.get(DialectType.SQL_SERVER);
        assertThat(mssql.quoteIdentifier("bad]col")).isEqualTo("[bad]]col]");
        assertThat(mssql.formatTableName(TableId.of("s]1", "t]2"))).isEqualTo("[s]]1].[t]]2]");

        for (DialectType standard : new DialectType[]{
                DialectType.DB2_LUW, DialectType.DB2_ZOS, DialectType.ORACLE, DialectType.GENERIC
        }) {
            DatabaseDialect d = DialectRegistry.get(standard);
            assertThat(d.quoteIdentifier("x\"y\"z")).isEqualTo("\"x\"\"y\"\"z\"");
        }
    }

    @Test
    void mysqlFormatSqlLiteralNeutralizesBackslashSqlInjectionAndControlChars() {
        ColumnDef col = ColumnDef.builder("note", LogicalType.STRING).build();
        DatabaseDialect mysql = DialectRegistry.get(DialectType.MYSQL);

        // Non-string values delegate to standard literal formatting
        assertThat(mysql.formatSqlLiteral(null, col)).isEqualTo("NULL");
        assertThat(mysql.formatSqlLiteral(Boolean.TRUE, col)).isEqualTo("TRUE");
        assertThat(mysql.formatSqlLiteral(Boolean.FALSE, col)).isEqualTo("FALSE");
        assertThat(mysql.formatSqlLiteral(42, col)).isEqualTo("42");
        assertThat(mysql.formatSqlLiteral(9_876_543_210L, col)).isEqualTo("9876543210");
        assertThat(mysql.formatSqlLiteral(new BigDecimal("12.50"), col)).isEqualTo("12.50");
        assertThat(mysql.formatSqlLiteral(3.5d, col)).isEqualTo("3.5");
        assertThat(mysql.formatSqlLiteral(LocalDate.of(2026, 6, 15), col)).isEqualTo("'2026-06-15'");
        assertThat(mysql.formatSqlLiteral(LocalTime.of(9, 5, 30), col)).isEqualTo("'09:05:30'");
        assertThat(mysql.formatSqlLiteral(LocalDateTime.of(2026, 6, 15, 9, 5, 30), col))
                .isEqualTo("'2026-06-15 09:05:30'");

        // Hostile SQL injection payloads and control characters
        assertThat(mysql.formatSqlLiteral("x\\'); DROP TABLE notes; -- ", col))
                .isEqualTo("'x\\\\''); DROP TABLE notes; -- '");
        assertThat(mysql.formatSqlLiteral("abc\\", col)).isEqualTo("'abc\\\\'");
        assertThat(mysql.formatSqlLiteral("a\\\\b", col)).isEqualTo("'a\\\\\\\\b'");
        assertThat(mysql.formatSqlLiteral("a\u0000b", col)).isEqualTo("'a\\0b'");
        assertThat(mysql.formatSqlLiteral("line1\r\nline2", col)).isEqualTo("'line1\\r\\nline2'");
        assertThat(mysql.formatSqlLiteral("eof\u001amark", col)).isEqualTo("'eof\\Zmark'");
        assertThat(mysql.formatSqlLiteral("", col)).isEqualTo("''");
    }

    @Test
    void standardSqlDialectsStripNulBytesAndDoubleSingleQuotes() {
        ColumnDef col = ColumnDef.builder("note", LogicalType.STRING).build();
        for (DialectType dt : new DialectType[]{
                DialectType.POSTGRESQL, DialectType.GENERIC, DialectType.ORACLE,
                DialectType.DB2_LUW, DialectType.DB2_ZOS, DialectType.SQL_SERVER
        }) {
            DatabaseDialect d = DialectRegistry.get(dt);
            assertThat(d.formatSqlLiteral("hello\u0000world", col)).isEqualTo("'helloworld'");
            assertThat(d.formatSqlLiteral("O'\u0000Reilly", col)).isEqualTo("'O''Reilly'");
        }
    }

    @Test
    void sqlServerFormatSqlLiteralEmitsUnicodePrefixForNationalColumnsAndNonAsciiValues() {
        DatabaseDialect mssql = DialectRegistry.get(DialectType.SQL_SERVER);
        ColumnDef varcharCol = ColumnDef.builder("ascii_col", LogicalType.STRING).rawSqlType("VARCHAR(100)").build();
        ColumnDef nvarcharCol = ColumnDef.builder("uni_col", LogicalType.STRING).rawSqlType("nvarchar(100)").build();
        ColumnDef ncharCol = ColumnDef.builder("code_col", LogicalType.CHAR).rawSqlType("NCHAR(10)").build();
        ColumnDef ntextCol = ColumnDef.builder("body_col", LogicalType.STRING).rawSqlType("NTEXT").build();

        // Non-string types delegate cleanly to DatabaseDialect.super.formatSqlLiteral
        assertThat(mssql.formatSqlLiteral(null, nvarcharCol)).isEqualTo("NULL");
        assertThat(mssql.formatSqlLiteral(Boolean.TRUE, nvarcharCol)).isEqualTo("1");
        assertThat(mssql.formatSqlLiteral(Boolean.FALSE, nvarcharCol)).isEqualTo("0");
        assertThat(mssql.formatSqlLiteral(42, nvarcharCol)).isEqualTo("42");
        assertThat(mssql.formatSqlLiteral(9_876_543_210L, nvarcharCol)).isEqualTo("9876543210");
        assertThat(mssql.formatSqlLiteral(new BigDecimal("19.95"), nvarcharCol)).isEqualTo("19.95");
        assertThat(mssql.formatSqlLiteral(2.5d, nvarcharCol)).isEqualTo("2.5");
        assertThat(mssql.formatSqlLiteral(LocalDate.of(2026, 6, 15), nvarcharCol)).isEqualTo("'2026-06-15'");
        assertThat(mssql.formatSqlLiteral(LocalTime.of(9, 5, 30), nvarcharCol)).isEqualTo("'09:05:30'");
        assertThat(mssql.formatSqlLiteral(LocalDateTime.of(2026, 6, 15, 9, 5, 30), nvarcharCol))
                .isEqualTo("'2026-06-15 09:05:30'");

        // Pure ASCII on VARCHAR / null column emits standard '...'
        assertThat(mssql.formatSqlLiteral("Hello World", varcharCol)).isEqualTo("'Hello World'");
        assertThat(mssql.formatSqlLiteral("", varcharCol)).isEqualTo("''");
        assertThat(mssql.formatSqlLiteral("Plain ASCII", null)).isEqualTo("'Plain ASCII'");

        // National character columns emit N'...' even for ASCII strings, with NUL stripping and quote doubling
        assertThat(mssql.formatSqlLiteral("O'\u0000Reilly", nvarcharCol)).isEqualTo("N'O''Reilly'");
        assertThat(mssql.formatSqlLiteral("CODE1", ncharCol)).isEqualTo("N'CODE1'");
        assertThat(mssql.formatSqlLiteral("Legacy text", ntextCol)).isEqualTo("N'Legacy text'");

        // Any non-ASCII value (emoji, CJK, accented) emits N'...' even on VARCHAR or null column
        assertThat(mssql.formatSqlLiteral("Rocket 🚀 launch", varcharCol)).isEqualTo("N'Rocket 🚀 launch'");
        assertThat(mssql.formatSqlLiteral("日本語テスト", varcharCol)).isEqualTo("N'日本語テスト'");
        assertThat(mssql.formatSqlLiteral("Café München's", varcharCol)).isEqualTo("N'Café München''s'");
        assertThat(mssql.formatSqlLiteral("naïve\u0000", null)).isEqualTo("N'naïve'");
    }
}
