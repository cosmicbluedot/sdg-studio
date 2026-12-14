package dev.sdg.core.generator;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableId;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end verification suite for the Tier-1 Business Data Engine extensions:
 * <ol>
 *   <li>Tenant-Scoped / Diamond-Consistent ("Same-Owner") Foreign Keys ({@code scopedForeignKeys} + {@code SCOPED_FK})</li>
 *   <li>Weighted Branching Finite State Machines ({@code stateMachine} + {@code STATE_MACHINE})</li>
 *   <li>Non-Overlapping Date Intervals &amp; Capacity Scheduling ({@code nonOverlappingRanges} + {@code NON_OVERLAPPING_RANGE})</li>
 * </ol>
 */
class ScopedFkStateMachineAndIntervalsTest {

    private final DdlSchemaParser parser = new DdlSchemaParser();
    private final ProjectConfigLoader loader = new ProjectConfigLoader();
    private final SyntheticDataGenerator generator = new SyntheticDataGenerator();

    private static final String MULTI_TENANT_DDL = """
            CREATE TABLE organizations (
                org_id    BIGINT PRIMARY KEY,
                org_name  VARCHAR(80) NOT NULL,
                tier      VARCHAR(16) NOT NULL
            );

            CREATE TABLE bank_accounts (
                account_id  BIGINT PRIMARY KEY,
                org_id      BIGINT NOT NULL REFERENCES organizations(org_id),
                iban        VARCHAR(34) NOT NULL
            );

            CREATE TABLE settlements (
                settlement_id   BIGINT PRIMARY KEY,
                org_id          BIGINT NOT NULL REFERENCES organizations(org_id),
                bank_account_id BIGINT REFERENCES bank_accounts(account_id),
                amount          DECIMAL(12,2) NOT NULL
            );
            """;

    @Test
    void tenantScopedForeignKeysGuaranteeZeroCrossOwnerLeaks() throws Exception {
        SchemaModel schema = parser.parse(MULTI_TENANT_DDL, DialectType.POSTGRESQL);

        String scopedYaml = """
                name: tenant-scoped-test
                dialect: POSTGRESQL
                seed: 4242
                tables:
                  organizations:
                    rows: 30
                    columns:
                      org_id: { type: SEQUENCE, start: 1 }
                      tier: { type: CONSTANT, constantValue: "ENTERPRISE" }
                  bank_accounts:
                    parentTable: organizations
                    minPerParent: 2
                    maxPerParent: 3
                    columns:
                      account_id: { type: SEQUENCE, start: 100 }
                  settlements:
                    rows: 180
                    scopedForeignKeys:
                      - name: Settlement bank account belongs to same org
                        fkColumns: [bank_account_id]
                        matchColumn: org_id
                        localColumn: org_id
                        fallbackPolicy: ERROR
                    columns:
                      settlement_id: { type: SEQUENCE, start: 1000 }
                      amount: { type: RANGE, min: 10, max: 5000 }
                invariants:
                  - name: Zero cross-tenant bank accounts on settlements
                    type: SCOPED_FK
                    table: settlements
                    fkColumns: [bank_account_id]
                    matchColumn: org_id
                    localColumn: org_id
                """;

        ProjectConfig cfg = loader.parseYaml(scopedYaml);
        RowSink.InMemory sink = new RowSink.InMemory();
        QualityReport report = generator.generate(schema, cfg, sink);

        assertTrue(report.allAssertionsPassed(), "Expected all assertions to pass: " + report.assertions());
        assertEquals(1, report.assertions().size());
        assertTrue(report.assertions().getFirst().details().contains("0 cross-owner leaks"));

        // Independent ground-truth check joining bank_accounts and settlements
        Map<Object, Object> ownerByAccount = new HashMap<>();
        for (GeneratedRow acct : sink.rowsFor(TableId.of("public", "bank_accounts"))) {
            ownerByAccount.put(acct.values().get("account_id"), acct.values().get("org_id"));
        }
        List<GeneratedRow> settlements = sink.rowsFor(TableId.of("public", "settlements"));
        assertEquals(180, settlements.size());
        for (GeneratedRow s : settlements) {
            Object orgId = s.values().get("org_id");
            Object acctId = s.values().get("bank_account_id");
            assertNotNull(acctId);
            assertEquals(orgId, ownerByAccount.get(acctId),
                    "Settlement " + s.values().get("settlement_id") + " leaked cross-org bank account");
        }

        // Negative verification: remove scopedForeignKeys and confirm SCOPED_FK invariant detects cross-owner leaks!
        String unscopedYaml = scopedYaml.replace("""
                    scopedForeignKeys:
                      - name: Settlement bank account belongs to same org
                        fkColumns: [bank_account_id]
                        matchColumn: org_id
                        localColumn: org_id
                        fallbackPolicy: ERROR
                """, "");
        ProjectConfig unscopedCfg = loader.parseYaml(unscopedYaml);
        QualityReport leakReport = generator.generate(schema, unscopedCfg, new RowSink.InMemory());
        assertFalse(leakReport.allAssertionsPassed(), "Expected SCOPED_FK invariant to detect cross-tenant leaks");
        assertTrue(leakReport.assertions().getFirst().details().contains("cross-owner leak"));
    }

