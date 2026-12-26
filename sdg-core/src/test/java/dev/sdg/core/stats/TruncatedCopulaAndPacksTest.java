package dev.sdg.core.stats;

import dev.sdg.core.config.*;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.*;
import dev.sdg.core.packs.*;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableId;
import net.jqwik.api.*;
import net.jqwik.api.constraints.DoubleRange;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies O(1) truncated-copula orderConstraints (Gaussian + Student-t + discrete delta +
 * cycle rejection) and DomainPackRegistry + DomainPackApplier across all 5 YAML domain packs.
 */
class TruncatedCopulaAndPacksTest {

    private final DdlSchemaParser ddlParser = new DdlSchemaParser();
    private final SyntheticDataGenerator generator = new SyntheticDataGenerator();

    @Property(tries = 15)
    void truncatedCopulaStrictlyRespectsChainedInequalitiesAndCallerColumnOrder(
            @ForAll @DoubleRange(min = -0.8, max = 0.9) double r,
            @ForAll boolean useStudentT
    ) {
        // Deliberately order caller columns reversed (upper before middle before lower)
        // so topo-sort remapping is verified on every sample.
        List<String> cols = List.of("max_amt", "mid_amt", "min_amt");
        List<ConditionalGaussianCopula.MarginalAdapter> marginals = List.of(
                ConditionalGaussianCopula.ofDistribution(new UniformDistribution(0.0, 1000.0, 0.0)),
                ConditionalGaussianCopula.ofDistribution(new UniformDistribution(0.0, 1000.0, 0.0)),
                ConditionalGaussianCopula.ofDistribution(new UniformDistribution(0.0, 1000.0, 0.0))
        );
        List<ConditionalGaussianCopula.ChildBounds> bounds = List.of(
                new ConditionalGaussianCopula.ChildBounds(0.0, 1000.0, 1.0),
                new ConditionalGaussianCopula.ChildBounds(0.0, 1000.0, 1.0),
                new ConditionalGaussianCopula.ChildBounds(0.0, 1000.0, 1.0)
        );
        double[][] corr = {
                {1.0, r, 0.2},
                {r, 1.0, r},
                {0.2, r, 1.0}
        };
        List<LinkedColumnsConfig.OrderConstraint> orders = List.of(
                new LinkedColumnsConfig.OrderConstraint("min_amt", "mid_amt", true),
                new LinkedColumnsConfig.OrderConstraint("mid_amt", "max_amt", false)
        );
        ConditionalGaussianCopula copula = new ConditionalGaussianCopula(
                cols, marginals, List.of(), List.of(), corr, 0.0,
                useStudentT ? 4.0 : null, orders, bounds);

        Random rng = new Random(1234L);
        for (int i = 0; i < 60; i++) {
            double[] s = copula.sampleRow(null, 0L, rng);
            double maxAmt = Math.rint(s[0]);
            double midAmt = Math.rint(s[1]);
            double minAmt = Math.rint(s[2]);
            assertThat(minAmt).isLessThan(midAmt);
            assertThat(midAmt).isLessThanOrEqualTo(maxAmt);
        }
    }

