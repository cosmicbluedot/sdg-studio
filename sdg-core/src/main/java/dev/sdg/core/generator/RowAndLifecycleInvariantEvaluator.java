package dev.sdg.core.generator;

import dev.sdg.core.config.BusinessInvariantConfig;
import dev.sdg.core.config.StateMachineConfig;
import dev.sdg.core.generator.InvariantEvaluator.Monitor;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;

import java.util.*;

import static dev.sdg.core.generator.InvariantEvaluator.MAX_SAMPLE_VIOLATIONS;
import static dev.sdg.core.generator.InvariantEvaluator.compareFlexible;
import static dev.sdg.core.generator.InvariantEvaluator.extractTuple;
import static dev.sdg.core.generator.InvariantEvaluator.labelOf;

/**
 * Package-private collaborator supplying row-level and event-chain monitors for
 * {@link InvariantEvaluator}: row predicates, logical unique keys, exclusive-arc XOR groups,
 * ordered lifecycle chains, and finite state machine walks.
 */
final class RowAndLifecycleInvariantEvaluator {

    private RowAndLifecycleInvariantEvaluator() {}

    static Monitor rowPredicate(BusinessInvariantConfig inv, TableDef table) {
        return new RowPredicateMonitor(inv, table);
    }

    static Monitor logicalUnique(BusinessInvariantConfig inv, TableDef table) {
        return new LogicalUniqueMonitor(inv, table);
    }

    static Monitor exclusiveGroup(BusinessInvariantConfig inv, TableDef table) {
        return new ExclusiveGroupMonitor(inv, table);
    }

    static Monitor lifecycleOrder(BusinessInvariantConfig inv, TableDef childDef, ForeignKeyDef fk) {
        return new LifecycleOrderMonitor(inv, childDef, fk);
    }

    static Monitor stateMachine(
            BusinessInvariantConfig inv,
            TableDef childDef,
            ForeignKeyDef fk,
            StateMachineConfig fallbackSm
    ) {
        return new StateMachineMonitor(inv, childDef, fk, fallbackSm);
    }

    private static final class RowPredicateMonitor implements Monitor {
        private final BusinessInvariantConfig inv;
        private final TableId targetId;
        private long checked = 0;
        private long violations = 0;

        RowPredicateMonitor(BusinessInvariantConfig inv, TableDef table) {
            this.inv = inv;
            this.targetId = table.id();
        }

        @Override
        public void onRow(TableDef table, Map<String, Object> row, ParentContext parentCtx) {
            if (!table.id().equals(targetId)) return;
            if (inv.getWhen() != null && !inv.getWhen().isBlank()
                    && !SpelExpressionEvaluator.SHARED.evaluateBoolean(inv.getWhen(), row, parentCtx)) {
                return;
            }
            checked++;
            if (!SpelExpressionEvaluator.SHARED.evaluateBoolean(inv.getExpression(), row, parentCtx)) {
                violations++;
            }
        }

        @Override
        public QualityReport.AssertionResult finish() {
            boolean pass = violations == 0;
            String details = pass
                    ? "0 violations across " + checked + " rows (100% legal)"
                    : violations + " violation(s) out of " + checked + " rows failed '" + inv.getExpression() + "'";
            return new QualityReport.AssertionResult(labelOf(inv), targetId.qualifiedName(), pass, details);
        }
    }

    private static final class LogicalUniqueMonitor implements Monitor {
        private final BusinessInvariantConfig inv;
        private final TableId targetId;
        private final Set<List<Object>> seen = new HashSet<>();
        private long checked = 0;
        private long duplicates = 0;

        LogicalUniqueMonitor(BusinessInvariantConfig inv, TableDef table) {
            this.inv = inv;
            this.targetId = table.id();
        }

        @Override
        public void onRow(TableDef table, Map<String, Object> row, ParentContext parentCtx) {
            if (!table.id().equals(targetId)) return;
            if (inv.getWhen() != null && !inv.getWhen().isBlank()
                    && !SpelExpressionEvaluator.SHARED.evaluateBoolean(inv.getWhen(), row, parentCtx)) {
                return;
            }
            checked++;
            List<Object> key = extractTuple(row, inv.getColumns());
            if (!seen.add(key)) duplicates++;
        }

