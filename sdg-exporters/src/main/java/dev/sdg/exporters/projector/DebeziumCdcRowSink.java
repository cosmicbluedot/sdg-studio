package dev.sdg.exporters.projector;

import dev.sdg.core.config.TableMode;
import dev.sdg.core.config.TargetProjectionConfig;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.SplittableRandom;

/**
 * Zero-driver Debezium CDC NDJSON sink writing envelopes to {@code debezium-cdc/<topic>.ndjson}.
 * Supports parallel components ({@code supportsParallelComponents() == true}) and deterministic
 * seeded delete tombstones ({@code op = "d"}) via bounded temp-file spill.
 */
public final class DebeziumCdcRowSink implements RowSink, AutoCloseable {

    private static final ObjectMapper JSON = JsonMapper.builder().build();
    private static final long BASE_TS_MS = 1_767_225_600_000L;

    private final Path cdcDir;
    private final String topicPrefix;
    private final boolean emitDeleteEvents;
    private final double deleteEventRate;
    private final boolean emitSchemaEnvelope;
    private final long seed;

    private final Map<TableId, TableDef> tableLookup = new LinkedHashMap<>();
    private final Map<TableId, BufferedWriter> writersByTable = new LinkedHashMap<>();

    private TableDef currentTable;
    private BufferedWriter currentWriter;
    private Path currentDeleteSpillFile;
    private BufferedWriter currentDeleteSpillWriter;
    private long currentDeleteCount;
    private long currentRowSeq;

    public DebeziumCdcRowSink(Path outputDir) throws IOException {
        this(outputDir, null, 42L);
    }

    public DebeziumCdcRowSink(Path outputDir, TargetProjectionConfig config, long seed) throws IOException {
        Objects.requireNonNull(outputDir, "outputDir must not be null");
        this.cdcDir = outputDir.resolve("debezium-cdc");
        this.topicPrefix = config != null && config.getTopicPrefix() != null && !config.getTopicPrefix().isBlank()
                ? config.getTopicPrefix().trim() : "sdg";
        this.emitDeleteEvents = config != null && config.isEmitDeleteEvents();
        double rate = config != null && config.getDeleteEventRate() != null ? config.getDeleteEventRate() : 0.05;
        this.deleteEventRate = Math.clamp(rate, 0.0, 1.0);
        this.emitSchemaEnvelope = config != null && config.isEmitSchemaEnvelope();
        this.seed = seed;
        Files.createDirectories(this.cdcDir);
    }

    private DebeziumCdcRowSink(
            Path cdcDir, String topicPrefix, boolean emitDeleteEvents,
            double deleteEventRate, boolean emitSchemaEnvelope, long seed
    ) {
        this.cdcDir = cdcDir;
        this.topicPrefix = topicPrefix;
        this.emitDeleteEvents = emitDeleteEvents;
        this.deleteEventRate = deleteEventRate;
        this.emitSchemaEnvelope = emitSchemaEnvelope;
        this.seed = seed;
    }

