package dev.sdg.exporters.projector;

import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ColumnTypeSpec;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.temporal.TemporalAccessor;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Shared JSON value normalization, Elasticsearch mapping builder, and spill-cleanup helpers
 * for {@link DebeziumCdcRowSink} and {@link RelationalToDocumentProjector}.
 */
final class DocumentProjectorSupport {

    static final ObjectMapper PRETTY_JSON = JsonMapper.builder()
            .enable(SerializationFeature.INDENT_OUTPUT)
            .build();

    private DocumentProjectorSupport() {}

    static Object toJsonCompatibleValue(Object val) {
        return switch (val) {
            case null -> null;
            case Integer i -> i;
            case Long l -> l;
            case Double d -> d;
            case Float f -> f;
            case Short s -> s;
            case Byte b -> b;
            case Boolean b -> b;
            case BigDecimal bd -> bd;
            case BigInteger bi -> bi;
            case String str -> str;
            case byte[] bytes -> Base64.getEncoder().encodeToString(bytes);
            case float[] fa -> {
                List<Float> list = new ArrayList<>(fa.length);
                for (float f : fa) list.add(f);
                yield list;
            }
            case double[] da -> {
                List<Double> list = new ArrayList<>(da.length);
                for (double d : da) list.add(d);
                yield list;
            }
            case int[] ia -> {
                List<Integer> list = new ArrayList<>(ia.length);
                for (int v : ia) list.add(v);
                yield list;
            }
            case long[] la -> {
                List<Long> list = new ArrayList<>(la.length);
                for (long v : la) list.add(v);
                yield list;
            }
            case Collection<?> col -> {
                List<Object> list = new ArrayList<>(col.size());
                for (Object item : col) list.add(toJsonCompatibleValue(item));
                yield list;
            }
            case Map<?, ?> map -> {
                Map<String, Object> out = new LinkedHashMap<>(map.size());
                for (Map.Entry<?, ?> e : map.entrySet()) {
                    out.put(String.valueOf(e.getKey()), toJsonCompatibleValue(e.getValue()));
                }
                yield out;
            }
            case TemporalAccessor ta -> ta.toString();
            default -> val.toString();
        };
    }

    static String buildElasticsearchMappingJson(TableDef rootTable, Map<String, TableDef> embeddedChildTables) {
        Map<String, Object> props = buildPropertiesMap(rootTable);
        for (Map.Entry<String, TableDef> child : embeddedChildTables.entrySet()) {
            Map<String, Object> nested = new LinkedHashMap<>();
            nested.put("type", "nested");
            nested.put("properties", buildPropertiesMap(child.getValue()));
            props.put(child.getKey(), nested);
        }
        Map<String, Object> mappings = Map.of("properties", props);
        Map<String, Object> root = Map.of("mappings", mappings);
        return PRETTY_JSON.writeValueAsString(root);
    }

    private static Map<String, Object> buildPropertiesMap(TableDef table) {
        Map<String, Object> props = new LinkedHashMap<>();
        for (ColumnDef col : table.generatableColumns()) {
            props.put(col.name(), mapColumnMapping(col));
        }
        return props;
    }

    private static Map<String, Object> mapColumnMapping(ColumnDef col) {
        ColumnTypeSpec spec = col.effectiveTypeSpec();
        if (spec.kind() == ColumnTypeSpec.Kind.VECTOR) {
            int dims = spec.vectorDimensions() != null && spec.vectorDimensions() > 0 ? spec.vectorDimensions() : 128;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("type", "dense_vector");
            m.put("dims", dims);
            return m;
        }
        if (spec.kind() == ColumnTypeSpec.Kind.STRUCT) {
            Map<String, Object> nestedProps = new LinkedHashMap<>();
            for (ColumnTypeSpec.StructField sf : spec.fields()) {
                nestedProps.put(sf.name(), mapScalarMapping(
                        sf.type().scalarType() != null ? sf.type().scalarType() : LogicalType.STRING));
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("type", "nested");
            m.put("properties", nestedProps);
            return m;
        }
        if (spec.kind() == ColumnTypeSpec.Kind.ARRAY) {
            ColumnTypeSpec elem = spec.elementType();
            if (elem != null && elem.kind() == ColumnTypeSpec.Kind.STRUCT) {
                return Map.of("type", "nested");
            }
            LogicalType elemType = (elem != null && elem.scalarType() != null) ? elem.scalarType() : LogicalType.STRING;
            return mapScalarMapping(elemType);
        }
        if (spec.kind() == ColumnTypeSpec.Kind.JSONB || col.logicalType() == LogicalType.JSON) {
            return Map.of("type", "object");
        }
        return mapScalarMapping(col.logicalType());
    }

    private static Map<String, Object> mapScalarMapping(LogicalType lt) {
        if (lt == null) return Map.of("type", "keyword");
        return switch (lt) {
            case INTEGER, BIGINT -> Map.of("type", "long");
            case DOUBLE, DECIMAL -> Map.of("type", "double");
            case BOOLEAN -> Map.of("type", "boolean");
            case DATE, TIMESTAMP -> Map.of("type", "date");
            case CLOB, XML -> Map.of("type", "text");
            default -> Map.of("type", "keyword");
        };
    }

    static String sanitizeSegment(String raw) {
        return raw.replaceAll("[^A-Za-z0-9._-]", "_").toLowerCase(Locale.ROOT);
    }

    static void writeMappingFile(Path file, TableDef rootTable, Map<String, TableDef> children) throws IOException {
        Path parent = file.getParent();
        if (parent != null) Files.createDirectories(parent);
        Files.writeString(file, buildElasticsearchMappingJson(rootTable, children), StandardCharsets.UTF_8);
    }

    static void deleteDirectoryQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) return;
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }
}