    @Test
    void scopedForeignKeyFallbackPoliciesNullIfNullableAndError() throws Exception {
        SchemaModel schema = parser.parse(MULTI_TENANT_DDL, DialectType.POSTGRESQL);

        // Orgs with tier=SOLO have 0 bank accounts; ENTERPRISE have 2 bank accounts
        String nullableFallbackYaml = """
                name: scoped-fallback-null
                dialect: POSTGRESQL
                seed: 77
                tables:
                  organizations:
                    rows: 20
                    columns:
                      org_id: { type: SEQUENCE, start: 1 }
                      tier:
                        type: CODE_SET
                        values:
                          - { value: "ENTERPRISE", weight: 50 }
                          - { value: "SOLO", weight: 50 }
                  bank_accounts:
                    parentTable: organizations
                    parentCardinalityRules:
                      - name: Enterprise bank accounts only
                        when: "#parent['tier'] == 'ENTERPRISE'"
                        minPerParent: 2
                        maxPerParent: 2
                    columns:
                      account_id: { type: SEQUENCE, start: 1 }
                  settlements:
                    parentTable: organizations
                    minPerParent: 2
                    maxPerParent: 2
                    scopedForeignKeys:
                      - name: Same-org bank account
                        fkColumns: [bank_account_id]
                        matchColumn: org_id
                        localColumn: org_id
                        fallbackPolicy: NULL_IF_NULLABLE
                    columns:
                      settlement_id: { type: SEQUENCE, start: 1 }
                invariants:
                  - name: Populated bank accounts stay within tenant
                    type: SCOPED_FK
                    table: settlements
                    fkColumns: [bank_account_id]
                    matchColumn: org_id
                    localColumn: org_id
                """;

        RowSink.InMemory sink = new RowSink.InMemory();
        QualityReport report = generator.generate(schema, loader.parseYaml(nullableFallbackYaml), sink);
        assertTrue(report.allAssertionsPassed(), "NULL_IF_NULLABLE fallback should pass invariant: " + report.assertions());

        List<GeneratedRow> settlements = sink.rowsFor(TableId.of("public", "settlements"));
        long nullCount = settlements.stream().filter(r -> r.values().get("bank_account_id") == null).count();
        long nonNullCount = settlements.size() - nullCount;
        assertTrue(nullCount > 0, "SOLO orgs without bank accounts should yield NULL bank_account_id");
        assertTrue(nonNullCount > 0, "ENTERPRISE orgs should resolve matching bank_account_id");

        // With fallbackPolicy: ERROR, missing matching owner must fail fast
        String errorPolicyYaml = nullableFallbackYaml.replace("fallbackPolicy: NULL_IF_NULLABLE", "fallbackPolicy: ERROR");
        assertThrows(IllegalStateException.class,
                () -> generator.generate(schema, loader.parseYaml(errorPolicyYaml), new RowSink.InMemory()));
    }

