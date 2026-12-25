package dev.sdg.core.masking;

import dev.sdg.core.api.PublicApi;
import dev.sdg.core.masking.PiiPolicyGateEvaluator.ColumnPolicyStatus;
import dev.sdg.core.masking.PiiPolicyGateEvaluator.PiiColumnFinding;
import dev.sdg.core.masking.PiiPolicyGateEvaluator.PiiPolicyReport;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Dependency-free formatter rendering {@link PiiPolicyReport} results as human-readable text,
 * structured JSON, GitHub Code Scanning-compatible SARIF 2.1.0 JSON, or CI-compatible JUnit XML.
 */
@PublicApi
public final class PolicyGateFormatter {

    public static final String RULE_UNMASKED_PII = "SDG-PII-001";
    public static final String RULE_FK_DRIFT = "SDG-PII-002";

    private static final String SARIF_SCHEMA = "https://json.schemastore.org/sarif-2.1.0.json";
    private static final String NL = "\n";

    private PolicyGateFormatter() {}

    public static String toText(PiiPolicyReport report, boolean strict) {
        Objects.requireNonNull(report, "report must not be null");
        StringBuilder sb = new StringBuilder();
        boolean passed = strict ? report.passedStrict() : report.passed();
        sb.append("PII Policy Gate: ").append(passed ? "PASS" : "FAIL")
                .append(" (tables=").append(report.totalTablesEvaluated())
                .append(", detectedPii=").append(report.detectedPiiColumns())
                .append(", masked=").append(report.maskedColumns())
                .append(", exempted=").append(report.exemptedColumns())
                .append(", blockers=").append(report.unmaskedBlockers())
                .append(", fkDrift=").append(report.fkDriftWarnings())
                .append(')').append(NL);

        for (PiiColumnFinding f : report.findings()) {
            sb.append("  [").append(f.status().name()).append("] ")
                    .append(f.qualifiedColumn())
                    .append(" (category=").append(f.piiCategory());
            if (f.detectedStrategy() != null) {
                sb.append(", detected=").append(f.detectedStrategy().name());
            }
            if (f.configuredStrategy() != null) {
                sb.append(", configured=").append(f.configuredStrategy().name());
            }
            if (f.exempted() && f.exemptionReason() != null) {
                sb.append(", exemption=").append(f.exemptionReason());
            }
            sb.append(')');
            if (f.fkCoherenceDrift() && f.fkCoherenceDetail() != null) {
                sb.append(" — ").append(f.fkCoherenceDetail());
            }
            sb.append(NL);
        }
        return sb.toString();
    }

    public static String toJson(PiiPolicyReport report) {
        Objects.requireNonNull(report, "report must not be null");
        StringBuilder sb = new StringBuilder(512);
        sb.append('{').append(NL);
        sb.append("  \"passed\": ").append(report.passed()).append(',').append(NL);
        sb.append("  \"passedStrict\": ").append(report.passedStrict()).append(',').append(NL);
        sb.append("  \"totalTablesEvaluated\": ").append(report.totalTablesEvaluated()).append(',').append(NL);
        sb.append("  \"detectedPiiColumns\": ").append(report.detectedPiiColumns()).append(',').append(NL);
        sb.append("  \"maskedColumns\": ").append(report.maskedColumns()).append(',').append(NL);
        sb.append("  \"exemptedColumns\": ").append(report.exemptedColumns()).append(',').append(NL);
        sb.append("  \"unmaskedBlockers\": ").append(report.unmaskedBlockers()).append(',').append(NL);
        sb.append("  \"fkDriftWarnings\": ").append(report.fkDriftWarnings()).append(',').append(NL);
        sb.append("  \"findings\": [");
        List<PiiColumnFinding> findings = report.findings();
        if (!findings.isEmpty()) {
            sb.append(NL);
            for (int i = 0; i < findings.size(); i++) {
                PiiColumnFinding f = findings.get(i);
                sb.append("    {").append(NL);
                sb.append("      \"table\": ").append(jsonString(f.table())).append(',').append(NL);
                sb.append("      \"column\": ").append(jsonString(f.column())).append(',').append(NL);
                sb.append("      \"piiCategory\": ").append(jsonString(f.piiCategory())).append(',').append(NL);
                sb.append("      \"detectedStrategy\": ").append(jsonNullableString(f.detectedStrategy() != null ? f.detectedStrategy().name() : null)).append(',').append(NL);
                sb.append("      \"configuredStrategy\": ").append(jsonNullableString(f.configuredStrategy() != null ? f.configuredStrategy().name() : null)).append(',').append(NL);
                sb.append("      \"exempted\": ").append(f.exempted()).append(',').append(NL);
                sb.append("      \"exemptionReason\": ").append(jsonNullableString(f.exemptionReason())).append(',').append(NL);
                sb.append("      \"fkCoherenceDrift\": ").append(f.fkCoherenceDrift()).append(',').append(NL);
                sb.append("      \"fkCoherenceDetail\": ").append(jsonNullableString(f.fkCoherenceDetail())).append(',').append(NL);
                sb.append("      \"status\": ").append(jsonString(f.status().name())).append(NL);
                sb.append("    }").append(i + 1 < findings.size() ? "," : "").append(NL);
            }
            sb.append("  ");
        }
        sb.append(']').append(NL);
        sb.append('}').append(NL);
        return sb.toString();
    }

