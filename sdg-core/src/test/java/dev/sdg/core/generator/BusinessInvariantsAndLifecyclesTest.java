package dev.sdg.core.generator;

import dev.sdg.core.config.*;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableId;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import java.util.random.RandomGenerator;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive verification suite for the Cross-Table Business Invariants &amp; Lifecycles Engine:
 * conditional cardinality, subtype routing, ordered lifecycle chains, sibling splits,
 * multi-parent diamond context, exclusive-arc XOR groups, filtered logical unique keys,
 * 3-level cascading &amp; FIRST/LAST rollups, self-ref hierarchy depth, regulatory checksums,
 * SpEL security guards, and 50-table deterministic scale/eviction.
 */
class BusinessInvariantsAndLifecyclesTest {

    private final DdlSchemaParser parser = new DdlSchemaParser();
    private final ProjectConfigLoader loader = new ProjectConfigLoader();
    private final SyntheticDataGenerator generator = new SyntheticDataGenerator();

    @Test
    void saasEndToEndConditionalCardinalityLifecycleSiblingSplitAndInvariants() throws Exception {
        String ddl = """
                CREATE TABLE service_plans (
                    plan_id       BIGINT PRIMARY KEY,
                    plan_code     VARCHAR(16) NOT NULL,
                    eff_date      DATE NOT NULL,
                    exp_date      DATE NOT NULL
                );

                CREATE TABLE organizations (
                    org_id         BIGINT PRIMARY KEY,
                    tax_ref        VARCHAR(11) NOT NULL,
                    plan_tier      VARCHAR(16) NOT NULL,
                    account_status VARCHAR(16) NOT NULL,
                    currency       VARCHAR(3) NOT NULL,
                    created_date   DATE NOT NULL,
                    closed_date    DATE
                );

                CREATE TABLE workspace_seats (
                    seat_id          BIGINT PRIMARY KEY,
                    org_id           BIGINT NOT NULL REFERENCES organizations(org_id),
                    seat_role        VARCHAR(16) NOT NULL,
                    provisioned_date DATE NOT NULL
                );

                CREATE TABLE subscription_events (
                    event_id      BIGINT PRIMARY KEY,
                    org_id        BIGINT NOT NULL REFERENCES organizations(org_id),
                    event_seq     INT NOT NULL,
                    event_type    VARCHAR(16) NOT NULL,
                    event_date    DATE NOT NULL
                );

                CREATE TABLE cost_allocations (
                    alloc_id       BIGINT PRIMARY KEY,
                    org_id         BIGINT NOT NULL REFERENCES organizations(org_id),
                    allocation_pct DECIMAL(5,2) NOT NULL
                );

                CREATE TABLE entitlements (
                    ent_id         BIGINT PRIMARY KEY,
                    org_id         BIGINT NOT NULL REFERENCES organizations(org_id),
                    plan_id        BIGINT NOT NULL REFERENCES service_plans(plan_id),
                    feature_module VARCHAR(16) NOT NULL,
                    status         VARCHAR(16) NOT NULL,
                    currency       VARCHAR(3) NOT NULL,
                    activated_on   DATE NOT NULL
                );
                """;

        String yaml = """
                name: saas-invariants-test
                dialect: POSTGRESQL
                seed: 2026
                referenceDate: "2026-06-15"
                defaultRows: 20
                tables:
                  service_plans:
                    rows: 10
                    columns:
                      plan_id: { type: SEQUENCE, start: 1 }
                      plan_code: { type: PATTERN, mask: "SKU-###" }
                      eff_date: { type: RANGE, startDate: "2024-01-01", endDate: "2024-06-01" }
                      exp_date: { type: RELATIVE_DATE, afterColumn: eff_date, minDays: 365, maxDays: 730 }

                  organizations:
                    rows: 80
                    rollups:
                      - targetColumn: closed_date
                        childTable: subscription_events
                        childColumn: event_date
                        function: LAST
                        where: "#row['event_type'] == 'CLOSED'"
                        orderByColumn: event_seq
                    columns:
                      org_id: { type: SEQUENCE, start: 1001 }
                      tax_ref: { type: FAKER, provider: "id.validSsn" }
                      plan_tier:
                        type: CODE_SET
                        values:
                          - { value: "ENTERPRISE", weight: 40 }
                          - { value: "TEAM", weight: 25 }
                          - { value: "SOLO", weight: 35 }
                      account_status:
                        type: CODE_SET
                        values:
                          - { value: "ACTIVE", weight: 70 }
                          - { value: "CHURNED", weight: 30 }
                      currency:
                        type: CODE_SET
                        values:
                          - { value: "USD", weight: 75 }
                          - { value: "EUR", weight: 25 }
                      created_date: { type: RANGE, startDate: "2021-01-01", endDate: "2025-01-01" }
                      closed_date: { type: CONSTANT, constantValue: null }

                  workspace_seats:
                    parentTable: organizations
                    parentCardinalityRules:
                      - name: "Enterprise plan requires 3-6 seats"
                        when: "#parent['plan_tier'] == 'ENTERPRISE'"
                        minPerParent: 3
                        maxPerParent: 6
                      - name: "Team plan requires exactly 2 collaborators"
                        when: "#parent['plan_tier'] == 'TEAM'"
                        minPerParent: 2
                        maxPerParent: 2
                        columnOverrides:
                          seat_role: { type: CONSTANT, constantValue: "COLLABORATOR" }
                      - name: "Solo plan has 0 additional seats"
                        when: "#parent['plan_tier'] == 'SOLO'"
                        minPerParent: 0
                        maxPerParent: 0
                    columns:
                      seat_id: { type: SEQUENCE, start: 5001 }
                      seat_role:
                        type: CODE_SET
                        values:
                          - { value: "ADMIN", weight: 30 }
                          - { value: "COLLABORATOR", weight: 70 }
                      provisioned_date:
                        type: RELATIVE_DATE
                        afterColumn: "parent.created_date"
                        minDays: 0
                        maxDays: 60

                  subscription_events:
                    parentTable: organizations
                    lifecycleChain:
                      sequenceColumn: event_seq
                      dateColumn: event_date
                      anchorDateExpression: "#parent['created_date']"
                      steps:
                        - name: "Account Created"
                          minCount: 1
                          maxCount: 1
                          dayGapMin: 0
                          dayGapMax: 0
                          columnOverrides:
                            event_type: { type: CONSTANT, constantValue: "CREATED" }
                        - name: "Upgrades"
                          minCount: 0
                          maxCount: 3
                          dayGapMin: 15
                          dayGapMax: 120
                          columnOverrides:
                            event_type: { type: CONSTANT, constantValue: "UPGRADED" }
                        - name: "Closed"
                          when: "#parent['account_status'] == 'CHURNED'"
                          minCount: 1
                          maxCount: 1
                          dayGapMin: 30
                          dayGapMax: 180
                          columnOverrides:
                            event_type: { type: CONSTANT, constantValue: "CLOSED" }
                    columns:
                      event_id: { type: SEQUENCE, start: 10001 }

                  cost_allocations:
                    parentTable: organizations
                    minPerParent: 1
                    maxPerParent: 4
                    siblingSplits:
                      - name: "Allocation sums to 100%"
                        column: allocation_pct
                        targetTotal: 100.00
                        scale: 2
                        minShare: 5.00
                    columns:
                      alloc_id: { type: SEQUENCE, start: 20001 }

                  entitlements:
                    parentTable: organizations
                    minPerParent: 1
                    maxPerParent: 4
                    logicalUniqueKeys:
                      - name: "At most 1 active entitlement per org+module"
                        columns: [org_id, feature_module]
                        where: "#row['status'] == 'ACTIVE'"
                    columns:
                      ent_id: { type: SEQUENCE, start: 30001 }
                      feature_module:
                        type: CODE_SET
                        values:
                          - { value: "API", weight: 40 }
                          - { value: "ANALYTICS", weight: 30 }
                          - { value: "SSO", weight: 30 }
                      status:
                        type: CODE_SET
                        values:
                          - { value: "ACTIVE", weight: 60 }
                          - { value: "EXPIRED", weight: 40 }
                      currency:
                        type: COMPUTED
                        expression: "#parent['currency']"
                      activated_on:
                        type: RANGE
                        startDate: "#fk['plan_id']['eff_date']"
                        endDate: "#fk['plan_id']['exp_date']"

                invariants:
                  - name: "ENTERPRISE tier has 3-6 seats"
                    type: PARENT_CHILD_CARDINALITY
                    table: organizations
                    childTable: workspace_seats
                    when: "#row['plan_tier'] == 'ENTERPRISE'"
                    minCount: 3
                    maxCount: 6
                  - name: "SOLO tier has 0 additional seats"
                    type: PARENT_CHILD_CARDINALITY
                    table: organizations
                    childTable: workspace_seats
                    when: "#row['plan_tier'] == 'SOLO'"
                    minCount: 0
                    maxCount: 0
                  - name: "Subscription events start with CREATED and have monotonic dates"
                    type: LIFECYCLE_ORDER
                    table: subscription_events
                    orderByColumn: event_seq
                    monotonicDateColumn: event_date
                    firstMatchExpression: "#row['event_type'] == 'CREATED'"
                  - name: "Cost allocations sum to 100.00%"
                    type: SIBLING_SUM
                    table: cost_allocations
                    sumColumn: allocation_pct
                    expectedTotal: 100.00
                    tolerance: 0.00
                  - name: "At most 1 ACTIVE entitlement per org + module"
                    type: LOGICAL_UNIQUE
                    table: entitlements
                    columns: [org_id, feature_module]
                    when: "#row['status'] == 'ACTIVE'"
                """;

        SchemaModel schema = parser.parse(ddl, DialectType.POSTGRESQL);
        ProjectConfig config = loader.parseYaml(yaml);
        RowSink.InMemory sink = new RowSink.InMemory();

        QualityReport report = generator.generate(schema, config, sink);

        assertTrue(report.allAssertionsPassed(),
                "Expected all business invariants to pass, got: " + report.assertions());
        assertEquals(5, report.assertions().size());
        report.assertions().forEach(a -> assertTrue(a.passed(), a.name() + ": " + a.details()));

        // Verify organizations & TEAM override
        Map<Object, GeneratedRow> orgById = new HashMap<>();
        for (GeneratedRow row : sink.rowsFor(TableId.of("public", "organizations"))) {
            orgById.put(row.values().get("org_id"), row);
            assertTrue(RegulatoryIdGenerator.isValidSsn(row.values().get("tax_ref").toString()));
        }
        assertEquals(80, orgById.size());

        // Verify workspace_seats provisioned_date >= parent.created_date & TEAM -> COLLABORATOR
        Map<Object, List<GeneratedRow>> seatsByOrg = new HashMap<>();
        for (GeneratedRow seat : sink.rowsFor(TableId.of("public", "workspace_seats"))) {
            Object orgId = seat.values().get("org_id");
            seatsByOrg.computeIfAbsent(orgId, _ -> new ArrayList<>()).add(seat);
            LocalDate createdDate = (LocalDate) orgById.get(orgId).values().get("created_date");
            LocalDate provisioned = (LocalDate) seat.values().get("provisioned_date");
            assertFalse(provisioned.isBefore(createdDate), "Seat provisioned before org created_date");
        }
        for (var e : orgById.entrySet()) {
            String tier = e.getValue().values().get("plan_tier").toString();
            List<GeneratedRow> seats = seatsByOrg.getOrDefault(e.getKey(), List.of());
            switch (tier) {
                case "ENTERPRISE" -> assertTrue(seats.size() >= 3 && seats.size() <= 6);
                case "TEAM" -> {
                    assertEquals(2, seats.size());
                    seats.forEach(s -> assertEquals("COLLABORATOR", s.values().get("seat_role")));
                }
                case "SOLO" -> assertEquals(0, seats.size());
            }
        }

        // Verify diamond multi-parent entitlements: currency == parent.currency AND activated_on inside [plan.eff_date, plan.exp_date]
        Map<Object, GeneratedRow> planById = new HashMap<>();
        for (GeneratedRow p : sink.rowsFor(TableId.of("public", "service_plans"))) {
            planById.put(p.values().get("plan_id"), p);
        }
        for (GeneratedRow ent : sink.rowsFor(TableId.of("public", "entitlements"))) {
            GeneratedRow org = orgById.get(ent.values().get("org_id"));
            GeneratedRow plan = planById.get(ent.values().get("plan_id"));
            assertEquals(org.values().get("currency"), ent.values().get("currency"));
            LocalDate activatedOn = (LocalDate) ent.values().get("activated_on");
            LocalDate eff = (LocalDate) plan.values().get("eff_date");
            LocalDate exp = (LocalDate) plan.values().get("exp_date");
            assertFalse(activatedOn.isBefore(eff) || activatedOn.isAfter(exp),
                    "Activation date " + activatedOn + " outside plan [" + eff + ", " + exp + "]");
        }

        // Verify filtered LAST rollup synced organizations.closed_date with CLOSED event_date
        Map<Object, LocalDate> expectedClosedDates = new HashMap<>();
        for (GeneratedRow ev : sink.rowsFor(TableId.of("public", "subscription_events"))) {
            if ("CLOSED".equals(ev.values().get("event_type"))) {
                expectedClosedDates.put(ev.values().get("org_id"), (LocalDate) ev.values().get("event_date"));
            }
        }
        assertFalse(expectedClosedDates.isEmpty(), "Expected churned orgs to have CLOSED events");
        Map<Object, Object> syncedClosedDates = new HashMap<>();
        for (RowSink.InMemory.DeferredUpdateRecord u : sink.deferredUpdates()) {
            if (u.tableId().name().equalsIgnoreCase("organizations")) {
                syncedClosedDates.put(u.pkValues().get("org_id"), u.fkUpdates().get("closed_date"));
            }
        }
        for (var e : expectedClosedDates.entrySet()) {
            assertEquals(e.getValue(), syncedClosedDates.get(e.getKey()),
                    "Filtered LAST rollup should sync organizations.closed_date with CLOSED event_date");
        }
    }

