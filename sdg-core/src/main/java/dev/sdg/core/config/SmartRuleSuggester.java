package dev.sdg.core.config;

import dev.sdg.core.schema.*;

import java.util.*;

/**
 * Non-destructive heuristic analyzer that inspects a normalized {@link SchemaModel} (column names,
 * SQL types, CHECK/ENUM constraints, and FK relationships) and proposes realistic generation rules,
 * correlated column groups, computed formulas, parent aggregate rollups, and child cardinalities
 * without overwriting rules the user already configured.
 */
public final class SmartRuleSuggester {

    public record RuleSuggestion(
            String table,
            String target,
            String category,
            String summary
    ) {}

    public record SuggestionResult(
            ProjectConfig suggestedConfig,
            List<RuleSuggestion> suggestions
    ) {}

    private static final List<String[]> DATE_PAIRS = List.of(
            new String[]{"DUE_DATE", "INVOICE_DATE"},
            new String[]{"PROMISED_DATE", "ORDER_DATE"},
            new String[]{"SHIP_DATE", "ORDER_DATE"},
            new String[]{"SHIPPED_DATE", "ORDER_DATE"},
            new String[]{"CLOSED_DATE", "OPENED_DATE"},
            new String[]{"END_DATE", "START_DATE"},
            new String[]{"EXPIRATION_DATE", "EFFECTIVE_DATE"},
            new String[]{"UPDATED_AT", "CREATED_AT"},
            new String[]{"DELIVERED_AT", "SHIPPED_AT"}
    );

    private final ProjectConfigLoader loader = new ProjectConfigLoader();

