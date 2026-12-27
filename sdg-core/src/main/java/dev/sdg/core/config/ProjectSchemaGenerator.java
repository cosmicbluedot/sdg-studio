package dev.sdg.core.config;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import dev.sdg.core.api.PublicApi;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.dialect.DialectType;
import tools.jackson.core.util.DefaultIndenter;
import tools.jackson.core.util.DefaultPrettyPrinter;
import tools.jackson.databind.json.JsonMapper;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Deterministic Draft 2020-12 JSON Schema generator that reflects over {@link ProjectConfig}
 * and all nested configuration POJOs, records, and enums to keep {@code sdg-project.schema.json}
 * strictly in sync with the Java configuration model.
 */
@PublicApi
public final class ProjectSchemaGenerator {

    public static final String DRAFT_2020_12 = "https://json-schema.org/draft/2020-12/schema";
    public static final String SCHEMA_ID = "https://sdg-studio.dev/schemas/sdg-project.schema.json";

    private static final JsonMapper MAPPER = JsonMapper.builder()
            .defaultPrettyPrinter(createPrettyPrinter())
            .build();

    private final Map<String, Map<String, Object>> defs = new TreeMap<>();
    private final Map<Class<?>, String> defNames = new LinkedHashMap<>();

    private ProjectSchemaGenerator() {}

    /**
     * Generates the full Draft 2020-12 JSON Schema model for {@link ProjectConfig}.
     */
    public static Map<String, Object> generateSchema() {
        return new ProjectSchemaGenerator().buildRootSchema();
    }

    /**
     * Generates deterministic, pretty-printed Draft 2020-12 JSON Schema text with LF line endings.
     */
    public static String generateJson() {
        return MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(generateSchema()) + "\n";
    }

    private static DefaultPrettyPrinter createPrettyPrinter() {
        DefaultIndenter indenter = new DefaultIndenter("  ", "\n");
        return new DefaultPrettyPrinter()
                .withObjectIndenter(indenter)
                .withArrayIndenter(indenter);
    }

    private Map<String, Object> buildRootSchema() {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("$schema", DRAFT_2020_12);
        root.put("$id", SCHEMA_ID);
        root.put("title", "SDG Studio Project Configuration");
        root.put("description",
                "Schema for sdg-project.yaml — auto-generated from ProjectConfig and validated by SDG Studio Web UI, REST API v1, CLI, and IDE YAML language servers.");
        root.put("type", "object");
        root.put("additionalProperties", false);
        root.put("properties", buildObjectProperties(ProjectConfig.class));
        root.put("$defs", defs);
        return root;
    }

    private Map<String, Object> buildObjectProperties(Class<?> owner) {
        Map<String, Object> props = new TreeMap<>();
        if (owner.isRecord()) {
            for (RecordComponent rc : owner.getRecordComponents()) {
                if (rc.isAnnotationPresent(JsonIgnore.class)) {
                    continue;
                }
                String name = resolvePropertyName(rc.getAnnotation(JsonProperty.class), rc.getName());
                Map<String, Object> propSchema = schemaForType(rc.getGenericType());
                applyFieldMetadata(owner, name, propSchema);
                props.put(name, propSchema);
            }
            return props;
        }

        for (Field field : collectSerializableFields(owner)) {
            String name = resolvePropertyName(field.getAnnotation(JsonProperty.class), field.getName());
            Map<String, Object> propSchema = schemaForType(field.getGenericType());
            applyFieldMetadata(owner, name, propSchema);
            props.put(name, propSchema);
        }
        return props;
    }

    private static List<Field> collectSerializableFields(Class<?> type) {
        List<Field> fields = new ArrayList<>();
        for (Class<?> cur = type; cur != null && cur != Object.class; cur = cur.getSuperclass()) {
            for (Field f : cur.getDeclaredFields()) {
                int mod = f.getModifiers();
                if (Modifier.isStatic(mod) || Modifier.isTransient(mod) || f.isSynthetic()) {
                    continue;
                }
                if (f.isAnnotationPresent(JsonIgnore.class)) {
                    continue;
                }
                fields.add(f);
            }
        }
        return fields;
    }

    private static String resolvePropertyName(JsonProperty annotation, String fallback) {
        if (annotation != null && !annotation.value().isBlank()) {
            return annotation.value();
        }
        return fallback;
    }

