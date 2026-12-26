package dev.sdg.core.generator;

import dev.sdg.core.config.*;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.schema.SchemaModel;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Deterministic Gate 2 regression tests for {@link InMemoryPreviewRunner} / {@link PreviewConfigCloner}
 * and {@link PreviewViolationInspector} boundary defects.
 */
class Gate2PreviewRegressionTest {

    private final DdlSchemaParser parser = new DdlSchemaParser();
    private final InMemoryPreviewRunner runner = new InMemoryPreviewRunner();
    private final ObjectMapper mapper = JsonMapper.builder().build();

    @Test
    void microPreviewIgnoresNullListElementsInTableConfigOverride() throws Exception {
        SchemaModel schema = parser.parse("""
                CREATE TABLE parents (id INT PRIMARY KEY, tier VARCHAR(16) NOT NULL);
                CREATE TABLE orders (
                    id INT PRIMARY KEY,
                    parent_id INT NOT NULL REFERENCES parents(id),
                    amount INT NOT NULL
                );
                """, DialectType.POSTGRESQL);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setDialect(DialectType.POSTGRESQL);
        cfg.setDefaultRows(5);

        TableConfig overrideWithNullElements = mapper.readValue("""
                {
                  "parentCardinalityRules": [null],
                  "lifecycleChain": {
                    "sequenceColumn": "id",
                    "steps": [null]
                  }
                }
                """, TableConfig.class);

        var res = runner.microPreview(
                schema,
                cfg,
                new InMemoryPreviewRunner.MicroPreviewOptions("orders", overrideWithNullElements, false, 42L, 5, 5_000L),
                null
        );
        assertThat(res.afterRows()).hasSize(5);
    }

    @Test
    void previewViolationInspectorDoesNotEmitFalsePositiveParentViolationsWhenParentBucketIsTruncated() {
        SchemaModel schema = parser.parse("""
                CREATE TABLE orgs (id INT PRIMARY KEY, tier VARCHAR(16) NOT NULL);
                CREATE TABLE accounts (
                    id INT PRIMARY KEY,
                    org_id INT NOT NULL REFERENCES orgs(id),
                    country VARCHAR(8) NOT NULL
                );
                CREATE TABLE orders (
                    id INT PRIMARY KEY,
                    account_id INT NOT NULL REFERENCES accounts(id),
                    amount INT NOT NULL
                );
                """, DialectType.POSTGRESQL);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setDialect(DialectType.POSTGRESQL);
        cfg.setDefaultRows(5);

        TableConfig acctCfg = new TableConfig();
        acctCfg.setMinPerParent(3);
        acctCfg.setMaxPerParent(3); // 5 orgs * 3 = 15 accounts > sink bound of 5
        ColumnRuleConfig countryRule = new ColumnRuleConfig();
        countryRule.setType(GeneratorType.CONSTANT);
        countryRule.setConstantValue("US");
        acctCfg.getColumns().put("country", countryRule);
        cfg.getTables().put("accounts", acctCfg);

        TableConfig ordCfg = new TableConfig();
        RowInvariantConfig ri = new RowInvariantConfig();
        ri.setName("must_be_us_parent");
        ri.setExpression("#parent['country'] == 'US'");
        ordCfg.setRowInvariants(List.of(ri));
        cfg.getTables().put("orders", ordCfg);

        var res = runner.microPreview(
                schema,
                cfg,
                new InMemoryPreviewRunner.MicroPreviewOptions("orders", null, false, 42L, 5, 5_000L),
                null
        );
        assertThat(res.violations()).isEmpty();
    }
}