    @Test
    void branchingStateMachineMarkovLifecycleWithGuardsLoopsAndBusinessDays() throws Exception {
        String claimsDdl = """
                CREATE TABLE claims (
                    claim_id      BIGINT PRIMARY KEY,
                    claim_amount  DECIMAL(12,2) NOT NULL,
                    filed_date    DATE NOT NULL
                );

                CREATE TABLE claim_events (
                    event_id    BIGINT PRIMARY KEY,
                    claim_id    BIGINT NOT NULL REFERENCES claims(claim_id),
                    event_seq   INT NOT NULL,
                    status      VARCHAR(32) NOT NULL,
                    event_date  DATE NOT NULL,
                    reviewer    VARCHAR(32) NOT NULL
                );
                """;
        SchemaModel schema = parser.parse(claimsDdl, DialectType.POSTGRESQL);

        String yaml = """
                name: claims-markov-test
                dialect: POSTGRESQL
                seed: 9001
                referenceDate: "2026-06-15"
                tables:
                  claims:
                    rows: 120
                    columns:
                      claim_id: { type: SEQUENCE, start: 1 }
                      claim_amount: { type: RANGE, min: 500, max: 25000 }
                      filed_date: { type: RANGE, startDate: "2025-01-01", endDate: "2025-12-01" }
                  claim_events:
                    stateMachine:
                      name: Claim Adjudication Workflow
                      parentTable: claims
                      stateColumn: status
                      sequenceColumn: event_seq
                      dateColumn: event_date
                      anchorDateExpression: "#parent['filed_date']"
                      businessDaysOnly: true
                      initialState: SUBMITTED
                      maxTransitions: 10
                      maxVisitsPerState: 2
                      states:
                        - name: SUBMITTED
                          dayGapMin: 0
                          dayGapMax: 0
                          columnOverrides:
                            reviewer: { type: CONSTANT, constantValue: "INTAKE_BOT" }
                          transitions:
                            - { to: MANUAL_AUDIT, weight: 60, when: "#parent['claim_amount'] > 10000" }
                            - { to: IN_REVIEW, weight: 40 }
                        - name: MANUAL_AUDIT
                          dayGapMin: 1
                          dayGapMax: 3
                          columnOverrides:
                            reviewer: { type: CONSTANT, constantValue: "SENIOR_AUDITOR" }
                          transitions:
                            - { to: IN_REVIEW, weight: 100 }
                        - name: IN_REVIEW
                          dayGapMin: 1
                          dayGapMax: 5
                          columnOverrides:
                            reviewer: { type: CONSTANT, constantValue: "ADJUSTER" }
                          transitions:
                            - { to: APPROVED, weight: 55 }
                            - { to: REJECTED, weight: 25 }
                            - { to: INFO_REQUESTED, weight: 20 }
                        - name: INFO_REQUESTED
                          dayGapMin: 2
                          dayGapMax: 7
                          columnOverrides:
                            reviewer: { type: CONSTANT, constantValue: "CLAIMANT" }
                          transitions:
                            - { to: IN_REVIEW, weight: 100 }
                        - name: APPROVED
                          dayGapMin: 1
                          dayGapMax: 2
                          columnOverrides:
                            reviewer: { type: CONSTANT, constantValue: "PAYOUT_ENGINE" }
                          transitions:
                            - { to: PAID, weight: 100 }
                        - name: PAID
                          terminal: true
                          dayGapMin: 1
                          dayGapMax: 3
                          columnOverrides:
                            reviewer: { type: CONSTANT, constantValue: "TREASURY" }
                        - name: REJECTED
                          dayGapMin: 1
                          dayGapMax: 2
                          columnOverrides:
                            reviewer: { type: CONSTANT, constantValue: "ADJUSTER" }
                          transitions:
                            - { to: APPEALED, weight: 40 }
                            - { to: CLOSED_DENIED, weight: 60 }
                        - name: APPEALED
                          dayGapMin: 3
                          dayGapMax: 10
                          columnOverrides:
                            reviewer: { type: CONSTANT, constantValue: "APPEALS_BOARD" }
                          transitions:
                            - { to: IN_REVIEW, weight: 100 }
                        - name: CLOSED_DENIED
                          terminal: true
                          dayGapMin: 0
                          dayGapMax: 1
                          columnOverrides:
                            reviewer: { type: CONSTANT, constantValue: "SYSTEM" }
                    columns:
                      event_id: { type: SEQUENCE, start: 1 }
                invariants:
                  - name: Claim transitions follow state machine graph
                    type: STATE_MACHINE
                    table: claim_events
                    stateColumn: status
                    orderByColumn: event_seq
                    monotonicDateColumn: event_date
                    initialState: SUBMITTED
                """;

        ProjectConfig cfg = loader.parseYaml(yaml);
        RowSink.InMemory sink1 = new RowSink.InMemory();
        QualityReport report = generator.generate(schema, cfg, sink1);
        assertTrue(report.allAssertionsPassed(), "State machine invariant should pass: " + report.assertions());
        assertTrue(report.assertions().getFirst().details().contains("0 illegal transitions"));

        // Verify determinism across two runs with same seed
        RowSink.InMemory sink2 = new RowSink.InMemory();
        generator.generate(schema, loader.parseYaml(yaml), sink2);
        List<GeneratedRow> events1 = sink1.rowsFor(TableId.of("public", "claim_events"));
        List<GeneratedRow> events2 = sink2.rowsFor(TableId.of("public", "claim_events"));
        assertEquals(events1.size(), events2.size());
        for (int i = 0; i < events1.size(); i++) {
            assertEquals(events1.get(i).values(), events2.get(i).values(), "Row " + i + " must be deterministic");
        }

        // Verify branch diversity, guard enforcement, business days, and maxVisitsPerState <= 2
        Map<Object, BigDecimal> claimAmounts = new HashMap<>();
        for (GeneratedRow c : sink1.rowsFor(TableId.of("public", "claims"))) {
            claimAmounts.put(c.values().get("claim_id"), new BigDecimal(c.values().get("claim_amount").toString()));
        }

        Set<String> observedStates = new HashSet<>();
        Map<Object, Map<String, Integer>> visitsByClaim = new HashMap<>();
        Map<Object, LocalDate> prevDateByClaim = new HashMap<>();

        for (GeneratedRow ev : events1) {
            Object claimId = ev.values().get("claim_id");
            String status = (String) ev.values().get("status");
            LocalDate evDate = (LocalDate) ev.values().get("event_date");
            observedStates.add(status);

            assertNotEquals(DayOfWeek.SATURDAY, evDate.getDayOfWeek());
            assertNotEquals(DayOfWeek.SUNDAY, evDate.getDayOfWeek());

            LocalDate prev = prevDateByClaim.put(claimId, evDate);
            if (prev != null) {
                assertFalse(evDate.isBefore(prev), "Event dates must be monotonic non-decreasing");
            }

            if ("MANUAL_AUDIT".equals(status)) {
                assertTrue(claimAmounts.get(claimId).compareTo(new BigDecimal("10000")) > 0,
                        "MANUAL_AUDIT guard must only fire when claim_amount > 10000");
                assertEquals("SENIOR_AUDITOR", ev.values().get("reviewer"));
            }

            int visits = visitsByClaim
                    .computeIfAbsent(claimId, _ -> new HashMap<>())
                    .merge(status, 1, Integer::sum);
            assertTrue(visits <= 2, "maxVisitsPerState=2 exceeded for claim " + claimId + " state " + status);
        }

        assertTrue(observedStates.containsAll(List.of("SUBMITTED", "MANUAL_AUDIT", "IN_REVIEW", "APPROVED", "PAID", "REJECTED")),
                "Expected diverse branches across 120 claims, observed: " + observedStates);

        // Negative verification: forbid APPROVED -> PAID in invariant and confirm STATE_MACHINE monitor catches it
        String strictFailYaml = yaml + """
                  - name: Disallow APPROVED to PAID (intentional failure test)
                    type: STATE_MACHINE
                    table: claim_events
                    stateColumn: status
                    orderByColumn: event_seq
                    initialState: SUBMITTED
                    allowedTransitions:
                      SUBMITTED: [MANUAL_AUDIT, IN_REVIEW]
                      MANUAL_AUDIT: [IN_REVIEW]
                      IN_REVIEW: [APPROVED, REJECTED, INFO_REQUESTED]
                      INFO_REQUESTED: [IN_REVIEW]
                      APPROVED: []
                      REJECTED: [APPEALED, CLOSED_DENIED]
                      APPEALED: [IN_REVIEW]
                """;
        QualityReport failReport = generator.generate(schema, loader.parseYaml(strictFailYaml), new RowSink.InMemory());
        assertFalse(failReport.allAssertionsPassed(), "Expected forbidden APPROVED -> PAID transition to fail invariant");
        assertTrue(failReport.assertions().get(1).details().contains("illegal transition APPROVED -> PAID"));
    }