    @Test
    void exclusiveArcFksBalancedDoubleEntryAndSelfRefMaxDepth() throws Exception {
        String ddl = """
                CREATE TABLE org_units (
                    unit_id    INT PRIMARY KEY,
                    parent_id  INT REFERENCES org_units(unit_id),
                    unit_name  VARCHAR(64) NOT NULL
                );

                CREATE TABLE bank_accounts (
                    acct_id    INT PRIMARY KEY,
                    iban       VARCHAR(34) NOT NULL
                );

                CREATE TABLE cards (
                    card_id    INT PRIMARY KEY,
                    card_num   VARCHAR(16) NOT NULL
                );

                CREATE TABLE payments (
                    pay_id          INT PRIMARY KEY,
                    bank_account_id INT REFERENCES bank_accounts(acct_id),
                    card_id         INT REFERENCES cards(card_id),
                    amount          DECIMAL(10,2) NOT NULL
                );

                CREATE TABLE journals (
                    journal_id INT PRIMARY KEY,
                    ref_code   VARCHAR(16) NOT NULL
                );

                CREATE TABLE journal_entries (
                    entry_id   INT PRIMARY KEY,
                    journal_id INT NOT NULL REFERENCES journals(journal_id),
                    side       VARCHAR(6) NOT NULL,
                    amount     DECIMAL(12,2) NOT NULL
                );
                """;

        String yaml = """
                name: finance-xor-ledger-hierarchy
                dialect: POSTGRESQL
                seed: 99
                tables:
                  org_units:
                    rows: 120
                    selfRefHierarchy:
                      maxDepth: 4
                      rootRate: 0.08
                    columns:
                      unit_id: { type: SEQUENCE, start: 1 }
                  bank_accounts:
                    rows: 20
                    columns:
                      acct_id: { type: SEQUENCE, start: 1 }
                      iban: { type: FAKER, provider: "finance.validIban" }
                  cards:
                    rows: 20
                    columns:
                      card_id: { type: SEQUENCE, start: 1 }
                      card_num: { type: FAKER, provider: "finance.luhnCard" }
                  payments:
                    rows: 100
                    exclusiveGroups:
                      - name: "Payment method XOR"
                        columns: [bank_account_id, card_id]
                        required: true
                        weights: [60, 40]
                    rowInvariants:
                      - name: "Positive payment amount"
                        expression: "#row['amount'] > 0"
                    columns:
                      pay_id: { type: SEQUENCE, start: 1 }
                      amount: { type: RANGE, min: 10.00, max: 500.00, scale: 2 }
                  journals:
                    rows: 30
                    columns:
                      journal_id: { type: SEQUENCE, start: 1 }
                  journal_entries:
                    parentTable: journals
                    minPerParent: 2
                    maxPerParent: 6
                    siblingSplits:
                      - name: "Double-entry debits == credits"
                        column: amount
                        mode: BALANCED_PAIRS
                        scale: 2
                        minShare: 1.00
                        debitCreditColumn: side
                        debitValue: DEBIT
                        creditValue: CREDIT
                    columns:
                      entry_id: { type: SEQUENCE, start: 1 }
                invariants:
                  - name: "Payments have exactly one of bank_account_id or card_id"
                    type: EXCLUSIVE_GROUP
                    table: payments
                    columns: [bank_account_id, card_id]
                    required: true
                  - name: "All payments strictly positive"
                    type: ROW_PREDICATE
                    table: payments
                    expression: "#row['amount'] > 0"
                """;

        SchemaModel schema = parser.parse(ddl, DialectType.POSTGRESQL);
        ProjectConfig config = loader.parseYaml(yaml);
        RowSink.InMemory sink = new RowSink.InMemory();

        QualityReport report = generator.generate(schema, config, sink);
        assertTrue(report.allAssertionsPassed(), "Expected all assertions to pass: " + report.assertions());

        // Verify Exclusive-Arc FK distribution: both bank_account_id and card_id used, never both on same row
        int bankCount = 0;
        int cardCount = 0;
        for (GeneratedRow pay : sink.rowsFor(TableId.of("public", "payments"))) {
            boolean hasBank = pay.values().get("bank_account_id") != null;
            boolean hasCard = pay.values().get("card_id") != null;
            assertTrue(hasBank ^ hasCard, "Payment must have XOR bank_account_id vs card_id");
            if (hasBank) bankCount++;
            if (hasCard) cardCount++;
        }
        assertTrue(bankCount > 10 && cardCount > 10, "Both XOR arc branches should be populated");

        // Verify double-entry ledger balance: SUM(DEBIT) == SUM(CREDIT) for every journal
        Map<Object, BigDecimal> debits = new HashMap<>();
        Map<Object, BigDecimal> credits = new HashMap<>();
        for (GeneratedRow je : sink.rowsFor(TableId.of("public", "journal_entries"))) {
            Object jid = je.values().get("journal_id");
            BigDecimal amt = (BigDecimal) je.values().get("amount");
            if ("DEBIT".equals(je.values().get("side"))) {
                debits.merge(jid, amt, BigDecimal::add);
            } else {
                credits.merge(jid, amt, BigDecimal::add);
            }
        }
        assertEquals(30, debits.size());
        for (Object jid : debits.keySet()) {
            assertEquals(0, debits.get(jid).compareTo(credits.get(jid)),
                    "Journal " + jid + " unbalanced: debit=" + debits.get(jid) + " credit=" + credits.get(jid));
        }

        // Verify self-ref org_units: acyclic tree with depth <= 4
        Map<Object, Object> parentById = new HashMap<>();
        for (GeneratedRow u : sink.rowsFor(TableId.of("public", "org_units"))) {
            parentById.put(u.values().get("unit_id"), u.values().get("parent_id"));
        }
        int maxObservedDepth = 0;
        for (Object id : parentById.keySet()) {
            int depth = 1;
            Object cur = parentById.get(id);
            Set<Object> visited = new HashSet<>(List.of(id));
            while (cur != null) {
                assertTrue(visited.add(cur), "Cycle detected in self-referencing hierarchy");
                depth++;
                cur = parentById.get(cur);
            }
            maxObservedDepth = Math.max(maxObservedDepth, depth);
        }
        assertTrue(maxObservedDepth <= 4, "Hierarchy depth " + maxObservedDepth + " exceeded maxDepth=4");
        assertTrue(maxObservedDepth >= 2, "Hierarchy should have multiple levels");
    }