        @Override
        public QualityReport.AssertionResult finish() {
            boolean pass = duplicates == 0;
            String details = pass
                    ? "0 duplicates across " + checked + " rows (100% unique)"
                    : duplicates + " duplicate key(s) out of " + checked + " rows on " + inv.getColumns();
            return new QualityReport.AssertionResult(labelOf(inv), targetId.qualifiedName(), pass, details);
        }
    }

    private static final class ExclusiveGroupMonitor implements Monitor {
        private final BusinessInvariantConfig inv;
        private final TableId targetId;
        private final boolean required;
        private long checked = 0;
        private long violations = 0;

        ExclusiveGroupMonitor(BusinessInvariantConfig inv, TableDef table) {
            this.inv = inv;
            this.targetId = table.id();
            this.required = inv.getRequired() == null || inv.getRequired();
        }

        @Override
        public void onRow(TableDef table, Map<String, Object> row, ParentContext parentCtx) {
            if (!table.id().equals(targetId)) return;
            if (inv.getWhen() != null && !inv.getWhen().isBlank()
                    && !SpelExpressionEvaluator.SHARED.evaluateBoolean(inv.getWhen(), row, parentCtx)) {
                return;
            }
            checked++;
            int nonNull = 0;
            for (String col : inv.getColumns()) {
                if (CaseInsensitiveRowView.getCI(row, col) != null) nonNull++;
            }
            boolean ok = required ? (nonNull == 1) : (nonNull <= 1);
            if (!ok) violations++;
        }

        @Override
        public QualityReport.AssertionResult finish() {
            boolean pass = violations == 0;
            String details = pass
                    ? "0 XOR violations across " + checked + " rows (100% legal)"
                    : violations + " row(s) out of " + checked + " violated XOR group " + inv.getColumns();
            return new QualityReport.AssertionResult(labelOf(inv), targetId.qualifiedName(), pass, details);
        }
    }

    private static final class LifecycleOrderMonitor implements Monitor {
        private record EventPoint(Object orderKey, long arrival, Object dateVal, boolean firstMatch, boolean lastMatch) {}

        private final BusinessInvariantConfig inv;
        private final TableDef childDef;
        private final ForeignKeyDef fk;
        private final Map<List<Object>, List<EventPoint>> eventsByParent = new LinkedHashMap<>();
        private long arrivalSeq = 0;

        LifecycleOrderMonitor(BusinessInvariantConfig inv, TableDef childDef, ForeignKeyDef fk) {
            this.inv = inv;
            this.childDef = childDef;
            this.fk = fk;
        }

        @Override
        public void onRow(TableDef table, Map<String, Object> row, ParentContext parentCtx) {
            if (!table.id().equals(childDef.id()) || fk == null) return;
            List<Object> key = extractTuple(row, fk.sourceColumns());
            Object orderKey = (inv.getOrderByColumn() != null && !inv.getOrderByColumn().isBlank())
                    ? CaseInsensitiveRowView.getCI(row, inv.getOrderByColumn()) : null;
            Object dateVal = (inv.getMonotonicDateColumn() != null && !inv.getMonotonicDateColumn().isBlank())
                    ? CaseInsensitiveRowView.getCI(row, inv.getMonotonicDateColumn()) : null;
            boolean firstOk = inv.getFirstMatchExpression() == null || inv.getFirstMatchExpression().isBlank()
                    || SpelExpressionEvaluator.SHARED.evaluateBoolean(inv.getFirstMatchExpression(), row, parentCtx);
            boolean lastOk = inv.getLastMatchExpression() == null || inv.getLastMatchExpression().isBlank()
                    || SpelExpressionEvaluator.SHARED.evaluateBoolean(inv.getLastMatchExpression(), row, parentCtx);
            eventsByParent.computeIfAbsent(key, _ -> new ArrayList<>())
                    .add(new EventPoint(orderKey, arrivalSeq++, dateVal, firstOk, lastOk));
        }

