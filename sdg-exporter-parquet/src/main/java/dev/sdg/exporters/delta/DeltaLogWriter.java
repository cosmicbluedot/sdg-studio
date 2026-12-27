package dev.sdg.exporters.delta;

import dev.sdg.core.schema.TableDef;
import dev.sdg.core.security.s3.S3MultipartClient;
import dev.sdg.exporters.delta.DeltaActionModels.AddAction;
import dev.sdg.exporters.delta.DeltaActionModels.AddFile;
import dev.sdg.exporters.delta.DeltaActionModels.CommitInfo;
import dev.sdg.exporters.delta.DeltaActionModels.CommitInfoAction;
import dev.sdg.exporters.delta.DeltaActionModels.FileStats;
import dev.sdg.exporters.delta.DeltaActionModels.Format;
import dev.sdg.exporters.delta.DeltaActionModels.MetaData;
import dev.sdg.exporters.delta.DeltaActionModels.MetaDataAction;
import dev.sdg.exporters.delta.DeltaActionModels.Protocol;
import dev.sdg.exporters.delta.DeltaActionModels.ProtocolAction;
import dev.sdg.exporters.parquet.ParquetExporter;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Pure-Jackson-3 Delta Lake transaction log writer producing version-0
 * {@code _delta_log/00000000000000000000.json} NDJSON commit logs locally or on S3.
 */
public final class DeltaLogWriter {

    public static final String LOG_DIR_NAME = "_delta_log";
    public static final String COMMIT_ZERO_FILE = "00000000000000000000.json";
    private static final String ENGINE_INFO = "sdg-studio/0.11.0";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    public record AddEntry(
            String relativePath,
            long sizeBytes,
            long modificationTimeMs,
            FileStats stats
    ) {}

    private DeltaLogWriter() {}

    public static String buildCommitNdjson(
            TableDef table,
            ParquetExporter.ParquetTypeMode typeMode,
            List<AddEntry> adds,
            long timestampMs
    ) {
        Objects.requireNonNull(table, "table must not be null");
        Objects.requireNonNull(adds, "adds must not be null");

        StringBuilder ndjson = new StringBuilder(1024);
        CommitInfoAction commitInfo = new CommitInfoAction(new CommitInfo(
                timestampMs,
                "WRITE",
                Map.of("mode", "Overwrite", "partitionBy", "[]"),
                true,
                ENGINE_INFO
        ));
        ndjson.append(JSON.writeValueAsString(commitInfo)).append('\n');

        ProtocolAction protocol = new ProtocolAction(new Protocol(1, 2));
        ndjson.append(JSON.writeValueAsString(protocol)).append('\n');

        MetaDataAction metaData = new MetaDataAction(new MetaData(
                UUID.randomUUID().toString(),
                table.id().qualifiedName(),
                new Format("parquet", Map.of()),
                DeltaSchemaMapper.toSchemaString(table, typeMode),
                List.of(),
                Map.of(),
                timestampMs
        ));
        ndjson.append(JSON.writeValueAsString(metaData)).append('\n');

        for (AddEntry entry : adds) {
            String statsJson = entry.stats() != null ? JSON.writeValueAsString(entry.stats()) : null;
            AddAction add = new AddAction(new AddFile(
                    entry.relativePath(),
                    Map.of(),
                    entry.sizeBytes(),
                    entry.modificationTimeMs(),
                    true,
                    statsJson
            ));
            ndjson.append(JSON.writeValueAsString(add)).append('\n');
        }
        return ndjson.toString();
    }

    public static Path writeInitialCommit(
            Path tableDir,
            TableDef table,
            ParquetExporter.ParquetTypeMode typeMode,
            List<AddEntry> adds,
            long timestampMs
    ) throws IOException {
        Objects.requireNonNull(tableDir, "tableDir must not be null");
        Path logDir = tableDir.resolve(LOG_DIR_NAME);
        Files.createDirectories(logDir);
        Path commitPath = logDir.resolve(COMMIT_ZERO_FILE);
        String content = buildCommitNdjson(table, typeMode, adds, timestampMs);
        Files.writeString(commitPath, content, StandardCharsets.UTF_8);
        return commitPath;
    }

    public static String writeInitialCommit(
            S3MultipartClient s3Client,
            String tablePrefix,
            TableDef table,
            ParquetExporter.ParquetTypeMode typeMode,
            List<AddEntry> adds,
            long timestampMs
    ) throws IOException {
        Objects.requireNonNull(s3Client, "s3Client must not be null");
        String cleanPrefix = trimSlashes(tablePrefix);
        String logKey = cleanPrefix.isEmpty()
                ? LOG_DIR_NAME + "/" + COMMIT_ZERO_FILE
                : cleanPrefix + "/" + LOG_DIR_NAME + "/" + COMMIT_ZERO_FILE;
        byte[] bytes = buildCommitNdjson(table, typeMode, adds, timestampMs).getBytes(StandardCharsets.UTF_8);
        s3Client.putObject(logKey, bytes, 0, bytes.length, "application/x-ndjson");
        return logKey;
    }

    private static String trimSlashes(String raw) {
        if (raw == null) return "";
        String t = raw.trim();
        while (t.startsWith("/")) t = t.substring(1);
        while (t.endsWith("/")) t = t.substring(0, t.length() - 1);
        return t;
    }
}