    @Test
    void nonOverlappingIntervalsSpacedContiguousCapacityAndBlackouts() throws Exception {
        String bookingDdl = """
                CREATE TABLE resources (
                    resource_id   BIGINT PRIMARY KEY,
                    resource_code VARCHAR(16) NOT NULL,
                    open_date     DATE NOT NULL
                );

                CREATE TABLE bookings (
                    booking_id   BIGINT PRIMARY KEY,
                    resource_id  BIGINT NOT NULL REFERENCES resources(resource_id),
                    start_date   DATE NOT NULL,
                    end_date     DATE NOT NULL
                );

                CREATE TABLE rate_windows (
                    window_id    BIGINT PRIMARY KEY,
                    resource_id  BIGINT NOT NULL REFERENCES resources(resource_id),
                    eff_start    DATE NOT NULL,
                    eff_end      DATE NOT NULL,
                    daily_rate   DECIMAL(8,2) NOT NULL
                );

                CREATE TABLE shared_slots (
                    slot_id      BIGINT PRIMARY KEY,
                    resource_id  BIGINT NOT NULL REFERENCES resources(resource_id),
                    slot_start   DATE NOT NULL,
                    slot_end     DATE NOT NULL
                );
                """;
        SchemaModel schema = parser.parse(bookingDdl, DialectType.POSTGRESQL);

        String yaml = """
                name: intervals-scheduling-test
                dialect: POSTGRESQL
                seed: 202607
                referenceDate: "2026-06-01"
                tables:
                  resources:
                    rows: 15
                    columns:
                      resource_id: { type: SEQUENCE, start: 1 }
                      resource_code: { type: PATTERN, mask: "RM-###" }
                      open_date: { type: CONSTANT, constantValue: "2026-06-01" }
                  bookings:
                    parentTable: resources
                    minPerParent: 6
                    maxPerParent: 8
                    nonOverlappingRanges:
                      - name: Exclusive room booking schedule
                        parentTable: resources
                        partitionColumns: [resource_id]
                        startColumn: start_date
                        endColumn: end_date
                        anchorDateExpression: "#parent['open_date']"
                        minDurationDays: 2
                        maxDurationDays: 5
                        minGapDays: 1
                        maxGapDays: 4
                        businessDaysOnly: true
                        maxConcurrent: 1
                        blackoutDates: ["2026-07-03", "2026-07-04", "2026-07-06"]
                    columns:
                      booking_id: { type: SEQUENCE, start: 1 }
                  rate_windows:
                    parentTable: resources
                    minPerParent: 4
                    maxPerParent: 4
                    nonOverlappingRanges:
                      - name: Contiguous seasonal rate schedule
                        parentTable: resources
                        partitionColumns: [resource_id]
                        startColumn: eff_start
                        endColumn: eff_end
                        anchorDateExpression: "#parent['open_date']"
                        minDurationDays: 30
                        maxDurationDays: 45
                        contiguous: true
                    columns:
                      window_id: { type: SEQUENCE, start: 1 }
                      daily_rate: { type: RANGE, min: 99, max: 350 }
                  shared_slots:
                    parentTable: resources
                    minPerParent: 8
                    maxPerParent: 8
                    nonOverlappingRanges:
                      - name: Dual-capacity coworking pods
                        parentTable: resources
                        partitionColumns: [resource_id]
                        startColumn: slot_start
                        endColumn: slot_end
                        anchorDateExpression: "#parent['open_date']"
                        minDurationDays: 10
                        maxDurationDays: 15
                        minGapDays: 1
                        maxGapDays: 2
                        maxConcurrent: 2
                    columns:
                      slot_id: { type: SEQUENCE, start: 1 }
                invariants:
                  - name: Zero overlapping room bookings
                    type: NON_OVERLAPPING_RANGE
                    table: bookings
                    columns: [resource_id]
                    startColumn: start_date
                    endColumn: end_date
                    maxConcurrent: 1
                  - name: Zero overlapping seasonal rate windows
                    type: NON_OVERLAPPING_RANGE
                    table: rate_windows
                    columns: [resource_id]
                    startColumn: eff_start
                    endColumn: eff_end
                    maxConcurrent: 1
                  - name: Shared pods never exceed capacity 2
                    type: NON_OVERLAPPING_RANGE
                    table: shared_slots
                    columns: [resource_id]
                    startColumn: slot_start
                    endColumn: slot_end
                    maxConcurrent: 2
                """;

        RowSink.InMemory sink = new RowSink.InMemory();
        QualityReport report = generator.generate(schema, loader.parseYaml(yaml), sink);
        assertTrue(report.allAssertionsPassed(), "All 3 interval invariants must pass: " + report.assertions());

        // 1. Verify bookings avoid blackout dates & weekends
        Set<LocalDate> blackouts = Set.of(
                LocalDate.parse("2026-07-03"),
                LocalDate.parse("2026-07-04"),
                LocalDate.parse("2026-07-06"));
        for (GeneratedRow b : sink.rowsFor(TableId.of("public", "bookings"))) {
            LocalDate s = (LocalDate) b.values().get("start_date");
            LocalDate e = (LocalDate) b.values().get("end_date");
            assertFalse(e.isBefore(s));
            assertNotEquals(DayOfWeek.SATURDAY, s.getDayOfWeek());
            assertNotEquals(DayOfWeek.SUNDAY, s.getDayOfWeek());
            assertNotEquals(DayOfWeek.SATURDAY, e.getDayOfWeek());
            assertNotEquals(DayOfWeek.SUNDAY, e.getDayOfWeek());
            for (LocalDate bd : blackouts) {
                assertTrue(bd.isBefore(s) || bd.isAfter(e),
                        "Booking [" + s + ".." + e + "] must not overlap blackout " + bd);
            }
        }

        // 2. Verify rate_windows are strictly contiguous (next.eff_start == prev.eff_end + 1 day)
        Map<Object, List<GeneratedRow>> windowsByRes = new LinkedHashMap<>();
        for (GeneratedRow w : sink.rowsFor(TableId.of("public", "rate_windows"))) {
            windowsByRes.computeIfAbsent(w.values().get("resource_id"), _ -> new ArrayList<>()).add(w);
        }
        assertEquals(15, windowsByRes.size());
        for (List<GeneratedRow> list : windowsByRes.values()) {
            assertEquals(4, list.size());
            list.sort(Comparator.comparing(r -> (LocalDate) r.values().get("eff_start")));
            for (int i = 1; i < list.size(); i++) {
                LocalDate prevEnd = (LocalDate) list.get(i - 1).values().get("eff_end");
                LocalDate nextStart = (LocalDate) list.get(i).values().get("eff_start");
                assertEquals(prevEnd.plusDays(1), nextStart, "Contiguous rate windows must have zero gap");
            }
        }

        // 3. Negative verification: verify a strict maxConcurrent=1 invariant FAILS against maxConcurrent=2 shared_slots
        String strictSlotFailYaml = yaml + """
                  - name: Shared pods strict capacity 1 (intentional failure test)
                    type: NON_OVERLAPPING_RANGE
                    table: shared_slots
                    columns: [resource_id]
                    startColumn: slot_start
                    endColumn: slot_end
                    maxConcurrent: 1
                """;
        QualityReport failReport = generator.generate(schema, loader.parseYaml(strictSlotFailYaml), new RowSink.InMemory());
        assertFalse(failReport.allAssertionsPassed(), "Expected capacity=2 slots to fail capacity=1 invariant");
        assertTrue(failReport.assertions().get(3).details().contains("overlap violation"));
    }

