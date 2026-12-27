package dev.sdg.exporters;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.vending.LocalSliceVendor;

import java.io.IOException;
import java.io.StringWriter;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * Formats a {@link LocalSliceVendor.VendSliceResult} into in-memory SQL scripts or RFC-4180 CSV
 * buffers via {@link LocalSliceVendor#replayIntoSink}, keeping {@code sdg-core} free of exporter
 * dependencies.
 */
public final class LocalSliceFormatter {

    public enum SliceFormat {
        JSON, SQL, CSV;

        public static SliceFormat parseOrDefault(String raw, SliceFormat fallback) {
            if (raw == null || raw.isBlank()) return fallback;
            return valueOf(raw.trim().toUpperCase(Locale.ROOT));
        }
    }

    public record FormattedSlice(String formattedText, Map<String, String> formattedFiles) {
        public FormattedSlice {
            formattedFiles = formattedFiles == null ? Map.of() : Map.copyOf(formattedFiles);
        }
    }

    private LocalSliceFormatter() {}

    public static FormattedSlice format(
            SchemaModel schema,
            ProjectConfig cfg,
            GenerationPlan plan,
            LocalSliceVendor.VendSliceResult payload,
            String format
    ) throws IOException {
        return format(schema, cfg, plan, payload, SliceFormat.parseOrDefault(format, SliceFormat.JSON));
    }

    public static FormattedSlice format(
            SchemaModel schema,
            ProjectConfig cfg,
            GenerationPlan plan,
            LocalSliceVendor.VendSliceResult payload,
            SliceFormat format
    ) throws IOException {
        Objects.requireNonNull(schema, "schema must not be null");
        Objects.requireNonNull(cfg, "cfg must not be null");
        Objects.requireNonNull(payload, "payload must not be null");

        SliceFormat effectiveFormat = format != null ? format : SliceFormat.JSON;
        if (effectiveFormat == SliceFormat.JSON) {
            return new FormattedSlice(null, Map.of());
        }

        GenerationPlan effectivePlan = plan != null ? plan : new DependencyPlanner().plan(schema, cfg);
        Map<String, StringWriter> buffers = new LinkedHashMap<>();

        if (effectiveFormat == SliceFormat.SQL) {
            try (SqlScriptExporter exp = SqlScriptExporter.inMemory(
                    cfg.getDialect(), schema.dataSourceDialects(), cfg.getChunkCommitSize(), buffers)) {
                LocalSliceVendor.replayIntoSink(effectivePlan, payload, schema, exp, false);
            }
            Map<String, String> files = new TreeMap<>();
            buffers.forEach((k, sw) -> files.put(k, sw.toString()));
            String combined = files.isEmpty()
                    ? ""
                    : (files.size() == 1 ? files.values().iterator().next() : String.join("\n\n", files.values()));
            return new FormattedSlice(combined, files);
        }

        try (CsvExporter exp = CsvExporter.inMemory(buffers)) {
            LocalSliceVendor.replayIntoSink(effectivePlan, payload, schema, exp, false);
        }
        Map<String, String> files = new TreeMap<>();
        buffers.forEach((k, sw) -> files.put(k, sw.toString()));
        return new FormattedSlice(null, files);
    }
}
