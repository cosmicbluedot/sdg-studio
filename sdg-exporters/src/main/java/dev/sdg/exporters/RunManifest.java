package dev.sdg.exporters;

import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.schema.TableId;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Streaming gzipped JSON-lines manifest recording exact primary keys inserted during a JDBC run,
 * enabling safe surgical rollback on shared Dev/QA databases via {@link JdbcRunRollback}.
 */
public final class RunManifest {

    private static final ObjectMapper MAPPER = JsonMapper.builder().build();

    public record Header(
            String runId,
            Instant createdAt,
            DialectType dialect,
            DialectId dialectId,
            List<String> deleteOrder
    ) {
        public Header(String runId, Instant createdAt, DialectType dialect, List<String> deleteOrder) {
            this(runId, createdAt, dialect == null ? DialectType.GENERIC : dialect,
                    DialectId.from(dialect), deleteOrder);
        }

        public Header(String runId, Instant createdAt, DialectId dialectId, List<String> deleteOrder) {
            this(runId, createdAt,
                    (dialectId == null ? DialectId.GENERIC : dialectId).toLegacyTypeOrGeneric(),
                    dialectId == null ? DialectId.GENERIC : dialectId,
                    deleteOrder);
        }

        public Header {
            dialectId = dialectId == null ? DialectId.from(dialect) : dialectId;
            dialect = dialect == null ? dialectId.toLegacyTypeOrGeneric() : dialect;
            deleteOrder = deleteOrder == null ? List.of() : List.copyOf(deleteOrder);
        }
    }

    public record RowEntry(
            String table,
            Map<String, Object> pk
    ) {}

    public record LoadedManifest(
            Header header,
            Map<TableId, List<Map<String, Object>>> pksByTable
    ) {}

    private RunManifest() {}

    public static Writer createWriter(Path manifestPath, String runId, DialectType dialect, List<TableId> deleteOrder)
            throws IOException {
        return createWriter(manifestPath, runId, DialectId.from(dialect), deleteOrder);
    }

    public static Writer createWriter(Path manifestPath, String runId, DialectId dialectId, List<TableId> deleteOrder)
            throws IOException {
        Path parentDir = manifestPath.getParent();
        if (parentDir != null) {
            Files.createDirectories(parentDir);
        }
        return new Writer(manifestPath, runId, dialectId, deleteOrder);
    }

    public static LoadedManifest read(Path manifestPath) throws IOException {
        Header header = null;
        Map<TableId, List<Map<String, Object>>> pksByTable = new LinkedHashMap<>();

        try (BufferedReader br = new BufferedReader(new InputStreamReader(
                new GZIPInputStream(Files.newInputStream(manifestPath)), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.isBlank()) continue;
                @SuppressWarnings("unchecked")
                Map<String, Object> obj = MAPPER.readValue(line, Map.class);
                String type = (String) obj.get("type");
                if ("HEADER".equals(type)) {
                    @SuppressWarnings("unchecked")
                    List<String> delOrder = (List<String>) obj.getOrDefault("deleteOrder", List.of());
                    String rawDialect = (String) obj.get("dialect");
                    DialectId dialectId = (rawDialect == null || rawDialect.isBlank())
                            ? DialectId.GENERIC : DialectId.of(rawDialect);
                    header = new Header(
                            (String) obj.get("runId"),
                            Instant.parse((String) obj.get("createdAt")),
                            dialectId,
                            delOrder
                    );
                } else if ("ROW".equals(type)) {
                    TableId tid = TableId.parse((String) obj.get("table"), null);
                    @SuppressWarnings("unchecked")
                    Map<String, Object> pk = (Map<String, Object>) obj.get("pk");
                    pksByTable.computeIfAbsent(tid, _ -> new ArrayList<>()).add(pk);
                }
            }
        }
        if (header == null) {
            throw new IOException("Invalid RunManifest (missing HEADER): " + manifestPath);
        }
        return new LoadedManifest(header, pksByTable);
    }

    public static final class Writer implements AutoCloseable {
        private final Path path;
        private final BufferedWriter out;

        Writer(Path path, String runId, DialectId dialectId, List<TableId> deleteOrder) throws IOException {
            this.path = path;
            DialectId resolved = dialectId == null ? DialectId.GENERIC : dialectId;
            this.out = new BufferedWriter(new OutputStreamWriter(
                    new GZIPOutputStream(Files.newOutputStream(path)), StandardCharsets.UTF_8));
            Map<String, Object> hdr = new LinkedHashMap<>();
            hdr.put("type", "HEADER");
            hdr.put("runId", runId);
            hdr.put("createdAt", Instant.now().toString());
            hdr.put("dialect", resolved.id());
            hdr.put("deleteOrder", deleteOrder.stream().map(TableId::qualifiedName).toList());
            out.write(MAPPER.writeValueAsString(hdr));
            out.newLine();
        }

        public Path path() {
            return path;
        }

        public synchronized void recordInsertedPk(TableId tableId, Map<String, Object> pkValues) throws IOException {
            if (pkValues == null || pkValues.isEmpty()) return;
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("type", "ROW");
            entry.put("table", tableId.qualifiedName());
            entry.put("pk", pkValues);
            out.write(MAPPER.writeValueAsString(entry));
            out.newLine();
        }

        @Override
        public synchronized void close() throws IOException {
            out.flush();
            out.close();
        }
    }
}
