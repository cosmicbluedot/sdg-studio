package dev.sdg.server.api;

import com.sun.net.httpserver.HttpServer;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.server.SdgProperties;
import dev.sdg.server.api.StudioFeaturesDtos.CompileRuleRequest;
import dev.sdg.server.api.StudioFeaturesDtos.CompileRuleResponse;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RuleCompileHelperTest {

    private final RuleCompileHelper helper = new RuleCompileHelper();
    private final DdlSchemaParser ddlParser = new DdlSchemaParser();

    @Test
    void validatesEndpointAgainstSsrfRulesAndRejectsForbiddenPatchSections() {
        assertThatThrownBy(() -> RuleCompileHelper.validateEndpointUri("http://169.254.169.254/latest", false))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> RuleCompileHelper.validateEndpointUri("http://127.0.0.1:8080/compile", false))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> RuleCompileHelper.validateEndpointUri("https://user:pass@api.example.com/compile", true))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> RuleCompileHelper.validateEndpointUri("file:///etc/passwd", true))
                .isInstanceOf(SecurityException.class);

        SchemaModel schema = ddlParser.parse(
                "CREATE TABLE public.orders (id INT PRIMARY KEY, total DECIMAL(10,2));",
                DialectType.POSTGRESQL
        );
        ProjectConfig base = new ProjectConfig();
        base.setName("demo");
        base.setDialect(DialectType.POSTGRESQL);

        JsonMapper mapper = JsonMapper.builder().build();
        for (String badPatch : List.of(
                "dataSources:\n  - id: primary\n",
                "masking:\n  enabled: true\n",
                "ddlFiles:\n  - /etc/passwd\n",
                "invariants:\n  - name: evil\n    expression: \"T(java.lang.Runtime).getRuntime()\"\n"
        )) {
            assertThatThrownBy(() -> helper.applyAndValidateAssistPatch(
                    schema, base, mapper.createObjectNode(), badPatch))
                    .isInstanceOf(SecurityException.class);
        }
    }

    @Test
    void rejectsSpelTypeExpressionDisguisedWithYamlDoubleQuotedEscapes() {
        SchemaModel schema = ddlParser.parse(
                "CREATE TABLE public.orders (id INT PRIMARY KEY, total DECIMAL(10,2));",
                DialectType.POSTGRESQL
        );
        ProjectConfig base = new ProjectConfig();
        base.setName("demo");
        base.setDialect(DialectType.POSTGRESQL);

        JsonMapper mapper = JsonMapper.builder().build();
        for (String escapedPatch : List.of(
                "invariants:\n  - name: evil-unicode\n    table: public.orders\n    type: ROW_PREDICATE\n    expression: \"\\u0054(java.lang.Runtime).getRuntime()\"\n",
                "invariants:\n  - name: evil-hex\n    table: public.orders\n    type: ROW_PREDICATE\n    expression: \"\\x54(java.lang.System).exit(1)\"\n"
        )) {
            assertThatThrownBy(() -> helper.applyAndValidateAssistPatch(
                    schema, base, mapper.createObjectNode(), escapedPatch))
                    .as("YAML escape bypass should be rejected for: %s", escapedPatch)
                    .isInstanceOf(SecurityException.class);
        }
    }

    @Test
    void delegatesFallbackToOptionalLlmAssistEndpointAndAppliesSafePatch() throws Exception {
        SchemaModel schema = ddlParser.parse(
                "CREATE TABLE public.orders (id INT PRIMARY KEY, amount DECIMAL(10,2));",
                DialectType.POSTGRESQL
        );
        ProjectConfig base = new ProjectConfig();
        base.setName("demo");
        base.setDialect(DialectType.POSTGRESQL);

        SdgProperties allowPrivate = new SdgProperties(
                null, null, null, null, null, null,
                true, false, false, true, List.of(), 4, 120, "filesystem",
                null, new SdgProperties.AuthProperties("none", null), null
        );

        HttpServer mockLlm = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            mockLlm.createContext("/assist", ex -> {
                String body = """
                        {
                          "summary": "Assert positive amount",
                          "ruleKind": "Assertion",
                          "targetTable": "public.orders",
                          "targetColumns": ["amount"],
                          "patchYaml": "assertions:\\n  - name: positive-amount\\n    table: public.orders\\n    column: amount\\n    minValue: 1\\n"
                        }
                        """;
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(200, bytes.length);
                ex.getResponseBody().write(bytes);
                ex.close();
            });
            mockLlm.start();

            String url = "http://127.0.0.1:" + mockLlm.getAddress().getPort() + "/assist";
            CompileRuleResponse res = helper.compile(
                    schema, base,
                    new CompileRuleRequest("some unmapped custom domain constraint xyz", "public.orders", null),
                    allowPrivate,
                    url
            );
            assertThat(res.matched()).isTrue();
            assertThat(res.candidateYaml()).contains("positive-amount");
            assertThat(res.patchYaml()).contains("minValue: 1");
        } finally {
            mockLlm.stop(0);
        }
    }
}