    @Test
    void threeLevelBottomUpCascadingRollupsAndSubtypeTables() throws Exception {
        String ddl = """
                CREATE TABLE accounts (
                    acct_id      INT PRIMARY KEY,
                    total_billed DECIMAL(12,2) NOT NULL
                );
                CREATE TABLE invoices (
                    inv_id       INT PRIMARY KEY,
                    acct_id      INT NOT NULL REFERENCES accounts(acct_id),
                    inv_total    DECIMAL(12,2) NOT NULL
                );
                CREATE TABLE invoice_items (
                    item_id      INT PRIMARY KEY,
                    inv_id       INT NOT NULL REFERENCES invoices(inv_id),
                    line_amount  DECIMAL(10,2) NOT NULL
                );
                CREATE TABLE claims (
                    claim_id     INT PRIMARY KEY,
                    claim_type   VARCHAR(10) NOT NULL
                );
                CREATE TABLE auto_claims (
                    auto_id      INT PRIMARY KEY,
                    claim_id     INT NOT NULL REFERENCES claims(claim_id),
                    vin          VARCHAR(17) NOT NULL
                );
                CREATE TABLE home_claims (
                    home_id      INT PRIMARY KEY,
                    claim_id     INT NOT NULL REFERENCES claims(claim_id),
                    roof_age     INT NOT NULL
                );
                """;

        String yaml = """
                name: three-level-rollup-and-subtypes
                dialect: POSTGRESQL
                seed: 77
                tables:
                  accounts:
                    rows: 10
                    rollups:
                      - targetColumn: total_billed
                        childTable: invoices
                        childColumn: inv_total
                        function: SUM
                    columns:
                      acct_id: { type: SEQUENCE, start: 1 }
                      total_billed: { type: CONSTANT, constantValue: "0.00" }
                  invoices:
                    parentTable: accounts
                    minPerParent: 2
                    maxPerParent: 3
                    rollups:
                      - targetColumn: inv_total
                        childTable: invoice_items
                        childColumn: line_amount
                        function: SUM
                    columns:
                      inv_id: { type: SEQUENCE, start: 101 }
                      inv_total: { type: CONSTANT, constantValue: "0.00" }
                  invoice_items:
                    parentTable: invoices
                    minPerParent: 2
                    maxPerParent: 4
                    columns:
                      item_id: { type: SEQUENCE, start: 1001 }
                      line_amount: { type: RANGE, min: 10.00, max: 100.00, scale: 2 }
                  claims:
                    rows: 40
                    columns:
                      claim_id: { type: SEQUENCE, start: 1 }
                      claim_type:
                        type: CODE_SET
                        values:
                          - { value: "AUTO", weight: 50 }
                          - { value: "HOME", weight: 50 }
                  auto_claims:
                    parentTable: claims
                    parentCardinalityRules:
                      - name: "Auto claim subtype"
                        when: "#parent['claim_type'] == 'AUTO'"
                        minPerParent: 1
                        maxPerParent: 1
                    columns:
                      auto_id: { type: SEQUENCE, start: 1 }
                      vin: { type: FAKER, provider: "auto.vin" }
                  home_claims:
                    parentTable: claims
                    parentCardinalityRules:
                      - name: "Home claim subtype"
                        when: "#parent['claim_type'] == 'HOME'"
                        minPerParent: 1
                        maxPerParent: 1
                    columns:
                      home_id: { type: SEQUENCE, start: 1 }
                      roof_age: { type: RANGE, min: 1, max: 30 }
                """;

        SchemaModel schema = parser.parse(ddl, DialectType.POSTGRESQL);
        ProjectConfig config = loader.parseYaml(yaml);
        RowSink.InMemory sink = new RowSink.InMemory();

        generator.generate(schema, config, sink);

        // Compute true grandchild sums per account directly from invoice_items -> invoices -> accounts
        Map<Object, Object> acctByInv = new HashMap<>();
        for (GeneratedRow inv : sink.rowsFor(TableId.of("public", "invoices"))) {
            acctByInv.put(inv.values().get("inv_id"), inv.values().get("acct_id"));
        }
        Map<Object, BigDecimal> expectedAcctTotal = new HashMap<>();
        for (GeneratedRow item : sink.rowsFor(TableId.of("public", "invoice_items"))) {
            Object acctId = acctByInv.get(item.values().get("inv_id"));
            expectedAcctTotal.merge(acctId, (BigDecimal) item.values().get("line_amount"), BigDecimal::add);
        }

        Map<Object, BigDecimal> rolledUpAcctTotal = new HashMap<>();
        for (RowSink.InMemory.DeferredUpdateRecord u : sink.deferredUpdates()) {
            if (u.tableId().name().equalsIgnoreCase("accounts")) {
                rolledUpAcctTotal.put(u.pkValues().get("acct_id"), (BigDecimal) u.fkUpdates().get("total_billed"));
            }
        }
        assertEquals(expectedAcctTotal.size(), rolledUpAcctTotal.size());
        for (var e : expectedAcctTotal.entrySet()) {
            assertEquals(0, e.getValue().compareTo(rolledUpAcctTotal.get(e.getKey())),
                    "3-level cascading rollup mismatch for account " + e.getKey());
        }

        // Verify class-table inheritance subtypes: auto_claims + home_claims == 40, zero overlap, valid VINs
        int autoRows = sink.rowsFor(TableId.of("public", "auto_claims")).size();
        int homeRows = sink.rowsFor(TableId.of("public", "home_claims")).size();
        assertEquals(40, autoRows + homeRows, "Every claim must route to exactly one subtype table");
        for (GeneratedRow ac : sink.rowsFor(TableId.of("public", "auto_claims"))) {
            assertTrue(RegulatoryIdGenerator.isValidVin(ac.values().get("vin").toString()));
        }
    }