    public SuggestionResult suggest(SchemaModel schema, ProjectConfig existing) {
        ProjectConfig cfg = loader.parseYaml(loader.toYaml(existing));
        List<RuleSuggestion> suggestions = new ArrayList<>();

        // Build lookup of child tables by parent TableId for parent rollup suggestions
        Map<TableId, List<TableDef>> childrenByParent = new HashMap<>();
        for (TableDef t : schema.allTables()) {
            for (ForeignKeyDef fk : t.foreignKeys()) {
                if (!fk.isSelfReference()) {
                    childrenByParent.computeIfAbsent(fk.targetTable(), _ -> new ArrayList<>()).add(t);
                }
            }
        }

        for (TableDef table : schema.allTables()) {
            String tableKey = resolveConfigTableKey(cfg, table.id());
            TableConfig tc = cfg.getTables().computeIfAbsent(tableKey, _ -> new TableConfig());
            if (tc.getMode() == TableMode.SKIP || tc.getMode() == TableMode.EXISTING_DB || tc.getMode() == TableMode.SEED_FILE) {
                continue;
            }

            Set<String> fkCols = new HashSet<>();
            for (ForeignKeyDef fk : table.foreignKeys()) {
                fk.sourceColumns().forEach(c -> fkCols.add(c.toLowerCase(Locale.ROOT)));
            }

            Set<String> correlatedClaimed = new HashSet<>();
            for (TableConfig.CorrelatedGroupConfig grp : tc.getCorrelatedGroups()) {
                if (grp.getColumns() != null) {
                    grp.getColumns().values().forEach(v -> correlatedClaimed.add(v.toLowerCase(Locale.ROOT)));
                }
            }

            // 1. Correlated PERSON_EMAIL group
            suggestPersonEmailGroup(table, tableKey, tc, correlatedClaimed, suggestions);

            // 2. Correlated LOCALE_IDENTITY (40 countries) or US_ADDRESS group
            if (!SmartRuleExtraSuggester.suggestLocaleIdentityGroup(table, tableKey, tc, correlatedClaimed, suggestions)) {
                suggestUsAddressGroup(table, tableKey, tc, correlatedClaimed, suggestions);
            }

            // 2b. PostgreSQL EXCLUDE USING gist -> NonOverlappingRangeConfig
            SmartRuleExtraSuggester.suggestExclusionConstraints(table, tableKey, tc, suggestions);

            // 3. Per-column heuristics
            for (ColumnDef col : table.generatableColumns()) {
                if (col.identity() || col.isSystemManaged()) continue;
                String colLower = col.name().toLowerCase(Locale.ROOT);
                if (fkCols.contains(colLower) || correlatedClaimed.contains(colLower)) continue;
                if (hasConfiguredColumnRule(tc, col.name())) continue;

                // 3a. CHECK / ENUM allowed values -> CODE_SET with tapered weights
                CheckConstraintDef enumCheck = table.checkConstraintsForColumn(col.name()).stream()
                        .filter(CheckConstraintDef::hasAllowedValues)
                        .findFirst()
                        .orElse(null);
                if (enumCheck != null) {
                    ColumnRuleConfig rule = new ColumnRuleConfig();
                    rule.setType(GeneratorType.CODE_SET);
                    List<String> vals = enumCheck.allowedValues();
                    List<ColumnRuleConfig.WeightedValue> weighted = new ArrayList<>();
                    for (int i = 0; i < vals.size(); i++) {
                        int weight = Math.max(10, (vals.size() - i) * 15);
                        weighted.add(new ColumnRuleConfig.WeightedValue(vals.get(i), weight));
                    }
                    rule.setValues(weighted);
                    tc.getColumns().put(col.name(), rule);
                    suggestions.add(new RuleSuggestion(
                            tableKey, col.name(), "Code Set",
                            "Weighted code set from constraint (" + String.join(", ", vals) + ")"
                    ));
                    continue;
                }

                // 3b. Two-column date CHECK or known date pairs -> RELATIVE_DATE
                if (col.logicalType() == LogicalType.DATE || col.logicalType() == LogicalType.TIMESTAMP) {
                    String anchor = findRelativeDateAnchor(table, col);
                    if (anchor != null) {
                        ColumnRuleConfig rule = new ColumnRuleConfig();
                        rule.setType(GeneratorType.RELATIVE_DATE);
                        rule.setAfterColumn(anchor);
                        rule.setMinDays(1);
                        rule.setMaxDays(30);
                        tc.getColumns().put(col.name(), rule);
                        suggestions.add(new RuleSuggestion(
                                tableKey, col.name(), "Relative Date",
                                "1–30 days after " + anchor
                        ));
                        continue;
                    }
                }

                // 3c. Line total formula: quantity * unit_price -> COMPUTED
                if (isLineTotalName(col.name())
                        && (col.logicalType() == LogicalType.DECIMAL || col.logicalType() == LogicalType.DOUBLE)) {
                    Optional<ColumnDef> qtyCol = findColumnByNames(table, "quantity", "qty", "units");
                    Optional<ColumnDef> priceCol = findColumnByNames(table, "unit_price", "price", "rate");
                    if (qtyCol.isPresent() && priceCol.isPresent()) {
                        String expr = "#row['" + qtyCol.get().name() + "'] * #row['" + priceCol.get().name() + "']";
                        ColumnRuleConfig rule = new ColumnRuleConfig();
                        rule.setType(GeneratorType.COMPUTED);
                        rule.setExpression(expr);
                        tc.getColumns().put(col.name(), rule);
                        suggestions.add(new RuleSuggestion(
                                tableKey, col.name(), "Computed Formula",
                                qtyCol.get().name() + " * " + priceCol.get().name()
                        ));
                        continue;
                    }
                }

                // 3d. Business codes / identifiers / phones / names -> PATTERN or FAKER
                if (col.logicalType() == LogicalType.STRING || col.logicalType() == LogicalType.CHAR) {
                    suggestStringColumnRule(tableKey, col, tc, suggestions);
                }
            }

            // 4. Parent aggregate rollup (e.g. sales_orders.total_amount = SUM(order_lines.line_total))
            suggestParentRollup(table, tableKey, tc, childrenByParent.getOrDefault(table.id(), List.of()), suggestions);

            // 5. Realistic child cardinality if table has a parent FK and no rows/cardinality set
            if (tc.getRows() == null && tc.getMinPerParent() == null && tc.getMaxPerParent() == null) {
                Optional<ForeignKeyDef> driverFk = table.foreignKeys().stream()
                        .filter(fk -> !fk.isSelfReference() && schema.findTable(fk.targetTable()).isPresent())
                        .findFirst();
                if (driverFk.isPresent()) {
                    String parentKey = driverFk.get().targetTable().qualifiedName();
                    tc.setParentTable(parentKey);
                    tc.setMinPerParent(1);
                    tc.setMaxPerParent(3);
                    suggestions.add(new RuleSuggestion(
                            tableKey, "(row count)", "Cardinality",
                            "Generate 1–3 rows per parent row in " + parentKey
                    ));
                }
            }

            // 6. Soft-delete cascades (COALESCE(parent.deleted_at, TODAY) + 1-col conditional NullGroup)
            SmartRuleExtraSuggester.suggestSoftDeleteCascades(schema, table, tableKey, tc, suggestions);
        }

        return new SuggestionResult(cfg, suggestions);
    }