    @Override
    public void onTableStart(TableDef table, TableMode mode) {
        tableLookup.put(table.id(), table);
        if (mode == TableMode.SKIP || mode == TableMode.EXISTING_DB) {
            currentTable = null;
            currentWriter = null;
            return;
        }
        try {
            currentTable = table;
            currentRowSeq = 0L;
            currentDeleteCount = 0L;
            currentWriter = writerFor(table.id());
            if (emitDeleteEvents && deleteEventRate > 0.0) {
                currentDeleteSpillFile = Files.createTempFile("sdg-cdc-del-", ".ndjson");
                currentDeleteSpillWriter = Files.newBufferedWriter(currentDeleteSpillFile, StandardCharsets.UTF_8);
            } else {
                currentDeleteSpillFile = null;
                currentDeleteSpillWriter = null;
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void onRow(GeneratedRow row) {
        if (currentTable == null || currentWriter == null) {
            return;
        }
        try {
            Map<String, Object> after = toCleanRowMap(currentTable, row);
            long ts = BASE_TS_MS + currentRowSeq;
            Map<String, Object> envelope = buildEnvelope(currentTable.id(), "c", null, after, ts);
            currentWriter.write(JSON.writeValueAsString(envelope));
            currentWriter.newLine();

            if (currentDeleteSpillWriter != null && shouldEmitDelete(currentTable.id(), row.rowIndex())) {
                currentDeleteSpillWriter.write(JSON.writeValueAsString(after));
                currentDeleteSpillWriter.newLine();
                currentDeleteCount++;
            }
            currentRowSeq++;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void onDeferredUpdate(TableId tableId, Map<String, Object> pkValues, Map<String, Object> fkUpdates) {
        if (pkValues == null || pkValues.isEmpty() || fkUpdates == null || fkUpdates.isEmpty()) {
            return;
        }
        try {
            BufferedWriter w = writerFor(tableId);
            Map<String, Object> before = toCleanMap(pkValues);
            Map<String, Object> after = new LinkedHashMap<>(before);
            after.putAll(toCleanMap(fkUpdates));
            Map<String, Object> envelope = buildEnvelope(tableId, "u", before, after, BASE_TS_MS + currentRowSeq++);
            w.write(JSON.writeValueAsString(envelope));
            w.newLine();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void onTableEnd(TableDef table, long rowsEmitted) {
        try {
            if (currentDeleteSpillWriter != null) {
                currentDeleteSpillWriter.close();
                currentDeleteSpillWriter = null;
            }
            if (currentDeleteSpillFile != null && currentDeleteCount > 0 && currentWriter != null) {
                emitDeletesInReverse(table.id(), currentDeleteSpillFile, currentWriter);
            }
            if (currentWriter != null) {
                currentWriter.flush();
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            cleanupSpillFile();
            currentTable = null;
            currentWriter = null;
            currentDeleteCount = 0L;
        }
    }

    @Override
    public boolean supportsParallelComponents() {
        return true;
    }

    @Override
    public RowSink forkForComponent(int componentIndex) {
        return new DebeziumCdcRowSink(
                cdcDir, topicPrefix, emitDeleteEvents, deleteEventRate, emitSchemaEnvelope, seed);
    }

    @Override
    public void flush() {
        for (BufferedWriter w : writersByTable.values()) {
            try {
                w.flush();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    @Override
    public void close() throws IOException {
        IOException first = null;
        if (currentDeleteSpillWriter != null) {
            try {
                currentDeleteSpillWriter.close();
            } catch (IOException e) {
                first = e;
            }
            currentDeleteSpillWriter = null;
        }
        cleanupSpillFile();
        for (BufferedWriter w : writersByTable.values()) {
            try {
                w.flush();
                w.close();
            } catch (IOException e) {
                if (first == null) first = e;
                else first.addSuppressed(e);
            }
        }
        writersByTable.clear();
        if (first != null) {
            throw first;
        }
    }

    private BufferedWriter writerFor(TableId tableId) throws IOException {
        BufferedWriter existing = writersByTable.get(tableId);
        if (existing != null) {
            return existing;
        }
        String topic = topicName(tableId);
        Path outFile = cdcDir.resolve(topic + ".ndjson");
        BufferedWriter created = Files.newBufferedWriter(outFile, StandardCharsets.UTF_8);
        writersByTable.put(tableId, created);
        return created;
    }

    private String topicName(TableId tableId) {
        String tbl = sanitizeTopicSegment(tableId.sqlName());
        if (tableId.dataSource() != null && !tableId.dataSource().isBlank()) {
            return sanitizeTopicSegment(topicPrefix) + "." + sanitizeTopicSegment(tableId.dataSource()) + "." + tbl;
        }
        return sanitizeTopicSegment(topicPrefix) + "." + tbl;
    }

    private boolean shouldEmitDelete(TableId tableId, long rowIndex) {
        long h = seed ^ (rowIndex * 0x9E3779B97F4A7C15L) ^ tableId.qualifiedName().hashCode();
        return new SplittableRandom(h).nextDouble() < deleteEventRate;
    }

    private void emitDeletesInReverse(TableId tableId, Path spillFile, BufferedWriter out) throws IOException {
        List<String> lines = new ArrayList<>();
        try (BufferedReader br = Files.newBufferedReader(spillFile, StandardCharsets.UTF_8)) {
            String line;
            while ((line = br.readLine()) != null) {
                if (!line.isBlank()) {
                    lines.add(line);
                }
            }
        }
        for (int i = lines.size() - 1; i >= 0; i--) {
            @SuppressWarnings("unchecked")
            Map<String, Object> before = JSON.readValue(lines.get(i), Map.class);
            Map<String, Object> envelope = buildEnvelope(tableId, "d", before, null, BASE_TS_MS + currentRowSeq++);
            out.write(JSON.writeValueAsString(envelope));
            out.newLine();
        }
    }

    private Map<String, Object> buildEnvelope(
            TableId tableId,
            String op,
            Map<String, Object> before,
            Map<String, Object> after,
            long tsMs
    ) {
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("version", "0.11.0");
        source.put("connector", "sdg-studio");
        source.put("name", topicPrefix);
        source.put("schema", tableId.schema());
        source.put("table", tableId.name());
        source.put("ts_ms", tsMs);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("before", before);
        payload.put("after", after);
        payload.put("source", source);
        payload.put("op", op);
        payload.put("ts_ms", tsMs);

        Map<String, Object> root = new LinkedHashMap<>();
        if (emitSchemaEnvelope) {
            root.put("schema", Map.of("type", "struct", "name", topicName(tableId) + ".Envelope"));
        }
        root.put("payload", payload);
        return root;
    }

    private static Map<String, Object> toCleanRowMap(TableDef table, GeneratedRow row) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (ColumnDef col : table.generatableColumns()) {
            out.put(col.name(), DocumentProjectorSupport.toJsonCompatibleValue(row.get(col.name())));
        }
        return out;
    }

    private static Map<String, Object> toCleanMap(Map<String, Object> raw) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : raw.entrySet()) {
            out.put(e.getKey(), DocumentProjectorSupport.toJsonCompatibleValue(e.getValue()));
        }
        return out;
    }

    private void cleanupSpillFile() {
        if (currentDeleteSpillFile != null) {
            try {
                Files.deleteIfExists(currentDeleteSpillFile);
            } catch (IOException ignored) {
            }
            currentDeleteSpillFile = null;
        }
    }

    private static String sanitizeTopicSegment(String raw) {
        return raw.replaceAll("[^A-Za-z0-9._-]", "_");
    }
}
