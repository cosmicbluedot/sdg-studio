package dev.sdg.core.masking;

import dev.sdg.core.api.PublicApi;
import dev.sdg.core.config.MaskingConfig;
import dev.sdg.core.generator.DataMasker;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Fail-closed PII policy gate evaluator that always runs {@link DataMasker#detectPiiColumns(Collection)}
 * across the schema (never skipped when a saved or request mask map already exists), verifies every
 * detected PII column is masked or backed by a DPO-signed exemption, and checks every
 * {@link ForeignKeyDef} for parent/child masking strategy drift.
 */
@PublicApi
public final class PiiPolicyGateEvaluator {

    private PiiPolicyGateEvaluator() {}

    public enum ColumnPolicyStatus {
        MASKED_FPE,
        MASKED_HMAC,
        MASKED_SYNTHETIC,
        EXEMPTED,
        UNMASKED_BLOCKER,
        FK_DRIFT_WARNING
    }

    public record PiiColumnFinding(
            String table,
            String column,
            String piiCategory,
            DataMasker.MaskStrategy detectedStrategy,
            DataMasker.MaskStrategy configuredStrategy,
            boolean exempted,
            String exemptionReason,
            boolean fkCoherenceDrift,
            String fkCoherenceDetail,
            ColumnPolicyStatus status
    ) {
        public String qualifiedColumn() {
            return table + "." + column;
        }
    }

    public record PiiPolicyReport(
            int totalTablesEvaluated,
            int detectedPiiColumns,
            int maskedColumns,
            int exemptedColumns,
            int unmaskedBlockers,
            int fkDriftWarnings,
            List<PiiColumnFinding> findings
    ) {
        public PiiPolicyReport {
            findings = findings == null ? List.of() : List.copyOf(findings);
        }

        public boolean passed() {
            return unmaskedBlockers == 0;
        }

        public boolean passedStrict() {
            return unmaskedBlockers == 0 && fkDriftWarnings == 0;
        }

        public List<PiiColumnFinding> blockerFindings() {
            return findings.stream()
                    .filter(f -> f.status() == ColumnPolicyStatus.UNMASKED_BLOCKER)
                    .toList();
        }

        public List<PiiColumnFinding> fkDriftFindings() {
            return findings.stream()
                    .filter(PiiColumnFinding::fkCoherenceDrift)
                    .toList();
        }
    }

    public static PiiPolicyReport evaluate(SchemaModel schema, MaskingConfig masking) {
        Map<String, Map<String, DataMasker.MaskStrategy>> configured =
                masking != null ? masking.getTables() : Map.of();
        Map<String, Map<String, String>> exemptions =
                masking != null ? masking.getExemptions() : Map.of();
        List<String> included = masking != null ? masking.getIncludedTables() : List.of();
        return evaluate(schema, configured, exemptions, included);
    }

    public static PiiPolicyReport evaluate(
            SchemaModel schema,
            Map<String, Map<String, DataMasker.MaskStrategy>> configuredMasks,
            Map<String, Map<String, String>> exemptions,
            Collection<String> includedTables
    ) {
        Objects.requireNonNull(schema, "schema must not be null");
        Map<String, Map<String, DataMasker.MaskStrategy>> masks =
                configuredMasks != null ? configuredMasks : Map.of();
        Map<String, Map<String, String>> exemptionMap =
                exemptions != null ? exemptions : Map.of();

        List<TableDef> targetTables = selectTargetTables(schema, includedTables);
        Map<String, TableDef> tableByQualifiedUpper = new LinkedHashMap<>();
        for (TableDef t : targetTables) {
            tableByQualifiedUpper.put(t.id().qualifiedName().toUpperCase(Locale.ROOT), t);
        }

        // Always detect PII columns across the full target schema — never bypassed by saved/request masks.
        List<DataMasker.DetectedPiiColumn> detected = DataMasker.detectPiiColumns(targetTables);
        Map<String, MutableFinding> findingsByKey = new LinkedHashMap<>();

        for (DataMasker.DetectedPiiColumn pii : detected) {
            TableDef table = tableByQualifiedUpper.get(pii.table().toUpperCase(Locale.ROOT));
            DataMasker.MaskStrategy configured = table != null
                    ? findConfiguredStrategy(masks, table, pii.column())
                    : findConfiguredStrategyByName(masks, pii.table(), pii.column());
            String reason = table != null
                    ? findExemptionReason(exemptionMap, table, pii.column())
                    : findExemptionReasonByName(exemptionMap, pii.table(), pii.column());
            boolean isExempted = reason != null && !reason.isBlank();

            ColumnPolicyStatus status;
            if (configured != null) {
                status = classifyMaskedStatus(configured);
            } else if (isExempted) {
                status = ColumnPolicyStatus.EXEMPTED;
            } else {
                status = ColumnPolicyStatus.UNMASKED_BLOCKER;
            }

            String key = findingKey(pii.table(), pii.column());
            findingsByKey.put(key, new MutableFinding(
                    pii.table(),
                    pii.column(),
                    categoryFor(pii.strategy()),
                    pii.strategy(),
                    configured,
                    isExempted,
                    isExempted ? reason.trim() : null,
                    status
            ));
        }

        // Inspect every ForeignKeyDef in the target tables for parent/child masking strategy coherence drift.
        for (TableDef childTable : targetTables) {
            for (ForeignKeyDef fk : childTable.foreignKeys()) {
                Optional<TableDef> parentOpt = schema.findTable(fk.targetTable());
                TableDef parentTable = parentOpt.orElse(null);
                String childTableName = childTable.id().qualifiedName();
                String parentTableName = parentTable != null
                        ? parentTable.id().qualifiedName()
                        : fk.targetTable().qualifiedName();

                int pairCount = Math.min(fk.sourceColumns().size(), fk.targetColumns().size());
                for (int i = 0; i < pairCount; i++) {
                    String childCol = fk.sourceColumns().get(i);
                    String parentCol = fk.targetColumns().get(i);

                    DataMasker.MaskStrategy childStrat = findConfiguredStrategy(masks, childTable, childCol);
                    DataMasker.MaskStrategy parentStrat = parentTable != null
                            ? findConfiguredStrategy(masks, parentTable, parentCol)
                            : findConfiguredStrategyByName(masks, parentTableName, parentCol);

                    Optional<DataMasker.MaskStrategy> childDetected = childTable.findColumn(childCol)
                            .flatMap(DataMasker::detectPiiStrategy);
                    Optional<DataMasker.MaskStrategy> parentDetected = parentTable != null
                            ? parentTable.findColumn(parentCol).flatMap(DataMasker::detectPiiStrategy)
                            : Optional.empty();

                    boolean involvesPiiOrMask = childStrat != null
                            || parentStrat != null
                            || childDetected.isPresent()
                            || parentDetected.isPresent();

                    if (involvesPiiOrMask && !Objects.equals(childStrat, parentStrat)) {
                        String detail = "FK " + fk.name() + ": child " + childTableName + "." + childCol
                                + " (" + strategyLabel(childStrat) + ") differs from referenced parent "
                                + parentTableName + "." + parentCol + " (" + strategyLabel(parentStrat) + ")";
                        String key = findingKey(childTableName, childCol);
                        MutableFinding existing = findingsByKey.get(key);
                        if (existing != null) {
                            existing.addFkDrift(detail);
                            if (existing.status != ColumnPolicyStatus.UNMASKED_BLOCKER) {
                                existing.status = ColumnPolicyStatus.FK_DRIFT_WARNING;
                            }
                        } else {
                            String category = parentDetected.map(PiiPolicyGateEvaluator::categoryFor)
                                    .orElse("FOREIGN_KEY_COHERENCE");
                            String reason = findExemptionReason(exemptionMap, childTable, childCol);
                            boolean isExempted = reason != null && !reason.isBlank();
                            MutableFinding driftFinding = new MutableFinding(
                                    childTableName,
                                    childCol,
                                    category,
                                    childDetected.orElse(null),
                                    childStrat,
                                    isExempted,
                                    isExempted ? reason.trim() : null,
                                    ColumnPolicyStatus.FK_DRIFT_WARNING
                            );
                            driftFinding.addFkDrift(detail);
                            findingsByKey.put(key, driftFinding);
                        }
                    }
                }
            }
        }

        List<PiiColumnFinding> finalFindings = new ArrayList<>(findingsByKey.size());
        int maskedCount = 0;
        int exemptedCount = 0;
        int blockerCount = 0;
        int driftCount = 0;

        for (MutableFinding mf : findingsByKey.values()) {
            PiiColumnFinding f = mf.toRecord();
            finalFindings.add(f);
            if (f.detectedStrategy() != null) {
                if (f.configuredStrategy() != null) {
                    maskedCount++;
                } else if (f.exempted()) {
                    exemptedCount++;
                }
            }
            if (f.status() == ColumnPolicyStatus.UNMASKED_BLOCKER) {
                blockerCount++;
            }
            if (f.fkCoherenceDrift()) {
                driftCount++;
            }
        }

        return new PiiPolicyReport(
                targetTables.size(),
                detected.size(),
                maskedCount,
                exemptedCount,
                blockerCount,
                driftCount,
                finalFindings
        );
    }

    public static ColumnPolicyStatus classifyMaskedStatus(DataMasker.MaskStrategy strategy) {
        if (DataMasker.isFpe(strategy)) {
            return ColumnPolicyStatus.MASKED_FPE;
        }
        if (strategy == DataMasker.MaskStrategy.HASH_PRESERVE_FORMAT
                || strategy == DataMasker.MaskStrategy.ACCOUNT_CODE) {
            return ColumnPolicyStatus.MASKED_HMAC;
        }
        return ColumnPolicyStatus.MASKED_SYNTHETIC;
    }

    public static String categoryFor(DataMasker.MaskStrategy strategy) {
        if (strategy == null) return "PII";
        return switch (strategy) {
            case FIRST_NAME, LAST_NAME, FULL_NAME -> "PERSONAL_NAME";
            case EMAIL, EMAIL_PRESERVE_DOMAIN -> "EMAIL_ADDRESS";
            case PHONE -> "PHONE_NUMBER";
            case SSN, FPE_SSN -> "GOVERNMENT_ID";
            case ADDRESS, CITY, ZIP -> "PHYSICAL_ADDRESS";
            case CREDIT_CARD, FPE_CREDIT_CARD, FPE_IBAN, ACCOUNT_CODE -> "FINANCIAL_IDENTIFIER";
            case DATE_SHIFT -> "DATE_OF_BIRTH";
            case NUMERIC_NOISE -> "COMPENSATION_DATA";
            case COMPANY -> "ORGANIZATION";
            case TEXT_REDACT -> "FREE_TEXT_PII";
            default -> "PII";
        };
    }

    private static List<TableDef> selectTargetTables(SchemaModel schema, Collection<String> includedTables) {
        List<TableDef> all = schema.allTables();
        if (includedTables == null || includedTables.isEmpty()) {
            return all;
        }
        List<TableDef> matched = new ArrayList<>();
        for (TableDef t : all) {
            if (matchesAny(t, includedTables)) {
                matched.add(t);
            }
        }
        return matched;
    }

    private static boolean matchesAny(TableDef table, Collection<String> names) {
        for (String n : names) {
            if (n == null || n.isBlank()) continue;
            if (matchesTableKey(n.trim(), table)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesTableKey(String key, TableDef table) {
        return key.equalsIgnoreCase(table.id().qualifiedName())
                || key.equalsIgnoreCase(table.id().sqlName())
                || key.equalsIgnoreCase(table.id().name());
    }

    private static DataMasker.MaskStrategy findConfiguredStrategy(
            Map<String, Map<String, DataMasker.MaskStrategy>> masks,
            TableDef table,
            String colName
    ) {
        for (Map.Entry<String, Map<String, DataMasker.MaskStrategy>> e : masks.entrySet()) {
            if (e.getKey() != null && matchesTableKey(e.getKey().trim(), table) && e.getValue() != null) {
                DataMasker.MaskStrategy found = findColIgnoreCase(e.getValue(), colName);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static DataMasker.MaskStrategy findConfiguredStrategyByName(
            Map<String, Map<String, DataMasker.MaskStrategy>> masks,
            String tableName,
            String colName
    ) {
        for (Map.Entry<String, Map<String, DataMasker.MaskStrategy>> e : masks.entrySet()) {
            if (e.getKey() != null && e.getKey().trim().equalsIgnoreCase(tableName) && e.getValue() != null) {
                DataMasker.MaskStrategy found = findColIgnoreCase(e.getValue(), colName);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static String findExemptionReason(
            Map<String, Map<String, String>> exemptions,
            TableDef table,
            String colName
    ) {
        for (Map.Entry<String, Map<String, String>> e : exemptions.entrySet()) {
            if (e.getKey() != null && matchesTableKey(e.getKey().trim(), table) && e.getValue() != null) {
                String found = findColIgnoreCase(e.getValue(), colName);
                if (found != null && !found.isBlank()) return found;
            }
        }
        return null;
    }

    private static String findExemptionReasonByName(
            Map<String, Map<String, String>> exemptions,
            String tableName,
            String colName
    ) {
        for (Map.Entry<String, Map<String, String>> e : exemptions.entrySet()) {
            if (e.getKey() != null && e.getKey().trim().equalsIgnoreCase(tableName) && e.getValue() != null) {
                String found = findColIgnoreCase(e.getValue(), colName);
                if (found != null && !found.isBlank()) return found;
            }
        }
        return null;
    }

    private static <V> V findColIgnoreCase(Map<String, V> cols, String colName) {
        for (Map.Entry<String, V> e : cols.entrySet()) {
            if (e.getKey() != null && e.getKey().trim().equalsIgnoreCase(colName)) {
                return e.getValue();
            }
        }
        return null;
    }

    private static String findingKey(String table, String column) {
        return table.toUpperCase(Locale.ROOT) + "::" + column.toUpperCase(Locale.ROOT);
    }

    private static String strategyLabel(DataMasker.MaskStrategy strategy) {
        return strategy == null ? "NONE" : strategy.name();
    }

    private static final class MutableFinding {
        final String table;
        final String column;
        final String piiCategory;
        final DataMasker.MaskStrategy detectedStrategy;
        final DataMasker.MaskStrategy configuredStrategy;
        final boolean exempted;
        final String exemptionReason;
        boolean fkCoherenceDrift;
        final List<String> driftDetails = new ArrayList<>();
        ColumnPolicyStatus status;

        MutableFinding(
                String table,
                String column,
                String piiCategory,
                DataMasker.MaskStrategy detectedStrategy,
                DataMasker.MaskStrategy configuredStrategy,
                boolean exempted,
                String exemptionReason,
                ColumnPolicyStatus status
        ) {
            this.table = table;
            this.column = column;
            this.piiCategory = piiCategory;
            this.detectedStrategy = detectedStrategy;
            this.configuredStrategy = configuredStrategy;
            this.exempted = exempted;
            this.exemptionReason = exemptionReason;
            this.status = status;
        }

        void addFkDrift(String detail) {
            this.fkCoherenceDrift = true;
            if (detail != null && !detail.isBlank() && !driftDetails.contains(detail)) {
                driftDetails.add(detail);
            }
        }

        PiiColumnFinding toRecord() {
            String joinedDetail = driftDetails.isEmpty() ? null : String.join("; ", driftDetails);
            return new PiiColumnFinding(
                    table,
                    column,
                    piiCategory,
                    detectedStrategy,
                    configuredStrategy,
                    exempted,
                    exemptionReason,
                    fkCoherenceDrift,
                    joinedDetail,
                    status
            );
        }
    }
}