    @Test
    void checkConstraintAutoInferenceAndCyclicOrderConstraintRejection() throws Exception {
        String ddl = """
                CREATE TABLE policy_claims (
                    id INT PRIMARY KEY,
                    deductible DECIMAL(10, 2) NOT NULL,
                    net_paid DECIMAL(10, 2) NOT NULL,
                    gross_loss DECIMAL(10, 2) NOT NULL,
                    filed_at DATE NOT NULL,
                    settled_at DATE NOT NULL,
                    CHECK (net_paid <= gross_loss),
                    CHECK (settled_at >= filed_at)
                );
                """;
        SchemaModel schema = ddlParser.parse(ddl, DialectType.POSTGRESQL);

        // 1. Cycle rejection in StatisticalConflictValidator
        ProjectConfig badCfg = new ProjectConfig();
        badCfg.setSchemaVersion("0.8");
        TableConfig badTc = new TableConfig();
        LinkedColumnsConfig badLg = new LinkedColumnsConfig();
        badLg.setColumns(List.of("deductible", "net_paid", "gross_loss"));
        badLg.setOrderConstraints(List.of(
                new LinkedColumnsConfig.OrderConstraint("deductible", "net_paid", false),
                new LinkedColumnsConfig.OrderConstraint("net_paid", "deductible", false)
        ));
        badTc.setLinkedColumns(List.of(badLg));
        badCfg.getTables().put("policy_claims", badTc);
        List<ValidationIssue> issues = new ProjectConfigLoader().validateDetailed(schema, badCfg);
        assertThat(issues).anyMatch(i -> "LINKED_ORDER_CYCLE".equals(i.code()));

        // 2. End-to-end generation with CHECK auto-inference + Student-t truncated copula
        ProjectConfig cfg = new ProjectConfig();
        cfg.setSchemaVersion("0.8");
        cfg.setSeed(707L);
        TableConfig tc = new TableConfig();
        tc.setRows(100);
        for (String num : List.of("deductible", "net_paid", "gross_loss")) {
            ColumnRuleConfig cr = new ColumnRuleConfig();
            cr.setType(GeneratorType.RANGE);
            cr.setMin(new BigDecimal("100.00"));
            cr.setMax(new BigDecimal("10000.00"));
            cr.setScale(2);
            tc.getColumns().put(num, cr);
        }
        LinkedColumnsConfig lg = new LinkedColumnsConfig();
        lg.setName("loss_bounds");
        lg.setColumns(List.of("net_paid", "gross_loss", "filed_at", "settled_at"));
        lg.setTailDegreesOfFreedom(5.0);
        lg.setCorrelations(List.of(
                new LinkedColumnsConfig.CorrelationPair("net_paid", "gross_loss", 0.8),
                new LinkedColumnsConfig.CorrelationPair("filed_at", "settled_at", 0.7)
        ));
        tc.setLinkedColumns(List.of(lg));
        cfg.getTables().put("policy_claims", tc);

        RowSink.InMemory sink = new RowSink.InMemory();
        generator.generate(schema, cfg, sink);
        List<GeneratedRow> claimRows = sink.rowsFor(schema.findTable("policy_claims").orElseThrow().id());
        assertThat(claimRows).hasSize(100);
        for (GeneratedRow row : claimRows) {
            BigDecimal net = (BigDecimal) row.get("net_paid");
            BigDecimal gross = (BigDecimal) row.get("gross_loss");
            LocalDate filed = (LocalDate) row.get("filed_at");
            LocalDate settled = (LocalDate) row.get("settled_at");
            assertThat(net).isLessThanOrEqualTo(gross);
            assertThat(settled).isAfterOrEqualTo(filed);
        }
    }

    @Test
    void domainPackRegistryLoadsAllFivePacksAndAppliesCleanly() {
        List<DomainPack> packs = DomainPackRegistry.listAll();
        assertThat(packs).hasSize(5);

        for (DomainPackId id : DomainPackId.values()) {
            DomainPack pack = DomainPackRegistry.get(id);
            assertThat(pack.getId()).isEqualTo(id.name());
            assertThat(pack.getTables()).isNotEmpty();
            assertThat(pack.getHighlights()).isNotEmpty();

            DomainPackApplier.ApplyResult result = DomainPackApplier.apply(new ProjectConfig(), pack, false);
            assertThat(result.config().getSchemaVersion()).isEqualTo("0.8");
            assertThat(result.tablesUpdated()).isGreaterThan(0);
            assertThat(result.rulesAdded()).isGreaterThan(0);

            // Second apply with overwrite=false is idempotent on column rules
            DomainPackApplier.ApplyResult second = DomainPackApplier.apply(result.config(), pack, false);
            assertThat(second.rulesAdded()).isEqualTo(0);
        }

        // Schema-filtered apply on RETAIL_INVENTORY
        String retailDdl = """
                CREATE TABLE customers (
                    id INT PRIMARY KEY,
                    first_name VARCHAR(50),
                    last_name VARCHAR(50),
                    email VARCHAR(100),
                    country VARCHAR(4),
                    currency VARCHAR(4)
                );
                CREATE TABLE orders (
                    id INT PRIMARY KEY,
                    customer_id INT NOT NULL REFERENCES customers(id),
                    status VARCHAR(20) NOT NULL,
                    total_amount DECIMAL(10, 2) NOT NULL
                );
                CREATE TABLE order_lines (
                    id INT PRIMARY KEY,
                    order_id INT NOT NULL REFERENCES orders(id),
                    line_amount DECIMAL(10, 2) NOT NULL
                );
                """;
        SchemaModel retailSchema = ddlParser.parse(retailDdl, DialectType.POSTGRESQL);
        DomainPack retailPack = DomainPackRegistry.getRequired("retail-inventory");
        DomainPackApplier.ApplyResult filtered = DomainPackApplier.apply(retailSchema, new ProjectConfig(), retailPack, false);
        assertThat(new ProjectConfigLoader().validate(retailSchema, filtered.config())).isEmpty();
    }
}