    /**
     * Formats the policy report as a GitHub Code Scanning-compatible SARIF 2.1.0 JSON document.
     */
    public static String toSarif(PiiPolicyReport report, String artifactUri) {
        Objects.requireNonNull(report, "report must not be null");
        String uri = (artifactUri == null || artifactUri.isBlank()) ? "sdg-project.yaml" : artifactUri;
        List<String> results = new ArrayList<>();

        for (PiiColumnFinding f : report.findings()) {
            if (f.status() == ColumnPolicyStatus.UNMASKED_BLOCKER) {
                String msg = "Unmasked PII column " + f.qualifiedColumn()
                        + " (category=" + f.piiCategory()
                        + ", suggestedStrategy=" + (f.detectedStrategy() != null ? f.detectedStrategy().name() : "UNKNOWN")
                        + "). Configure a masking strategy under masking.tables or record a DPO-signed exemption under masking.exemptions.";
                results.add(buildSarifResult(RULE_UNMASKED_PII, "error", msg, uri, f));
            }
            if (f.fkCoherenceDrift()) {
                String msg = f.fkCoherenceDetail() != null
                        ? f.fkCoherenceDetail()
                        : "Foreign key masking strategy drift on " + f.qualifiedColumn();
                results.add(buildSarifResult(RULE_FK_DRIFT, "warning", msg, uri, f));
            }
        }

        StringBuilder sb = new StringBuilder(1024);
        sb.append('{').append(NL);
        sb.append("  \"$schema\": ").append(jsonString(SARIF_SCHEMA)).append(',').append(NL);
        sb.append("  \"version\": \"2.1.0\",").append(NL);
        sb.append("  \"runs\": [").append(NL);
        sb.append("    {").append(NL);
        sb.append("      \"tool\": {").append(NL);
        sb.append("        \"driver\": {").append(NL);
        sb.append("          \"name\": \"SDG Studio PII Policy Gate\",").append(NL);
        sb.append("          \"informationUri\": \"https://github.com/sdg-studio/sdg-studio\",").append(NL);
        sb.append("          \"version\": \"1.0.0\",").append(NL);
        sb.append("          \"rules\": [").append(NL);
        sb.append("            {").append(NL);
        sb.append("              \"id\": ").append(jsonString(RULE_UNMASKED_PII)).append(',').append(NL);
        sb.append("              \"name\": \"UnmaskedPiiColumn\",").append(NL);
        sb.append("              \"shortDescription\": { \"text\": \"Unmasked PII column detected\" },").append(NL);
        sb.append("              \"fullDescription\": { \"text\": \"A column detected as PII has neither a configured masking strategy nor a DPO-signed exemption.\" },").append(NL);
        sb.append("              \"defaultConfiguration\": { \"level\": \"error\" },").append(NL);
        sb.append("              \"properties\": { \"tags\": [\"security\", \"privacy\", \"pii\"] }").append(NL);
        sb.append("            },").append(NL);
        sb.append("            {").append(NL);
        sb.append("              \"id\": ").append(jsonString(RULE_FK_DRIFT)).append(',').append(NL);
        sb.append("              \"name\": \"FkCoherenceDrift\",").append(NL);
        sb.append("              \"shortDescription\": { \"text\": \"Foreign key masking strategy drift detected\" },").append(NL);
        sb.append("              \"fullDescription\": { \"text\": \"A foreign key column and its referenced parent column have differing effective masking strategies.\" },").append(NL);
        sb.append("              \"defaultConfiguration\": { \"level\": \"warning\" },").append(NL);
        sb.append("              \"properties\": { \"tags\": [\"data-integrity\", \"privacy\", \"foreign-key\"] }").append(NL);
        sb.append("            }").append(NL);
        sb.append("          ]").append(NL);
        sb.append("        }").append(NL);
        sb.append("      },").append(NL);
        sb.append("      \"results\": [");
        if (!results.isEmpty()) {
            sb.append(NL);
            for (int i = 0; i < results.size(); i++) {
                sb.append(results.get(i)).append(i + 1 < results.size() ? "," : "").append(NL);
            }
            sb.append("      ");
        }
        sb.append(']').append(NL);
        sb.append("    }").append(NL);
        sb.append("  ]").append(NL);
        sb.append('}').append(NL);
        return sb.toString();
    }

