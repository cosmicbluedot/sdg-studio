package dev.sdg.core.generator;

import dev.sdg.core.config.*;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.planner.ShardPlanner;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import dev.sdg.core.stats.StatisticalFidelityMonitor;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.attribute.CodeAttribute;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CounterRngAndFastPathTest {

    @Test
    void generateStatelessRowBytecodeIsStrictlyUnder200Bytes() throws Exception {
        byte[] classBytes;
        try (InputStream is = RowGenerationPipeline.class.getResourceAsStream("RowGenerationPipeline.class")) {
            assertThat(is).isNotNull();
            classBytes = is.readAllBytes();
        }
        ClassModel cm = ClassFile.of().parse(classBytes);
        MethodModel target = cm.methods().stream()
                .filter(m -> m.methodName().equalsString("generateStatelessRow"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("generateStatelessRow method not found"));

        CodeAttribute codeAttr = target.code()
                .map(CodeAttribute.class::cast)
                .orElseThrow(() -> new AssertionError("generateStatelessRow has no Code attribute"));

        int bytecodeLength = codeAttr.codeLength();
        assertThat(bytecodeLength)
                .as("RowGenerationPipeline.generateStatelessRow bytecode length must stay < 200B for C2 inlining")
                .isLessThan(200);
    }

    @Test
    void counterRngAndReseedableCounterRandomProduceDeterministicBoundedDraws() {
        CounterRng rngA = new CounterRng();
        CounterRng rngB = new CounterRng();

        rngA.reseed(12345L, 987654321L, 3L, 2);
        rngB.reseed(12345L, 987654321L, 3L, 2);

        ReseedableCounterRandom randA = new ReseedableCounterRandom(new CounterRng());
        ReseedableCounterRandom randB = new ReseedableCounterRandom(new CounterRng());
        randA.reseed(12345L, 987654321L, 3L, 2);
        randB.reseed(12345L, 987654321L, 3L, 2);

        for (int i = 0; i < 200; i++) {
            assertThat(rngA.nextLong()).isEqualTo(rngB.nextLong());
            assertThat(rngA.nextInt()).isEqualTo(rngB.nextInt());
            assertThat(rngA.nextInt(17)).isEqualTo(rngB.nextInt(17)).isBetween(0, 16);
            assertThat(rngA.nextInt(16)).isEqualTo(rngB.nextInt(16)).isBetween(0, 15);
            assertThat(rngA.nextInt(10, 50)).isEqualTo(rngB.nextInt(10, 50)).isBetween(10, 49);
            assertThat(rngA.nextInt(Integer.MIN_VALUE, Integer.MAX_VALUE))
                    .isEqualTo(rngB.nextInt(Integer.MIN_VALUE, Integer.MAX_VALUE));
            assertThat(rngA.nextLong(64L)).isEqualTo(rngB.nextLong(64L)).isBetween(0L, 63L);
            assertThat(rngA.nextLong(100L)).isEqualTo(rngB.nextLong(100L)).isBetween(0L, 99L);
            assertThat(rngA.nextLong(1000L, 5000L)).isEqualTo(rngB.nextLong(1000L, 5000L)).isBetween(1000L, 4999L);
            assertThat(rngA.nextLong(0L, 1024L)).isEqualTo(rngB.nextLong(0L, 1024L)).isBetween(0L, 1023L);
            assertThat(rngA.nextLong(Long.MIN_VALUE, Long.MAX_VALUE))
                    .isEqualTo(rngB.nextLong(Long.MIN_VALUE, Long.MAX_VALUE));
            assertThat(rngA.nextFloat()).isEqualTo(rngB.nextFloat()).isBetween(0.0f, 1.0f);
            assertThat(rngA.nextDouble()).isEqualTo(rngB.nextDouble()).isBetween(0.0, 1.0);
            assertThat(rngA.nextBoolean()).isEqualTo(rngB.nextBoolean());
            assertThat(rngA.nextGaussian()).isEqualTo(rngB.nextGaussian()).isFinite();

            assertThat(randA.nextInt()).isEqualTo(randB.nextInt());
            assertThat(randA.nextInt(31)).isEqualTo(randB.nextInt(31)).isBetween(0, 30);
            assertThat(randA.nextInt(5, 25)).isEqualTo(randB.nextInt(5, 25)).isBetween(5, 24);
            assertThat(randA.nextLong()).isEqualTo(randB.nextLong());
            assertThat(randA.nextLong(77L)).isEqualTo(randB.nextLong(77L)).isBetween(0L, 76L);
            assertThat(randA.nextLong(10L, 90L)).isEqualTo(randB.nextLong(10L, 90L)).isBetween(10L, 89L);
            assertThat(randA.nextFloat()).isEqualTo(randB.nextFloat()).isBetween(0.0f, 1.0f);
            assertThat(randA.nextDouble()).isEqualTo(randB.nextDouble()).isBetween(0.0, 1.0);
            assertThat(randA.nextBoolean()).isEqualTo(randB.nextBoolean());
            assertThat(randA.nextGaussian()).isEqualTo(randB.nextGaussian()).isFinite();
            assertThat(randA.next(12)).isEqualTo(randB.next(12)).isBetween(0, (1 << 12) - 1);
        }

        byte[] bytesA = new byte[19];
        byte[] bytesB = new byte[19];
        randA.nextBytes(bytesA);
        randB.nextBytes(bytesB);
        assertThat(bytesA).isEqualTo(bytesB);
        assertThat(randA.delegate()).isNotNull();
        randA.setSeed(99L); // no-op guard
    }

    @Test
    void filteredParentRowPoolAndRowAssignmentBackwardsCompatOverloadsPreserveLineageUid() {
        TableDef parentTbl = new TableDef(
                TableId.of("app", "accounts"),
                List.of(
                        ColumnDef.builder("id", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("tier", LogicalType.STRING).length(16).nullable(false).build()
                ),
                List.of("id"), List.of(), List.of(), List.of());
        ColumnarRowPool pool = new ColumnarRowPool(parentTbl, List.of("id", "tier"));
        TableColumnLayout layout = TableColumnLayout.forTable(parentTbl);
        int[] mapIdx = pool.mapLayoutIndices(layout);
        IndexedRow row = new IndexedRow(layout);
        for (int i = 0; i < 6; i++) {
            row.clear();
            row.putByIndex(0, i + 1);
            row.putByIndex(1, (i % 2 == 0) ? "GOLD" : "FREE");
            pool.addProjected(row, mapIdx, CounterRng.mix64(100L + i));
        }

        TableDef childTbl = new TableDef(
                TableId.of("app", "orders"),
                List.of(
                        ColumnDef.builder("id", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("acct_id", LogicalType.INTEGER).nullable(false).build()
                ),
                List.of("id"), List.of(),
                List.of(new dev.sdg.core.schema.ForeignKeyDef("fk_acct", TableId.of("app", "orders"), List.of("acct_id"),
                        TableId.of("app", "accounts"), List.of("id"), false)),
                List.of());
        TableConfig childTc = new TableConfig();
        TableConfig.FilteredForeignKeyConfig ffk = new TableConfig.FilteredForeignKeyConfig();
        ffk.setFkColumns(List.of("acct_id"));
        ffk.setParentFilterColumn("tier");
        ffk.setParentAllowedValues(List.of("GOLD"));
        childTc.setFilteredForeignKeys(List.of(ffk));

        List<Map<String, Object>> filtered = ForeignKeyRowPopulator.filterParentPool(
                childTbl.foreignKeys().getFirst(), childTc, pool);
        assertThat(filtered).hasSize(3).isInstanceOf(ParentRowPool.class);
        ParentRowPool fp = (ParentRowPool) filtered;
        assertThat(fp.columnIndex("tier")).isEqualTo(1);
        assertThat(fp.getValue(1, 0)).isEqualTo(3);
        assertThat(fp.getLineageUid(1)).isEqualTo(pool.getLineageUid(2));
        assertThat(ForeignKeyRowPopulator.originalOrdinal(filtered, 1)).isEqualTo(2);
        assertThat(fp.mapLayoutIndices(layout)).hasSize(2);

        RowAssignmentPlanner.RowAssignment legacyRa = new RowAssignmentPlanner.RowAssignment(
                childTbl.foreignKeys().getFirst(), filtered.getFirst(), Map.of(), Map.of(), Map.of());
        assertThat(legacyRa.drivingParentOrdinal()).isEqualTo(-1);
        assertThat(legacyRa.lineageUid()).isZero();
    }

    @Test
    void virtualSequencePoolTracksLineageUidAndPreservesPriorUidsOnSpill() {
        ColumnDef idCol = ColumnDef.builder("id", LogicalType.BIGINT).identity(true).nullable(false).build();
        TableDef table = new TableDef(TableId.of("app", "roots"), List.of(idCol), List.of("id"), List.of(), List.of(), List.of());

        long salt = 3L << 32;
        long start = 1L;
        long stride = 4L;
        VirtualSequencePool pool = new VirtualSequencePool(table, idCol, salt, start, stride);
        TableColumnLayout layout = TableColumnLayout.forTable(table);
        int[] indices = pool.mapLayoutIndices(layout);
        IndexedRow row = new IndexedRow(layout);

        for (int r = 0; r < 100; r++) {
            long globalIdx = start + r * stride;
            long uid = CounterRng.mix64(salt ^ globalIdx);
            row.putByIndex(0, globalIdx + 1L);
            pool.addProjected(row, indices, uid);
            assertThat(pool.getLineageUid(r)).isEqualTo(uid);
        }
        assertThat(pool.isVirtual()).isTrue();

        // Force spill via custom non-arithmetic lineageUid -> prior lineageUids remain intact
        long customUid = 0xCAFEBABE12345678L;
        row.putByIndex(0, 9999L);
        pool.addProjected(row, indices, customUid);
        assertThat(pool.isVirtual()).isFalse();
        assertThat(pool.size()).isEqualTo(101);
        for (int r = 0; r < 100; r++) {
            assertThat(pool.getLineageUid(r)).isEqualTo(CounterRng.mix64(salt ^ (start + r * stride)));
        }
        assertThat(pool.getLineageUid(100)).isEqualTo(customUid);
    }

    @Test
    void tableExecutionContextActivatesStatelessFastPathOnlyWhenFeatureMaskIsZero() throws Exception {
        SchemaModel schema = new DdlSchemaParser().parse("""
                CREATE TABLE app.fast_tbl (
                    id BIGINT NOT NULL PRIMARY KEY,
                    amount DECIMAL(10, 2) NOT NULL,
                    status VARCHAR(16) NOT NULL CHECK (status IN ('NEW', 'PAID'))
                );
                CREATE TABLE app.stateful_tbl (
                    id BIGINT NOT NULL PRIMARY KEY,
                    email VARCHAR(80) NOT NULL,
                    score INT NOT NULL
                );
                """, DialectType.POSTGRESQL);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setDialect(DialectType.POSTGRESQL);
        cfg.setDefaultRows(10);

        TableConfig fastTc = new TableConfig();
        ColumnRuleConfig idSeq = new ColumnRuleConfig();
        idSeq.setType(GeneratorType.SEQUENCE);
        idSeq.setStart(1L);
        fastTc.getColumns().put("id", idSeq);
        ColumnRuleConfig amtRule = new ColumnRuleConfig();
        amtRule.setType(GeneratorType.RANGE);
        amtRule.setMin(BigDecimal.ONE);
        amtRule.setMax(BigDecimal.TEN);
        fastTc.getColumns().put("amount", amtRule);
        cfg.getTables().put("app.fast_tbl", fastTc);

        TableConfig statefulTc = new TableConfig();
        statefulTc.getColumns().put("id", idSeq);
        RowInvariantConfig ri = new RowInvariantConfig();
        ri.setName("score_gt_5");
        ri.setExpression("#row['score'] > 5");
        statefulTc.setRowInvariants(List.of(ri));
        cfg.getTables().put("app.stateful_tbl", statefulTc);

        GenerationPlan plan = new DependencyPlanner().plan(schema, cfg);
        TablePlan fastTp = plan.insertOrder().get(0);
        TablePlan statefulTp = plan.insertOrder().get(1);

        RollupTracker rt = new RollupTracker(plan, cfg, Map.of());
        InvariantEvaluator ie = new InvariantEvaluator(plan, cfg, List.of());
        StatisticalFidelityMonitor fm = new StatisticalFidelityMonitor(cfg.getSeed());
        ColumnValueGenerator cvg = new ColumnValueGenerator();

        TableExecutionContext fastCtx = new TableExecutionContext(
                0, fastTp, fastTc, cfg, null, LocalDateTime.of(2026, 6, 15, 12, 0),
                Map.of(), new HashMap<>(), new HashMap<>(), rt, ie, fm, cvg, 25, ShardPlanner.TableShardSlice.IDENTITY);
        assertThat(fastCtx.featureMask).isZero();
        assertThat(fastCtx.fastStatelessPath).isTrue();
        assertThat(fastCtx.usesFaker).isFalse();

        TableExecutionContext statefulCtx = new TableExecutionContext(
                1, statefulTp, statefulTc, cfg, null, LocalDateTime.of(2026, 6, 15, 12, 0),
                Map.of(), new HashMap<>(), new HashMap<>(), rt, ie, fm, cvg, 25, ShardPlanner.TableShardSlice.IDENTITY);
        assertThat(statefulCtx.featureMask).isNotZero();
        assertThat(statefulCtx.fastStatelessPath).isFalse();
        assertThat(statefulCtx.usesFaker).isTrue(); // AUTO_HEURISTIC EMAIL
    }

    @Test
    void poolMemoryEstimatorAccountsForVirtualSequenceAndDetects2GbOverflow() {
        SchemaModel schema = new DdlSchemaParser().parse("""
                CREATE TABLE dw.dim_pk_only (
                    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY
                );
                CREATE TABLE dw.dim_wide (
                    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    name VARCHAR(120) NOT NULL
                );
                CREATE TABLE dw.fact_wide (
                    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    pk_only_id BIGINT NOT NULL REFERENCES dw.dim_pk_only(id),
                    wide_id BIGINT NOT NULL REFERENCES dw.dim_wide(id),
                    note VARCHAR(40) NOT NULL
                );
                """, DialectType.POSTGRESQL);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setDialect(DialectType.POSTGRESQL);
        TableConfig pkOnly = new TableConfig();
        pkOnly.setRows(100_000_000);
        TableConfig wideDim = new TableConfig();
        wideDim.setRows(20_000_000);
        TableConfig fact = new TableConfig();
        fact.setRows(1_000);
        // Retain dim_wide.name in parent pool via computed reference
        ColumnRuleConfig noteRule = new ColumnRuleConfig();
        noteRule.setType(GeneratorType.COMPUTED);
        noteRule.setExpression("#fk['wide_id']['name']");
        fact.getColumns().put("note", noteRule);

        cfg.getTables().put("dw.dim_pk_only", pkOnly);
        cfg.getTables().put("dw.dim_wide", wideDim);
        cfg.getTables().put("dw.fact_wide", fact);

        GenerationPlan plan = new DependencyPlanner().plan(schema, cfg);
        long bytes = PoolMemoryEstimator.estimateReplicatedPoolBytes(plan, cfg);
        assertThat(bytes).isGreaterThan(PoolMemoryEstimator.MAX_REPLICATED_POOL_BYTES);

        // Shrink wideDim rows so only pkOnly is huge -> VirtualSequencePool keeps total << 2 GB
        wideDim.setRows(1_000);
        GenerationPlan smallPlan = new DependencyPlanner().plan(schema, cfg);
        long smallBytes = PoolMemoryEstimator.estimateReplicatedPoolBytes(smallPlan, cfg);
        assertThat(smallBytes).isLessThan(1_000_000L);

        // Exercise FACT_RANGE, ROOT_RANGE, and COMPONENT modes in PoolMemoryEstimator
        cfg.setReferenceDate("2026-06-15");
        cfg.setSharding(new dev.sdg.core.config.ShardConfig(0, 2, dev.sdg.core.config.ShardConfig.ShardMode.COMPONENT, null, null));
        assertThat(PoolMemoryEstimator.estimateReplicatedPoolBytes(smallPlan, cfg)).isZero();

        cfg.setSharding(new dev.sdg.core.config.ShardConfig(0, 2, dev.sdg.core.config.ShardConfig.ShardMode.FACT_RANGE, null, null));
        assertThat(PoolMemoryEstimator.estimateReplicatedPoolBytes(smallPlan, cfg)).isGreaterThan(0L);

        cfg.setSharding(new dev.sdg.core.config.ShardConfig(0, 2, dev.sdg.core.config.ShardConfig.ShardMode.ROOT_RANGE, "dw.dim_wide", null));
        assertThat(PoolMemoryEstimator.estimateReplicatedPoolBytes(smallPlan, cfg)).isEqualTo(64L);

        // Cover all logical types in PoolMemoryEstimator width calculation
        SchemaModel allTypesSchema = new DdlSchemaParser().parse("""
                CREATE TABLE dw.dim_all (
                    id INT PRIMARY KEY,
                    flag BOOLEAN NOT NULL,
                    big BIGINT NOT NULL,
                    dbl DOUBLE PRECISION NOT NULL,
                    dt DATE NOT NULL,
                    tm TIME NOT NULL,
                    ts TIMESTAMP NOT NULL,
                    dec DECIMAL(10, 2) NOT NULL,
                    uid UUID NOT NULL,
                    txt VARCHAR(40) NOT NULL
                );
                CREATE TABLE dw.child_all (
                    id INT PRIMARY KEY,
                    dim_id INT NOT NULL REFERENCES dw.dim_all(id),
                    expr VARCHAR(200) NOT NULL
                );
                """, DialectType.POSTGRESQL);
        ProjectConfig allCfg = new ProjectConfig();
        TableConfig allDimTc = new TableConfig();
        allDimTc.setRows(1_000);
        TableConfig allChildTc = new TableConfig();
        ColumnRuleConfig exprRule = new ColumnRuleConfig();
        exprRule.setType(GeneratorType.COMPUTED);
        exprRule.setExpression("#parent['flag'] + '' + #parent['big'] + #parent['dbl'] + #parent['dt'] + #parent['tm'] + #parent['ts'] + #parent['dec'] + #parent['uid'] + #parent['txt']");
        allChildTc.getColumns().put("expr", exprRule);
        allCfg.getTables().put("dw.dim_all", allDimTc);
        allCfg.getTables().put("dw.child_all", allChildTc);
        assertThat(PoolMemoryEstimator.estimateReplicatedPoolBytes(
                new DependencyPlanner().plan(allTypesSchema, allCfg), allCfg)).isGreaterThan(100_000L);
    }

    @Test
    void foreignKeyRowPopulatorCoversOrdinalZipfEmptyNullableAndLegacyOverloads() {
        TableDef parentTbl = new TableDef(
                TableId.of("app", "p"),
                List.of(ColumnDef.builder("id", LogicalType.INTEGER).nullable(false).build()),
                List.of("id"), List.of(), List.of(), List.of());
        TableDef childTbl = new TableDef(
                TableId.of("app", "c"),
                List.of(
                        ColumnDef.builder("id", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("p_id", LogicalType.INTEGER).nullable(true).build()
                ),
                List.of("id"), List.of(),
                List.of(new dev.sdg.core.schema.ForeignKeyDef("fk_p", TableId.of("app", "c"), List.of("p_id"),
                        TableId.of("app", "p"), List.of("id"), false)),
                List.of());

        TableColumnLayout layout = TableColumnLayout.forTable(childTbl);
        IndexedRow row = new IndexedRow(layout);
        CounterRng rng = new CounterRng(42L);
        List<Map<String, Object>> plainPool = List.of(Map.of("id", 10), Map.of("id", 20));
        TableExecutionContext.CompiledFkPlan zipfPlan = new TableExecutionContext.CompiledFkPlan(
                childTbl, layout, childTbl.foreignKeys().getFirst(), false, true, plainPool);

        int picked = ForeignKeyRowPopulator.populateCompiledFkOrdinal(childTbl, zipfPlan, null, rng, row);
        assertThat(picked).isBetween(0, 1);
        assertThat(ForeignKeyRowPopulator.populateCompiledFk(childTbl, zipfPlan, null, rng, row, true)).isNotNull();
        assertThat(ForeignKeyRowPopulator.populateCompiledFk(childTbl, zipfPlan, null, new SplittableRandom(7L), row, false)).isNotNull();

        TableExecutionContext.CompiledFkPlan emptyNullable = new TableExecutionContext.CompiledFkPlan(
                childTbl, layout, childTbl.foreignKeys().getFirst(), false, false, List.of());
        assertThat(ForeignKeyRowPopulator.populateCompiledFkOrdinal(childTbl, emptyNullable, null, rng, row)).isEqualTo(-1);
        assertThat(row.get("p_id")).isNull();
    }

    @Test
    void virtualSequencePoolViewSpillAndShardPlannerGuardBranches() {
        TableDef seqTable = new TableDef(
                TableId.of("app", "vseq"),
                List.of(ColumnDef.builder("id", LogicalType.INTEGER).nullable(false).build()),
                List.of("id"), List.of(), List.of(), List.of());
        VirtualSequencePool vpool = new VirtualSequencePool(seqTable, seqTable.columns().getFirst(), 77L, 1L, 1L);
        vpool.add(Map.of("id", 10));
        vpool.add(Map.of("id", 20));
        Map<String, Object> view = vpool.get(1);
        assertThat(view.size()).isEqualTo(1);
        assertThat(view.containsKey("id")).isTrue();
        assertThat(view.containsKey("other")).isFalse();
        assertThat(view.containsKey(123)).isFalse();
        assertThat(view.get("id")).isEqualTo(20);
        assertThat(view.get("other")).isNull();
        assertThat(view.get(123)).isNull();
        CaseInsensitiveLookup cil = (CaseInsensitiveLookup) view;
        assertThat(cil.containsKeyIgnoreCase("ID")).isTrue();
        assertThat(cil.containsKeyIgnoreCase("id")).isTrue();
        assertThat(cil.containsKeyIgnoreCase(null)).isFalse();
        assertThat(cil.containsKeyIgnoreCase("nope")).isFalse();
        assertThat(cil.getIgnoreCase("ID")).isEqualTo(20);
        assertThat(cil.getIgnoreCase("nope")).isNull();
        assertThat(cil.getIgnoreCase(null)).isNull();
        assertThat(view.entrySet()).containsExactly(Map.entry("id", 20));
        assertThatThrownBy(() -> vpool.get(-1)).isInstanceOf(IndexOutOfBoundsException.class);
        assertThatThrownBy(() -> vpool.getLineageUid(-1)).isInstanceOf(IndexOutOfBoundsException.class);
        // Trigger spill fallback via non-arithmetic entry and subsequent add
        vpool.add(Map.of("id", 99));
        vpool.add(Map.of("id", 100));
        assertThat(vpool.size()).isEqualTo(4);
        assertThat(vpool.get(3).get("id")).isEqualTo(100);
        assertThat(vpool.getLineageUid(2)).isNotZero();

        assertThat(PoolMemoryEstimator.estimateReplicatedPoolBytes(null, null)).isZero();
        assertThat(PoolMemoryEstimator.estimateReplicatedPools(null, null, null).totalBytes()).isZero();

        SchemaModel schema = new DdlSchemaParser().parse("""
                CREATE TABLE dim (id INT PRIMARY KEY);
                CREATE TABLE root (id INT PRIMARY KEY);
                CREATE TABLE child (
                    id INT PRIMARY KEY,
                    root_id INT NOT NULL REFERENCES root(id),
                    dim_id INT NOT NULL REFERENCES dim(id)
                );
                """, DialectType.POSTGRESQL);
        ProjectConfig cfg = new ProjectConfig();
        cfg.setReferenceDate("2026-06-15");
        TableConfig dimTc = new TableConfig();
        dimTc.setRows(5);
        TableConfig rootTc = new TableConfig();
        rootTc.setRows(6);
        TableConfig childTc = new TableConfig();
        childTc.setRows(12);
        cfg.getTables().put("dim", dimTc);
        cfg.getTables().put("root", rootTc);
        cfg.getTables().put("child", childTc);
        GenerationPlan plan = new DependencyPlanner().plan(schema, cfg);

        cfg.setSharding(new ShardConfig(0, 0, ShardConfig.ShardMode.COMPONENT, null, ShardConfig.ShardPhase.ALL));
        assertThat(ShardPlanner.planForShard(plan, cfg).scopedPlan()).isSameAs(plan);
        cfg.setSharding(new ShardConfig(-1, 2, ShardConfig.ShardMode.COMPONENT, null, ShardConfig.ShardPhase.ALL));
        assertThatThrownBy(() -> ShardPlanner.planForShard(plan, cfg)).isInstanceOf(IllegalArgumentException.class);
        cfg.setSharding(new ShardConfig(2, 2, ShardConfig.ShardMode.COMPONENT, null, ShardConfig.ShardPhase.ALL));
        assertThatThrownBy(() -> ShardPlanner.planForShard(plan, cfg)).isInstanceOf(IllegalArgumentException.class);
        cfg.setSharding(new ShardConfig(0, 2, ShardConfig.ShardMode.ROOT_RANGE, null, ShardConfig.ShardPhase.ALL));
        assertThatThrownBy(() -> ShardPlanner.planForShard(plan, cfg)).isInstanceOf(IllegalArgumentException.class);
        cfg.setSharding(new ShardConfig(0, 2, ShardConfig.ShardMode.ROOT_RANGE, "missing_tbl", ShardConfig.ShardPhase.ALL));
        assertThatThrownBy(() -> ShardPlanner.planForShard(plan, cfg)).isInstanceOf(IllegalArgumentException.class);
        cfg.setReferenceDate("");
        assertThatThrownBy(() -> ShardPlanner.planForShard(plan, cfg)).isInstanceOf(IllegalArgumentException.class);
        cfg.setReferenceDate("2026-06-15");

        // Exercise FACT_RANGE REPLICATED/SHARDED phases and ROOT_RANGE phases + partition alignment refs
        cfg.setSharding(new ShardConfig(0, 2, ShardConfig.ShardMode.FACT_RANGE, null, ShardConfig.ShardPhase.REPLICATED));
        assertThat(ShardPlanner.planForShard(plan, cfg).scopedPlan().insertOrder()).isNotEmpty();
        cfg.setSharding(new ShardConfig(1, 2, ShardConfig.ShardMode.FACT_RANGE, null, ShardConfig.ShardPhase.SHARDED));
        assertThat(ShardPlanner.planForShard(plan, cfg).scopedPlan().insertOrder()).isNotEmpty();
        cfg.setSharding(new ShardConfig(0, 2, ShardConfig.ShardMode.ROOT_RANGE, "root", ShardConfig.ShardPhase.REPLICATED));
        assertThat(ShardPlanner.planForShard(plan, cfg).scopedPlan().insertOrder()).isNotEmpty();
        cfg.setSharding(new ShardConfig(1, 2, ShardConfig.ShardMode.ROOT_RANGE, "root", ShardConfig.ShardPhase.SHARDED));
        assertThat(ShardPlanner.planForShard(plan, cfg).scopedPlan().insertOrder()).isNotEmpty();

        // ROOT_RANGE stateAccumulators parent./fk. refs and siblingSplits replicated target rejection
        LedgerAccumulatorConfig laParent = new LedgerAccumulatorConfig();
        laParent.setName("p_ref");
        laParent.setParentTable("root");
        laParent.setPartitionColumns(List.of("parent.id", "fk.root.id"));
        childTc.setStateAccumulators(List.of(laParent));
        cfg.setSharding(new ShardConfig(0, 2, ShardConfig.ShardMode.ROOT_RANGE, "root", ShardConfig.ShardPhase.ALL));
        assertThat(ShardPlanner.planForShard(plan, cfg).slicesByTable()).isNotEmpty();

        SiblingSplitConfig badSplit = new SiblingSplitConfig();
        badSplit.setName("rep_split");
        badSplit.setParentTable("dim");
        badSplit.setColumn("id");
        childTc.setSiblingSplits(List.of(badSplit));
        assertThatThrownBy(() -> ShardPlanner.planForShard(plan, cfg))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("siblingSplits");
    }

    @Test
    void rootRangeStandaloneSiblingSplitsWithRemainderMatchesUnshardedPerParent() throws Exception {
        SchemaModel schema = new DdlSchemaParser().parse("""
                CREATE TABLE invoices (id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY, total_amt DECIMAL(10, 2) NOT NULL);
                CREATE TABLE invoice_lines (id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY, invoice_id BIGINT NOT NULL REFERENCES invoices(id), line_amt DECIMAL(10, 2) NOT NULL);
                """, DialectType.POSTGRESQL);
        SyntheticDataGenerator gen = new SyntheticDataGenerator();
        for (int[] pair : new int[][]{{5, 12}, {7, 18}, {3, 5}}) {
            int roots = pair[0], lines = pair[1];
            RowSink.InMemory unsharded = new RowSink.InMemory();
            gen.generate(schema, buildRemainderSplitConfig(roots, lines), unsharded);
            Map<Object, List<Object>> expected = new LinkedHashMap<>();
            for (GeneratedRow r : unsharded.rowsFor(TableId.of("public", "invoice_lines"))) {
                expected.computeIfAbsent(r.get("invoice_id"), _ -> new ArrayList<>()).add(r.get("line_amt"));
            }
            Map<Object, List<Object>> actual = new LinkedHashMap<>();
            int total = 0;
            for (int s = 0; s < 4; s++) {
                ProjectConfig sc = buildRemainderSplitConfig(roots, lines);
                sc.setSharding(new ShardConfig(s, 4, ShardConfig.ShardMode.ROOT_RANGE, "invoices", ShardConfig.ShardPhase.ALL));
                RowSink.InMemory sink = new RowSink.InMemory();
                gen.generate(schema, sc, sink);
                List<GeneratedRow> rows = sink.rowsFor(TableId.of("public", "invoice_lines"));
                total += rows.size();
                for (GeneratedRow r : rows) actual.computeIfAbsent(r.get("invoice_id"), _ -> new ArrayList<>()).add(r.get("line_amt"));
            }
            assertThat(total).isEqualTo(lines);
            assertThat(actual).isEqualTo(expected);
        }
    }

    private static ProjectConfig buildRemainderSplitConfig(int roots, int lines) {
        ProjectConfig cfg = new ProjectConfig();
        cfg.setSchemaVersion("0.8");
        cfg.setSeed(20260901L);
        cfg.setReferenceDate("2026-06-15");
        TableConfig invTc = new TableConfig();
        invTc.setRows(roots);
        ColumnRuleConfig totRule = new ColumnRuleConfig();
        totRule.setType(GeneratorType.CONSTANT);
        totRule.setConstantValue(new BigDecimal("100.00"));
        invTc.getColumns().put("total_amt", totRule);
        cfg.getTables().put("invoices", invTc);
        TableConfig lineTc = new TableConfig();
        lineTc.setRows(lines);
        SiblingSplitConfig split = new SiblingSplitConfig();
        split.setName("line_split");
        split.setColumn("line_amt");
        split.setTargetTotalExpression("#parent['total_amt']");
        lineTc.setSiblingSplits(List.of(split));
        cfg.getTables().put("invoice_lines", lineTc);
        return cfg;
    }
}