    private void suggestPersonEmailGroup(
            TableDef table,
            String tableKey,
            TableConfig tc,
            Set<String> claimed,
            List<RuleSuggestion> suggestions
    ) {
        boolean alreadyHas = tc.getCorrelatedGroups().stream()
                .anyMatch(g -> "PERSON_EMAIL".equalsIgnoreCase(g.getType()));
        if (alreadyHas) return;

        Optional<ColumnDef> first = findColumnByNames(table, "first_name", "firstname", "fname", "given_name");
        Optional<ColumnDef> last = findColumnByNames(table, "last_name", "lastname", "lname", "surname", "family_name");
        Optional<ColumnDef> email = findColumnByNames(table, "email", "email_address", "email_addr");

        int matches = (first.isPresent() ? 1 : 0) + (last.isPresent() ? 1 : 0) + (email.isPresent() ? 1 : 0);
        if (matches >= 2) {
            TableConfig.CorrelatedGroupConfig grp = new TableConfig.CorrelatedGroupConfig();
            grp.setType("PERSON_EMAIL");
            first.ifPresent(c -> { grp.getColumns().put("firstName", c.name()); claimed.add(c.name().toLowerCase(Locale.ROOT)); });
            last.ifPresent(c -> { grp.getColumns().put("lastName", c.name()); claimed.add(c.name().toLowerCase(Locale.ROOT)); });
            email.ifPresent(c -> { grp.getColumns().put("email", c.name()); claimed.add(c.name().toLowerCase(Locale.ROOT)); });
            tc.getCorrelatedGroups().add(grp);
            suggestions.add(new RuleSuggestion(
                    tableKey, String.join(", ", grp.getColumns().values()), "Correlated Group",
                    "Link realistic person names with matching synthetic emails (PERSON_EMAIL)"
            ));
        }
    }

    private void suggestUsAddressGroup(
            TableDef table,
            String tableKey,
            TableConfig tc,
            Set<String> claimed,
            List<RuleSuggestion> suggestions
    ) {
        boolean alreadyHas = tc.getCorrelatedGroups().stream()
                .anyMatch(g -> "US_ADDRESS".equalsIgnoreCase(g.getType()));
        if (alreadyHas) return;

        Optional<ColumnDef> street = findColumnByNames(table, "street", "street_address", "address_line1", "addr_line1");
        Optional<ColumnDef> city = findColumnByNames(table, "city", "city_name");
        Optional<ColumnDef> state = findColumnByNames(table, "state", "state_code", "state_abbr");
        Optional<ColumnDef> zip = findColumnByNames(table, "zip", "zip_code", "postal_code", "zipcode");

        int matches = (city.isPresent() ? 1 : 0) + (state.isPresent() ? 1 : 0) + (zip.isPresent() ? 1 : 0);
        if (matches >= 2) {
            TableConfig.CorrelatedGroupConfig grp = new TableConfig.CorrelatedGroupConfig();
            grp.setType("US_ADDRESS");
            street.ifPresent(c -> { grp.getColumns().put("street", c.name()); claimed.add(c.name().toLowerCase(Locale.ROOT)); });
            city.ifPresent(c -> { grp.getColumns().put("city", c.name()); claimed.add(c.name().toLowerCase(Locale.ROOT)); });
            state.ifPresent(c -> { grp.getColumns().put("state", c.name()); claimed.add(c.name().toLowerCase(Locale.ROOT)); });
            zip.ifPresent(c -> { grp.getColumns().put("zip", c.name()); claimed.add(c.name().toLowerCase(Locale.ROOT)); });
            tc.getCorrelatedGroups().add(grp);
            suggestions.add(new RuleSuggestion(
                    tableKey, String.join(", ", grp.getColumns().values()), "Correlated Group",
                    "Generate state-consistent US city, state & ZIP tuples (US_ADDRESS)"
            ));
        }
    }