    @Test
    void preFlightValidationCatchesMalformedScopedFkStateMachineAndIntervalConfigs() {
        SchemaModel schema = parser.parse(MULTI_TENANT_DDL, DialectType.POSTGRESQL);

        String badYaml = """
                name: bad-tier1-config
                dialect: POSTGRESQL
                tables:
                  settlements:
                    scopedForeignKeys:
                      - name: Missing columns
                        fkColumns: [bank_account_id]
                        matchColumn: ""
                        localColumn: ""
                    stateMachine:
                      name: Bad SM
                      stateColumn: ""
                      initialState: MISSING_STATE
                      states:
                        - name: START
                          transitions:
                            - { to: GHOST_STATE, weight: 10, when: "T(java.lang.Runtime).getRuntime()" }
                    nonOverlappingRanges:
                      - name: Bad Dates
                        startColumn: ""
                        endColumn: ""
                        blackoutDates: ["not-a-date"]
                invariants:
                  - name: Bad SCOPED_FK
                    type: SCOPED_FK
                    table: settlements
                    fkColumns: [bank_account_id]
                  - name: Bad NON_OVERLAPPING
                    type: NON_OVERLAPPING_RANGE
                    table: settlements
                """;

        ProjectConfig cfg = loader.parseYaml(badYaml);
        List<String> issues = loader.validate(schema, cfg);
        assertFalse(issues.isEmpty(), "Expected multiple pre-flight validation errors");
        String joined = String.join("\n", issues);
        assertTrue(joined.contains("matchColumn"), "Missing matchColumn check: " + joined);
        assertTrue(joined.contains("localColumn"), "Missing localColumn check: " + joined);
        assertTrue(joined.contains("stateColumn"), "Missing stateColumn check: " + joined);
        assertTrue(joined.contains("MISSING_STATE"), "Missing initialState check: " + joined);
        assertTrue(joined.contains("GHOST_STATE"), "Missing unknown transition target check: " + joined);
        assertTrue(joined.contains("not-a-date"), "Missing blackoutDates format check: " + joined);
        assertTrue(joined.contains("startColumn"), "Missing startColumn check: " + joined);
    }

