package dev.sdg.core.planner;

import dev.sdg.core.config.FpeColumnConfig;
import dev.sdg.core.config.MaskingConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.SubsetConfig;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.DataMasker;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SubsetGraphPlannerTest {

    private final DdlSchemaParser parser = new DdlSchemaParser();

    private SchemaModel buildCommerceSchema() {
        String ddl = """
                CREATE TABLE country (
                    country_code VARCHAR(3) PRIMARY KEY,
                    name VARCHAR(60) NOT NULL
                );
                CREATE TABLE currency (
                    currency_code VARCHAR(3) PRIMARY KEY,
                    country_code VARCHAR(3) NOT NULL REFERENCES country (country_code)
                );
                CREATE TABLE region (
                    region_id INT PRIMARY KEY,
                    name VARCHAR(60) NOT NULL
                );
                CREATE TABLE unrelated_store (
                    store_id INT PRIMARY KEY,
                    region_id INT NOT NULL REFERENCES region (region_id)
                );
                CREATE TABLE category (
                    category_id INT PRIMARY KEY,
                    label VARCHAR(60) NOT NULL
                );
                CREATE TABLE unrelated_promo (
                    promo_id INT PRIMARY KEY,
                    category_id INT NOT NULL REFERENCES category (category_id)
                );
                CREATE TABLE product (
                    product_id INT PRIMARY KEY,
                    category_id INT NOT NULL REFERENCES category (category_id)
                );
                CREATE TABLE customer (
                    customer_id INT PRIMARY KEY,
                    region_id INT NOT NULL REFERENCES region (region_id),
                    tier VARCHAR(20) NOT NULL
                );
                CREATE TABLE orders (
                    tenant_id VARCHAR(4) NOT NULL,
                    order_id INT NOT NULL,
                    customer_id INT NOT NULL REFERENCES customer (customer_id),
                    product_id INT NOT NULL REFERENCES product (product_id),
                    PRIMARY KEY (tenant_id, order_id)
                );
                CREATE TABLE order_item (
                    tenant_id VARCHAR(4) NOT NULL,
                    order_id INT NOT NULL,
                    line_no INT NOT NULL,
                    qty INT NOT NULL,
                    PRIMARY KEY (tenant_id, order_id, line_no),
                    CONSTRAINT fk_item_order FOREIGN KEY (tenant_id, order_id) REFERENCES orders (tenant_id, order_id)
                );
                """;
        return parser.parse(ddl, DialectType.GENERIC);
    }

    @Test
    void plansDownwardChildrenUpwardParentsAndFullCopyWithoutExpandingUpwardSiblings() {
        SchemaModel schema = buildCommerceSchema();
        SubsetConfig subset = new SubsetConfig();
        subset.setEnabled(true);
        subset.setAnchorTable("customer");
        subset.setMode(SubsetConfig.SampleMode.PERCENT);
        subset.setPercent(15.0);
        subset.setWhereClause("tier = 'GOLD'");
        subset.setFullCopyTables(List.of("currency"));

        SubsetGraphPlanner.StaticSubsetPlan plan = SubsetGraphPlanner.plan(schema, new ProjectConfig(), subset, null);

        assertThat(plan.anchorTable()).isEqualTo("customer");
        assertThat(plan.mode()).isEqualTo(SubsetConfig.SampleMode.PERCENT);
        assertThat(plan.hasCycles()).isFalse();
        assertThat(plan.hasSelfReferences()).isFalse();

        Map<String, SubsetGraphPlanner.PlannedTable> byName = new LinkedHashMap<>();
        for (SubsetGraphPlanner.PlannedTable pt : plan.tables()) {
            byName.put(pt.table(), pt);
        }

        // Included: anchor + downward children + upward parents + full-copy reference & its parent
        assertThat(byName.keySet()).containsExactlyInAnyOrder(
                "customer", "orders", "order_item",
                "region", "product", "category",
                "currency", "country"
        );
        // Must NOT expand downward from upward-only parents (region -> unrelated_store, category -> unrelated_promo)
        assertThat(byName).doesNotContainKeys("unrelated_store", "unrelated_promo");

        assertThat(byName.get("customer").role()).isEqualTo("ANCHOR");
        assertThat(byName.get("customer").depth()).isEqualTo(0);
        assertThat(byName.get("customer").reason()).contains("15.0%").contains("filtered");

        assertThat(byName.get("orders").role()).isEqualTo("DOWNWARD_AND_UPWARD");
        assertThat(byName.get("orders").depth()).isEqualTo(1);
        assertThat(byName.get("orders").primaryKeyColumns()).containsExactly("tenant_id", "order_id");

        assertThat(byName.get("order_item").role()).isEqualTo("DOWNWARD_CHILD");
        assertThat(byName.get("order_item").depth()).isEqualTo(2);
        assertThat(byName.get("order_item").hasPrimaryKey()).isTrue();
        assertThat(byName.get("order_item").primaryKeyColumns()).containsExactly("tenant_id", "order_id", "line_no");

        assertThat(byName.get("region").role()).isEqualTo("UPWARD_PARENT");
        assertThat(byName.get("product").role()).isEqualTo("UPWARD_PARENT");
        assertThat(byName.get("category").role()).isEqualTo("UPWARD_PARENT");
        assertThat(byName.get("currency").role()).isEqualTo("FULL_COPY");
        assertThat(byName.get("country").role()).isEqualTo("UPWARD_PARENT");

        // Parent-first topological order
        List<String> order = plan.tables().stream().map(SubsetGraphPlanner.PlannedTable::table).toList();
        assertThat(order.indexOf("region")).isLessThan(order.indexOf("customer"));
        assertThat(order.indexOf("category")).isLessThan(order.indexOf("product"));
        assertThat(order.indexOf("customer")).isLessThan(order.indexOf("orders"));
        assertThat(order.indexOf("product")).isLessThan(order.indexOf("orders"));
        assertThat(order.indexOf("orders")).isLessThan(order.indexOf("order_item"));
        assertThat(order.indexOf("country")).isLessThan(order.indexOf("currency"));

        // Composite FK edge captured cleanly
        assertThat(plan.edges()).anySatisfy(e -> {
            assertThat(e.direction()).isEqualTo("DOWN");
            assertThat(e.fromTable()).isEqualTo("orders");
            assertThat(e.toTable()).isEqualTo("order_item");
            assertThat(e.fkColumns()).containsExactly("tenant_id", "order_id");
            assertThat(e.selfRef()).isFalse();
            assertThat(e.logical()).isFalse();
        });
        assertThat(plan.edges()).anySatisfy(e -> {
            assertThat(e.direction()).isEqualTo("UP");
            assertThat(e.fromTable()).isEqualTo("orders");
            assertThat(e.toTable()).isEqualTo("product");
        });
    }

    @Test
    void respectsMaxDownwardDepthAndDirectionToggles() {
        SchemaModel schema = buildCommerceSchema();

        // maxDownwardDepth = 1 stops at orders, skips order_item
        SubsetConfig depth1 = new SubsetConfig();
        depth1.setAnchorTable("customer");
        depth1.setMaxDownwardDepth(1);
        var p1 = SubsetGraphPlanner.plan(schema, new ProjectConfig(), depth1, null);
        assertThat(p1.tables()).extracting(SubsetGraphPlanner.PlannedTable::table)
                .contains("customer", "orders", "region", "product", "category")
                .doesNotContain("order_item");

        // maxDownwardDepth = 0 includes no children at all
        SubsetConfig depth0 = new SubsetConfig();
        depth0.setAnchorTable("customer");
        depth0.setMaxDownwardDepth(0);
        var p0 = SubsetGraphPlanner.plan(schema, new ProjectConfig(), depth0, null);
        assertThat(p0.tables()).extracting(SubsetGraphPlanner.PlannedTable::table)
                .containsExactlyInAnyOrder("customer", "region");

        // includeDownward = false -> only anchor + upward parents
        SubsetConfig noDown = new SubsetConfig();
        noDown.setAnchorTable("customer");
        noDown.setIncludeDownward(false);
        var pNoDown = SubsetGraphPlanner.plan(schema, new ProjectConfig(), noDown, null);
        assertThat(pNoDown.tables()).extracting(SubsetGraphPlanner.PlannedTable::table)
                .containsExactlyInAnyOrder("customer", "region");

        // includeUpward = false, includeSelfRefAncestors = false -> only anchor + downward children
        SubsetConfig noUp = new SubsetConfig();
        noUp.setAnchorTable("customer");
        noUp.setIncludeUpward(false);
        noUp.setIncludeSelfRefAncestors(false);
        var pNoUp = SubsetGraphPlanner.plan(schema, new ProjectConfig(), noUp, null);
        assertThat(pNoUp.tables()).extracting(SubsetGraphPlanner.PlannedTable::table)
                .containsExactlyInAnyOrder("customer", "orders", "order_item");
    }

    @Test
    void detectsDownwardAndUpwardRoleLogicalForeignKeysAndDataSourceFilter() {
        String dsADdl = """
                CREATE TABLE anchor_t (
                    id INT PRIMARY KEY
                );
                CREATE TABLE mid_t (
                    id INT PRIMARY KEY,
                    anchor_id INT NOT NULL REFERENCES anchor_t (id)
                );
                CREATE TABLE leaf_t (
                    id INT PRIMARY KEY,
                    anchor_id INT NOT NULL REFERENCES anchor_t (id),
                    mid_id INT NOT NULL
                );
                """;
        String dsBDdl = """
                CREATE TABLE other_ds_table (
                    id INT PRIMARY KEY
                );
                """;
        SchemaModel merged = SchemaModel.merge(DialectType.GENERIC, Map.of(
                "ds_a", parser.parse(dsADdl, DialectType.GENERIC),
                "ds_b", parser.parse(dsBDdl, DialectType.GENERIC)
        ));

        // Add a logical FK leaf_t.mid_id -> mid_t.id so mid_t is reached BOTH downward from anchor_t and upward from leaf_t
        ProjectConfig cfg = new ProjectConfig();
        ProjectConfig.LogicalForeignKeyConfig lfk = new ProjectConfig.LogicalForeignKeyConfig();
        lfk.setName("lfk_leaf_mid");
        lfk.setSourceTable("ds_a::leaf_t");
        lfk.setSourceColumns(List.of("mid_id"));
        lfk.setTargetTable("ds_a::mid_t");
        lfk.setTargetColumns(List.of("id"));
        cfg.setLogicalForeignKeys(List.of(lfk));

        SubsetConfig subset = new SubsetConfig();
        subset.setAnchorTable("anchor_t");
        subset.setMode(SubsetConfig.SampleMode.ROW_COUNT);
        subset.setRowCount(25);
        subset.setWhereClause("id > 0");

        SubsetGraphPlanner.StaticSubsetPlan plan = SubsetGraphPlanner.plan(merged, cfg, subset, "ds_a");

        assertThat(plan.tables()).extracting(SubsetGraphPlanner.PlannedTable::table)
                .containsExactly("ds_a::anchor_t", "ds_a::mid_t", "ds_a::leaf_t");
        assertThat(plan.tables()).filteredOn(pt -> pt.table().equals("ds_a::mid_t"))
                .singleElement()
                .satisfies(pt -> assertThat(pt.role()).isEqualTo("DOWNWARD_AND_UPWARD"));
        assertThat(plan.tables()).filteredOn(pt -> pt.table().equals("ds_a::anchor_t"))
                .singleElement()
                .satisfies(pt -> assertThat(pt.reason()).contains("25 rows").contains("filtered"));
        assertThat(plan.edges()).anySatisfy(e -> {
            assertThat(e.fkName()).isEqualTo("lfk_leaf_mid");
            assertThat(e.logical()).isTrue();
            assertThat(e.direction()).isEqualTo("UP");
        });
    }

    @Test
    void handlesSelfReferencesNullableMultiTableCyclesAndNonNullableCycleFallback() {
        // 1. Self-referencing employee hierarchy
        String selfDdl = """
                CREATE TABLE employee (
                    emp_id INT PRIMARY KEY,
                    mgr_id INT NULL REFERENCES employee (emp_id)
                );
                """;
        SchemaModel selfSchema = parser.parse(selfDdl, DialectType.GENERIC);

        SubsetConfig withSelf = new SubsetConfig();
        withSelf.setAnchorTable("employee");
        withSelf.setIncludeSelfRefAncestors(true);
        var selfPlan = SubsetGraphPlanner.plan(selfSchema, new ProjectConfig(), withSelf, null);
        assertThat(selfPlan.hasSelfReferences()).isTrue();
        assertThat(selfPlan.hasCycles()).isFalse();
        assertThat(selfPlan.edges()).singleElement().satisfies(e -> {
            assertThat(e.direction()).isEqualTo("SELF_UP");
            assertThat(e.selfRef()).isTrue();
        });

        SubsetConfig withoutSelf = new SubsetConfig();
        withoutSelf.setAnchorTable("employee");
        withoutSelf.setIncludeSelfRefAncestors(false);
        var noSelfPlan = SubsetGraphPlanner.plan(selfSchema, new ProjectConfig(), withoutSelf, null);
        assertThat(noSelfPlan.hasSelfReferences()).isFalse();
        assertThat(noSelfPlan.edges()).isEmpty();

        // 2. Multi-table nullable cycle (DependencyPlanner breaks cleanly)
        String nullableCycleDdl = """
                CREATE TABLE dept (
                    dept_id INT PRIMARY KEY,
                    lead_emp_id INT NULL
                );
                CREATE TABLE emp (
                    emp_id INT PRIMARY KEY,
                    dept_id INT NOT NULL REFERENCES dept (dept_id)
                );
                ALTER TABLE dept ADD CONSTRAINT fk_dept_lead FOREIGN KEY (lead_emp_id) REFERENCES emp (emp_id);
                """;
        SchemaModel nullableCycleSchema = parser.parse(nullableCycleDdl, DialectType.GENERIC);
        SubsetConfig cycleSub = new SubsetConfig();
        cycleSub.setAnchorTable("dept");
        var nullablePlan = SubsetGraphPlanner.plan(nullableCycleSchema, new ProjectConfig(), cycleSub, null);
        assertThat(nullablePlan.hasCycles()).isTrue();
        assertThat(nullablePlan.warnings()).anyMatch(w -> w.contains("Multi-table FK cycle detected"));
        assertThat(nullablePlan.tables()).extracting(SubsetGraphPlanner.PlannedTable::table)
                .containsExactly("dept", "emp");

        // 3. Multi-table NON-NULLABLE cycle (DependencyPlanner throws IllegalStateException -> fallback sort + warning)
        String strictCycleDdl = """
                CREATE TABLE a (
                    id INT PRIMARY KEY,
                    b_id INT NOT NULL
                );
                CREATE TABLE b (
                    id INT PRIMARY KEY,
                    a_id INT NOT NULL REFERENCES a (id)
                );
                ALTER TABLE a ADD CONSTRAINT fk_a_b FOREIGN KEY (b_id) REFERENCES b (id);
                """;
        SchemaModel strictCycleSchema = parser.parse(strictCycleDdl, DialectType.GENERIC);
        SubsetConfig strictSub = new SubsetConfig();
        strictSub.setAnchorTable("a");
        strictSub.setMode(SubsetConfig.SampleMode.WHERE_ONLY);
        strictSub.setMaxAnchorRows(500);
        var strictPlan = SubsetGraphPlanner.plan(strictCycleSchema, new ProjectConfig(), strictSub, null);
        assertThat(strictPlan.hasCycles()).isTrue();
        assertThat(strictPlan.warnings()).anyMatch(w -> w.contains("DISABLE_TARGET_FKS"));
        assertThat(strictPlan.tables()).extracting(SubsetGraphPlanner.PlannedTable::table)
                .containsExactly("a", "b");
        assertThat(strictPlan.tables().getFirst().reason()).contains("WHERE filter").contains("cap 500");
    }

    @Test
    void warnsOnExcludedNotNullParentsAndMissingPrimaryKeys() {
        String ddl = """
                CREATE TABLE req_parent (
                    id INT PRIMARY KEY
                );
                CREATE TABLE opt_parent (
                    id INT PRIMARY KEY
                );
                CREATE TABLE anchor_tbl (
                    id INT PRIMARY KEY,
                    req_parent_id INT NOT NULL REFERENCES req_parent (id),
                    opt_parent_id INT NULL REFERENCES opt_parent (id)
                );
                CREATE TABLE audit_nopk (
                    anchor_id INT NOT NULL REFERENCES anchor_tbl (id),
                    note VARCHAR(50)
                );
                CREATE TABLE lookup_nopk (
                    code VARCHAR(10),
                    label VARCHAR(40)
                );
                """;
        SchemaModel schema = parser.parse(ddl, DialectType.GENERIC);

        SubsetConfig subset = new SubsetConfig();
        subset.setAnchorTable("anchor_tbl");
        subset.setMode(SubsetConfig.SampleMode.WHERE_ONLY);
        subset.setMaxAnchorRows(0); // uncapped WHERE_ONLY branch
        // Anchor in excludedTables must be ignored; lookup_nopk in fullCopyTables must not trigger no-PK warning
        subset.setExcludedTables(List.of("anchor_tbl", "req_parent", "opt_parent"));
        subset.setFullCopyTables(List.of("lookup_nopk", "opt_parent")); // opt_parent is excluded so skipped from fullCopy

        SubsetGraphPlanner.StaticSubsetPlan plan = SubsetGraphPlanner.plan(schema, new ProjectConfig(), subset, null);

        assertThat(plan.tables()).extracting(SubsetGraphPlanner.PlannedTable::table)
                .containsExactlyInAnyOrder("anchor_tbl", "audit_nopk", "lookup_nopk");
        assertThat(plan.tables()).filteredOn(pt -> pt.table().equals("anchor_tbl"))
                .singleElement()
                .satisfies(pt -> assertThat(pt.reason()).isEqualTo("Anchor table (WHERE filter)"));
        assertThat(plan.tables()).filteredOn(pt -> pt.table().equals("audit_nopk"))
                .singleElement()
                .satisfies(pt -> assertThat(pt.hasPrimaryKey()).isFalse());

        // NOT NULL FK to excluded req_parent emits warning; nullable FK to excluded opt_parent does not
        assertThat(plan.warnings()).anyMatch(w -> w.contains("req_parent") && w.contains("referencing excluded table"));
        assertThat(plan.warnings()).noneMatch(w -> w.contains("opt_parent"));
        // audit_nopk warns about missing PK; full-copy lookup_nopk does not
        assertThat(plan.warnings()).anyMatch(w -> w.contains("audit_nopk") && w.contains("no declared PRIMARY KEY"));
        assertThat(plan.warnings()).noneMatch(w -> w.contains("lookup_nopk"));
    }

    @Test
    void validatesNullOrUnknownInputsAndFindTableMatching() {
        SchemaModel schema = buildCommerceSchema();

        assertThatThrownBy(() -> SubsetGraphPlanner.plan(null, new ProjectConfig(), new SubsetConfig(), null))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> SubsetGraphPlanner.plan(schema, new ProjectConfig(), null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("anchorTable is required");

        SubsetConfig blank = new SubsetConfig();
        blank.setAnchorTable("   ");
        assertThatThrownBy(() -> SubsetGraphPlanner.plan(schema, new ProjectConfig(), blank, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("anchorTable is required");

        SubsetConfig missing = new SubsetConfig();
        missing.setAnchorTable("does_not_exist");
        assertThatThrownBy(() -> SubsetGraphPlanner.plan(schema, new ProjectConfig(), missing, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Anchor table not found");

        TableDef qualified = new TableDef(
                TableId.of("ds1", "CORE", "MEMBER"),
                List.of(ColumnDef.builder("ID", LogicalType.INTEGER).nullable(false).build()),
                List.of("ID"), List.of(), List.of(), List.of()
        );
        assertThat(SubsetGraphPlanner.findTable(List.of(qualified), null)).isNull();
        assertThat(SubsetGraphPlanner.findTable(List.of(qualified), "  ")).isNull();
        assertThat(SubsetGraphPlanner.findTable(List.of(qualified), "ds1::core.member")).isEqualTo(qualified);
        assertThat(SubsetGraphPlanner.findTable(List.of(qualified), "core.member")).isEqualTo(qualified);
        assertThat(SubsetGraphPlanner.findTable(List.of(qualified), "member")).isEqualTo(qualified);
        assertThat(SubsetGraphPlanner.findTable(List.of(qualified), "unknown")).isNull();
    }

    @Test
    void compositeKeyNormalizesMixedJdbcTypesAndSupportsMultiColumnEquality() {
        assertThatThrownBy(() -> CompositeKey.of(null)).isInstanceOf(NullPointerException.class);

        CompositeKey kLong = CompositeKey.ofSingle(42L);
        CompositeKey kInt = CompositeKey.ofSingle(42);
        CompositeKey kShort = CompositeKey.ofSingle((short) 42);
        CompositeKey kByte = CompositeKey.ofSingle((byte) 42);
        CompositeKey kDec = CompositeKey.ofSingle(new BigDecimal("42.00"));
        CompositeKey kDouble = CompositeKey.ofSingle(42.0d);
        CompositeKey kFloat = CompositeKey.ofSingle(42.0f);

        assertThat(kLong).isEqualTo(kLong);
        assertThat(kLong).isNotEqualTo("not-a-key");
        for (CompositeKey candidate : List.of(kInt, kShort, kByte, kDec, kDouble, kFloat)) {
            assertThat(candidate).isEqualTo(kLong);
            assertThat(candidate.hashCode()).isEqualTo(kLong.hashCode());
        }
        assertThat(kDec.rawValues()).containsExactly(new BigDecimal("42.00"));
        assertThat(kDec.normalizedValues()).containsExactly(42L);
        assertThat(kDec.size()).isEqualTo(1);
        assertThat(kDec.hasAnyNull()).isFalse();
        assertThat(kDec.toString()).isEqualTo("[42]");

        // Fractional, huge BigDecimal (overflows longValueExact), non-integer & non-finite Float/Double
        assertThat(CompositeKey.normalize(new BigDecimal("12.3400"))).isEqualTo("12.34");
        BigDecimal huge = new BigDecimal("999999999999999999999999999999");
        assertThat(CompositeKey.normalize(huge)).isEqualTo("999999999999999999999999999999");
        assertThat(CompositeKey.normalize(12.5d)).isEqualTo(12.5d);
        assertThat(CompositeKey.normalize(Double.POSITIVE_INFINITY)).isEqualTo(Double.POSITIVE_INFINITY);
        assertThat(CompositeKey.normalize(1e20d)).isEqualTo(1e20d);
        assertThat(CompositeKey.normalize(12.5f)).isEqualTo(12.5d);
        assertThat(CompositeKey.normalize(Float.NaN)).isEqualTo(Double.NaN);

        // String, UUID, Temporal, and fallback Object normalization
        UUID uuid = UUID.fromString("A1B2C3D4-E5F6-4708-9A0B-1C2D3E4F5A6B");
        assertThat(CompositeKey.ofSingle(uuid)).isEqualTo(CompositeKey.ofSingle("  a1b2c3d4-e5f6-4708-9a0b-1c2d3e4f5a6b  "));

        LocalDate ld = LocalDate.of(2026, 6, 15);
        assertThat(CompositeKey.ofSingle(ld)).isEqualTo(CompositeKey.ofSingle(Date.valueOf(ld)));

        LocalDateTime ldt = LocalDateTime.of(2026, 6, 15, 14, 30, 0);
        assertThat(CompositeKey.ofSingle(ldt)).isEqualTo(CompositeKey.ofSingle(Timestamp.valueOf(ldt)));

        assertThat(CompositeKey.normalize(new StringBuilder("  custom-val  "))).isEqualTo("custom-val");
        assertThat(CompositeKey.normalize(null)).isNull();

        // Multi-column composite key & null detection
        CompositeKey multi1 = CompositeKey.of(Arrays.asList("T01", 100, new BigDecimal("7.50")));
        CompositeKey multi2 = CompositeKey.of(Arrays.asList(" T01 ", 100L, new BigDecimal("7.5")));
        CompositeKey multiDiff = CompositeKey.of(Arrays.asList("T01", 101, new BigDecimal("7.5")));
        assertThat(multi1).isEqualTo(multi2);
        assertThat(multi1.hashCode()).isEqualTo(multi2.hashCode());
        assertThat(multi1).isNotEqualTo(multiDiff);
        assertThat(multi1.size()).isEqualTo(3);
        assertThat(multi1.hasAnyNull()).isFalse();

        Map<CompositeKey, String> index = new HashMap<>();
        index.put(multi1, "matched");
        assertThat(index.get(multi2)).isEqualTo("matched");

        CompositeKey withNull = CompositeKey.of(Arrays.asList("T01", null));
        assertThat(withNull.hasAnyNull()).isTrue();
        assertThat(withNull.normalizedValues()).containsExactly("T01", null);
    }

    @Test
    void subsetConfigMaskingConfigAndFpeOptionsCoverDefaultsClampingAndNullSafety() {
        // SubsetConfig defaults, trimming, clamping, and defensive copies
        SubsetConfig sub = new SubsetConfig();
        assertThat(sub.isEnabled()).isFalse();
        assertThat(sub.getAnchorTable()).isNull();
        assertThat(sub.getMode()).isEqualTo(SubsetConfig.SampleMode.PERCENT);
        assertThat(sub.getPercent()).isEqualTo(10.0);
        assertThat(sub.effectivePercent()).isEqualTo(10.0);
        assertThat(sub.getRowCount()).isEqualTo(500);
        assertThat(sub.effectiveRowCount()).isEqualTo(500);
        assertThat(sub.getWhereClause()).isNull();
        assertThat(sub.getMaxAnchorRows()).isEqualTo(50_000);
        assertThat(sub.effectiveMaxAnchorRows()).isEqualTo(50_000);
        assertThat(sub.isIncludeDownward()).isTrue();
        assertThat(sub.isIncludeUpward()).isTrue();
        assertThat(sub.isIncludeSelfRefAncestors()).isTrue();
        assertThat(sub.getMaxDownwardDepth()).isNull();
        assertThat(sub.getMaxChildrenPerParent()).isNull();
        assertThat(sub.getMaxRowsPerTable()).isEqualTo(100_000);
        assertThat(sub.effectiveMaxRowsPerTable()).isEqualTo(100_000);
        assertThat(sub.getFullCopyTables()).isEmpty();
        assertThat(sub.getExcludedTables()).isEmpty();
        assertThat(sub.getSeed()).isNull();

        sub.setEnabled(true);
        sub.setAnchorTable("  CORE.MEMBER  ");
        assertThat(sub.getAnchorTable()).isEqualTo("CORE.MEMBER");
        sub.setAnchorTable("   ");
        assertThat(sub.getAnchorTable()).isNull();
        sub.setAnchorTable(null);
        assertThat(sub.getAnchorTable()).isNull();

        sub.setMode(null);
        assertThat(sub.getMode()).isEqualTo(SubsetConfig.SampleMode.PERCENT);
        sub.setMode(SubsetConfig.SampleMode.ROW_COUNT);
        assertThat(sub.getMode()).isEqualTo(SubsetConfig.SampleMode.ROW_COUNT);

        sub.setPercent(null);
        assertThat(sub.effectivePercent()).isEqualTo(10.0);
        sub.setPercent(Double.NaN);
        assertThat(sub.effectivePercent()).isEqualTo(10.0);
        sub.setPercent(0.0);
        assertThat(sub.effectivePercent()).isEqualTo(0.01);
        sub.setPercent(250.0);
        assertThat(sub.effectivePercent()).isEqualTo(100.0);
        sub.setPercent(22.5);
        assertThat(sub.effectivePercent()).isEqualTo(22.5);

        sub.setRowCount(null);
        assertThat(sub.effectiveRowCount()).isEqualTo(500);
        sub.setRowCount(0);
        assertThat(sub.effectiveRowCount()).isEqualTo(500);
        sub.setRowCount(-10);
        assertThat(sub.effectiveRowCount()).isEqualTo(500);
        sub.setRowCount(75);
        assertThat(sub.effectiveRowCount()).isEqualTo(75);

        sub.setWhereClause("  status = 'OPEN'  ");
        assertThat(sub.getWhereClause()).isEqualTo("status = 'OPEN'");
        sub.setWhereClause(" ");
        assertThat(sub.getWhereClause()).isNull();

        sub.setMaxAnchorRows(null);
        assertThat(sub.effectiveMaxAnchorRows()).isEqualTo(50_000);
        sub.setMaxAnchorRows(-5);
        assertThat(sub.effectiveMaxAnchorRows()).isEqualTo(0);
        sub.setMaxAnchorRows(2500);
        assertThat(sub.effectiveMaxAnchorRows()).isEqualTo(2500);

        sub.setIncludeDownward(false);
        sub.setIncludeUpward(false);
        sub.setIncludeSelfRefAncestors(false);
        assertThat(sub.isIncludeDownward()).isFalse();
        assertThat(sub.isIncludeUpward()).isFalse();
        assertThat(sub.isIncludeSelfRefAncestors()).isFalse();

        sub.setMaxDownwardDepth(-1);
        assertThat(sub.getMaxDownwardDepth()).isNull();
        sub.setMaxDownwardDepth(3);
        assertThat(sub.getMaxDownwardDepth()).isEqualTo(3);

        sub.setMaxChildrenPerParent(0);
        assertThat(sub.getMaxChildrenPerParent()).isNull();
        sub.setMaxChildrenPerParent(12);
        assertThat(sub.getMaxChildrenPerParent()).isEqualTo(12);

        sub.setMaxRowsPerTable(null);
        assertThat(sub.effectiveMaxRowsPerTable()).isEqualTo(100_000);
        sub.setMaxRowsPerTable(-50);
        assertThat(sub.effectiveMaxRowsPerTable()).isEqualTo(0);
        sub.setMaxRowsPerTable(10_000);
        assertThat(sub.effectiveMaxRowsPerTable()).isEqualTo(10_000);

        sub.setFullCopyTables(null);
        assertThat(sub.getFullCopyTables()).isEmpty();
        sub.setFullCopyTables(List.of("ref_a", "ref_b"));
        assertThat(sub.getFullCopyTables()).containsExactly("ref_a", "ref_b");

        sub.setExcludedTables(null);
        assertThat(sub.getExcludedTables()).isEmpty();
        sub.setExcludedTables(List.of("audit_log"));
        assertThat(sub.getExcludedTables()).containsExactly("audit_log");

        sub.setSeed(9876L);
        assertThat(sub.getSeed()).isEqualTo(9876L);

        // MaskingConfig defaults, clamping, and null-safe collections
        MaskingConfig mask = new MaskingConfig();
        assertThat(mask.getFkMode()).isEqualTo(MaskingConfig.FkHandlingMode.FK_COHERENT);
        assertThat(mask.isRevalidateConstraints()).isFalse();
        assertThat(mask.isPreserveSourceIds()).isTrue();
        assertThat(mask.getDefaultMaxRowsPerTable()).isEqualTo(5_000);
        assertThat(mask.getBatchCommitSize()).isNull();
        assertThat(mask.getParallelism()).isEqualTo(4);
        assertThat(mask.getSeed()).isNull();
        assertThat(mask.getIncludedTables()).isEmpty();
        assertThat(mask.getTableWhereClauses()).isEmpty();
        assertThat(mask.getTableRowLimits()).isEmpty();
        assertThat(mask.getTables()).isEmpty();
        assertThat(mask.getFpeOptions()).isEmpty();
        assertThat(mask.getSubset()).isNull();

        mask.setFkMode(null);
        assertThat(mask.getFkMode()).isEqualTo(MaskingConfig.FkHandlingMode.FK_COHERENT);
        mask.setFkMode(MaskingConfig.FkHandlingMode.DISABLE_TARGET_FKS);
        assertThat(mask.getFkMode()).isEqualTo(MaskingConfig.FkHandlingMode.DISABLE_TARGET_FKS);
        mask.setFkMode(MaskingConfig.FkHandlingMode.IGNORE_FKS);
        assertThat(mask.getFkMode()).isEqualTo(MaskingConfig.FkHandlingMode.IGNORE_FKS);

        mask.setRevalidateConstraints(true);
        mask.setPreserveSourceIds(false);
        mask.setDefaultMaxRowsPerTable(-99);
        mask.setBatchCommitSize(1000);
        mask.setParallelism(0);
        assertThat(mask.isRevalidateConstraints()).isTrue();
        assertThat(mask.isPreserveSourceIds()).isFalse();
        assertThat(mask.getDefaultMaxRowsPerTable()).isEqualTo(0);
        assertThat(mask.getBatchCommitSize()).isEqualTo(1000);
        assertThat(mask.getParallelism()).isEqualTo(1);
        mask.setParallelism(99);
        assertThat(mask.getParallelism()).isEqualTo(8);
        mask.setSeed(12345L);
        assertThat(mask.getSeed()).isEqualTo(12345L);

        mask.setIncludedTables(null);
        assertThat(mask.getIncludedTables()).isEmpty();
        mask.setIncludedTables(List.of("CUSTOMERS"));
        assertThat(mask.getIncludedTables()).containsExactly("CUSTOMERS");

        mask.setTableWhereClauses(null);
        assertThat(mask.getTableWhereClauses()).isEmpty();
        mask.setTableWhereClauses(Map.of("CUSTOMERS", "ID < 100"));
        assertThat(mask.getTableWhereClauses()).containsEntry("CUSTOMERS", "ID < 100");

        mask.setTableRowLimits(null);
        assertThat(mask.getTableRowLimits()).isEmpty();
        mask.setTableRowLimits(Map.of("CUSTOMERS", 200));
        assertThat(mask.getTableRowLimits()).containsEntry("CUSTOMERS", 200);

        mask.setTables(null);
        assertThat(mask.getTables()).isEmpty();
        mask.setTables(Map.of("CUSTOMERS", Map.of("EMAIL", DataMasker.MaskStrategy.EMAIL)));
        assertThat(mask.getTables().get("CUSTOMERS")).containsEntry("EMAIL", DataMasker.MaskStrategy.EMAIL);

        FpeColumnConfig fpe = FpeColumnConfig.of("  card-domain  ", 6, 4);
        fpe.setPreserveCheckDigit(false);
        fpe.setMinValue(1000L);
        fpe.setMaxValue(9999L);
        assertThat(fpe.getTweak()).isEqualTo("card-domain");
        assertThat(fpe.getPreservePrefix()).isEqualTo(6);
        assertThat(fpe.getPreserveSuffix()).isEqualTo(4);
        assertThat(fpe.getPreserveCheckDigit()).isFalse();
        assertThat(fpe.isPreserveCheckDigitEffective()).isFalse();
        assertThat(fpe.getMinValue()).isEqualTo(1000L);
        assertThat(fpe.getMaxValue()).isEqualTo(9999L);
        assertThat(FpeColumnConfig.EMPTY.isPreserveCheckDigitEffective()).isTrue();
        fpe.setTweak("  ");
        fpe.setPreservePrefix(-2);
        fpe.setPreserveSuffix(-3);
        assertThat(fpe.getTweak()).isNull();
        assertThat(fpe.getPreservePrefix()).isEqualTo(0);
        assertThat(fpe.getPreserveSuffix()).isEqualTo(0);

        mask.setFpeOptions(null);
        assertThat(mask.getFpeOptions()).isEmpty();
        mask.setFpeOptions(Map.of("CUSTOMERS", Map.of("CARD_NO", fpe)));
        assertThat(mask.getFpeOptions().get("CUSTOMERS")).containsKey("CARD_NO");

        mask.setSubset(sub);
        assertThat(mask.getSubset()).isSameAs(sub);
    }
}
