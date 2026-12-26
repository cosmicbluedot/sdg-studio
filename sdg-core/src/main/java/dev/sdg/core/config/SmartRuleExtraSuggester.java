package dev.sdg.core.config;

import dev.sdg.core.config.SmartRuleSuggester.RuleSuggestion;
import dev.sdg.core.schema.*;

import java.util.*;

/**
 * Additional non-destructive suggestions for v0.8 invariants: PostgreSQL {@code EXCLUDE USING gist}
 * intervals, 40-country {@code LOCALE_IDENTITY} groups, and parent soft-delete cascades.
 */
final class SmartRuleExtraSuggester {

    private SmartRuleExtraSuggester() {}

    static boolean suggestLocaleIdentityGroup(
            TableDef table,
            String tableKey,
            TableConfig tc,
            Set<String> claimed,
            List<RuleSuggestion> suggestions
    ) {
        boolean alreadyHas = tc.getCorrelatedGroups().stream()
                .anyMatch(g -> "LOCALE_IDENTITY".equalsIgnoreCase(g.getType())
                        || "GLOBAL_ADDRESS".equalsIgnoreCase(g.getType()));
        if (alreadyHas) return true;

        Optional<ColumnDef> country = findCol(table, "country", "country_code", "country_iso");
        if (country.isEmpty()) return false;

        Optional<ColumnDef> currency = findCol(table, "currency", "currency_code", "iso_currency");
        Optional<ColumnDef> phone = findCol(table, "phone", "phone_number", "mobile", "telephone");
        Optional<ColumnDef> postal = findCol(table, "postal_code", "zip", "zip_code", "zipcode", "postcode");
        Optional<ColumnDef> state = findCol(table, "state", "state_code", "region", "province");
        Optional<ColumnDef> city = findCol(table, "city", "city_name");
        Optional<ColumnDef> street = findCol(table, "street", "street_address", "address_line1", "addr_line1");
        Optional<ColumnDef> tz = findCol(table, "timezone", "time_zone", "tz");
        Optional<ColumnDef> iban = findCol(table, "iban", "bank_iban");
        Optional<ColumnDef> bic = findCol(table, "bic", "swift", "swift_code");

        int secondaryMatches = (currency.isPresent() ? 1 : 0)
                + (phone.isPresent() ? 1 : 0)
                + (postal.isPresent() ? 1 : 0)
                + (state.isPresent() ? 1 : 0)
                + (tz.isPresent() ? 1 : 0)
                + (iban.isPresent() ? 1 : 0);
        if (secondaryMatches < 1) return false;

        TableConfig.CorrelatedGroupConfig grp = new TableConfig.CorrelatedGroupConfig();
        grp.setType("LOCALE_IDENTITY");
        addMapped(grp, "country", country, claimed);
        addMapped(grp, "currency", currency, claimed);
        addMapped(grp, "phone", phone, claimed);
        addMapped(grp, "postalCode", postal, claimed);
        addMapped(grp, "state", state, claimed);
        addMapped(grp, "city", city, claimed);
        addMapped(grp, "street", street, claimed);
        addMapped(grp, "timezone", tz, claimed);
        addMapped(grp, "iban", iban, claimed);
        addMapped(grp, "bic", bic, claimed);

        tc.getCorrelatedGroups().add(grp);
        suggestions.add(new RuleSuggestion(
                tableKey, String.join(", ", grp.getColumns().values()), "Correlated Group",
                "Link country, currency, phone, postal, timezone & IBAN consistently (LOCALE_IDENTITY)"
        ));
        return true;
    }

    static void suggestExclusionConstraints(
            TableDef table,
            String tableKey,
            TableConfig tc,
            List<RuleSuggestion> suggestions
    ) {
        if (table.exclusionConstraints().isEmpty()) return;
        for (ExclusionConstraintDef ec : table.exclusionConstraints()) {
            boolean alreadyCovered = tc.getNonOverlappingRanges().stream().anyMatch(nr ->
                    ec.startColumn().equalsIgnoreCase(nr.getStartColumn())
                            && ec.endColumn().equalsIgnoreCase(nr.getEndColumn()));
            if (alreadyCovered) continue;

            NonOverlappingRangeConfig nr = new NonOverlappingRangeConfig();
            nr.setName(ec.name() != null ? ec.name() : "excl_" + ec.startColumn());
            nr.setPartitionColumns(new ArrayList<>(ec.partitionColumns()));
            nr.setStartColumn(ec.startColumn());
            nr.setEndColumn(ec.endColumn());
            nr.setMaxConcurrent(1);
            tc.getNonOverlappingRanges().add(nr);
            suggestions.add(new RuleSuggestion(
                    tableKey, ec.startColumn() + ".." + ec.endColumn(), "Non-Overlapping Range",
                    "Enforce PostgreSQL EXCLUDE USING gist (" + ec.startColumn() + ", " + ec.endColumn() + ")"
            ));
        }
    }