    @Test
    void invariantEvaluatorDetectsViolationsAndFailsQualityGate() throws Exception {
        String ddl = """
                CREATE TABLE parents (id INT PRIMARY KEY, tier VARCHAR(16) NOT NULL);
                CREATE TABLE children (id INT PRIMARY KEY, parent_id INT NOT NULL REFERENCES parents(id));
                """;
        String yaml = """
                name: intentional-failure-test
                dialect: POSTGRESQL
                seed: 1
                tables:
                  parents:
                    rows: 10
                    columns:
                      id: { type: SEQUENCE, start: 1 }
                      tier: { type: CONSTANT, constantValue: "ENTERPRISE" }
                  children:
                    parentTable: parents
                    minPerParent: 0
                    maxPerParent: 0
                    columns:
                      id: { type: SEQUENCE, start: 1 }
                invariants:
                  - name: "ENTERPRISE must have >= 1 child"
                    type: PARENT_CHILD_CARDINALITY
                    table: parents
                    childTable: children
                    when: "#row['tier'] == 'ENTERPRISE'"
                    minCount: 1
                """;

        SchemaModel schema = parser.parse(ddl, DialectType.POSTGRESQL);
        ProjectConfig config = loader.parseYaml(yaml);
        QualityReport report = generator.generate(schema, config, new RowSink.InMemory());

        assertFalse(report.allAssertionsPassed(), "Expected broken invariant to fail quality gate");
        assertEquals(1, report.assertions().size());
        assertFalse(report.assertions().getFirst().passed());
        assertTrue(report.assertions().getFirst().details().contains("10 violation(s)"));
    }

