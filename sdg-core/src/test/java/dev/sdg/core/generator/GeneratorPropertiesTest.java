package dev.sdg.core.generator;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableId;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.constraints.IntRange;

import java.math.BigDecimal;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class GeneratorPropertiesTest {

    private static final SchemaModel PARENT_CHILD_SCHEMA = new DdlSchemaParser().parse("""
            CREATE TABLE app.customers (
                customer_id  INT          PRIMARY KEY,
                full_name    VARCHAR(20)  NOT NULL,
                credit_score INT          NOT NULL CHECK (credit_score BETWEEN 300 AND 850)
            );

            CREATE TABLE app.orders (
                order_id    INT            PRIMARY KEY,
                customer_id INT            NOT NULL REFERENCES app.customers (customer_id),
                order_code  VARCHAR(12)    NOT NULL,
                amount      DECIMAL(10, 2) NOT NULL CHECK (amount BETWEEN 10.00 AND 5000.00)
            );
            """, DialectType.POSTGRESQL);

    private static final TableId CUSTOMERS_ID = TableId.of("app", "customers");
    private static final TableId ORDERS_ID = TableId.of("app", "orders");
    private static final BigDecimal MIN_AMOUNT = new BigDecimal("10.00");
    private static final BigDecimal MAX_AMOUNT = new BigDecimal("5000.00");

    @Property(tries = 25)
    void sameSeedProducesIdenticalRows(
            @ForAll long seed,
            @ForAll @IntRange(min = 1, max = 30) int rowCount
    ) throws Exception {
        ProjectConfig cfg = parentChildConfig(seed, rowCount);

        RowSink.InMemory run1 = new RowSink.InMemory();
        RowSink.InMemory run2 = new RowSink.InMemory();
        new SyntheticDataGenerator().generate(PARENT_CHILD_SCHEMA, cfg, run1);
        new SyntheticDataGenerator().generate(PARENT_CHILD_SCHEMA, cfg, run2);

        assertThat(run1.rowsFor(CUSTOMERS_ID)).hasSize(rowCount);
        assertThat(run1.allRows()).isEqualTo(run2.allRows());
    }

    @Property(tries = 25)
    void generatedForeignKeysAreAlwaysSubsetOfParentPrimaryKeys(
            @ForAll long seed,
            @ForAll @IntRange(min = 2, max = 25) int parentRows
    ) throws Exception {
        ProjectConfig cfg = parentChildConfig(seed, parentRows);
        RowSink.InMemory sink = new RowSink.InMemory();
        QualityReport report = new SyntheticDataGenerator().generate(PARENT_CHILD_SCHEMA, cfg, sink);

        assertThat(report.allForeignKeysVerified()).isTrue();
        assertThat(report.allAssertionsPassed()).isTrue();

        List<GeneratedRow> parents = sink.rowsFor(CUSTOMERS_ID);
        List<GeneratedRow> children = sink.rowsFor(ORDERS_ID);
        assertThat(parents).hasSize(parentRows);
        assertThat(children.size()).isBetween(parentRows, parentRows * 3);

        Set<Object> parentPks = new HashSet<>();
        for (GeneratedRow parent : parents) {
            Object pk = parent.get("customer_id");
            assertThat(pk).isNotNull();
            assertThat(parentPks.add(pk)).isTrue();

            String fullName = (String) parent.get("full_name");
            assertThat(fullName).isNotNull();
            assertThat(fullName.length()).isLessThanOrEqualTo(20);

            Integer score = (Integer) parent.get("credit_score");
            assertThat(score).isNotNull().isBetween(300, 850);
        }

        for (GeneratedRow child : children) {
            assertThat(child.get("order_id")).isNotNull();
            Object fk = child.get("customer_id");
            assertThat(fk).isNotNull();
            assertThat(parentPks).contains(fk);

            String code = (String) child.get("order_code");
            assertThat(code).isNotNull();
            assertThat(code.length()).isLessThanOrEqualTo(12);

            BigDecimal amount = (BigDecimal) child.get("amount");
            assertThat(amount).isNotNull();
            assertThat(amount).isGreaterThanOrEqualTo(MIN_AMOUNT).isLessThanOrEqualTo(MAX_AMOUNT);
        }
    }

    @Property(tries = 25)
    void formatPreservingCipherIsStrictBijection(
            @ForAll("keys") String key,
            @ForAll("tweaks") String tweak,
            @ForAll("digits") String input
    ) {
        FormatPreservingCipher cipher1 = new FormatPreservingCipher(42L, key);
        FormatPreservingCipher cipher2 = new FormatPreservingCipher(42L, key);

        String encrypted = cipher1.encryptFormat(input, tweak, 0, 0);
        String encryptedAgain = cipher2.encryptFormat(input, tweak, 0, 0);
        String decrypted = cipher1.decryptFormat(encrypted, tweak, 0, 0);

        assertThat(encrypted).isEqualTo(encryptedAgain);
        assertThat(encrypted).hasSize(input.length());
        assertThat(encrypted).matches("\\d+");
        assertThat(decrypted).isEqualTo(input);
    }

    @Property(tries = 25)
    void mysqlEscapingNeverLeavesUnescapedSingleQuoteOrTrailingBackslash(@ForAll String raw) {
        assertValidMySqlEscaping(raw);
        assertValidMySqlEscaping(raw + "'\\\u0000\r\n\u001a🚀日本語\\");
    }

    @Provide
    Arbitrary<String> keys() {
        return Arbitraries.strings().alpha().numeric().ofMinLength(4).ofMaxLength(32);
    }

    @Provide
    Arbitrary<String> tweaks() {
        return Arbitraries.strings().alpha().numeric().ofMinLength(1).ofMaxLength(24);
    }

    @Provide
    Arbitrary<String> digits() {
        return Arbitraries.strings().numeric().ofMinLength(2).ofMaxLength(20);
    }

    private static ProjectConfig parentChildConfig(long seed, int parentRows) {
        ProjectConfig cfg = new ProjectConfig();
        cfg.setDialect(DialectType.POSTGRESQL);
        cfg.setSeed(seed);
        cfg.setReferenceDate("2026-06-15");
        cfg.setEdgeCaseRate(0.0);

        TableConfig custCfg = new TableConfig();
        custCfg.setRows(parentRows);
        cfg.getTables().put("app.customers", custCfg);

        TableConfig ordCfg = new TableConfig();
        ordCfg.setParentTable("app.customers");
        ordCfg.setMinPerParent(1);
        ordCfg.setMaxPerParent(3);
        cfg.getTables().put("app.orders", ordCfg);
        return cfg;
    }

    private static void assertValidMySqlEscaping(String raw) {
        DatabaseDialect mysql = DialectRegistry.get(DialectType.MYSQL);
        ColumnDef col = ColumnDef.builder("note", LogicalType.STRING).build();
        String literal = mysql.formatSqlLiteral(raw, col);

        assertThat(literal).startsWith("'").endsWith("'");
        String body = literal.substring(1, literal.length() - 1);
        assertThat(body).doesNotContain("\u0000", "\r", "\n", "\u001a");

        StringBuilder unescaped = new StringBuilder(body.length());
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (c == '\\') {
                assertThat(i + 1)
                        .as("Dangling trailing backslash in MySQL literal: %s", literal)
                        .isLessThan(body.length());
                char next = body.charAt(++i);
                switch (next) {
                    case '\\' -> unescaped.append('\\');
                    case '0' -> unescaped.append('\u0000');
                    case 'n' -> unescaped.append('\n');
                    case 'r' -> unescaped.append('\r');
                    case 'Z' -> unescaped.append('\u001a');
                    default -> throw new AssertionError("Unexpected MySQL escape \\" + next + " in " + literal);
                }
            } else if (c == '\'') {
                assertThat(i + 1)
                        .as("Unescaped single quote at end of MySQL literal: %s", literal)
                        .isLessThan(body.length());
                assertThat(body.charAt(++i))
                        .as("Unescaped single quote in MySQL literal: %s", literal)
                        .isEqualTo('\'');
                unescaped.append('\'');
            } else {
                unescaped.append(c);
            }
        }
        assertThat(unescaped.toString()).isEqualTo(raw);
    }
}
