package dev.sdg.core.masking;

import dev.sdg.core.config.MaskingConfig;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.DataMasker.MaskStrategy;
import dev.sdg.core.masking.PiiPolicyGateEvaluator.ColumnPolicyStatus;
import dev.sdg.core.masking.PiiPolicyGateEvaluator.PiiColumnFinding;
import dev.sdg.core.masking.PiiPolicyGateEvaluator.PiiPolicyReport;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.xml.sax.InputSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.StringReader;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class PiiPolicyGateEvaluatorTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static SchemaModel sampleSchema() {
        TableId custId = TableId.of("app", "customers");
        TableId ordId = TableId.of("app", "orders");

        TableDef customers = new TableDef(
                custId,
                List.of(
                        ColumnDef.builder("id", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("email", LogicalType.STRING).length(120).nullable(false).build(),
                        ColumnDef.builder("ssn", LogicalType.STRING).length(20).nullable(false).build(),
                        ColumnDef.builder("phone", LogicalType.STRING).length(30).nullable(true).build(),
                        ColumnDef.builder("status", LogicalType.STRING).length(20).nullable(false).build()
                ),
                List.of("id"), List.of(), List.of(), List.of()
        );
        TableDef orders = new TableDef(
                ordId,
                List.of(
                        ColumnDef.builder("order_id", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("customer_id", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("customer_email", LogicalType.STRING).length(120).nullable(false).build(),
                        ColumnDef.builder("amount", LogicalType.DECIMAL).precision(10).scale(2).nullable(false).build()
                ),
                List.of("order_id"),
                List.of(),
                List.of(
                        new ForeignKeyDef("fk_ord_cust", ordId, List.of("customer_id"), custId, List.of("id"), false),
                        new ForeignKeyDef("fk_ord_email", ordId, List.of("customer_email"), custId, List.of("email"), true)
                ),
                List.of()
        );
        return new SchemaModel(DialectType.POSTGRESQL, List.of(customers, orders));
    }

    @Test
    void detectsNewlyAddedUnmaskedPiiEvenWhenExistingMaskMapIsPresent() {
        SchemaModel schema = sampleSchema();
        MaskingConfig masking = new MaskingConfig();
        // Existing policy only masks email + customer_email; newly added ssn & phone are omitted
        masking.setTables(Map.of(
                "app.customers", Map.of("email", MaskStrategy.EMAIL),
                "app.orders", Map.of("customer_email", MaskStrategy.EMAIL)
        ));

        PiiPolicyReport report = PiiPolicyGateEvaluator.evaluate(schema, masking);

        assertThat(report.passed()).isFalse();
        assertThat(report.totalTablesEvaluated()).isEqualTo(2);
        assertThat(report.detectedPiiColumns()).isEqualTo(4);
        assertThat(report.maskedColumns()).isEqualTo(2);
        assertThat(report.unmaskedBlockers()).isEqualTo(2);
        assertThat(report.blockerFindings())
                .extracting(PiiColumnFinding::qualifiedColumn)
                .containsExactlyInAnyOrder("app.customers.ssn", "app.customers.phone");
    }

    @Test
    void classifiesFpeHmacSyntheticAndExemptedColumnsAccurately() {
        SchemaModel schema = sampleSchema();
        MaskingConfig masking = new MaskingConfig();
        masking.setTables(Map.of(
                "app.customers", Map.of(
                        "email", MaskStrategy.EMAIL,
                        "ssn", MaskStrategy.FPE_SSN
                ),
                "app.orders", Map.of(
                        "customer_email", MaskStrategy.EMAIL
                )
        ));
        masking.setExemptions(Map.of(
                "app.customers", Map.of("phone", "DPO-2026-42: Synthetic placeholder numbers only")
        ));

        PiiPolicyReport report = PiiPolicyGateEvaluator.evaluate(schema, masking);

        assertThat(report.passed()).isTrue();
        assertThat(report.passedStrict()).isTrue();
        assertThat(report.unmaskedBlockers()).isZero();
        assertThat(report.fkDriftWarnings()).isZero();
        assertThat(report.maskedColumns()).isEqualTo(3);
        assertThat(report.exemptedColumns()).isEqualTo(1);

        assertThat(findByCol(report, "app.customers", "ssn").status()).isEqualTo(ColumnPolicyStatus.MASKED_FPE);
        assertThat(findByCol(report, "app.customers", "email").status()).isEqualTo(ColumnPolicyStatus.MASKED_SYNTHETIC);
        PiiColumnFinding phone = findByCol(report, "app.customers", "phone");
        assertThat(phone.status()).isEqualTo(ColumnPolicyStatus.EXEMPTED);
        assertThat(phone.exempted()).isTrue();
        assertThat(phone.exemptionReason()).contains("DPO-2026-42");

        // Verify HMAC strategy classification as well
        PiiPolicyReport hmacReport = PiiPolicyGateEvaluator.evaluate(
                schema,
                Map.of(
                        "app.customers", Map.of(
                                "email", MaskStrategy.EMAIL,
                                "ssn", MaskStrategy.HASH_PRESERVE_FORMAT,
                                "phone", MaskStrategy.PHONE
                        ),
                        "app.orders", Map.of("customer_email", MaskStrategy.EMAIL)
                ),
                Map.of(),
                List.of()
        );
        assertThat(findByCol(hmacReport, "app.customers", "ssn").status()).isEqualTo(ColumnPolicyStatus.MASKED_HMAC);
    }

    @Test
    void detectsFkCoherenceDriftBetweenParentAndChildStrategies() {
        SchemaModel schema = sampleSchema();
        Map<String, Map<String, MaskStrategy>> masks = Map.of(
                "app.customers", Map.of(
                        "id", MaskStrategy.FPE_INTEGER,      // parent FPE_INTEGER, child customer_id is NONE -> drift!
                        "email", MaskStrategy.FPE_FORMAT,    // parent FPE_FORMAT, child customer_email is EMAIL -> drift!
                        "ssn", MaskStrategy.FPE_SSN,
                        "phone", MaskStrategy.PHONE
                ),
                "app.orders", Map.of(
                        "customer_email", MaskStrategy.EMAIL
                )
        );

        PiiPolicyReport report = PiiPolicyGateEvaluator.evaluate(schema, masks, Map.of(), List.of());

        assertThat(report.passed()).isTrue();
        assertThat(report.passedStrict()).isFalse();
        assertThat(report.unmaskedBlockers()).isZero();
        assertThat(report.fkDriftWarnings()).isEqualTo(2);

        PiiColumnFinding idDrift = findByCol(report, "app.orders", "customer_id");
        assertThat(idDrift.fkCoherenceDrift()).isTrue();
        assertThat(idDrift.status()).isEqualTo(ColumnPolicyStatus.FK_DRIFT_WARNING);
        assertThat(idDrift.fkCoherenceDetail())
                .contains("fk_ord_cust")
                .contains("NONE")
                .contains("FPE_INTEGER");

        PiiColumnFinding emailDrift = findByCol(report, "app.orders", "customer_email");
        assertThat(emailDrift.fkCoherenceDrift()).isTrue();
        assertThat(emailDrift.status()).isEqualTo(ColumnPolicyStatus.FK_DRIFT_WARNING);
        assertThat(emailDrift.fkCoherenceDetail())
                .contains("fk_ord_email")
                .contains("EMAIL")
                .contains("FPE_FORMAT");
    }

    @Test
    void formatsValidSarif210AndJunitXmlAndJsonOutputs() throws Exception {
        SchemaModel schema = sampleSchema();
        Map<String, Map<String, MaskStrategy>> masks = Map.of(
                "app.customers", Map.of(
                        "id", MaskStrategy.FPE_INTEGER,
                        "email", MaskStrategy.EMAIL
                ),
                "app.orders", Map.of(
                        "customer_email", MaskStrategy.EMAIL
                )
        );
        Map<String, Map<String, String>> exemptions = Map.of(
                "app.customers", Map.of("phone", "DPO-2026-99: <exempt & \"quoted\">")
        );

        PiiPolicyReport report = PiiPolicyGateEvaluator.evaluate(schema, masks, exemptions, List.of());

        // 1. SARIF 2.1.0 JSON validation
        String sarif = PolicyGateFormatter.toSarif(report, "sdg-project.yaml");
        JsonNode sarifNode = JSON.readTree(sarif);
        assertThat(sarifNode.get("version").asString()).isEqualTo("2.1.0");
        assertThat(sarifNode.get("$schema").asString()).contains("sarif-2.1.0");
        JsonNode run = sarifNode.get("runs").get(0);
        assertThat(run.get("tool").get("driver").get("rules")).hasSize(2);
        JsonNode results = run.get("results");
        assertThat(results).hasSize(2); // 1 UNMASKED_BLOCKER (ssn) + 1 FK_DRIFT_WARNING (customer_id)
        assertThat(results.toString()).contains(PolicyGateFormatter.RULE_UNMASKED_PII);
        assertThat(results.toString()).contains(PolicyGateFormatter.RULE_FK_DRIFT);

        // 2. JUnit XML validation (non-strict vs strict)
        String junitNonStrict = PolicyGateFormatter.toJunitXml(report, false);
        Document docNonStrict = parseXml(junitNonStrict);
        assertThat(docNonStrict.getDocumentElement().getTagName()).isEqualTo("testsuites");
        assertThat(docNonStrict.getDocumentElement().getAttribute("failures")).isEqualTo("1");

        String junitStrict = PolicyGateFormatter.toJunitXml(report, true);
        Document docStrict = parseXml(junitStrict);
        assertThat(docStrict.getDocumentElement().getAttribute("failures")).isEqualTo("2");
        assertThat(junitStrict).contains("UNMASKED_BLOCKER").contains("FK_DRIFT_WARNING");

        // 3. Dependency-free JSON validation
        String json = PolicyGateFormatter.toJson(report);
        JsonNode jsonNode = JSON.readTree(json);
        assertThat(jsonNode.get("passed").asBoolean()).isFalse();
        assertThat(jsonNode.get("unmaskedBlockers").asInt()).isEqualTo(1);
        assertThat(jsonNode.get("fkDriftWarnings").asInt()).isEqualTo(1);
    }

    private static PiiColumnFinding findByCol(PiiPolicyReport report, String table, String col) {
        return report.findings().stream()
                .filter(f -> f.table().equalsIgnoreCase(table) && f.column().equalsIgnoreCase(col))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing finding for " + table + "." + col));
    }

    private static Document parseXml(String xml) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        return factory.newDocumentBuilder().parse(new InputSource(new StringReader(xml)));
    }
}