    private String findRelativeDateAnchor(TableDef table, ColumnDef col) {
        for (CheckConstraintDef ck : table.checkConstraintsForColumn(col.name())) {
            if (ck.hasColumnComparison() && ck.comparisonOp().startsWith(">")) {
                return table.findColumn(ck.comparedColumn()).map(ColumnDef::name).orElse(ck.comparedColumn());
            }
        }
        String norm = normalizeName(col.name());
        for (String[] pair : DATE_PAIRS) {
            if (norm.equals(normalizeName(pair[0]))) {
                Optional<ColumnDef> anchor = findColumnByNames(table, pair[1]);
                if (anchor.isPresent()) return anchor.get().name();
            }
        }
        return null;
    }

    private void suggestStringColumnRule(
            String tableKey,
            ColumnDef col,
            TableConfig tc,
            List<RuleSuggestion> suggestions
    ) {
        String norm = normalizeName(col.name());
        int maxLen = col.length() != null && col.length() > 0 ? col.length() : 32;

        String mask = null;
        if (norm.contains("sku")) {
            mask = fitMask("SKU-####-??", maxLen);
        } else if (norm.contains("tracking")) {
            mask = fitMask("TRK-####-????-####", maxLen);
        } else if (norm.contains("invoiceno") || norm.contains("invoicenum")) {
            mask = fitMask("INV-####-????", maxLen);
        } else if (norm.contains("orderno") || norm.contains("ordernum")) {
            mask = fitMask("ORD-######-??", maxLen);
        } else if (norm.contains("contractno") || norm.contains("contractnum")) {
            mask = fitMask("CTR-######-??", maxLen);
        } else if (norm.contains("warehousecode")) {
            mask = fitMask("WH-###", maxLen);
        } else if (norm.contains("customercode") || norm.contains("custcode")) {
            mask = fitMask("CUST-#####", maxLen);
        } else if (norm.contains("memberno") || norm.contains("membernum") || norm.contains("empno") || norm.contains("employeeno")) {
            mask = fitMask("#########", maxLen);
        } else if (norm.contains("accountno") || norm.contains("accountnum") || norm.contains("accountcode")) {
            mask = fitMask("ACC-####", maxLen);
        } else if (norm.contains("projectcode")) {
            mask = fitMask("PRJ-####-??", maxLen);
        } else if (norm.contains("deptcode") || norm.contains("departmentcode")) {
            mask = fitMask("DPT###", maxLen);
        } else if (norm.contains("phone") || norm.contains("mobile")) {
            mask = fitMask("###-###-####", maxLen);
        } else if (norm.endsWith("code") && maxLen >= 4 && maxLen <= 12) {
            mask = fitMask("CD-######", maxLen);
        }

        if (mask != null && mask.length() <= maxLen) {
            ColumnRuleConfig rule = new ColumnRuleConfig();
            rule.setType(GeneratorType.PATTERN);
            rule.setMask(mask);
            tc.getColumns().put(col.name(), rule);
            suggestions.add(new RuleSuggestion(tableKey, col.name(), "Pattern", "Structured mask " + mask));
            return;
        }

        String fakerProvider = null;
        if (norm.contains("company") || norm.contains("warehousename") || norm.contains("branchname") || norm.contains("vendor")) {
            fakerProvider = "company.name";
        } else if (norm.contains("productname") || norm.equals("description") || norm.contains("projectname") || norm.contains("deptname")) {
            fakerProvider = "commerce.productName";
        } else if (norm.contains("notes") || norm.contains("comment") || norm.contains("remark") || norm.equals("bio")) {
            fakerProvider = "lorem.sentence";
        } else if (norm.contains("city")) {
            fakerProvider = "address.city";
        }

        if (fakerProvider != null) {
            ColumnRuleConfig rule = new ColumnRuleConfig();
            rule.setType(GeneratorType.FAKER);
            rule.setProvider(fakerProvider);
            tc.getColumns().put(col.name(), rule);
            suggestions.add(new RuleSuggestion(tableKey, col.name(), "Faker", "Realistic " + fakerProvider));
        }
    }