        @Override
        public QualityReport.AssertionResult finish() {
            if (fk == null) {
                return new QualityReport.AssertionResult(labelOf(inv), childDef.id().qualifiedName(), false,
                        "No foreign key found on " + childDef.id() + " to group lifecycle chains");
            }
            long violations = 0;
            List<String> samples = new ArrayList<>();
            for (Map.Entry<List<Object>, List<EventPoint>> e : eventsByParent.entrySet()) {
                List<EventPoint> pts = e.getValue();
                if (pts.isEmpty()) continue;
                pts.sort((a, b) -> {
                    if (a.orderKey() != null && b.orderKey() != null) {
                        int cmp = compareFlexible(a.orderKey(), b.orderKey());
                        if (cmp != 0) return cmp;
                    }
                    return Long.compare(a.arrival(), b.arrival());
                });

                boolean bad = false;
                String reason = null;
                if (inv.getFirstMatchExpression() != null && !inv.getFirstMatchExpression().isBlank()
                        && !pts.getFirst().firstMatch()) {
                    bad = true;
                    reason = "first event failed '" + inv.getFirstMatchExpression() + "'";
                }
                if (!bad && inv.getLastMatchExpression() != null && !inv.getLastMatchExpression().isBlank()
                        && !pts.getLast().lastMatch()) {
                    bad = true;
                    reason = "last event failed '" + inv.getLastMatchExpression() + "'";
                }
                if (!bad && inv.getMonotonicDateColumn() != null && !inv.getMonotonicDateColumn().isBlank()) {
                    Object prevDate = null;
                    for (EventPoint p : pts) {
                        if (prevDate != null && p.dateVal() != null && compareFlexible(p.dateVal(), prevDate) < 0) {
                            bad = true;
                            reason = "non-monotonic " + inv.getMonotonicDateColumn() + " (" + p.dateVal() + " < " + prevDate + ")";
                            break;
                        }
                        if (p.dateVal() != null) prevDate = p.dateVal();
                    }
                }
                if (bad) {
                    violations++;
                    if (samples.size() < MAX_SAMPLE_VIOLATIONS) {
                        samples.add("parent=" + e.getKey() + ": " + reason);
                    }
                }
            }
            boolean pass = violations == 0;
            String details = pass
                    ? "0 violations across " + eventsByParent.size() + " lifecycle chains (100% legal)"
                    : violations + " violation(s) out of " + eventsByParent.size()
                            + " lifecycle chains (" + String.join("; ", samples) + ")";
            return new QualityReport.AssertionResult(labelOf(inv), childDef.id().qualifiedName(), pass, details);
        }
    }

    private static final class StateMachineMonitor implements Monitor {
        private record StateEvent(Object orderKey, long arrival, String state, Object dateVal) {}

        private final BusinessInvariantConfig inv;
        private final TableDef childDef;
        private final ForeignKeyDef fk;
        private final String stateCol;
        private final String orderCol;
        private final String dateCol;
        private final String initialState;
        private final Set<String> explicitTerminalStates;
        private final Map<String, Set<String>> allowedUpper;
        private final Map<List<Object>, List<StateEvent>> eventsByParent = new LinkedHashMap<>();
        private long arrivalSeq = 0;

        StateMachineMonitor(
                BusinessInvariantConfig inv,
                TableDef childDef,
                ForeignKeyDef fk,
                StateMachineConfig fallbackSm
        ) {
            this.inv = inv;
            this.childDef = childDef;
            this.fk = fk;
            this.stateCol = firstNonBlank(inv.getStateColumn(), fallbackSm != null ? fallbackSm.getStateColumn() : null);
            this.orderCol = firstNonBlank(inv.getOrderByColumn(), fallbackSm != null ? fallbackSm.getSequenceColumn() : null);
            this.dateCol = firstNonBlank(inv.getMonotonicDateColumn(), fallbackSm != null ? fallbackSm.getDateColumn() : null);
            this.initialState = firstNonBlank(inv.getInitialState(), fallbackSm != null ? fallbackSm.getInitialState() : null);

            Set<String> terms = new HashSet<>();
            for (String t : inv.getTerminalStates()) {
                if (t != null && !t.isBlank()) terms.add(t.trim().toUpperCase(Locale.ROOT));
            }
            this.explicitTerminalStates = terms;

            Map<String, Set<String>> allowed = new HashMap<>();
            if (!inv.getAllowedTransitions().isEmpty()) {
                for (Map.Entry<String, List<String>> e : inv.getAllowedTransitions().entrySet()) {
                    Set<String> targets = new HashSet<>();
                    if (e.getValue() != null) {
                        for (String to : e.getValue()) {
                            if (to != null && !to.isBlank()) targets.add(to.trim().toUpperCase(Locale.ROOT));
                        }
                    }
                    allowed.put(e.getKey().trim().toUpperCase(Locale.ROOT), targets);
                }
            } else if (fallbackSm != null) {
                for (StateMachineConfig.StateConfig st : fallbackSm.getStates()) {
                    if (st.getName() == null || st.getName().isBlank()) continue;
                    Set<String> targets = new HashSet<>();
                    for (StateMachineConfig.TransitionConfig tr : st.getTransitions()) {
                        if (tr.getTo() != null && !tr.getTo().isBlank()) {
                            targets.add(tr.getTo().trim().toUpperCase(Locale.ROOT));
                        }
                    }
                    allowed.put(st.getName().trim().toUpperCase(Locale.ROOT), targets);
                }
            }
            this.allowedUpper = allowed;
        }

