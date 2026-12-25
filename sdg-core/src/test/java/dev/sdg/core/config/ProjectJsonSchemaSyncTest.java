package dev.sdg.core.config;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.dataformat.yaml.YAMLMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Contract guard ensuring root {@code sdg-project.schema.json} never drifts from
 * {@link ProjectSchemaGenerator#generateJson()} and that all committed {@code examples/**}
 * YAML configurations load cleanly and conform to the Draft 2020-12 schema.
 *
 * <p>Run with {@code -Dsdg.schema.update=true} to refresh {@code sdg-project.schema.json}.
 */
class ProjectJsonSchemaSyncTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final YAMLMapper YAML = YAMLMapper.builder().build();

    @Test
    void committedJsonSchemaMatchesGeneratorByteForByte() throws Exception {
        Path schemaPath = resolveRepoFile("sdg-project.schema.json");
        String generated = ProjectSchemaGenerator.generateJson();

        if (Boolean.getBoolean("sdg.schema.update")) {
            Files.writeString(schemaPath, generated, StandardCharsets.UTF_8);
        }

        assertThat(schemaPath)
                .as("Committed JSON Schema must exist at sdg-project.schema.json")
                .exists();

        String committed = Files.readString(schemaPath, StandardCharsets.UTF_8);
        assertThat(committed)
                .as("sdg-project.schema.json drifted from ProjectSchemaGenerator.generateJson(). "
                        + "Refresh via -Dsdg.schema.update=true.")
                .isEqualTo(generated);
    }

    @Test
    void generatedSchemaIsDraft202012WithAllDefsAndExtensibleDialect() throws Exception {
        JsonNode root = JSON.readTree(ProjectSchemaGenerator.generateJson());

        assertThat(root.path("$schema").asString()).isEqualTo(ProjectSchemaGenerator.DRAFT_2020_12);
        assertThat(root.path("$id").asString()).isEqualTo(ProjectSchemaGenerator.SCHEMA_ID);
        assertThat(root.path("type").asString()).isEqualTo("object");

        JsonNode props = root.path("properties");
        assertThat(props.has("schemaVersion")).isTrue();
        assertThat(props.has("workers")).isTrue();
        assertThat(props.has("sharding")).isTrue();
        assertThat(props.has("masking")).isTrue();
        assertThat(props.has("dialect")).isTrue();
        assertThat(props.has("tables")).isTrue();
        assertThat(props.has("dataSources")).isTrue();
        assertThat(props.has("invariants")).isTrue();

        JsonNode defs = root.path("$defs");
        for (String expectedDef : List.of(
                "TableConfig",
                "ColumnRuleConfig",
                "SiblingSplitConfig",
                "Scd2Config",
                "BusinessInvariantConfig",
                "SubsetConfig",
                "DataSourceConfig",
                "ShardConfig",
                "MaskingConfig",
                "DialectType",
                "GeneratorType",
                "TableMode",
                "MaskStrategy",
                "FpeColumnConfig",
                "FpeAlgorithm"
        )) {
            assertThat(defs.has(expectedDef))
                    .as("$defs must contain '%s'", expectedDef)
                    .isTrue();
        }

        // Masking exemptions nested map coverage
        JsonNode exemptions = defs.path("MaskingConfig").path("properties").path("exemptions");
        assertThat(exemptions.path("type").asString()).isEqualTo("object");
        assertThat(exemptions.path("additionalProperties").path("type").asString()).isEqualTo("object");
        assertThat(exemptions.path("additionalProperties").path("additionalProperties").path("type").asString())
                .isEqualTo("string");

        // Extensible ServiceLoader dialect validation via anyOf
        JsonNode dialectDef = defs.path("DialectType");
        assertThat(dialectDef.path("anyOf").isArray()).isTrue();
        assertThat(dialectDef.path("anyOf")).hasSize(2);
        assertThat(dialectDef.path("anyOf").get(0).path("enum").isArray()).isTrue();
        assertThat(dialectDef.path("anyOf").get(1).path("pattern").asString()).isEqualTo("^[A-Z0-9_]+$");

        // Built-in dialect and custom ServiceLoader plugin dialect both pass; lowercase invalid dialect fails
        assertThat(validateAgainstSchema(JSON.readTree("{\"dialect\":\"POSTGRESQL\"}"), root)).isEmpty();
        assertThat(validateAgainstSchema(JSON.readTree("{\"dialect\":\"SNOWFLAKE_PLUGIN_V2\"}"), root)).isEmpty();
        assertThat(validateAgainstSchema(JSON.readTree("{\"dialect\":\"invalid-dialect\"}"), root)).isNotEmpty();
    }

    @Test
    void allExampleProjectsLoadCleanlyAndConformToGeneratedJsonSchema() throws Exception {
        Path examplesDir = resolveRepoFile("examples");
        assertThat(examplesDir).isDirectory();

        JsonNode schemaRoot = JSON.readTree(ProjectSchemaGenerator.generateJson());
        ProjectConfigLoader loader = new ProjectConfigLoader();
        List<Path> exampleYamls;
        try (Stream<Path> walk = Files.walk(examplesDir, 3)) {
            exampleYamls = walk
                    .filter(p -> p.getFileName().toString().equals("sdg-project.yaml"))
                    .sorted()
                    .toList();
        }
        assertThat(exampleYamls).isNotEmpty();

        for (Path yamlPath : exampleYamls) {
            ProjectConfig cfg = loader.load(yamlPath);
            assertThat(cfg.getName()).as("Loaded project name for %s", yamlPath).isNotBlank();
            assertThat(cfg.effectiveSchemaVersion()).isEqualTo(ProjectConfig.LEGACY_DEFAULT_SCHEMA_VERSION);

            JsonNode doc = YAML.readTree(Files.readString(yamlPath, StandardCharsets.UTF_8));
            List<String> violations = validateAgainstSchema(doc, schemaRoot);
            assertThat(violations)
                    .as("Schema validation violations for %s", yamlPath)
                    .isEmpty();
        }
    }

    private static Path resolveRepoFile(String relativePath) {
        Path fromModule = Path.of("..").resolve(relativePath).normalize();
        if (Files.exists(fromModule)) {
            return fromModule;
        }
        return Path.of(relativePath).normalize();
    }

    private static List<String> validateAgainstSchema(JsonNode doc, JsonNode rootSchema) {
        List<String> violations = new ArrayList<>();
        validateNode("$", doc, rootSchema, rootSchema, violations);
        return violations;
    }

    private static void validateNode(
            String path,
            JsonNode node,
            JsonNode schema,
            JsonNode rootSchema,
            List<String> violations
    ) {
        if (schema == null || schema.isMissingNode()) {
            return;
        }
        if (schema.has("$ref")) {
            String ref = schema.get("$ref").asString();
            assertThat(ref).startsWith("#/$defs/");
            String defName = ref.substring("#/$defs/".length());
            JsonNode target = rootSchema.path("$defs").path(defName);
            assertThat(target.isMissingNode())
                    .as("Unresolved $ref '%s' at %s", ref, path)
                    .isFalse();
            validateNode(path, node, target, rootSchema, violations);
            return;
        }

        if (schema.has("anyOf")) {
            boolean matched = false;
            for (JsonNode branch : schema.get("anyOf")) {
                List<String> branchErrors = new ArrayList<>();
                validateNode(path, node, branch, rootSchema, branchErrors);
                if (branchErrors.isEmpty()) {
                    matched = true;
                    break;
                }
            }
            if (!matched) {
                violations.add(path + ": value " + node + " did not match anyOf " + schema.get("anyOf"));
            }
            return;
        }

        if (schema.has("type")) {
            String expectedType = schema.get("type").asString();
            boolean typeOk = switch (expectedType) {
                case "object" -> node.isObject();
                case "array" -> node.isArray();
                case "string" -> node.isString();
                case "boolean" -> node.isBoolean();
                case "integer" -> node.isIntegralNumber();
                case "number" -> node.isNumber();
                default -> false;
            };
            if (!typeOk) {
                violations.add(path + ": expected type '" + expectedType + "' but got " + node.getNodeType());
                return;
            }
        }

        if (schema.has("enum")) {
            boolean matched = false;
            for (JsonNode allowed : schema.get("enum")) {
                if (allowed.equals(node)) {
                    matched = true;
                    break;
                }
            }
            if (!matched) {
                violations.add(path + ": value " + node + " not in enum " + schema.get("enum"));
            }
        }

        if (node.isString()) {
            String val = node.asString();
            if (schema.has("pattern") && !Pattern.compile(schema.get("pattern").asString()).matcher(val).matches()) {
                violations.add(path + ": string '" + val + "' failed pattern " + schema.get("pattern").asString());
            }
            if (schema.has("minLength") && val.length() < schema.get("minLength").asInt()) {
                violations.add(path + ": string shorter than minLength");
            }
            if (schema.has("maxLength") && val.length() > schema.get("maxLength").asInt()) {
                violations.add(path + ": string longer than maxLength");
            }
        }

        if (node.isNumber()) {
            double val = node.asDouble();
            if (schema.has("minimum") && val < schema.get("minimum").asDouble()) {
                violations.add(path + ": number " + val + " < minimum " + schema.get("minimum").asDouble());
            }
            if (schema.has("maximum") && val > schema.get("maximum").asDouble()) {
                violations.add(path + ": number " + val + " > maximum " + schema.get("maximum").asDouble());
            }
        }

        if (node.isObject()) {
            if (schema.has("required")) {
                for (JsonNode req : schema.get("required")) {
                    String field = req.asString();
                    if (!node.has(field) || node.get(field).isNull()) {
                        violations.add(path + ": missing required property '" + field + "'");
                    }
                }
            }
            Set<String> declared = new HashSet<>();
            JsonNode props = schema.get("properties");
            if (props != null && props.isObject()) {
                for (Map.Entry<String, JsonNode> entry : props.properties()) {
                    declared.add(entry.getKey());
                    if (node.has(entry.getKey()) && !node.get(entry.getKey()).isNull()) {
                        validateNode(path + "." + entry.getKey(), entry.getValue() == null ? null : node.get(entry.getKey()),
                                entry.getValue(), rootSchema, violations);
                    }
                }
            }
            if (schema.has("additionalProperties")) {
                JsonNode addl = schema.get("additionalProperties");
                for (Map.Entry<String, JsonNode> entry : node.properties()) {
                    if (declared.contains(entry.getKey())) {
                        continue;
                    }
                    if (addl.isBoolean() && !addl.asBoolean()) {
                        violations.add(path + ": unexpected additional property '" + entry.getKey() + "'");
                    } else if (addl.isObject() && !entry.getValue().isNull()) {
                        validateNode(path + "." + entry.getKey(), entry.getValue(), addl, rootSchema, violations);
                    }
                }
            }
        } else if (node.isArray() && schema.has("items")) {
            JsonNode itemSchema = schema.get("items");
            for (int i = 0; i < node.size(); i++) {
                validateNode(path + "[" + i + "]", node.get(i), itemSchema, rootSchema, violations);
            }
        }
    }
}