    @Test
    void regulatoryChecksumGeneratorsPassMathematicalValidators() {
        RandomGenerator rng = new SplittableRandom(12345L);
        for (int i = 0; i < 500; i++) {
            assertTrue(RegulatoryIdGenerator.isValidLuhn(RegulatoryIdGenerator.generateLuhnTestCard(rng)));
            assertTrue(RegulatoryIdGenerator.isValidAbaRouting(RegulatoryIdGenerator.generateAbaRoutingNumber(rng)));
            assertTrue(RegulatoryIdGenerator.isValidIban(RegulatoryIdGenerator.generateValidIban(rng)));
            assertTrue(RegulatoryIdGenerator.isValidNpi(RegulatoryIdGenerator.generateNpi(rng)));
            assertTrue(RegulatoryIdGenerator.isValidVin(RegulatoryIdGenerator.generateVin(rng)));
            assertTrue(RegulatoryIdGenerator.isValidCusip(RegulatoryIdGenerator.generateCusip(rng)));
            assertTrue(RegulatoryIdGenerator.isValidIsin(RegulatoryIdGenerator.generateIsin(rng)));
            assertTrue(RegulatoryIdGenerator.isValidSsn(RegulatoryIdGenerator.generateValidSsn(rng)));
        }
    }

    @Test
    void preflightValidatorRejectsUnsafeSpelAndInvalidRules() {
        String ddl = """
                CREATE TABLE t_parent (id INT PRIMARY KEY, tier VARCHAR(10) NOT NULL);
                CREATE TABLE t_child (id INT PRIMARY KEY, parent_id INT REFERENCES t_parent(id), a VARCHAR(10) NOT NULL, b VARCHAR(10));
                """;
        String badYaml = """
                name: bad-config
                dialect: POSTGRESQL
                tables:
                  t_child:
                    parentCardinalityRules:
                      - name: "Unsafe SpEL"
                        when: "T(java.lang.Runtime).getRuntime().exec('id')"
                        minPerParent: 5
                        maxPerParent: 2
                    exclusiveGroups:
                      - name: "Non-nullable XOR"
                        columns: [a, b]
                """;

        SchemaModel schema = parser.parse(ddl, DialectType.POSTGRESQL);
        ProjectConfig config = loader.parseYaml(badYaml);
        List<String> issues = loader.validate(schema, config);

        assertTrue(issues.stream().anyMatch(s -> s.contains("Forbidden SpEL")), "Expected forbidden SpEL rejection: " + issues);
        assertTrue(issues.stream().anyMatch(s -> s.contains("maxPerParent")), "Expected bounds error: " + issues);
        assertTrue(issues.stream().anyMatch(s -> s.contains("must be nullable")), "Expected non-nullable XOR error: " + issues);
    }