    private Map<String, Object> schemaForType(Type type) {
        if (type instanceof ParameterizedType pt) {
            return schemaForParameterizedType(pt);
        }
        if (type instanceof Class<?> clazz) {
            return schemaForClass(clazz);
        }
        return new LinkedHashMap<>();
    }

    private Map<String, Object> schemaForParameterizedType(ParameterizedType pt) {
        Type raw = pt.getRawType();
        if (raw instanceof Class<?> rawClass) {
            if (Collection.class.isAssignableFrom(rawClass)) {
                Map<String, Object> arr = new LinkedHashMap<>();
                arr.put("type", "array");
                Type[] args = pt.getActualTypeArguments();
                arr.put("items", args.length == 1 ? schemaForType(args[0]) : new LinkedHashMap<>());
                return arr;
            }
            if (Map.class.isAssignableFrom(rawClass)) {
                Map<String, Object> obj = new LinkedHashMap<>();
                obj.put("type", "object");
                Type[] args = pt.getActualTypeArguments();
                obj.put("additionalProperties", args.length == 2 ? schemaForType(args[1]) : new LinkedHashMap<>());
                return obj;
            }
            return schemaForClass(rawClass);
        }
        return new LinkedHashMap<>();
    }

    private Map<String, Object> schemaForClass(Class<?> clazz) {
        if (clazz == String.class) {
            return typed("string");
        }
        if (clazz == boolean.class || clazz == Boolean.class) {
            return typed("boolean");
        }
        if (clazz == int.class || clazz == Integer.class
                || clazz == long.class || clazz == Long.class
                || clazz == short.class || clazz == Short.class
                || clazz == byte.class || clazz == Byte.class
                || clazz == BigInteger.class) {
            return typed("integer");
        }
        if (clazz == double.class || clazz == Double.class
                || clazz == float.class || clazz == Float.class
                || clazz == BigDecimal.class || clazz == Number.class) {
            return typed("number");
        }
        if (clazz == Object.class) {
            return new LinkedHashMap<>();
        }
        if (clazz.isArray()) {
            Map<String, Object> arr = new LinkedHashMap<>();
            arr.put("type", "array");
            arr.put("items", schemaForClass(clazz.getComponentType()));
            return arr;
        }
        if (clazz == DialectType.class || clazz == DialectId.class) {
            return refToDef(DialectType.class, this::buildDialectSchema);
        }
        if (clazz.isEnum()) {
            return refToDef(clazz, () -> buildEnumSchema(clazz));
        }
        return refToDef(clazz, () -> buildComplexObjectSchema(clazz));
    }

    private Map<String, Object> refToDef(Class<?> clazz, java.util.function.Supplier<Map<String, Object>> builder) {
        String defName = defNames.get(clazz);
        if (defName == null) {
            defName = allocateDefName(clazz);
            defNames.put(clazz, defName);
            // Reserve entry before recursing so self-referential types (e.g. ColumnRuleConfig) terminate cleanly
            defs.put(defName, new LinkedHashMap<>());
            defs.put(defName, builder.get());
        }
        Map<String, Object> ref = new LinkedHashMap<>();
        ref.put("$ref", "#/$defs/" + defName);
        return ref;
    }

    private String allocateDefName(Class<?> clazz) {
        String simple = clazz.getSimpleName();
        if (!defs.containsKey(simple)) {
            return simple;
        }
        Class<?> enclosing = clazz.getEnclosingClass();
        String qualified = (enclosing != null ? enclosing.getSimpleName() + "_" : "") + simple;
        return qualified;
    }

    private Map<String, Object> buildDialectSchema() {
        List<String> builtIn = Arrays.stream(DialectType.values()).map(Enum::name).toList();
        Map<String, Object> enumBranch = new LinkedHashMap<>();
        enumBranch.put("enum", builtIn);
        Map<String, Object> pluginBranch = new LinkedHashMap<>();
        pluginBranch.put("type", "string");
        pluginBranch.put("pattern", "^[A-Z0-9_]+$");

        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("description", "SQL dialect (built-in enum or ServiceLoader dialect plugin identifier).");
        schema.put("anyOf", List.of(enumBranch, pluginBranch));
        return schema;
    }

