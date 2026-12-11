package dev.sdg.core.schema;

import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.config.GeneratorType;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.parser.CheckConstraintParser;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.safety.ProductionGuard;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SchemaDiffAndValidationTest {

    private final DdlSchemaParser parser = new DdlSchemaParser();
    private final ProjectConfigLoader loader = new ProjectConfigLoader();

    @Test
    void detectsNonDestructiveAndBreakingSchemaDrift() {
        String v1 = """
                CREATE TABLE core.member (
                    member_id VARCHAR(12) PRIMARY KEY,
                    status VARCHAR(10) NULL,
                    legacy_col INT
                );
                """;
        String v2 = """
                CREATE TABLE core.member (
                    member_id VARCHAR(9) PRIMARY KEY,
                    status VARCHAR(10) NOT NULL,
                    new_col VARCHAR(20)
                );
                CREATE TABLE core.notes (
                    note_id INT PRIMARY KEY
                );
                """;

        SchemaDiff diff = SchemaDiff.compare(
                parser.parse(v1, DialectType.POSTGRESQL),
                parser.parse(v2, DialectType.POSTGRESQL)
        );

        assertThat(diff.hasChanges()).isTrue();
        assertThat(diff.hasBreakingChanges()).isTrue();
        assertThat(diff.addedTables()).containsExactly(TableId.of("core", "notes"));
        assertThat(diff.columnChanges()).extracting(SchemaDiff.ColumnChange::kind)
                .contains(
                        SchemaDiff.ChangeKind.LENGTH_NARROWED,
                        SchemaDiff.ChangeKind.NULLABILITY_TIGHTENED,
                        SchemaDiff.ChangeKind.ADDED,
                        SchemaDiff.ChangeKind.REMOVED
                );
    }

    @Test
    void validatesRuleBoundsAgainstColumnLengthsAndNullability() {
        SchemaModel schema = parser.parse("""
                CREATE TABLE core.member (
                    member_id CHAR(9) NOT NULL PRIMARY KEY
                );
                """, DialectType.DB2_ZOS);

        ProjectConfig cfg = new ProjectConfig();
        TableConfig tc = new TableConfig();
        ColumnRuleConfig badMask = new ColumnRuleConfig();
        badMask.setType(GeneratorType.PATTERN);
        badMask.setMask("############"); // 12 > CHAR(9)
        badMask.setNullRate(0.2);      // NOT NULL column!
        tc.getColumns().put("member_id", badMask);
        cfg.getTables().put("core.member", tc);

        List<String> issues = loader.validate(schema, cfg);
        assertThat(issues).hasSize(2);
        assertThat(issues.get(0)).contains("NOT NULL");
        assertThat(issues.get(1)).contains("exceeds column max length 9");
    }

    @Test
    void productionGuardBlocksProdUrlsUnlessOverridden() {
        List<String> patterns = List.of("(?i).*prod.*", "(?i).*prd.*");

        assertThatThrownBy(() -> ProductionGuard.assertSafeTarget("jdbc:db2://prod-zos.corp:50000/DBPROD", patterns, false))
                .isInstanceOf(ProductionGuard.ProductionSafetyException.class);

        // Safe dev URL passes
        ProductionGuard.assertSafeTarget("jdbc:postgresql://localhost:5432/sdg_demo", patterns, false);

        // Explicit override passes
        ProductionGuard.assertSafeTarget("jdbc:db2://prod-zos.corp:50000/DBPROD", patterns, true);
    }

    @Test
    void mapsJdbcNativeTypeAliasesWithoutFalseDrift() {
        DatabaseDialect pg = DialectRegistry.get(DialectType.POSTGRESQL);
        assertThat(pg.mapSqlType("bpchar")).isEqualTo(LogicalType.CHAR);
        assertThat(pg.mapSqlType("int4")).isEqualTo(LogicalType.INTEGER);
        assertThat(pg.mapSqlType("int8")).isEqualTo(LogicalType.BIGINT);
        assertThat(pg.mapSqlType("float8")).isEqualTo(LogicalType.DOUBLE);
        assertThat(pg.mapSqlType("timestamptz")).isEqualTo(LogicalType.TIMESTAMP);
        assertThat(pg.mapSqlType("timetz")).isEqualTo(LogicalType.TIME);

        DatabaseDialect mysql = DialectRegistry.get(DialectType.MYSQL);
        assertThat(mysql.mapSqlType("BIGINT UNSIGNED")).isEqualTo(LogicalType.BIGINT);
        assertThat(mysql.mapSqlType("INT UNSIGNED")).isEqualTo(LogicalType.INTEGER);
        assertThat(mysql.mapSqlType("CHAR")).isEqualTo(LogicalType.CHAR);

        DatabaseDialect mssql = DialectRegistry.get(DialectType.SQL_SERVER);
        assertThat(mssql.mapSqlType("int identity")).isEqualTo(LogicalType.INTEGER);
        assertThat(mssql.mapSqlType("bigint identity")).isEqualTo(LogicalType.BIGINT);
        assertThat(mssql.mapSqlType("numeric() identity")).isEqualTo(LogicalType.DECIMAL);
    }

    @Test
    void parsesPostgresMysqlAndSqlServerCatalogCheckConstraints() {
        // Real PostgreSQL 17 catalog CHECK syntax for IN (...)
        CheckConstraintDef pgTier = CheckConstraintParser.parse(
                "customers_tier_check",
                "((tier)::text = ANY ((ARRAY['BRONZE'::character varying, 'SILVER'::character varying, 'GOLD'::character varying, 'PLATINUM'::character varying])::text[]))"
        );
        assertThat(pgTier.columnName()).isEqualTo("tier");
        assertThat(pgTier.allowedValues()).containsExactly("BRONZE", "SILVER", "GOLD", "PLATINUM");

        // Real PostgreSQL 17 catalog CHECK syntax for >= (0)::numeric and > (0)::numeric
        CheckConstraintDef pgTotal = CheckConstraintParser.parse("sales_orders_total_amount_check", "(total_amount >= (0)::numeric)");
        assertThat(pgTotal.columnName()).isEqualTo("total_amount");
        assertThat(pgTotal.minValue()).isEqualByComparingTo("0");

        CheckConstraintDef pgPrice = CheckConstraintParser.parse("order_lines_unit_price_check", "(unit_price > (0)::numeric)");
        assertThat(pgPrice.columnName()).isEqualTo("unit_price");
        assertThat(pgPrice.minValue()).isPositive();

        // Real PostgreSQL 17 catalog CHECK syntax for BETWEEN
        CheckConstraintDef pgBetween = CheckConstraintParser.parse("products_unit_price_check", "((unit_price >= 5.00) AND (unit_price <= 2500.00))");
        assertThat(pgBetween.columnName()).isEqualTo("unit_price");
        assertThat(pgBetween.minValue()).isEqualByComparingTo("5.00");
        assertThat(pgBetween.maxValue()).isEqualByComparingTo("2500.00");

        // MySQL 8 catalog CHECK syntax with charset introducers
        CheckConstraintDef myStatus = CheckConstraintParser.parse("chk_status", "(`status` in (_utf8mb4'OPEN',_utf8mb4'PAID'))");
        assertThat(myStatus.columnName()).isEqualTo("status");
        assertThat(myStatus.allowedValues()).containsExactly("OPEN", "PAID");

        // SQL Server catalog CHECK syntax with OR equality chain
        CheckConstraintDef msStatus = CheckConstraintParser.parse("CK_Status", "([Status]='NEW' OR [Status]='SHIPPED' OR [Status]='CLOSED')");
        assertThat(msStatus.columnName()).isEqualTo("Status");
        assertThat(msStatus.allowedValues()).containsExactly("NEW", "SHIPPED", "CLOSED");

        // Two-column CHECK constraint: promised_date >= order_date
        CheckConstraintDef twoColDate = CheckConstraintParser.parse("chk_dates", "((promised_date >= order_date))");
        assertThat(twoColDate.hasColumnComparison()).isTrue();
        assertThat(twoColDate.columnName()).isEqualTo("promised_date");
        assertThat(twoColDate.comparedColumn()).isEqualTo("order_date");
        assertThat(twoColDate.comparisonOp()).isEqualTo(">=");
    }
}