    @Test
    void fiftyTableEnterpriseSchemaScaleProjectionEvictionAndDeterminism() throws Exception {
        StringBuilder ddl = new StringBuilder();
        ddl.append("CREATE TABLE t0 (id INT PRIMARY KEY, tier VARCHAR(10) NOT NULL, unused_blob VARCHAR(200));\n");
        for (int i = 1; i < 50; i++) {
            int parent = (i <= 5) ? 0 : (i - 1);
            ddl.append(String.format(Locale.ROOT,
                    "CREATE TABLE t%d (id INT PRIMARY KEY, parent_id INT NOT NULL REFERENCES t%d(id), tag VARCHAR(20) NOT NULL, pct DECIMAL(5,2));\n",
                    i, parent));
        }

        ProjectConfig cfg = new ProjectConfig();
        cfg.setName("fifty-table-scale");
        cfg.setDialect(DialectType.POSTGRESQL);
        cfg.setSeed(4242L);
        cfg.setDefaultRows(10);

        TableConfig rootCfg = new TableConfig();
        rootCfg.setRows(15);
        ColumnRuleConfig tierRule = new ColumnRuleConfig();
        tierRule.setType(GeneratorType.CODE_SET);
        tierRule.setValues(List.of(
                new ColumnRuleConfig.WeightedValue("GOLD", 60),
                new ColumnRuleConfig.WeightedValue("BASIC", 40)));
        rootCfg.getColumns().put("tier", tierRule);
        cfg.getTables().put("t0", rootCfg);

        // Configure conditional cardinality + #parent['tier'] + siblingSplit on t1
        TableConfig t1Cfg = new TableConfig();
        t1Cfg.setParentTable("t0");
        t1Cfg.setParentCardinalityRules(List.of(
                ParentCardinalityRuleConfig.of("Gold gets 2", "#parent['tier'] == 'GOLD'", 2, 2),
                ParentCardinalityRuleConfig.of("Basic gets 1", "#parent['tier'] == 'BASIC'", 1, 1)
        ));
        SiblingSplitConfig split = new SiblingSplitConfig();
        split.setName("Split 100");
        split.setColumn("pct");
        split.setTargetTotal(new BigDecimal("100.00"));
        split.setScale(2);
        t1Cfg.setSiblingSplits(List.of(split));
        ColumnRuleConfig tagRule = new ColumnRuleConfig();
        tagRule.setType(GeneratorType.COMPUTED);
        tagRule.setExpression("#parent['tier'] + '-CHILD'");
        t1Cfg.getColumns().put("tag", tagRule);
        cfg.getTables().put("t1", t1Cfg);

        // Verify selective projection & auto-eviction schedule on 50-table plan
        SchemaModel schema = parser.parse(ddl.toString(), DialectType.POSTGRESQL);
        GenerationPlan plan = new DependencyPlanner().plan(schema, cfg);
        ParentProjectionAnalyzer.ProjectionPlan proj = ParentProjectionAnalyzer.analyze(plan, cfg);

        TableId t0Id = TableId.of("public", "t0");
        Set<String> t0Retained = proj.retainedColumns(t0Id);
        assertTrue(t0Retained.contains("id") || t0Retained.contains("ID"));
        assertTrue(t0Retained.contains("tier"));
        assertFalse(t0Retained.contains("unused_blob"), "Unreferenced columns must NOT be retained in parent pool");
        assertTrue(proj.lastConsumerIndexByParent().get(t0Id) < 49,
                "t0 pool should be evicted well before the 50th table completes");

        // Verify deterministic reproducibility across two runs
        RowSink.InMemory sink1 = new RowSink.InMemory();
        RowSink.InMemory sink2 = new RowSink.InMemory();
        QualityReport r1 = generator.generate(schema, cfg, sink1);
        QualityReport r2 = generator.generate(schema, cfg, sink2);

        assertEquals(50, r1.tables().size());
        assertEquals(r1.totalRowsGenerated(), r2.totalRowsGenerated());
        assertEquals(sink1.rowsFor(TableId.of("public", "t1")), sink2.rowsFor(TableId.of("public", "t1")));
        assertEquals(sink1.rowsFor(TableId.of("public", "t49")), sink2.rowsFor(TableId.of("public", "t49")));
    }