    private void suggestParentRollup(
            TableDef parent,
            String parentKey,
            TableConfig parentTc,
            List<TableDef> children,
            List<RuleSuggestion> suggestions
    ) {
        if (children.isEmpty()) return;
        Optional<ColumnDef> totalCol = findColumnByNames(parent, "total_amount", "order_total", "invoice_total", "grand_total", "amount");
        if (totalCol.isEmpty()) return;
        if (totalCol.get().logicalType() != LogicalType.DECIMAL && totalCol.get().logicalType() != LogicalType.DOUBLE) return;

        boolean alreadyHas = parentTc.getRollups().stream()
                .anyMatch(r -> totalCol.get().name().equalsIgnoreCase(r.getTargetColumn()));
        if (alreadyHas) return;

        for (TableDef child : children) {
            Optional<ColumnDef> childLineCol = findColumnByNames(child, "line_total", "extended_price", "subtotal", "item_total", "amount");
            if (childLineCol.isPresent()
                    && (childLineCol.get().logicalType() == LogicalType.DECIMAL
                    || childLineCol.get().logicalType() == LogicalType.DOUBLE)) {
                TableConfig.RollupRuleConfig rollup = new TableConfig.RollupRuleConfig(
                        totalCol.get().name(),
                        child.id().qualifiedName(),
                        childLineCol.get().name(),
                        "SUM"
                );
                parentTc.getRollups().add(rollup);
                suggestions.add(new RuleSuggestion(
                        parentKey, totalCol.get().name(), "Parent Rollup",
                        "SUM(" + child.id().sqlName() + "." + childLineCol.get().name() + ") after child inserts"
                ));
                return;
            }
        }
    }

    private static String fitMask(String preferred, int maxLen) {
        if (preferred.length() <= maxLen) return preferred;
        if (maxLen <= 0) return null;
        return "#".repeat(maxLen);
    }

    private static String normalizeName(String name) {
        return name == null ? "" : name.replace("_", "").toLowerCase(Locale.ROOT);
    }

    private static boolean isLineTotalName(String name) {
        String n = normalizeName(name);
        return n.equals("linetotal") || n.equals("extendedprice") || n.equals("subtotal") || n.equals("itemtotal");
    }

    private static boolean hasConfiguredColumnRule(TableConfig tc, String colName) {
        return tc.getColumns().keySet().stream().anyMatch(k -> k.equalsIgnoreCase(colName));
    }

    private static Optional<ColumnDef> findColumnByNames(TableDef table, String... candidates) {
        for (String name : candidates) {
            Optional<ColumnDef> match = table.findColumn(name);
            if (match.isPresent()) return match;
            String targetNorm = normalizeName(name);
            for (ColumnDef c : table.columns()) {
                if (normalizeName(c.name()).equals(targetNorm)) {
                    return Optional.of(c);
                }
            }
        }
        return Optional.empty();
    }

    private static String resolveConfigTableKey(ProjectConfig cfg, TableId id) {
        for (String key : cfg.getTables().keySet()) {
            if (key.equalsIgnoreCase(id.qualifiedName())
                    || key.equalsIgnoreCase(id.sqlName())
                    || (id.dataSource() == null && key.equalsIgnoreCase(id.name()))) {
                return key;
            }
        }
        return id.qualifiedName();
    }
}