    @Test
    void multiBranchConditionalLadderWeightedMixAndColumnToColumnCheck() throws Exception {
        String ddl = """
                CREATE TABLE accounts (
                    acct_id          BIGINT PRIMARY KEY,
                    risk_score       INT NOT NULL,
                    credit_limit     DECIMAL(12,2) NOT NULL,
                    order_amount     DECIMAL(12,2) NOT NULL,
                    enroll_date_num  DECIMAL(8,0) NOT NULL,
                    close_date_num   DECIMAL(8,0) NOT NULL
                );
                """;
        SchemaModel schema = parser.parse(ddl, DialectType.POSTGRESQL);

        String yaml = """
                name: multi-branch-and-mix-test
                dialect: POSTGRESQL
                seed: 202612
                tables:
                  accounts:
                    rows: 150
                    rowInvariants:
                      - name: Enroll date before close date
                        expression: "#row['enroll_date_num'] < #row['close_date_num']"
                    columns:
                      acct_id: { type: SEQUENCE, start: 1 }
                      risk_score: { type: RANGE, min: 450, max: 850 }
                      credit_limit:
                        type: CONDITIONAL
                        cases:
                          - when: "#row['risk_score'] >= 750"
                            thenRule: { type: RANGE, min: 25000, max: 100000, scale: 2 }
                          - when: "#row['risk_score'] >= 600"
                            thenRule: { type: RANGE, min: 5000, max: 24999, scale: 2 }
                        elseRule: { type: RANGE, min: 500, max: 4999, scale: 2 }
                      order_amount:
                        type: WEIGHTED_MIX
                        variants:
                          - label: Retail
                            weight: 80
                            rule: { type: RANGE, min: 10, max: 500, scale: 2 }
                          - label: Wholesale
                            weight: 20
                            rule: { type: RANGE, min: 5000, max: 50000, scale: 2 }
                      enroll_date_num:
                        type: LEGACY_DATE
                        format: yyyyMMdd
                        startDate: "2020-01-01"
                        endDate: "2024-12-31"
                      close_date_num:
                        type: LEGACY_DATE
                        format: yyyyMMdd
                        startDate: "2021-01-01"
                        endDate: "2026-12-31"
                invariants:
                  - name: Verify enroll_date_num < close_date_num
                    type: ROW_PREDICATE
                    table: accounts
                    expression: "#row['enroll_date_num'] < #row['close_date_num']"
                """;

        RowSink.InMemory sink = new RowSink.InMemory();
        QualityReport report = generator.generate(schema, loader.parseYaml(yaml), sink);
        assertTrue(report.allAssertionsPassed(), "Expected all assertions to pass: " + report.assertions());

        List<GeneratedRow> rows = sink.rowsFor(TableId.of("public", "accounts"));
        assertEquals(150, rows.size());

        int highTier = 0, midTier = 0, lowTier = 0;
        int retail = 0, wholesale = 0;
        for (GeneratedRow r : rows) {
            int risk = ((Number) r.values().get("risk_score")).intValue();
            BigDecimal limit = new BigDecimal(r.values().get("credit_limit").toString());
            BigDecimal amt = new BigDecimal(r.values().get("order_amount").toString());
            BigDecimal enroll = new BigDecimal(r.values().get("enroll_date_num").toString());
            BigDecimal close = new BigDecimal(r.values().get("close_date_num").toString());

            assertTrue(enroll.compareTo(close) < 0, "enroll_date_num must be < close_date_num");

            if (risk >= 750) {
                highTier++;
                assertTrue(limit.compareTo(new BigDecimal("25000")) >= 0 && limit.compareTo(new BigDecimal("100000")) <= 0);
            } else if (risk >= 600) {
                midTier++;
                assertTrue(limit.compareTo(new BigDecimal("5000")) >= 0 && limit.compareTo(new BigDecimal("24999")) <= 0);
            } else {
                lowTier++;
                assertTrue(limit.compareTo(new BigDecimal("500")) >= 0 && limit.compareTo(new BigDecimal("4999")) <= 0);
            }

            if (amt.compareTo(new BigDecimal("500")) <= 0) retail++;
            else if (amt.compareTo(new BigDecimal("5000")) >= 0) wholesale++;
            else fail("order_amount fell outside both WEIGHTED_MIX variants: " + amt);
        }

        assertTrue(highTier > 0 && midTier > 0 && lowTier > 0, "All 3 conditional tiers should be populated");
        assertTrue(retail > wholesale && wholesale > 0, "80/20 weighted mix should produce mostly retail plus wholesale outliers");

        // Pre-flight validation catches unsafe SpEL inside cases[].when and empty WEIGHTED_MIX variants
        String badMixYaml = """
                name: bad-mix
                dialect: POSTGRESQL
                tables:
                  accounts:
                    columns:
                      credit_limit:
                        type: CONDITIONAL
                        cases:
                          - when: "T(java.lang.System).exit(0)"
                            thenRule: { type: CONSTANT, constantValue: 100 }
                      order_amount:
                        type: WEIGHTED_MIX
                        variants: []
                """;
        List<String> issues = loader.validate(schema, loader.parseYaml(badMixYaml));
        String joined = String.join("\n", issues);
        assertTrue(joined.contains("CONDITIONAL branch #1"), "Expected unsafe SpEL error in cases[].when: " + joined);
        assertTrue(joined.contains("WEIGHTED_MIX"), "Expected empty variants error: " + joined);
    }
}