    @Test
    void perParentSiblingSlotCapsAndParentExpressionSplitTotals() throws Exception {
        String ddl = """
                CREATE TABLE workspaces (
                    ws_id        INT PRIMARY KEY,
                    tier         VARCHAR(16) NOT NULL,
                    invoice_amt  DECIMAL(10,2) NOT NULL
                );
                CREATE TABLE team_members (
                    member_id    INT PRIMARY KEY,
                    ws_id        INT NOT NULL REFERENCES workspaces(ws_id),
                    slot_seq     INT NOT NULL,
                    role         VARCHAR(16) NOT NULL
                );
                CREATE TABLE split_payments (
                    split_id     INT PRIMARY KEY,
                    ws_id        INT NOT NULL REFERENCES workspaces(ws_id),
                    paid_amount  DECIMAL(10,2) NOT NULL
                );
                """;
        String yaml = """
                name: slots-and-parent-split
                dialect: POSTGRESQL
                seed: 314
                tables:
                  workspaces:
                    rows: 40
                    columns:
                      ws_id: { type: SEQUENCE, start: 1 }
                      tier: { type: CONSTANT, constantValue: "ENTERPRISE" }
                      invoice_amt: { type: RANGE, min: 50.00, max: 500.00, scale: 2 }
                  team_members:
                    parentTable: workspaces
                    lifecycleChain:
                      sequenceColumn: slot_seq
                      steps:
                        - name: "Workspace owner"
                          minCount: 1
                          maxCount: 1
                          columnOverrides:
                            role: { type: CONSTANT, constantValue: "OWNER" }
                        - name: "Optional single billing admin"
                          minCount: 0
                          maxCount: 1
                          probability: 0.65
                          columnOverrides:
                            role: { type: CONSTANT, constantValue: "BILLING_ADMIN" }
                        - name: "Standard members"
                          minCount: 1
                          maxCount: 3
                          columnOverrides:
                            role: { type: CONSTANT, constantValue: "MEMBER" }
                    columns:
                      member_id: { type: SEQUENCE, start: 1 }
                  split_payments:
                    parentTable: workspaces
                    minPerParent: 2
                    maxPerParent: 4
                    siblingSplits:
                      - name: "Split payments sum exactly to invoice_amt"
                        column: paid_amount
                        targetTotalExpression: "#parent['invoice_amt']"
                        scale: 2
                        minShare: 1.00
                    columns:
                      split_id: { type: SEQUENCE, start: 1 }
                invariants:
                  - name: "First member slot is always OWNER"
                    type: LIFECYCLE_ORDER
                    table: team_members
                    orderByColumn: slot_seq
                    firstMatchExpression: "#row['role'] == 'OWNER'"
                  - name: "Split payments equal parent invoice_amt"
                    type: SIBLING_SUM
                    table: split_payments
                    sumColumn: paid_amount
                    expectedTotalExpression: "#row['invoice_amt']"
                    tolerance: 0.00
                """;

        SchemaModel schema = parser.parse(ddl, DialectType.POSTGRESQL);
        ProjectConfig config = loader.parseYaml(yaml);
        RowSink.InMemory sink = new RowSink.InMemory();

        QualityReport report = generator.generate(schema, config, sink);
        assertTrue(report.allAssertionsPassed(), "Expected slot & split invariants to pass: " + report.assertions());

        // Verify per-workspace slot caps: exactly 1 OWNER, <= 1 BILLING_ADMIN, 1..3 MEMBER
        Map<Object, Map<String, Integer>> countsByWs = new HashMap<>();
        for (GeneratedRow m : sink.rowsFor(TableId.of("public", "team_members"))) {
            countsByWs.computeIfAbsent(m.values().get("ws_id"), _ -> new HashMap<>())
                    .merge(m.values().get("role").toString(), 1, Integer::sum);
        }
        assertEquals(40, countsByWs.size());
        for (var e : countsByWs.entrySet()) {
            assertEquals(1, e.getValue().getOrDefault("OWNER", 0), "Every workspace must have exactly 1 OWNER");
            assertTrue(e.getValue().getOrDefault("BILLING_ADMIN", 0) <= 1, "At most 1 BILLING_ADMIN per workspace");
            int members = e.getValue().getOrDefault("MEMBER", 0);
            assertTrue(members >= 1 && members <= 3, "Expected 1..3 MEMBER rows, got " + members);
        }
    }
}
