package dev.sdg.core.generator;

import dev.sdg.core.config.*;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableId;
import org.junit.jupiter.api.Test;
import org.springframework.expression.spel.SpelEvaluationException;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SyntheticDataGeneratorTest {

    private final DdlSchemaParser parser = new DdlSchemaParser();
    private final ProjectConfigLoader configLoader = new ProjectConfigLoader();
    private final SyntheticDataGenerator generator = new SyntheticDataGenerator();

    @Test
    void generatesDb2ZosWorkspaceEndToEndWithCompositeFksScenariosAndDeterminism() throws Exception {
        Path wsDir = Path.of("../examples/banking-db2-zos");
        ProjectConfig config = configLoader.load(wsDir.resolve("sdg-project.yaml"));
        SchemaModel schema = parser.parseFiles(List.of(wsDir.resolve("schema.sql")), config.getDialect());

        RowSink.InMemory run1 = new RowSink.InMemory();
        QualityReport report1 = generator.generate(schema, config, run1, wsDir, ExistingKeyProvider.EMPTY);

        // Run again with identical seed -> 100% deterministic output
        RowSink.InMemory run2 = new RowSink.InMemory();
        generator.generate(schema, config, run2, wsDir, ExistingKeyProvider.EMPTY);
        assertThat(run1.allRows()).isEqualTo(run2.allRows());

        // Verify SKIP mode on trigger-populated audit table
        assertThat(run1.rowsFor(TableId.of("BILLING", "ACCOUNT_AUDIT"))).isEmpty();

        // Verify members: 9-digit formatted sequence, scenario overrides, correlated email, legacy YYYYMMDD numeric date
        List<GeneratedRow> members = run1.rowsFor(TableId.of("CORE", "MEMBER"));
        assertThat(members).hasSize(500);
        Set<List<Object>> memberKeys = new HashSet<>();
        Set<String> distinctFirstNames = new HashSet<>();
        Set<String> distinctLastNames = new HashSet<>();
        Set<String> distinctStates = new HashSet<>();
        long delinquentVipCount = 0;
        for (GeneratedRow m : members) {
            assertThat(m.values()).doesNotContainKeys("SYS_START", "SYS_END", "TRANS_ID");
            String memberId = (String) m.get("MEMBER_ID");
            assertThat(memberId).matches("\\d{9}");
            memberKeys.add(List.of(m.get("TENANT_ID"), memberId));

            // Correlated email contains sanitized lowercase firstName
            String firstName = (String) m.get("FIRST_NAME");
            String lastName = (String) m.get("LAST_NAME");
            String email = (String) m.get("EMAIL");
            distinctFirstNames.add(firstName);
            distinctLastNames.add(lastName);
            distinctStates.add((String) m.get("STATE_CODE"));
            assertThat(email).contains(firstName.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", ""));
            assertThat(email).contains("@");
            String zip = (String) m.get("ZIP_CODE");
            assertThat(zip).matches("\\d{5}").doesNotStartWith("00");

            // Legacy YYYYMMDD numeric date
            BigDecimal enrollDate = (BigDecimal) m.get("ENROLL_DATE_NUM");
            assertThat(enrollDate.toPlainString()).matches("202[0-6]\\d{4}");

            if ("delinquent_vip".equals(m.scenarioName())) {
                delinquentVipCount++;
                assertThat(m.get("STATUS_CODE")).isEqualTo("DEL");
                assertThat((Integer) m.get("RISK_SCORE")).isBetween(300, 450);
            }
        }
        assertThat(delinquentVipCount).isEqualTo(25);
        // Verify Datafaker-backed correlated groups have rich diversity (not a small static list)
        assertThat(distinctFirstNames.size()).isGreaterThan(100);
        assertThat(distinctLastNames.size()).isGreaterThan(100);
        assertThat(distinctStates.size()).isGreaterThan(30);

        // Verify accounts: cardinality (1..3 per member), composite FK integrity, mask pattern, relative date, JSON payload
        List<GeneratedRow> accounts = run1.rowsFor(TableId.of("BILLING", "ACCOUNT"));
        assertThat(accounts.size()).isBetween(500, 1500);
        for (GeneratedRow acct : accounts) {
            assertThat(memberKeys).contains(List.of(acct.get("TENANT_ID"), acct.get("MEMBER_ID")));
            assertThat((String) acct.get("ACCOUNT_NUM")).matches("ACC-\\d{4}-[A-Z]{4}");
            LocalDate opened = (LocalDate) acct.get("OPENED_DATE");
            LocalDate closed = (LocalDate) acct.get("CLOSED_DATE");
            if (closed != null) {
                assertThat(closed).isAfter(opened);
            }
            assertThat((String) acct.get("METADATA_JSON")).contains("\"channel\":", "\"tier\":");
        }

        // Verify QualityReport JSON & Markdown rendering
        assertThat(report1.allForeignKeysVerified()).isTrue();
        assertThat(report1.toJson()).contains("banking-db2-zos");
        assertThat(report1.toMarkdown()).contains("CORE.MEMBER", "BILLING.ACCOUNT");
    }

    @Test
    void generatesPostgresWorkspaceWithSeedFileFilteredFkPolymorphicFkAndComputedSpel() throws Exception {
        Path wsDir = Path.of("../examples/ecommerce-postgres");
        ProjectConfig config = configLoader.load(wsDir.resolve("sdg-project.yaml"));
        SchemaModel schema = parser.parseFiles(List.of(wsDir.resolve("schema.sql")), config.getDialect());

        RowSink.InMemory sink = new RowSink.InMemory();
        generator.generate(schema, config, sink, wsDir, ExistingKeyProvider.EMPTY);

        // SEED_FILE categories loaded verbatim
        List<GeneratedRow> categories = sink.rowsFor(TableId.of("shop", "categories"));
        assertThat(categories).hasSize(5);
        Set<Object> catCodes = new HashSet<>();
        categories.forEach(r -> catCodes.add(r.get("category_code")));

        // Collect ACTIVE customer IDs
        List<GeneratedRow> customers = sink.rowsFor(TableId.of("shop", "customers"));
        Set<Object> activeCustomerIds = new HashSet<>();
        Set<Object> allCustomerIds = new HashSet<>();
        for (GeneratedRow c : customers) {
            allCustomerIds.add(c.get("customer_id"));
            if ("ACTIVE".equals(c.get("status"))) {
                activeCustomerIds.add(c.get("customer_id"));
            }
        }
        assertThat(activeCustomerIds).isNotEmpty();

        // Orders: filtered FK -> ONLY ACTIVE customers; computed SpEL total_amount = quantity * unit_price
        List<GeneratedRow> orders = sink.rowsFor(TableId.of("shop", "orders"));
        Set<Object> allOrderIds = new HashSet<>();
        for (GeneratedRow o : orders) {
            allOrderIds.add(o.get("order_id"));
            assertThat(activeCustomerIds).contains(o.get("customer_id"));
            assertThat(catCodes).contains(o.get("category_code"));
            int qty = (Integer) o.get("quantity");
            BigDecimal price = (BigDecimal) o.get("unit_price");
            BigDecimal total = (BigDecimal) o.get("total_amount");
            assertThat(total).isEqualByComparingTo(price.multiply(BigDecimal.valueOf(qty)));
        }

        // Polymorphic FK: activity_notes match either customers or orders based on entity_type
        List<GeneratedRow> notes = sink.rowsFor(TableId.of("shop", "activity_notes"));
        assertThat(notes).hasSize(150);
        for (GeneratedRow n : notes) {
            String type = (String) n.get("entity_type");
            Object id = n.get("entity_id");
            if ("CUSTOMER".equals(type)) {
                assertThat(allCustomerIds).contains(id);
            } else if ("ORDER".equals(type)) {
                assertThat(allOrderIds).contains(id);
            } else {
                throw new AssertionError("Unexpected polymorphic discriminator: " + type);
            }
        }
    }

    @Test
    void handlesCyclicForeignKeysWithDeferredUpdates() throws Exception {
        SchemaModel schema = parser.parse("""
                CREATE TABLE dept (
                    dept_id INT PRIMARY KEY,
                    lead_emp_id INT NULL
                );
                CREATE TABLE emp (
                    emp_id INT PRIMARY KEY,
                    dept_id INT NOT NULL REFERENCES dept (dept_id)
                );
                ALTER TABLE dept ADD CONSTRAINT fk_dept_lead FOREIGN KEY (lead_emp_id) REFERENCES emp (emp_id);
                """, DialectType.POSTGRESQL);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setDefaultRows(20);
        RowSink.InMemory sink = new RowSink.InMemory();
        generator.generate(schema, cfg, sink);

        assertThat(sink.rowsFor(TableId.of("public", "dept"))).hasSize(20);
        assertThat(sink.rowsFor(TableId.of("public", "emp"))).hasSize(20);
        assertThat(sink.deferredUpdates()).hasSize(20);
    }

    @Test
    void spelSandboxBlocksUnsafeTypeInvocation() {
        SchemaModel schema = parser.parse("""
                CREATE TABLE t (
                    id INT PRIMARY KEY,
                    evil VARCHAR(100)
                );
                """, DialectType.POSTGRESQL);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setDefaultRows(1);
        TableConfig tc = new TableConfig();
        ColumnRuleConfig bad = new ColumnRuleConfig();
        bad.setType(GeneratorType.COMPUTED);
        bad.setExpression("T(java.lang.Runtime).getRuntime().availableProcessors()");
        tc.getColumns().put("evil", bad);
        cfg.getTables().put("public.t", tc);

        assertThatThrownBy(() -> generator.generate(schema, cfg, new RowSink.InMemory()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Forbidden SpEL construct");
        assertThatThrownBy(() -> SpelExpressionEvaluator.SHARED.evaluate(
                "T(java.lang.Runtime).getRuntime().availableProcessors()", Map.of()))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Forbidden SpEL construct");
    }

    @Test
    void generates100kRowsFastInStreamingMode() throws Exception {
        SchemaModel schema = parser.parse("""
                CREATE TABLE core.customer (
                    cust_id CHAR(9) PRIMARY KEY,
                    status CHAR(3) NOT NULL CHECK (status IN ('ACT', 'PEN', 'CLS')),
                    credit_limit DECIMAL(10, 2) NOT NULL
                );
                CREATE TABLE core.txn (
                    txn_id BIGINT PRIMARY KEY,
                    cust_id CHAR(9) NOT NULL REFERENCES core.customer (cust_id),
                    ref_code VARCHAR(12) NOT NULL,
                    amount DECIMAL(10, 2) NOT NULL
                );
                """, DialectType.DB2_ZOS);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setSeed(99L);

        TableConfig custCfg = new TableConfig();
        custCfg.setRows(20_000);
        ColumnRuleConfig custIdRule = new ColumnRuleConfig();
        custIdRule.setType(GeneratorType.SEQUENCE);
        custIdRule.setStart(100_000_001L);
        custIdRule.setFormat("%09d");
        custCfg.getColumns().put("cust_id", custIdRule);
        cfg.getTables().put("core.customer", custCfg);

        TableConfig txnCfg = new TableConfig();
        txnCfg.setRows(100_000);
        ColumnRuleConfig txnIdRule = new ColumnRuleConfig();
        txnIdRule.setType(GeneratorType.SEQUENCE);
        txnIdRule.setStart(1L);
        txnCfg.getColumns().put("txn_id", txnIdRule);
        ColumnRuleConfig refRule = new ColumnRuleConfig();
        refRule.setType(GeneratorType.PATTERN);
        refRule.setMask("TXN-########");
        txnCfg.getColumns().put("ref_code", refRule);
        cfg.getTables().put("core.txn", txnCfg);

        AtomicLong streamedCount = new AtomicLong();
        QualityReport report = generator.generate(schema, cfg, row -> streamedCount.incrementAndGet());

        assertThat(streamedCount.get()).isEqualTo(120_000L);
        assertThat(report.totalRowsGenerated()).isEqualTo(120_000L);
        assertThat(report.durationMs()).isLessThan(15_000L);
    }

    @Test
    void generatesMultiDataSourceProjectWithCrossDatabaseMapping() throws Exception {
        Path wsDir = Path.of("../examples/enterprise-multi-db");
        ProjectConfig cfg = configLoader.load(wsDir.resolve("sdg-project.yaml"));

        Map<String, SchemaModel> byDs = new LinkedHashMap<>();
        for (DataSourceConfig ds : cfg.getDataSources()) {
            List<Path> paths = ds.getDdlFiles().stream().map(wsDir::resolve).toList();
            byDs.put(ds.getId(), parser.parseFiles(paths, ds.getDialect()));
        }
        SchemaModel unified = SchemaModel.merge(cfg.getDialect(), byDs);

        RowSink.InMemory sink = new RowSink.InMemory();
        QualityReport report = generator.generate(unified, cfg, sink, wsDir, ExistingKeyProvider.EMPTY);

        List<GeneratedRow> members = sink.rowsFor(TableId.of("core-db2", "CORE", "MEMBER"));
        List<GeneratedRow> claims = sink.rowsFor(TableId.of("claims-mssql", "dbo", "Claim"));
        List<GeneratedRow> notes = sink.rowsFor(TableId.of("claims-mssql", "dbo", "ClaimNote"));

        assertThat(members).hasSize(100);
        assertThat(claims.size()).isBetween(100, 300);
        assertThat(notes.size()).isGreaterThanOrEqualTo(claims.size());

        Set<List<Object>> db2MemberKeys = new HashSet<>();
        members.forEach(m -> db2MemberKeys.add(List.of(m.get("TENANT_ID"), m.get("MEMBER_ID"))));

        // Every SQL Server Claim row matches an exact composite key from DB2 z/OS CORE.MEMBER!
        for (GeneratedRow claim : claims) {
            assertThat(db2MemberKeys).contains(List.of(claim.get("TenantId"), claim.get("MemberId")));
            assertThat((String) claim.get("ClaimNumber")).matches("CLM-\\d{4}-[A-Z]{4}");
        }
        assertThat(report.allForeignKeysVerified()).isTrue();
    }

    @Test
    void computesParentAggregateRollupsAndSmartRuleSuggestions() throws Exception {
        SchemaModel schema = parser.parse("""
                CREATE TABLE orders.customers (
                    customer_id BIGSERIAL PRIMARY KEY,
                    customer_code CHAR(10) NOT NULL UNIQUE,
                    first_name VARCHAR(50) NOT NULL,
                    last_name VARCHAR(50) NOT NULL,
                    email VARCHAR(120) NOT NULL UNIQUE,
                    city VARCHAR(60) NOT NULL,
                    state_code CHAR(2) NOT NULL,
                    zip_code CHAR(5) NOT NULL,
                    tier VARCHAR(12) NOT NULL CHECK (tier IN ('BRONZE', 'SILVER', 'GOLD'))
                );
                CREATE TABLE orders.sales_orders (
                    order_id BIGSERIAL PRIMARY KEY,
                    order_number VARCHAR(20) NOT NULL UNIQUE,
                    customer_id BIGINT NOT NULL REFERENCES orders.customers (customer_id),
                    order_date DATE NOT NULL,
                    promised_date DATE NOT NULL,
                    item_count INT NOT NULL,
                    total_amount DECIMAL(12, 2) NOT NULL
                );
                CREATE TABLE orders.order_lines (
                    line_id BIGSERIAL PRIMARY KEY,
                    order_id BIGINT NOT NULL REFERENCES orders.sales_orders (order_id),
                    quantity INT NOT NULL CHECK (quantity BETWEEN 1 AND 10),
                    unit_price DECIMAL(10, 2) NOT NULL CHECK (unit_price BETWEEN 10.00 AND 200.00),
                    line_total DECIMAL(12, 2) NOT NULL
                );
                """, DialectType.POSTGRESQL);

        ProjectConfig base = new ProjectConfig();
        base.setSeed(2026L);
        base.setDefaultRows(10);

        SmartRuleSuggester.SuggestionResult suggested = new SmartRuleSuggester().suggest(schema, base);
        assertThat(suggested.suggestions()).extracting(SmartRuleSuggester.RuleSuggestion::category)
                .contains("Correlated Group", "Code Set", "Relative Date", "Computed Formula", "Parent Rollup", "Pattern", "Cardinality");

        // Also add a COUNT rollup on item_count and run full generation
        ProjectConfig cfg = suggested.suggestedConfig();
        cfg.findTableConfig(TableId.of("orders", "sales_orders")).orElseThrow()
                .getRollups().add(new TableConfig.RollupRuleConfig("item_count", "orders.order_lines", null, "COUNT"));

        RowSink.InMemory sink = new RowSink.InMemory();
        generator.generate(schema, cfg, sink);

        // Compute expected SUM(line_total) and COUNT(*) per order_id from generated child lines
        Map<Object, BigDecimal> expectedSum = new HashMap<>();
        Map<Object, Integer> expectedCount = new HashMap<>();
        for (GeneratedRow line : sink.rowsFor(TableId.of("orders", "order_lines"))) {
            Object oid = line.get("order_id");
            BigDecimal lt = (BigDecimal) line.get("line_total");
            expectedSum.merge(oid, lt, BigDecimal::add);
            expectedCount.merge(oid, 1, Integer::sum);
        }

        // Verify every deferred rollup update on sales_orders matches exact child totals & counts
        List<RowSink.InMemory.DeferredUpdateRecord> orderUpdates = sink.deferredUpdates().stream()
                .filter(u -> u.tableId().equals(TableId.of("orders", "sales_orders")))
                .toList();
        assertThat(orderUpdates).hasSize(sink.rowsFor(TableId.of("orders", "sales_orders")).size());
        for (RowSink.InMemory.DeferredUpdateRecord upd : orderUpdates) {
            Object oid = upd.pkValues().get("order_id");
            assertThat((BigDecimal) upd.fkUpdates().get("total_amount"))
                    .isEqualByComparingTo(expectedSum.getOrDefault(oid, BigDecimal.ZERO));
            assertThat((Integer) upd.fkUpdates().get("item_count"))
                    .isEqualTo(expectedCount.getOrDefault(oid, 0));
        }
    }

    @Test
    void supportsZipfSkewEnterpriseDomainGeneratorsLocaleAndQualityAssertions() throws Exception {
        SchemaModel schema = parser.parse("""
                CREATE TABLE fin.accounts (
                    acct_id INT PRIMARY KEY,
                    card_no VARCHAR(16) NOT NULL,
                    routing_no CHAR(9) NOT NULL,
                    test_ssn CHAR(11) NOT NULL
                );
                CREATE TABLE fin.payments (
                    pay_id INT PRIMARY KEY,
                    acct_id INT NOT NULL REFERENCES fin.accounts (acct_id)
                );
                """, DialectType.POSTGRESQL);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setLocale("en-GB");
        cfg.setSeed(9001L);

        TableConfig acctCfg = new TableConfig();
        acctCfg.setRows(20);
        ColumnRuleConfig cardRule = new ColumnRuleConfig();
        cardRule.setType(GeneratorType.FAKER);
        cardRule.setProvider("finance.luhnCard");
        acctCfg.getColumns().put("card_no", cardRule);

        ColumnRuleConfig routingRule = new ColumnRuleConfig();
        routingRule.setType(GeneratorType.FAKER);
        routingRule.setProvider("finance.routingNumber");
        acctCfg.getColumns().put("routing_no", routingRule);

        ColumnRuleConfig ssnRule = new ColumnRuleConfig();
        ssnRule.setType(GeneratorType.FAKER);
        ssnRule.setProvider("id.testSsn");
        acctCfg.getColumns().put("test_ssn", ssnRule);
        cfg.getTables().put("fin.accounts", acctCfg);

        TableConfig payCfg = new TableConfig();
        payCfg.setRows(400);
        payCfg.setFkDistribution("ZIPF");
        cfg.getTables().put("fin.payments", payCfg);

        ProjectConfig.AssertionConfig passAssert = new ProjectConfig.AssertionConfig();
        passAssert.setName("At least 400 payments");
        passAssert.setTable("fin.payments");
        passAssert.setMinRows(400L);
        ProjectConfig.AssertionConfig failAssert = new ProjectConfig.AssertionConfig();
        failAssert.setName("Impossible 1000 accounts");
        failAssert.setTable("fin.accounts");
        failAssert.setMinRows(1000L);
        cfg.setAssertions(List.of(passAssert, failAssert));

        RowSink.InMemory sink = new RowSink.InMemory();
        QualityReport report = generator.generate(schema, cfg, sink);

        // Verify Luhn-valid cards, ABA routing numbers, and reserved 9xx test SSNs
        for (GeneratedRow a : sink.rowsFor(TableId.of("fin", "accounts"))) {
            String card = (String) a.get("card_no");
            assertThat(card).matches("4242\\d{12}");
            int luhnSum = 0;
            for (int i = 0; i < 16; i++) {
                int d = card.charAt(15 - i) - '0';
                if (i % 2 == 1) { d *= 2; if (d > 9) d -= 9; }
                luhnSum += d;
            }
            assertThat(luhnSum % 10).isZero();
            assertThat((String) a.get("routing_no")).matches("\\d{9}");
            assertThat((String) a.get("test_ssn")).matches("9\\d{2}-\\d{2}-\\d{4}");
        }

        // Verify Zipf skew concentrates payments heavily onto top 20% of accounts (4 of 20 accounts)
        Map<Object, Long> countsByAcct = new HashMap<>();
        for (GeneratedRow p : sink.rowsFor(TableId.of("fin", "payments"))) {
            countsByAcct.merge(p.get("acct_id"), 1L, Long::sum);
        }
        long top4Count = countsByAcct.values().stream()
                .sorted(Comparator.reverseOrder())
                .limit(4)
                .mapToLong(Long::longValue)
                .sum();
        assertThat(top4Count).isGreaterThan(160L); // well above uniform 80

        // Verify quality assertions evaluation
        assertThat(report.assertions()).hasSize(2);
        assertThat(report.assertions().get(0).passed()).isTrue();
        assertThat(report.assertions().get(1).passed()).isFalse();
        assertThat(report.allAssertionsPassed()).isFalse();
    }
}
