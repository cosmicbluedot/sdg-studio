package dev.sdg.core.generator;

import dev.sdg.core.config.*;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableId;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class StatisticalEngineAndConflictsTest {

    private final DdlSchemaParser parser = new DdlSchemaParser();
    private final ProjectConfigLoader loader = new ProjectConfigLoader();
    private final SyntheticDataGenerator generator = new SyntheticDataGenerator();

    private static final String LENDING_DDL = """
            CREATE TABLE customers (
                customer_id   BIGINT PRIMARY KEY,
                annual_income DECIMAL(12, 2)
            );
            CREATE TABLE products (
                product_id BIGINT PRIMARY KEY,
                unit_price DECIMAL(10, 2) NOT NULL
            );
            CREATE TABLE loans (
                loan_id       BIGINT PRIMARY KEY,
                customer_id   BIGINT NOT NULL REFERENCES customers(customer_id),
                product_id    BIGINT NOT NULL REFERENCES products(product_id),
                credit_score  INTEGER NOT NULL CHECK (credit_score BETWEEN 300 AND 850),
                interest_rate DECIMAL(5, 2) NOT NULL,
                loan_amount   DECIMAL(12, 2) NOT NULL
            );
            CREATE TABLE loan_splits (
                split_id    BIGINT PRIMARY KEY,
                loan_id     BIGINT NOT NULL REFERENCES loans(loan_id),
                share_amt   DECIMAL(12, 2) NOT NULL
            );
            """;

    @Test
    void crossTableAndSameTableMultiCurveCopulaPreservesCorrelationsAndFidelity() throws Exception {
        SchemaModel schema = parser.parse(LENDING_DDL, DialectType.POSTGRESQL);
        String yaml = """
                name: lending-stats
                dialect: POSTGRESQL
                seed: 2026
                tables:
                  customers:
                    rows: 400
                    columns:
                      customer_id: { type: SEQUENCE, start: 1 }
                      annual_income:
                        type: RANGE
                        min: 20000
                        max: 500000
                        distribution: LOG_NORMAL
                        median: 75000
                        p90: 190000
                        nullRate: 0.25
                  products:
                    rows: 100
                    columns:
                      product_id: { type: SEQUENCE, start: 1 }
                      unit_price:
                        type: RANGE
                        min: 500
                        max: 50000
                        distribution: LOG_NORMAL
                        median: 4000
                        p90: 18000
                  loans:
                    rows: 1200
                    parentTable: customers
                    columns:
                      loan_id: { type: SEQUENCE, start: 1 }
                      credit_score:
                        type: RANGE
                        min: 300
                        max: 850
                        distribution: NORMAL
                        median: 690
                        stdDev: 75
                      interest_rate:
                        type: RANGE
                        min: 3.0
                        max: 25.0
                        distribution: LOG_NORMAL
                        median: 8.5
                        p90: 16.0
                      loan_amount:
                        type: RANGE
                        min: 1000
                        max: 250000
                        distribution: LOG_NORMAL
                        median: 18000
                        p90: 85000
                    linkedColumns:
                      - name: underwriting-joint
                        columns: [credit_score, interest_rate, loan_amount]
                        parentColumns: [parent.annual_income, fk.product_id.unit_price]
                        correlations:
                          - { columnA: credit_score, columnB: interest_rate, r: -0.80 }
                          - { columnA: parent.annual_income, columnB: loan_amount, r: 0.72 }
                          - { columnA: fk.product_id.unit_price, columnB: loan_amount, r: 0.40 }
                  loan_splits:
                    minPerParent: 2
                    maxPerParent: 4
                    parentTable: loans
                    columns:
                      split_id: { type: SEQUENCE, start: 1 }
                      share_amt:
                        type: RANGE
                        min: 1
                        max: 1000
                        distribution: LOG_NORMAL
                        median: 10
                        p90: 400
                    siblingSplits:
                      - name: exact-loan-split
                        column: share_amt
                        mode: PARTITION
                        targetTotalExpression: "#parent['loan_amount']"
                        scale: 2
                """;

        ProjectConfig cfg = loader.parseYaml(yaml);
        // Should have 0 blocking ERRORs (only 1 advisory WARNING for curve + Exact Total Split on share_amt)
        assertTrue(loader.validate(schema, cfg).isEmpty(), () -> "Unexpected errors: " + loader.validate(schema, cfg));

        RowSink.InMemory sink = new RowSink.InMemory();
        QualityReport report = generator.generate(schema, cfg, sink);

        assertNotNull(report.statisticalFidelity());
        assertNotNull(report.statisticalFidelity().overallScorePct());
        assertTrue(report.statisticalFidelity().overallScorePct() >= 85.0,
                "Expected high fidelity, got " + report.statisticalFidelity());

        // Check Markdown report includes Statistical Fidelity section
        assertTrue(report.toMarkdown().contains("## Statistical Fidelity"));

        // Verify exact penny-accurate sibling splits on loan_splits
        TableId loansId = schema.findTable("loans").orElseThrow().id();
        TableId splitsId = schema.findTable("loan_splits").orElseThrow().id();
        List<GeneratedRow> loanRows = sink.rowsFor(loansId);
        List<GeneratedRow> splitRows = sink.rowsFor(splitsId);
        assertEquals(1200, loanRows.size());
        assertFalse(splitRows.isEmpty());

        Map<Object, BigDecimal> loanTotals = new HashMap<>();
        for (GeneratedRow row : loanRows) {
            loanTotals.put(row.get("loan_id"), (BigDecimal) row.get("loan_amount"));
        }
        Map<Object, BigDecimal> splitSums = new HashMap<>();
        for (GeneratedRow row : splitRows) {
            splitSums.merge(row.get("loan_id"), (BigDecimal) row.get("share_amt"), BigDecimal::add);
        }
        assertEquals(loanTotals.size(), splitSums.size());
        for (var e : splitSums.entrySet()) {
            assertEquals(0, loanTotals.get(e.getKey()).compareTo(e.getValue()),
                    "Split mismatch for loan " + e.getKey());
        }

        // Verify empirical correlations on generated rows (even with 25% NULL customer incomes!)
        var corrByPair = new HashMap<String, Double>();
        for (var cf : report.statisticalFidelity().correlations()) {
            corrByPair.put(cf.columnA() + "::" + cf.columnB(), cf.observedR());
            assertEquals("PASS", cf.status(), "Correlation failed: " + cf);
        }
        assertTrue(corrByPair.get("credit_score::interest_rate") < -0.68);
        assertTrue(corrByPair.get("parent.annual_income::loan_amount") > 0.58);
        assertTrue(corrByPair.get("fk.product_id.unit_price::loan_amount") > 0.25);

        // Verify deterministic reproducibility
        RowSink.InMemory sink2 = new RowSink.InMemory();
        QualityReport report2 = generator.generate(schema, cfg, sink2);
        assertEquals(report.statisticalFidelity().overallScorePct(), report2.statisticalFidelity().overallScorePct());
        assertEquals(
                loanRows.get(42).values(),
                sink2.rowsFor(loansId).get(42).values()
        );
    }

    @Test
    void withinParentConsistencyClustersSiblingsTogether() throws Exception {
        SchemaModel schema = parser.parse("""
                CREATE TABLE customers (id BIGINT PRIMARY KEY);
                CREATE TABLE orders (
                    id BIGINT PRIMARY KEY,
                    customer_id BIGINT NOT NULL REFERENCES customers(id),
                    amount DECIMAL(10, 2) NOT NULL
                );
                """, DialectType.POSTGRESQL);

        ProjectConfig cfg = loader.parseYaml("""
                name: icc-test
                dialect: POSTGRESQL
                seed: 77
                tables:
                  customers:
                    rows: 100
                    columns:
                      id: { type: SEQUENCE, start: 1 }
                  orders:
                    parentTable: customers
                    minPerParent: 10
                    maxPerParent: 10
                    columns:
                      id: { type: SEQUENCE, start: 1 }
                      amount: { type: RANGE, min: 10, max: 1000, distribution: NORMAL, median: 500, stdDev: 150 }
                    linkedColumns:
                      - name: customer-habit
                        columns: [amount]
                        withinParentConsistency: 0.85
                """);

        RowSink.InMemory sink = new RowSink.InMemory();
        generator.generate(schema, cfg, sink);

        Map<Object, List<Double>> byCust = new HashMap<>();
        List<GeneratedRow> orderRows = sink.rowsFor(schema.findTable("orders").orElseThrow().id());
        assertEquals(1000, orderRows.size());
        for (GeneratedRow r : orderRows) {
            byCust.computeIfAbsent(r.get("customer_id"), _ -> new ArrayList<>())
                    .add(((Number) r.get("amount")).doubleValue());
        }
        double withinVarSum = 0;
        List<Double> means = new ArrayList<>();
        for (List<Double> vals : byCust.values()) {
            double m = vals.stream().mapToDouble(Double::doubleValue).average().orElse(0);
            means.add(m);
            double v = vals.stream().mapToDouble(x -> (x - m) * (x - m)).average().orElse(0);
            withinVarSum += v;
        }
        double avgWithinVar = withinVarSum / byCust.size();
        double grandMean = means.stream().mapToDouble(Double::doubleValue).average().orElse(0);
        double betweenVar = means.stream().mapToDouble(m -> (m - grandMean) * (m - grandMean)).average().orElse(0);
        assertTrue(betweenVar > avgWithinVar * 2.5,
                "High sibling consistency should make between-parent variance >> within-parent variance: "
                        + betweenVar + " vs " + avgWithinVar);
    }

    @Test
    void conflictAnalyzerDetectsAndQuickFixesResolveAllSupportedConflicts() {
        SchemaModel schema = parser.parse("""
                CREATE TABLE t (
                    id BIGINT PRIMARY KEY,
                    code INT UNIQUE NOT NULL,
                    score INT NOT NULL CHECK (score BETWEEN 300 AND 850),
                    a DECIMAL(10,2) NOT NULL,
                    b DECIMAL(10,2) NOT NULL,
                    c DECIMAL(10,2) NOT NULL,
                    emp DECIMAL(10,2) NOT NULL,
                    tier VARCHAR(16),
                    flag VARCHAR(16),
                    dt DATE NOT NULL
                );
                CREATE TABLE p (pid BIGINT PRIMARY KEY, tier VARCHAR(16));
                CREATE TABLE ch (
                    cid BIGINT PRIMARY KEY,
                    pid BIGINT NOT NULL REFERENCES p(pid),
                    pct DECIMAL(5,2) NOT NULL,
                    st VARCHAR(16)
                );
                """, DialectType.POSTGRESQL);

        ProjectConfig cfg = loader.parseYaml("""
                name: conflict-suite
                dialect: POSTGRESQL
                tables:
                  t:
                    rows: 100
                    columns:
                      id: { type: SEQUENCE, start: 1 }
                      code: { type: RANGE, min: 1, max: 1000, zeroRate: 0.2, nullRate: 0.1 }
                      score: { type: RANGE, min: 900, max: 1000, distribution: NORMAL }
                      a: { type: RANGE, min: 0, max: 100, distribution: NORMAL }
                      b: { type: RANGE, min: 0, max: 100, distribution: NORMAL }
                      c: { type: RANGE, min: 0, max: 100, distribution: NORMAL }
                      emp:
                        type: RANGE
                        min: 0
                        max: 100
                        distribution: EMPIRICAL
                        quantiles:
                          - { p: 0.8, value: 80 }
                          - { p: 0.2, value: 20 }
                          - { p: 0.5, value: 90 }
                      flag:
                        type: CONDITIONAL
                        cases:
                          - { when: "#row['tier'] == 'A'", thenRule: { type: CONSTANT, constantValue: "X" } }
                          - { when: "#row['tier'] == 'A'", thenRule: { type: CONSTANT, constantValue: "Y" } }
                        elseRule: { type: CONSTANT, constantValue: "Z" }
                      dt: { type: RANGE, startDate: "2026-06-06", endDate: "2026-06-07", businessDaysOnly: true }
                    linkedColumns:
                      - name: g1
                        columns: [a, b, c]
                        correlations:
                          - { columnA: a, columnB: b, r: 0.95 }
                          - { columnA: b, columnB: c, r: 0.95 }
                          - { columnA: a, columnB: c, r: -0.95 }
                      - name: g2
                        columns: [b, c]
                        correlations:
                          - { columnA: b, columnB: c, r: 0.5 }
                  p:
                    rows: 10
                  ch:
                    parentTable: p
                    maxPerParent: 5
                    parentCardinalityRules:
                      - { name: r1, when: "#parent['tier'] == 'A'", minPerParent: 1, maxPerParent: 2 }
                      - { name: r2, when: "#parent['tier'] == 'A'", minPerParent: 3, maxPerParent: 5 }
                    siblingSplits:
                      - { name: bad-split, column: pct, mode: PARTITION, targetTotal: 100, minShare: 30 }
                """);

        List<ValidationIssue> issues = loader.validateDetailed(schema, cfg);
        Set<String> codes = new HashSet<>();
        for (ValidationIssue vi : issues) codes.add(vi.code());

        assertTrue(codes.contains("NULL_RATE_ON_NOT_NULL"));
        assertTrue(codes.contains("ZERO_RATE_ON_UNIQUE"));
        assertTrue(codes.contains("RANGE_DISJOINT_FROM_CHECK"));
        assertTrue(codes.contains("EMPIRICAL_UNSORTED_QUANTILES"));
        assertTrue(codes.contains("LINKED_MATRIX_NOT_PSD"));
        assertTrue(codes.contains("LINKED_COL_DUPLICATE_GROUP"));
        assertTrue(codes.contains("DUPLICATE_CONDITIONAL_BRANCH"));
        assertTrue(codes.contains("DUPLICATE_CARDINALITY_CONDITION"));
        assertTrue(codes.contains("IMPOSSIBLE_SIBLING_SPLIT"));
        assertTrue(codes.contains("BUSINESS_DAYS_WEEKEND_ONLY"));

        // Iteratively apply every available QuickFix and verify all fixable issues vanish!
        ProjectConfig current = cfg;
        for (int step = 0; step < 15; step++) {
            Optional<ValidationIssue.QuickFix> nextFix = loader.validateDetailed(schema, current).stream()
                    .map(ValidationIssue::quickFix)
                    .filter(Objects::nonNull)
                    .findFirst();
            if (nextFix.isEmpty()) break;
            current = RuleConflictFixer.applyFix(schema, current, nextFix.get());
        }
        Set<String> remaining = new HashSet<>();
        for (ValidationIssue vi : loader.validateDetailed(schema, current)) remaining.add(vi.code());
        assertFalse(remaining.contains("NULL_RATE_ON_NOT_NULL"));
        assertFalse(remaining.contains("ZERO_RATE_ON_UNIQUE"));
        assertFalse(remaining.contains("RANGE_DISJOINT_FROM_CHECK"));
        assertFalse(remaining.contains("EMPIRICAL_UNSORTED_QUANTILES"));
        assertFalse(remaining.contains("LINKED_MATRIX_NOT_PSD"));
        assertFalse(remaining.contains("LINKED_COL_DUPLICATE_GROUP"));
        assertFalse(remaining.contains("DUPLICATE_CONDITIONAL_BRANCH"));
        assertFalse(remaining.contains("DUPLICATE_CARDINALITY_CONDITION"));
        // Business-decision errors remain blocked cleanly
        assertTrue(remaining.contains("IMPOSSIBLE_SIBLING_SPLIT"));
        assertTrue(remaining.contains("BUSINESS_DAYS_WEEKEND_ONLY"));
    }

    @Test
    void lifecycleAndStateMachineConflictIsBlockedAndAutoRepairDowngradesWarning() {
        SchemaModel schema = parser.parse("""
                CREATE TABLE p (id BIGINT PRIMARY KEY);
                CREATE TABLE ev (
                    id BIGINT PRIMARY KEY,
                    pid BIGINT NOT NULL REFERENCES p(pid),
                    st VARCHAR(16),
                    a INT, b INT, c INT
                );
                """.replace("p(pid)", "p(id)"), DialectType.POSTGRESQL);

        ProjectConfig cfg = loader.parseYaml("""
                name: lc-sm-conflict
                dialect: POSTGRESQL
                tables:
                  p: { rows: 5 }
                  ev:
                    lifecycleChain:
                      steps: [{ name: s1, minCount: 1, maxCount: 1 }]
                    stateMachine:
                      stateColumn: st
                      initialState: NEW
                      states: [{ name: NEW, terminal: true }]
                    linkedColumns:
                      - name: auto-repaired
                        columns: [a, b, c]
                        autoRepairMatrix: true
                        correlations:
                          - { columnA: a, columnB: b, r: 0.95 }
                          - { columnA: b, columnB: c, r: 0.95 }
                          - { columnA: a, columnB: c, r: -0.95 }
                """);

        List<ValidationIssue> issues = loader.validateDetailed(schema, cfg);
        assertTrue(issues.stream().anyMatch(i -> "CONFLICT_LIFECYCLE_AND_STATE_MACHINE".equals(i.code())
                && i.severity() == ValidationIssue.Severity.ERROR));
        assertTrue(issues.stream().anyMatch(i -> "LINKED_MATRIX_AUTO_REPAIRED".equals(i.code())
                && i.severity() == ValidationIssue.Severity.WARNING));
    }

    @Test
    void allBundledExampleProjectsValidateCleanlyWithZeroErrors() throws Exception {
        Path examplesDir = Path.of("../examples").toAbsolutePath().normalize();
        if (!Files.isDirectory(examplesDir)) return;
        try (var dirs = Files.list(examplesDir)) {
            for (Path dir : dirs.filter(Files::isDirectory).toList()) {
                Path yamlPath = dir.resolve("sdg-project.yaml");
                if (!Files.isRegularFile(yamlPath)) continue;
                ProjectConfig cfg = loader.load(yamlPath);
                List<Path> ddls = new ArrayList<>();
                for (String f : cfg.getDdlFiles()) ddls.add(dir.resolve(f));
                for (DataSourceConfig ds : cfg.getDataSources()) {
                    for (String f : ds.getDdlFiles()) {
                        Path p = dir.resolve(f);
                        if (Files.isRegularFile(p) && !ddls.contains(p)) ddls.add(p);
                    }
                }
                if (ddls.isEmpty()) continue;
                SchemaModel schema = parser.parseFiles(ddls, cfg.getDialect());
                List<String> errors = loader.validate(schema, cfg);
                // Multi-datasource projects may prefix table names; only assert single-source examples here
                if (cfg.getDataSources().size() <= 1) {
                    assertTrue(errors.isEmpty(), () -> "Example " + dir.getFileName() + " has validation errors: " + errors);
                }
            }
        }
    }
}