    /**
     * Formats the policy report as a JUnit XML document compatible with CI/CD test publishers.
     */
    public static String toJunitXml(PiiPolicyReport report, boolean strict) {
        Objects.requireNonNull(report, "report must not be null");
        List<PiiColumnFinding> findings = report.findings();
        int tests = findings.isEmpty() ? 1 : findings.size();
        int failures = 0;
        int skipped = 0;
        for (PiiColumnFinding f : findings) {
            if (f.status() == ColumnPolicyStatus.UNMASKED_BLOCKER) {
                failures++;
            } else if (strict && f.fkCoherenceDrift()) {
                failures++;
            } else if (f.status() == ColumnPolicyStatus.EXEMPTED) {
                skipped++;
            }
        }

        StringBuilder sb = new StringBuilder(1024);
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>").append(NL);
        sb.append("<testsuites name=\"SDG PII Policy Gate\" tests=\"").append(tests)
                .append("\" failures=\"").append(failures)
                .append("\" errors=\"0\">").append(NL);
        sb.append("  <testsuite name=\"sdg.pii.policy-gate\" tests=\"").append(tests)
                .append("\" failures=\"").append(failures)
                .append("\" errors=\"0\" skipped=\"").append(skipped).append("\">").append(NL);

        if (findings.isEmpty()) {
            sb.append("    <testcase classname=\"sdg.pii.policy-gate\" name=\"schema-pii-policy-check\"/>").append(NL);
        } else {
            for (PiiColumnFinding f : findings) {
                String tcName = f.column() + " [" + f.piiCategory() + "]";
                sb.append("    <testcase classname=\"").append(xmlAttr(f.table()))
                        .append("\" name=\"").append(xmlAttr(tcName)).append('"');

                if (f.status() == ColumnPolicyStatus.UNMASKED_BLOCKER) {
                    String msg = "Unmasked PII column " + f.qualifiedColumn()
                            + " (detected=" + (f.detectedStrategy() != null ? f.detectedStrategy().name() : "UNKNOWN") + ")";
                    String body = msg + (f.fkCoherenceDrift() && f.fkCoherenceDetail() != null
                            ? NL + "FK drift: " + f.fkCoherenceDetail()
                            : "");
                    sb.append('>').append(NL);
                    sb.append("      <failure type=\"UNMASKED_BLOCKER\" message=\"")
                            .append(xmlAttr(msg)).append("\">")
                            .append(xmlText(body)).append("</failure>").append(NL);
                    sb.append("    </testcase>").append(NL);
                } else if (strict && f.fkCoherenceDrift()) {
                    String msg = f.fkCoherenceDetail() != null
                            ? f.fkCoherenceDetail()
                            : "FK coherence drift on " + f.qualifiedColumn();
                    sb.append('>').append(NL);
                    sb.append("      <failure type=\"FK_DRIFT_WARNING\" message=\"")
                            .append(xmlAttr(msg)).append("\">")
                            .append(xmlText(msg)).append("</failure>").append(NL);
                    sb.append("    </testcase>").append(NL);
                } else if (f.status() == ColumnPolicyStatus.EXEMPTED) {
                    String msg = "Exempted: " + (f.exemptionReason() != null ? f.exemptionReason() : "approved");
                    sb.append('>').append(NL);
                    sb.append("      <skipped message=\"").append(xmlAttr(msg)).append("\"/>").append(NL);
                    sb.append("    </testcase>").append(NL);
                } else if (f.fkCoherenceDrift()) {
                    String msg = f.fkCoherenceDetail() != null
                            ? f.fkCoherenceDetail()
                            : "FK coherence drift on " + f.qualifiedColumn();
                    sb.append('>').append(NL);
                    sb.append("      <system-out>").append(xmlText("WARNING: " + msg)).append("</system-out>").append(NL);
                    sb.append("    </testcase>").append(NL);
                } else {
                    sb.append("/>").append(NL);
                }
            }
        }

        sb.append("  </testsuite>").append(NL);
        sb.append("</testsuites>").append(NL);
        return sb.toString();
    }

