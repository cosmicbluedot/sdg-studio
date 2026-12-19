package dev.sdg.core.generator;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.config.RuleConflictAnalyzer;
import dev.sdg.core.config.ValidationIssue;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableId;
import dev.sdg.core.stats.StatisticalFidelityMonitor;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class StatisticalEngineIntegrationTest {

    private final DdlSchemaParser parser = new DdlSchemaParser();
    private final ProjectConfigLoader loader = new ProjectConfigLoader();
    private final SyntheticDataGenerator generator = new SyntheticDataGenerator();

    private static final String DDL = """
            CREATE TABLE orgs (
                org_id      BIGINT PRIMARY KEY,
                country     VARCHAR(8) NOT NULL,
                plan_tier   VARCHAR(16) NOT NULL,
                signup_date DATE NOT NULL,
                open_bal    DECIMAL(12, 2) NOT NULL
            );
            CREATE TABLE orders (
                order_id        BIGINT PRIMARY KEY,
                org_id          BIGINT NOT NULL REFERENCES orgs(org_id),
                status          VARCHAR(16) NOT NULL,
                billing_cycle   VARCHAR(16) NOT NULL,
                invoice_terms   VARCHAR(16) NOT NULL,
                ordered_at      DATE NOT NULL,
                shipped_at      DATE,
                carrier         VARCHAR(24),
                tracking_no     VARCHAR(32),
                note_a          VARCHAR(24),
                note_b          VARCHAR(24),
                promo_code      VARCHAR(16)
            );
            CREATE TABLE balances (
                snap_id     BIGINT PRIMARY KEY,
                org_id      BIGINT NOT NULL REFERENCES orgs(org_id),
                snap_seq    INTEGER NOT NULL,
                balance     DECIMAL(12, 2) NOT NULL,
                guard_flag  VARCHAR(8) NOT NULL
            );
            CREATE TABLE lifecycle_events (
                evt_id      BIGINT PRIMARY KEY,
                org_id      BIGINT NOT NULL REFERENCES orgs(org_id),
                evt_seq     INTEGER NOT NULL,
                evt_type    VARCHAR(16) NOT NULL,
                evt_date    DATE NOT NULL
            );
            CREATE TABLE sm_events (
                evt_id      BIGINT PRIMARY KEY,
                org_id      BIGINT NOT NULL REFERENCES orgs(org_id),
                evt_seq     INTEGER NOT NULL,
                state       VARCHAR(16) NOT NULL,
                evt_date    DATE NOT NULL
            );
            """;

    @Test
    void curvedLagsCardinalityNullGroupsDriftCptAndFidelityEndToEnd() throws Exception {
        SchemaModel schema = parser.parse(DDL, DialectType.POSTGRESQL);
        String yaml = """
                name: phase15-e2e
                dialect: POSTGRESQL
                seed: 20261218
                referenceDate: "2026-06-01"
                tables:
                  orgs:
                    rows: 120
                    columns:
                      org_id: { type: SEQUENCE, start: 1 }
                      country:
                        type: CODE_SET
                        values:
                          - { value: US, weight: 70 }
                          - { value: DE, weight: 30 }
                      plan_tier:
                        type: CODE_SET
                        values:
                          - { value: ENT, weight: 50 }
                          - { value: SOLO, weight: 50 }
                      signup_date:
                        type: RANGE
                        startDate: "2025-01-01"
                        endDate: "2025-12-31"
                        distribution: SEASONAL
                        seasonalPattern: { preset: Q4_RETAIL }
                      open_bal: { type: RANGE, min: 1000, max: 1000, distribution: UNIFORM }
                  orders:
                    parentTable: orgs
                    minPerParent: 0
                    maxPerParent: 20
                    cardinalityDistribution: POISSON
                    cardinalityMean: 3.0
                    columns:
                      order_id: { type: SEQUENCE, start: 1 }
                      status:
                        type: CODE_SET
                        values:
                          - { value: PENDING, weight: 40 }
                          - { value: SHIPPED, weight: 60 }
                      ordered_at: { type: RANGE, startDate: "2025-06-01", endDate: "2026-05-01" }
                      shipped_at:
                        type: RELATIVE_DATE
                        afterColumn: ordered_at
                        minDays: 0
                        maxDays: 30
                        distribution: EXPONENTIAL
                        median: 2
                      carrier: { type: STRING, minLength: 3, maxLength: 6, nullRate: 0.5 }
                      tracking_no: { type: STRING, minLength: 8, maxLength: 10, nullRate: 0.5 }
                      note_a: { type: STRING, minLength: 3, maxLength: 6 }
                      note_b: { type: STRING, minLength: 3, maxLength: 6 }
                    nullGroups:
                      - name: pending-unshipped
                        columns: [shipped_at, carrier, tracking_no]
                        when: "#row['status'] == 'PENDING'"
                        inverseWhenFalse: true
                      - name: optional-notes
                        columns: [note_a, note_b]
                        nullRate: 0.4
                    categoricalDependencies:
                      # Chained CPT declared intentionally out of order: invoice_terms depends on billing_cycle!
                      - name: cycle-to-terms
                        givenColumns: [billing_cycle]
                        targetColumn: invoice_terms
                        distributions:
                          ANNUAL: [{ value: NET30, weight: 100 }]
                          MONTHLY: [{ value: DUE_NOW, weight: 100 }]
                      - name: parent-to-cycle
                        givenColumns: [parent.country, parent.plan_tier]
                        targetColumn: billing_cycle
                        distributions:
                          "US|ENT": [{ value: ANNUAL, weight: 100 }]
                          "*": [{ value: MONTHLY, weight: 100 }]
                  balances:
                    parentTable: orgs
                    minPerParent: 8
                    maxPerParent: 8
                    columns:
                      snap_id: { type: SEQUENCE, start: 1 }
                      snap_seq: { type: SEQUENCE, start: 1 }
                      balance: { type: RANGE, min: 0, max: 5000 }
                      guard_flag:
                        type: CODE_SET
                        values:
                          - { value: OK, weight: 50 }
                          - { value: RETRY, weight: 50 }
                    rowInvariants:
                      - name: force-retries
                        expression: "#row['guard_flag'] == 'OK'"
                        maxRetries: 40
                    timeSeriesDrifts:
                      - name: steady-growth
                        column: balance
                        autocorrelation: 1.0
                        driftPerStep: 100.0
                        shockStdDev: 0.0001
                        initialExpression: "#parent['open_bal']"
                  lifecycle_events:
                    parentTable: orgs
                    lifecycleChain:
                      sequenceColumn: evt_seq
                      dateColumn: evt_date
                      anchorDateExpression: "#parent['signup_date']"
                      steps:
                        - name: created
                          minCount: 1
                          maxCount: 1
                          dayGapMin: 0
                          dayGapMax: 0
                          columnOverrides: { evt_type: { type: CONSTANT, constantValue: CREATED } }
                        - name: activated
                          minCount: 1
                          maxCount: 1
                          dayGapMin: 0
                          dayGapMax: 60
                          dayGapDistribution: EXPONENTIAL
                          dayGapMedian: 3
                          columnOverrides: { evt_type: { type: CONSTANT, constantValue: ACTIVATED } }
                    columns:
                      evt_id: { type: SEQUENCE, start: 1 }
                  sm_events:
                    parentTable: orgs
                    stateMachine:
                      stateColumn: state
                      sequenceColumn: evt_seq
                      dateColumn: evt_date
                      anchorDateExpression: "#parent['signup_date']"
                      initialState: OPEN
                      maxTransitions: 2
                      states:
                        - name: OPEN
                          dayGapMin: 0
                          dayGapMax: 0
                          transitions: [{ to: CLOSED, weight: 100 }]
                        - name: CLOSED
                          terminal: true
                          dayGapMin: 0
                          dayGapMax: 60
                          dayGapDistribution: EXPONENTIAL
                          dayGapMedian: 3
                    columns:
                      evt_id: { type: SEQUENCE, start: 1 }
                """;

        ProjectConfig cfg = loader.parseYaml(yaml);
        assertTrue(loader.validate(schema, cfg).isEmpty(), () -> "Unexpected errors: " + loader.validate(schema, cfg));

        RowSink.InMemory sink = new RowSink.InMemory();
        QualityReport report = generator.generate(schema, cfg, sink);

        TableId orgsId = schema.findTable("orgs").orElseThrow().id();
        TableId ordersId = schema.findTable("orders").orElseThrow().id();
        TableId balancesId = schema.findTable("balances").orElseThrow().id();
        TableId lcId = schema.findTable("lifecycle_events").orElseThrow().id();
        TableId smId = schema.findTable("sm_events").orElseThrow().id();

        List<GeneratedRow> orgs = sink.rowsFor(orgsId);
        List<GeneratedRow> orders = sink.rowsFor(ordersId);
        List<GeneratedRow> balances = sink.rowsFor(balancesId);
        assertEquals(120, orgs.size());
        assertFalse(orders.isEmpty());
        // Poisson(3.0) on [0, 20] -> average per parent ≈ 3.0 (far below Uniform midpoint 10.0)
        double avgOrders = (double) orders.size() / orgs.size();
        assertTrue(avgOrders >= 2.0 && avgOrders <= 4.5, "Expected Poisson mean ~3.0, got " + avgOrders);

        Map<Object, String> orgKeyById = new HashMap<>();
        for (GeneratedRow o : orgs) {
            orgKeyById.put(o.get("org_id"), o.get("country") + "|" + o.get("plan_tier"));
        }

        // Verify conditional & unconditional nullGroups, chained CPT (with parent.*), and curved RELATIVE_DATE
        int uncondNullCount = 0;
        List<Long> shipLags = new ArrayList<>();
        for (GeneratedRow ord : orders) {
            String status = (String) ord.get("status");
            boolean sNull = ord.get("shipped_at") == null;
            boolean cNull = ord.get("carrier") == null;
            boolean tNull = ord.get("tracking_no") == null;
            if ("PENDING".equals(status)) {
                assertTrue(sNull && cNull && tNull, "PENDING must have all 3 shipping cols NULL");
            } else {
                assertFalse(sNull || cNull || tNull, "SHIPPED must have all 3 shipping cols populated");
                long lag = ChronoUnit.DAYS.between((LocalDate) ord.get("ordered_at"), (LocalDate) ord.get("shipped_at"));
                assertTrue(lag >= 0 && lag <= 30);
                shipLags.add(lag);
            }
            boolean aNull = ord.get("note_a") == null;
            boolean bNull = ord.get("note_b") == null;
            assertEquals(aNull, bNull, "Unconditional nullGroup notes must match nullability");
            if (aNull) uncondNullCount++;

            String orgKey = orgKeyById.get(ord.get("org_id"));
            String cycle = (String) ord.get("billing_cycle");
            String terms = (String) ord.get("invoice_terms");
            if ("US|ENT".equals(orgKey)) {
                assertEquals("ANNUAL", cycle);
                assertEquals("NET30", terms);
            } else {
                assertEquals("MONTHLY", cycle);
                assertEquals("DUE_NOW", terms);
            }
        }
        double noteNullFrac = (double) uncondNullCount / orders.size();
        assertTrue(noteNullFrac > 0.25 && noteNullFrac < 0.55, "Expected ~40% blank notes, got " + noteNullFrac);
        Collections.sort(shipLags);
        long medianShipLag = shipLags.get(shipLags.size() / 2);
        assertTrue(medianShipLag <= 6, "Expected exponential median lag <= 6d, got " + medianShipLag);

        // Verify retry-safe Time-Series Drift: despite ~50% retries on guard_flag, every org climbs exact 1000, 1100, ..., 1700!
        Map<Object, List<BigDecimal>> balByOrg = new LinkedHashMap<>();
        for (GeneratedRow b : balances) {
            assertEquals("OK", b.get("guard_flag"));
            balByOrg.computeIfAbsent(b.get("org_id"), _ -> new ArrayList<>()).add((BigDecimal) b.get("balance"));
        }
        assertEquals(120, balByOrg.size());
        for (List<BigDecimal> series : balByOrg.values()) {
            assertEquals(8, series.size());
            for (int i = 0; i < 8; i++) {
                double expected = 1000.0 + i * 100.0;
                assertEquals(expected, series.get(i).doubleValue(), 0.05,
                        "Retry attempts must not advance drift state at step " + i);
            }
        }

        // Verify curved lifecycle & state-machine day gaps (median far below uniform 30d)
        assertTrue(medianGapByParent(sink.rowsFor(lcId)) <= 8);
        assertTrue(medianGapByParent(sink.rowsFor(smId)) <= 8);

        // Verify Categorical & Seasonal fidelity appear and pass, plus Markdown rendering
        StatisticalFidelityMonitor.FidelitySummary fid = report.statisticalFidelity();
        assertNotNull(fid);
        assertTrue(fid.categoricals().stream().anyMatch(c -> c.column().equalsIgnoreCase("country") && "PASS".equals(c.status())),
                "Expected PASS categorical fidelity for orgs.country, got " + fid.categoricals());
        assertTrue(fid.seasonals().stream().anyMatch(s -> s.column().equalsIgnoreCase("signup_date") && "PASS".equals(s.status())),
                "Expected PASS seasonal fidelity for orgs.signup_date, got " + fid.seasonals());
        // Chained CPT target columns must NOT be falsely checked as flat CODE_SETs
        assertTrue(fid.categoricals().stream().noneMatch(c -> c.column().equalsIgnoreCase("billing_cycle")));
        String md = report.toMarkdown();
        assertTrue(md.contains("orgs.country"));
        assertTrue(md.contains("orgs.signup_date"));
        assertTrue(md.contains("### Business Rule Fidelity & Summary"));

        // Verify unified RuleFidelity entries across all Phase 1.5 probabilistic & informational rules
        var rules = fid.rules();
        assertEquals(2, rules.stream().filter(r -> "NULL_GROUP".equals(r.ruleType()) && "PASS".equals(r.status())).count(),
                () -> "Expected 2 PASS NULL_GROUP entries, got " + rules);
        assertEquals(1, rules.stream().filter(r -> "TIME_SERIES".equals(r.ruleType()) && "PASS".equals(r.status())).count(),
                () -> "Expected 1 PASS TIME_SERIES entry, got " + rules);
        assertEquals(2, rules.stream().filter(r -> "CAT_DEP".equals(r.ruleType()) && "PASS".equals(r.status())).count(),
                () -> "Expected 2 PASS CAT_DEP entries, got " + rules);
        assertEquals(1, rules.stream().filter(r -> "CARDINALITY".equals(r.ruleType()) && "PASS".equals(r.status())).count(),
                () -> "Expected 1 PASS CARDINALITY entry, got " + rules);
        assertEquals(3, rules.stream().filter(r -> "DAY_LAG".equals(r.ruleType()) && "PASS".equals(r.status())).count(),
                () -> "Expected 3 PASS DAY_LAG entries, got " + rules);
        assertTrue(rules.stream().anyMatch(r -> "LIFECYCLE".equals(r.ruleType()) && "INFO".equals(r.status())));
        assertTrue(rules.stream().anyMatch(r -> "STATE_MACHINE".equals(r.ruleType()) && "INFO".equals(r.status())));
    }

    @Test
    void perBranchCountCurvesXorAndStudentTTailFidelity() throws Exception {
        String ddl = """
                CREATE TABLE parents (
                    id BIGINT PRIMARY KEY,
                    tier VARCHAR(8) NOT NULL,
                    score DECIMAL(10, 2) NOT NULL,
                    spend DECIMAL(10, 2) NOT NULL
                );
                CREATE TABLE items (
                    item_id BIGINT PRIMARY KEY,
                    parent_id BIGINT NOT NULL REFERENCES parents(id),
                    rail_a VARCHAR(12),
                    rail_b VARCHAR(12),
                    share DECIMAL(8, 2) NOT NULL
                );
                """;
        SchemaModel schema = parser.parse(ddl, DialectType.POSTGRESQL);
        String yaml = """
                name: branch-and-tails
                dialect: POSTGRESQL
                seed: 909
                tables:
                  parents:
                    rows: 160
                    columns:
                      id: { type: SEQUENCE, start: 1 }
                      tier: { type: CODE_SET, values: [{ value: ENT, weight: 60 }, { value: SOLO, weight: 40 }] }
                      score: { type: RANGE, min: 0, max: 100 }
                      spend: { type: RANGE, min: 0, max: 100 }
                    linkedColumns:
                      - name: tail-link
                        columns: [score, spend]
                        tailDegreesOfFreedom: 3.0
                        correlations: [{ columnA: score, columnB: spend, r: 0.7 }]
                  items:
                    parentTable: parents
                    parentCardinalityRules:
                      - name: ent-spiky
                        when: "#parent['tier'] == 'ENT'"
                        minPerParent: 1
                        maxPerParent: 25
                        cardinalityDistribution: NEGATIVE_BINOMIAL
                        cardinalityMean: 3.0
                        cardinalityDispersion: 0.8
                      - name: solo-zero
                        when: "#parent['tier'] == 'SOLO'"
                        minPerParent: 0
                        maxPerParent: 0
                    exclusiveGroups:
                      - { name: rail-xor, columns: [rail_a, rail_b], required: true }
                    siblingSplits:
                      - { name: pct-split, column: share, mode: PARTITION, targetTotal: 100, scale: 2 }
                    columns:
                      item_id: { type: SEQUENCE, start: 1 }
                      rail_a: { type: STRING, minLength: 4, maxLength: 6 }
                      rail_b: { type: STRING, minLength: 4, maxLength: 6 }
                      share: { type: RANGE, min: 1, max: 100 }
                """;
        ProjectConfig cfg = loader.parseYaml(yaml);
        assertTrue(loader.validate(schema, cfg).isEmpty(), () -> "Unexpected errors: " + loader.validate(schema, cfg));
        QualityReport report = generator.generate(schema, cfg, new RowSink.InMemory());
        var fid = report.statisticalFidelity();
        assertNotNull(fid);
        assertTrue(fid.rules().stream().anyMatch(r -> "CARDINALITY".equals(r.ruleType()) && "ent-spiky".equals(r.ruleName())),
                () -> "Expected ent-spiky CARDINALITY rule fidelity, got " + fid.rules());
        assertTrue(fid.rules().stream().anyMatch(r -> "COND_CARDINALITY".equals(r.ruleType())
                        && "solo-zero".equals(r.ruleName()) && "INFO".equals(r.status()) && r.observedSummary().contains("avg 0.0")),
                () -> "Expected solo-zero INFO summary, got " + fid.rules());
        assertTrue(fid.rules().stream().anyMatch(r -> "XOR_SPLIT".equals(r.ruleType()) && "INFO".equals(r.status())),
                () -> "Expected XOR_SPLIT INFO summary, got " + fid.rules());
        assertTrue(fid.rules().stream().anyMatch(r -> "SIBLING_SPLIT".equals(r.ruleType()) && "INFO".equals(r.status())),
                () -> "Expected SIBLING_SPLIT INFO summary, got " + fid.rules());
        assertEquals(1, fid.correlations().size());
        assertEquals(3.0, fid.correlations().getFirst().tailDegreesOfFreedom());
        assertNotNull(fid.correlations().getFirst().observedJointTailPct());
    }

    @Test
    void conflictAnalyzerCatchesAllStatisticalRuleErrors() throws Exception {
        SchemaModel schema = parser.parse(DDL, DialectType.POSTGRESQL);
        String badYaml = """
                name: bad-p15
                dialect: POSTGRESQL
                tables:
                  orders:
                    columns:
                      order_id: { type: SEQUENCE, start: 1 }
                    exclusiveGroups:
                      - { name: xor1, columns: [note_a, note_b] }
                    nullGroups:
                      - { name: ng-not-null, columns: [status, carrier] }
                      - { name: ng-xor, columns: [note_a, promo_code] }
                    timeSeriesDrifts:
                      - { name: bad-type, column: status, autocorrelation: 0.8 }
                    categoricalDependencies:
                      - name: c1
                        givenColumns: [billing_cycle]
                        targetColumn: invoice_terms
                        distributions: { "*": [{ value: X, weight: 1 }] }
                      - name: c2
                        givenColumns: [invoice_terms]
                        targetColumn: billing_cycle
                        distributions: { "*": [{ value: Y, weight: 1 }] }
                  orgs:
                    columns:
                      org_id: { type: SEQUENCE, start: 1 }
                      open_bal: { type: RANGE, min: 0, max: 100, distribution: BETA, alpha: -1.0, beta: 2.0 }
                    linkedColumns:
                      - name: bad-df
                        columns: [org_id, open_bal]
                        tailDegreesOfFreedom: 1.5
                        correlations: [{ columnA: org_id, columnB: open_bal, r: 0.5 }]
                """;
        ProjectConfig cfg = loader.parseYaml(badYaml);
        Set<String> errorCodes = new HashSet<>();
        for (ValidationIssue iss : RuleConflictAnalyzer.analyze(schema, cfg)) {
            if (iss.severity() == ValidationIssue.Severity.ERROR) {
                errorCodes.add(iss.code());
            }
        }
        assertTrue(errorCodes.contains("NULL_GROUP_NOT_NULL_COL"), () -> "Missing NULL_GROUP_NOT_NULL_COL: " + errorCodes);
        assertTrue(errorCodes.contains("NULL_GROUP_XOR_CONFLICT"), () -> "Missing NULL_GROUP_XOR_CONFLICT: " + errorCodes);
        assertTrue(errorCodes.contains("TS_DRIFT_WRONG_TYPE"), () -> "Missing TS_DRIFT_WRONG_TYPE: " + errorCodes);
        assertTrue(errorCodes.contains("CAT_DEP_CYCLE"), () -> "Missing CAT_DEP_CYCLE: " + errorCodes);
        assertTrue(errorCodes.contains("LINKED_INVALID_TAIL_DF"), () -> "Missing LINKED_INVALID_TAIL_DF: " + errorCodes);
        assertTrue(errorCodes.contains("INVALID_BETA_ALPHA"), () -> "Missing INVALID_BETA_ALPHA: " + errorCodes);
    }

    private static long medianGapByParent(List<GeneratedRow> rows) {
        Map<Object, List<LocalDate>> datesByOrg = new HashMap<>();
        for (GeneratedRow r : rows) {
            datesByOrg.computeIfAbsent(r.get("org_id"), _ -> new ArrayList<>()).add((LocalDate) r.get("evt_date"));
        }
        List<Long> gaps = new ArrayList<>();
        for (List<LocalDate> ds : datesByOrg.values()) {
            if (ds.size() >= 2) {
                Collections.sort(ds);
                gaps.add(ChronoUnit.DAYS.between(ds.get(0), ds.get(1)));
            }
        }
        assertFalse(gaps.isEmpty());
        Collections.sort(gaps);
        return gaps.get(gaps.size() / 2);
    }
}
