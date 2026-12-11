package dev.sdg.core.planner;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableId;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DependencyPlannerTest {

    private final DdlSchemaParser parser = new DdlSchemaParser();
    private final DependencyPlanner planner = new DependencyPlanner();

    @Test
    void ordersParentsBeforeChildrenAndSubsetsAncestors() throws Exception {
        SchemaModel schema = parser.parseFiles(List.of(Path.of("../examples/banking-db2-zos/schema.sql")), DialectType.DB2_ZOS);

        ProjectConfig config = new ProjectConfig();
        config.setSubsetTables(List.of("BILLING.ACCOUNT"));

        GenerationPlan plan = planner.plan(schema, config);

        List<TableId> order = plan.insertOrder().stream().map(tp -> tp.table().id()).toList();
        assertThat(order).containsExactly(
                TableId.of("CORE", "BRANCH"),
                TableId.of("CORE", "MEMBER"),
                TableId.of("BILLING", "ACCOUNT")
        );
        assertThat(plan.deleteOrder()).containsExactly(
                TableId.of("BILLING", "ACCOUNT"),
                TableId.of("CORE", "MEMBER"),
                TableId.of("CORE", "BRANCH")
        );
    }

    @Test
    void breaksNullableMultiTableCycleViaDeferredUpdate() {
        String cyclicDdl = """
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
        SchemaModel schema = parser.parse(cyclicDdl, DialectType.POSTGRESQL);
        GenerationPlan plan = planner.plan(schema, new ProjectConfig());

        assertThat(plan.deferredCycleUpdates()).hasSize(1);
        assertThat(plan.deferredCycleUpdates().getFirst().name()).isEqualToIgnoringCase("fk_dept_lead");
        assertThat(plan.insertOrder()).extracting(tp -> tp.table().id().name())
                .containsExactly("dept", "emp");
    }

    @Test
    void rejectsUnbreakableNonNullableCycle() {
        String nonNullableCycle = """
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
        SchemaModel schema = parser.parse(nonNullableCycle, DialectType.POSTGRESQL);
        assertThatThrownBy(() -> planner.plan(schema, new ProjectConfig()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Unbreakable cyclic");
    }
}
