package dev.sdg.server.jobs;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.TargetProjectionConfig;
import dev.sdg.core.config.TargetProjectionConfig.ProjectionType;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.plugin.PluginRegistry;
import dev.sdg.core.plugin.PluginSinkContext;
import dev.sdg.core.plugin.RowSinkProvider;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.exporters.CsvExporter;
import dev.sdg.exporters.ExportFormat;
import dev.sdg.exporters.JsonExporter;
import dev.sdg.exporters.SqlScriptExporter;
import dev.sdg.exporters.delta.DeltaLakeExporter;
import dev.sdg.exporters.parquet.ParquetExporter;
import dev.sdg.exporters.parquet.ParquetExporter.ParquetTypeMode;
import dev.sdg.exporters.projector.DebeziumCdcRowSink;
import dev.sdg.exporters.projector.RelationalToDocumentProjector;
import org.apache.parquet.hadoop.metadata.CompressionCodecName;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Shared server sink assembly helper for {@link GenerationOrchestrator} and
 * {@link CopyMaskOrchestrator}, handling exhaustive {@link ExportFormat} switching
 * (including Delta Lake, Debezium CDC, and Document/_bulk projectors) and
 * {@link RowSinkProvider} SPI plugin formats.
 */
final class ServerExportSinkHelper {

    private ServerExportSinkHelper() {}

    static void validatePluginFormats(List<String> pluginFormats) {
        if (pluginFormats == null || pluginFormats.isEmpty()) {
            return;
        }
        for (String raw : pluginFormats) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            String id = raw.trim();
            if (PluginRegistry.findRowSinkProvider(id).isEmpty()) {
                throw new IllegalArgumentException(
                        "Unknown plugin RowSinkProvider format '" + id + "'. Registered: "
                                + PluginRegistry.registeredSinkFormats());
            }
        }
    }

    static void addFileSinks(
            List<RowSink> sinks,
            List<ExportFormat> formats,
            List<String> pluginFormats,
            Path outputDir,
            DialectId defaultDialectId,
            SchemaModel schema,
            ProjectConfig cfg,
            CompressionCodecName parquetCompression,
            ParquetTypeMode parquetTypeMode
    ) throws IOException {
        if (formats != null) {
            for (ExportFormat fmt : formats) {
                switch (fmt) {
                    case JDBC -> {}
                    case SQL -> sinks.add(new SqlScriptExporter(
                            outputDir.resolve("sql"),
                            defaultDialectId,
                            schema.dataSourceDialectIds(),
                            true,
                            cfg.getChunkCommitSize()));
                    case CSV -> sinks.add(new CsvExporter(outputDir.resolve("csv")));
                    case JSON -> sinks.add(new JsonExporter(outputDir.resolve("json"), false));
                    case NDJSON -> sinks.add(new JsonExporter(outputDir.resolve("ndjson"), true));
                    case PARQUET -> sinks.add(new ParquetExporter(
                            outputDir.resolve("parquet"),
                            parquetCompression,
                            parquetTypeMode,
                            GenerationChaosHelper.resolveChaos(cfg)));
                    case DELTA -> sinks.add(new DeltaLakeExporter(
                            outputDir.resolve("delta"),
                            parquetCompression,
                            parquetTypeMode,
                            GenerationChaosHelper.resolveChaos(cfg)));
                    case CDC_DEBEZIUM -> addDebeziumSinks(sinks, outputDir, cfg);
                    case DOCUMENT_NDJSON -> addDocumentProjectors(sinks, outputDir, cfg, ProjectionType.DOCUMENT_NDJSON);
                    case ELASTICSEARCH_BULK -> addDocumentProjectors(sinks, outputDir, cfg, ProjectionType.ELASTICSEARCH_BULK);
                }
            }
        }

        if (pluginFormats != null) {
            for (String rawFmt : pluginFormats) {
                if (rawFmt == null || rawFmt.isBlank()) {
                    continue;
                }
                String fmtId = rawFmt.trim();
                RowSinkProvider provider = PluginRegistry.findRowSinkProvider(fmtId)
                        .orElseThrow(() -> new IllegalArgumentException(
                                "Unknown plugin RowSinkProvider format '" + fmtId + "'. Registered: "
                                        + PluginRegistry.registeredSinkFormats()));
                RowSink customSink = provider.create(new PluginSinkContext(outputDir, fmtId, Map.of(), schema, cfg));
                if (customSink != null) {
                    sinks.add(customSink);
                }
            }
        }
    }

    private static void addDebeziumSinks(List<RowSink> sinks, Path outputDir, ProjectConfig cfg) throws IOException {
        List<TargetProjectionConfig> matching = cfg.getTargetProjections().stream()
                .filter(p -> p.getType() == ProjectionType.CDC_DEBEZIUM)
                .toList();
        if (matching.isEmpty()) {
            sinks.add(new DebeziumCdcRowSink(outputDir, null, cfg.getSeed()));
            return;
        }
        for (TargetProjectionConfig proj : matching) {
            sinks.add(new DebeziumCdcRowSink(outputDir, proj, cfg.getSeed()));
        }
    }

    private static void addDocumentProjectors(
            List<RowSink> sinks, Path outputDir, ProjectConfig cfg, ProjectionType type
    ) throws IOException {
        List<TargetProjectionConfig> matching = cfg.getTargetProjections().stream()
                .filter(p -> p.getType() == type)
                .toList();
        if (matching.isEmpty()) {
            sinks.add(new RelationalToDocumentProjector(outputDir, type));
            return;
        }
        for (TargetProjectionConfig proj : matching) {
            sinks.add(new RelationalToDocumentProjector(outputDir, proj));
        }
    }
}