        @Override
        public void onRow(TableDef table, Map<String, Object> row, ParentContext parentCtx) {
            if (!table.id().equals(childDef.id()) || fk == null || stateCol == null) return;
            List<Object> key = extractTuple(row, fk.sourceColumns());
            Object rawState = CaseInsensitiveRowView.getCI(row, stateCol);
            String state = rawState != null ? rawState.toString().trim() : "";
            Object orderKey = orderCol != null ? CaseInsensitiveRowView.getCI(row, orderCol) : null;
            Object dateVal = dateCol != null ? CaseInsensitiveRowView.getCI(row, dateCol) : null;
            eventsByParent.computeIfAbsent(key, _ -> new ArrayList<>())
                    .add(new StateEvent(orderKey, arrivalSeq++, state, dateVal));
        }

        @Override
        public QualityReport.AssertionResult finish() {
            if (fk == null || stateCol == null) {
                return new QualityReport.AssertionResult(labelOf(inv), childDef.id().qualifiedName(), false,
                        "StateMachine invariant requires a foreign key and stateColumn on " + childDef.id());
            }
            long violations = 0;
            List<String> samples = new ArrayList<>();
            for (Map.Entry<List<Object>, List<StateEvent>> e : eventsByParent.entrySet()) {
                List<StateEvent> events = e.getValue();
                if (events.isEmpty()) continue;
                events.sort((a, b) -> {
                    if (a.orderKey() != null && b.orderKey() != null) {
                        int cmp = compareFlexible(a.orderKey(), b.orderKey());
                        if (cmp != 0) return cmp;
                    }
                    return Long.compare(a.arrival(), b.arrival());
                });

                String reason = null;
                if (initialState != null && !events.getFirst().state().equalsIgnoreCase(initialState)) {
                    reason = "started in '" + events.getFirst().state() + "' instead of '" + initialState + "'";
                }
                if (reason == null && !allowedUpper.isEmpty()) {
                    for (int i = 1; i < events.size(); i++) {
                        String from = events.get(i - 1).state().toUpperCase(Locale.ROOT);
                        String to = events.get(i).state().toUpperCase(Locale.ROOT);
                        Set<String> validTargets = allowedUpper.getOrDefault(from, Set.of());
                        if (!validTargets.contains(to)) {
                            reason = "illegal transition " + events.get(i - 1).state() + " -> " + events.get(i).state();
                            break;
                        }
                    }
                }
                if (reason == null && dateCol != null) {
                    Object prevDate = null;
                    for (StateEvent ev : events) {
                        if (prevDate != null && ev.dateVal() != null && compareFlexible(ev.dateVal(), prevDate) < 0) {
                            reason = "non-monotonic " + dateCol + " (" + ev.dateVal() + " < " + prevDate + ")";
                            break;
                        }
                        if (ev.dateVal() != null) prevDate = ev.dateVal();
                    }
                }
                if (reason == null && !explicitTerminalStates.isEmpty()
                        && !explicitTerminalStates.contains(events.getLast().state().toUpperCase(Locale.ROOT))) {
                    reason = "ended in non-terminal state '" + events.getLast().state() + "'";
                }
                if (reason != null) {
                    violations++;
                    if (samples.size() < MAX_SAMPLE_VIOLATIONS) {
                        samples.add("parent=" + e.getKey() + ": " + reason);
                    }
                }
            }
            boolean pass = violations == 0;
            String details = pass
                    ? "0 illegal transitions across " + eventsByParent.size() + " state-machine walks (100% valid)"
                    : violations + " invalid walk(s) out of " + eventsByParent.size()
                            + " (" + String.join("; ", samples) + ")";
            return new QualityReport.AssertionResult(labelOf(inv), childDef.id().qualifiedName(), pass, details);
        }

        private static String firstNonBlank(String a, String b) {
            if (a != null && !a.isBlank()) return a;
            if (b != null && !b.isBlank()) return b;
            return null;
        }
    }
}