    private static String buildSarifResult(
            String ruleId,
            String level,
            String message,
            String artifactUri,
            PiiColumnFinding f
    ) {
        StringBuilder sb = new StringBuilder(384);
        sb.append("        {").append(NL);
        sb.append("          \"ruleId\": ").append(jsonString(ruleId)).append(',').append(NL);
        sb.append("          \"level\": ").append(jsonString(level)).append(',').append(NL);
        sb.append("          \"message\": { \"text\": ").append(jsonString(message)).append(" },").append(NL);
        sb.append("          \"locations\": [").append(NL);
        sb.append("            {").append(NL);
        sb.append("              \"physicalLocation\": {").append(NL);
        sb.append("                \"artifactLocation\": { \"uri\": ").append(jsonString(artifactUri)).append(" }").append(NL);
        sb.append("              },").append(NL);
        sb.append("              \"logicalLocations\": [").append(NL);
        sb.append("                {").append(NL);
        sb.append("                  \"name\": ").append(jsonString(f.qualifiedColumn())).append(',').append(NL);
        sb.append("                  \"fullyQualifiedName\": ").append(jsonString(f.qualifiedColumn())).append(',').append(NL);
        sb.append("                  \"kind\": \"member\"").append(NL);
        sb.append("                }").append(NL);
        sb.append("              ]").append(NL);
        sb.append("            }").append(NL);
        sb.append("          ],").append(NL);
        sb.append("          \"properties\": {").append(NL);
        sb.append("            \"table\": ").append(jsonString(f.table())).append(',').append(NL);
        sb.append("            \"column\": ").append(jsonString(f.column())).append(',').append(NL);
        sb.append("            \"piiCategory\": ").append(jsonString(f.piiCategory())).append(',').append(NL);
        sb.append("            \"detectedStrategy\": ").append(jsonNullableString(f.detectedStrategy() != null ? f.detectedStrategy().name() : null)).append(',').append(NL);
        sb.append("            \"configuredStrategy\": ").append(jsonNullableString(f.configuredStrategy() != null ? f.configuredStrategy().name() : null)).append(',').append(NL);
        sb.append("            \"status\": ").append(jsonString(f.status().name())).append(NL);
        sb.append("          }").append(NL);
        sb.append("        }");
        return sb.toString();
    }

    private static String jsonNullableString(String value) {
        return value == null ? "null" : jsonString(value);
    }

    private static String jsonString(String value) {
        if (value == null) return "\"\"";
        StringBuilder sb = new StringBuilder(value.length() + 2);
        sb.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
        return sb.toString();
    }

    private static String xmlAttr(String value) {
        return escapeXml(value, true);
    }

    private static String xmlText(String value) {
        return escapeXml(value, false);
    }

    private static String escapeXml(String value, boolean escapeQuotes) {
        if (value == null) return "";
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '&' -> sb.append("&amp;");
                case '<' -> sb.append("&lt;");
                case '>' -> sb.append("&gt;");
                case '"' -> sb.append(escapeQuotes ? "&quot;" : "\"");
                case '\'' -> sb.append(escapeQuotes ? "&apos;" : "'");
                default -> {
                    if (c == '\t' || c == '\n' || c == '\r' || c >= 0x20) {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }
}