    private Map<String, Object> buildEnumSchema(Class<?> enumClass) {
        Object[] constants = enumClass.getEnumConstants();
        List<String> values = Arrays.stream(constants)
                .map(c -> ((Enum<?>) c).name())
                .toList();
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "string");
        schema.put("enum", values);
        return schema;
    }

    private Map<String, Object> buildComplexObjectSchema(Class<?> clazz) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("additionalProperties", false);
        if (clazz == DataSourceConfig.class) {
            schema.put("required", List.of("id"));
        }
        schema.put("properties", buildObjectProperties(clazz));
        return schema;
    }

    private static Map<String, Object> typed(String jsonType) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("type", jsonType);
        return map;
    }

    private static void applyFieldMetadata(Class<?> owner, String fieldName, Map<String, Object> schema) {
        if (owner == ProjectConfig.class) {
            switch (fieldName) {
                case "schemaVersion" -> {
                    schema.put("pattern", "^\\d+\\.\\d+(?:\\.\\d+)?$");
                    schema.put("default", ProjectConfig.CURRENT_SCHEMA_VERSION);
                    schema.put("description",
                            "Configuration schema version (major.minor). Legacy files omitting this field default to 0.5.");
                }
                case "name" -> {
                    schema.put("minLength", 1);
                    schema.put("maxLength", 64);
                    schema.put("pattern", "^[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}$");
                    schema.put("description", "Canonical project slug.");
                }
                case "dialect" -> schema.put("description", "Primary SQL dialect.");
                case "seed" -> schema.put("description", "Deterministic PRNG root seed.");
                case "locale" -> {
                    schema.put("default", "en-US");
                    schema.put("description", "BCP-47 locale for Datafaker generators.");
                }
                case "defaultRows" -> {
                    schema.put("minimum", 0);
                    schema.put("default", 100);
                }
                case "edgeCaseRate" -> {
                    schema.put("minimum", 0);
                    schema.put("maximum", 1);
                    schema.put("default", 0);
                }
                case "chunkCommitSize" -> {
                    schema.put("minimum", 1);
                    schema.put("default", 2000);
                }
                case "workers" -> {
                    schema.put("minimum", 1);
                    schema.put("description", "Optional parallel table-generation worker count.");
                }
                case "referenceDate" -> schema.put("description",
                        "Optional anchor ISO date or offset (e.g. 2026-01-01, TODAY-30d).");
                case "projectTables" -> schema.put("description", "Core table scope for large schemas.");
                case "protectedHostPatterns" -> schema.put("description",
                        "Regex patterns blocked from writes by ProductionGuard.");
                default -> { }
            }
        } else if (owner == TableConfig.class && "rows".equals(fieldName)) {
            schema.put("minimum", 0);
        } else if (owner == MaskingConfig.class) {
            switch (fieldName) {
                case "defaultMaxRowsPerTable" -> schema.put("minimum", 0);
                case "batchCommitSize" -> schema.put("minimum", 1);
                case "parallelism" -> {
                    schema.put("minimum", 1);
                    schema.put("maximum", 8);
                }
                case "exemptions" -> schema.put("description",
                        "Per-table, per-column PII masking policy exemptions with justification notes.");
                default -> { }
            }
        } else if (owner == SubsetConfig.class) {
            if ("spillThresholdKeys".equals(fieldName)) {
                schema.put("minimum", 1);
                schema.put("default", 250_000);
            } else if ("useCatalogRowEstimates".equals(fieldName)) {
                schema.put("default", true);
            }
        } else if (owner == MaskingConfig.CopyMaskExecutionConfig.class) {
            switch (fieldName) {
                case "checkpointIntervalRows" -> {
                    schema.put("minimum", 1);
                    schema.put("default", 50_000);
                }
                case "queryTimeoutSeconds" -> {
                    schema.put("minimum", 0);
                    schema.put("default", 0);
                }
                case "deleteChunkSize" -> {
                    schema.put("minimum", 1);
                    schema.put("default", 50_000);
                }
                default -> { }
            }
        } else if (owner == ShardConfig.class) {
            if ("shardIndex".equals(fieldName)) {
                schema.put("minimum", 0);
            } else if ("shardCount".equals(fieldName)) {
                schema.put("minimum", 1);
            }
        } else if (owner == ChaosConfig.class) {
            if ("rate".equals(fieldName)) {
                schema.put("minimum", 0);
                schema.put("maximum", 0.5);
                schema.put("default", 0.01);
            } else if ("maxInjections".equals(fieldName)) {
                schema.put("minimum", 1);
            }
        }
    }
}