    static void suggestSoftDeleteCascades(
            SchemaModel schema,
            TableDef table,
            String tableKey,
            TableConfig tc,
            List<RuleSuggestion> suggestions
    ) {
        for (ForeignKeyDef fk : table.foreignKeys()) {
            if (fk.isSelfReference()) continue;
            TableDef parent = schema.findTable(fk.targetTable()).orElse(null);
            if (parent == null) continue;

            Optional<ColumnDef> parentDel = findSoftDeleteCol(parent);
            Optional<ColumnDef> childDel = findSoftDeleteCol(table);
            if (parentDel.isEmpty() || childDel.isEmpty()) continue;

            ColumnDef cDel = childDel.get();
            ColumnDef pDel = parentDel.get();
            if (!cDel.nullable()) continue;
            boolean hasRule = tc.getColumns().keySet().stream().anyMatch(k -> k.equalsIgnoreCase(cDel.name()));
            boolean inNullGroup = tc.getNullGroups().stream()
                    .anyMatch(ng -> ng.getColumns().stream().anyMatch(c -> c.equalsIgnoreCase(cDel.name())));
            if (hasRule || inNullGroup) continue;

            boolean isDriving = tc.getParentTable() == null
                    || tc.getParentTable().equalsIgnoreCase(parent.id().qualifiedName())
                    || tc.getParentTable().equalsIgnoreCase(parent.id().sqlName())
                    || tc.getParentTable().equalsIgnoreCase(parent.id().name());
            String prefix = isDriving ? "parent." : "fk." + fk.sourceColumns().getFirst() + ".";
            String whenExpr = isDriving
                    ? "#parent['" + pDel.name() + "'] == null"
                    : "#fk['" + fk.sourceColumns().getFirst() + "']['" + pDel.name() + "'] == null";

            ColumnRuleConfig rangeRule = new ColumnRuleConfig();
            rangeRule.setType(GeneratorType.RANGE);
            Optional<ColumnDef> parentCreated = findCol(parent, "created_at", "created_date", "start_date");
            rangeRule.setStartDate(parentCreated.map(c -> prefix + c.name()).orElse("TODAY-365d"));
            rangeRule.setEndDate("COALESCE(" + prefix + pDel.name() + ", TODAY)");
            tc.getColumns().put(cDel.name(), rangeRule);

            NullGroupConfig ng = new NullGroupConfig();
            ng.setName("soft_delete_cascade_" + cDel.name());
            ng.setColumns(List.of(cDel.name()));
            ng.setWhen(whenExpr);
            ng.setNullRate(0.85);
            ng.setInverseWhenFalse(true);
            tc.getNullGroups().add(ng);

            suggestions.add(new RuleSuggestion(
                    tableKey, cDel.name(), "Soft-Delete Cascade",
                    "Bound " + cDel.name() + " by COALESCE(" + prefix + pDel.name() + ", TODAY) and cascade nullity"
            ));
            return;
        }
    }

    private static Optional<ColumnDef> findSoftDeleteCol(TableDef table) {
        return findCol(table, "deleted_at", "deleted_date", "cancelled_at", "canceled_at", "cancelled_date");
    }

    private static void addMapped(
            TableConfig.CorrelatedGroupConfig grp,
            String role,
            Optional<ColumnDef> col,
            Set<String> claimed
    ) {
        col.ifPresent(c -> {
            grp.getColumns().put(role, c.name());
            claimed.add(c.name().toLowerCase(Locale.ROOT));
        });
    }

    private static Optional<ColumnDef> findCol(TableDef table, String... candidates) {
        for (String name : candidates) {
            Optional<ColumnDef> exact = table.findColumn(name);
            if (exact.isPresent()) return exact;
            String normTarget = name.replace("_", "").toLowerCase(Locale.ROOT);
            for (ColumnDef c : table.columns()) {
                if (c.name().replace("_", "").toLowerCase(Locale.ROOT).equals(normTarget)) {
                    return Optional.of(c);
                }
            }
        }
        return Optional.empty();
    }
}
