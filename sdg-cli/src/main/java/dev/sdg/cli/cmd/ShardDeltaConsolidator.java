package dev.sdg.cli.cmd;

import dev.sdg.core.config.TableMode;
import dev.sdg.core.generator.QualityReport;
import dev.sdg.core.generator.QualityReport.AssertionResult;
import dev.sdg.core.generator.QualityReport.ColumnQualityStats;
import dev.sdg.core.generator.QualityReport.TableQualityStats;
import dev.sdg.core.stats.KllSketch;
import dev.sdg.exporters.delta.DeltaActionModels.AddAction;
import dev.sdg.exporters.delta.DeltaActionModels.AddFile;
import dev.sdg.exporters.delta.DeltaActionModels.CommitInfo;
import dev.sdg.exporters.delta.DeltaActionModels.CommitInfoAction;
import dev.sdg.exporters.delta.DeltaActionModels.Format;
import dev.sdg.exporters.delta.DeltaActionModels.MetaData;
import dev.sdg.exporters.delta.DeltaActionModels.MetaDataAction;
import dev.sdg.exporters.delta.DeltaActionModels.Protocol;
import dev.sdg.exporters.delta.DeltaActionModels.ProtocolAction;
import dev.sdg.exporters.delta.DeltaLogWriter;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Merges shard {@link QualityReport}s, {@link KllSketch}es, and per-shard Delta Lake
 * {@code _delta_log} tables into consolidated output artifacts for {@link ReduceShardsCommand}.
 */
final class ShardDeltaConsolidator {

    static final ObjectMapper JSON = JsonMapper.builder()
            .enable(SerializationFeature.INDENT_OUTPUT)
            .build();
    private static final ObjectMapper COMPACT_JSON = JsonMapper.builder().build();

    private ShardDeltaConsolidator() {}

    static QualityReport mergeReports(List<QualityReport> reports) {
        QualityReport first = reports.getFirst();
        String projectName = first.projectName();
        long seed = first.seed();
        Instant earliestStart = first.startedAt() != null ? first.startedAt() : Instant.now();
        long maxDurationMs = 0L;
        long totalRows = 0L;
        boolean allFkOk = true;
        boolean allAssertionsOk = true;

        Map<String, TableMerge> tables = new LinkedHashMap<>();
        List<AssertionResult> assertions = new ArrayList<>();

        for (QualityReport r : reports) {
            if (!String.valueOf(projectName).equals(String.valueOf(r.projectName()))) {
                throw new IllegalArgumentException("Shard projectName mismatch: expected '"
                        + projectName + "', got '" + r.projectName() + "'.");
            }
            if (r.seed() != seed) {
                throw new IllegalArgumentException("Shard seed mismatch: expected "
                        + seed + ", got " + r.seed() + ".");
            }
            if (r.startedAt() != null && r.startedAt().isBefore(earliestStart)) {
                earliestStart = r.startedAt();
            }
            maxDurationMs = Math.max(maxDurationMs, Math.max(0L, r.durationMs()));
            totalRows += r.totalRowsGenerated();
            allFkOk &= r.allForeignKeysVerified();
            allAssertionsOk &= r.allAssertionsPassed();
            assertions.addAll(r.assertions());

            for (TableQualityStats ts : r.tables()) {
                tables.computeIfAbsent(ts.table(), _ -> new TableMerge(ts.table(), ts.mode())).merge(ts);
            }
        }

        double rps = maxDurationMs > 0 ? (totalRows * 1000.0) / maxDurationMs : totalRows;
        List<TableQualityStats> mergedTables = tables.values().stream().map(TableMerge::build).toList();
        return new QualityReport(
                projectName, seed, earliestStart, maxDurationMs, totalRows, rps,
                allFkOk, mergedTables, assertions, allAssertionsOk, null, null);
    }

    static Map<String, KllSketch> mergeKllSketches(List<Path> shardDirs) throws IOException {
        Map<String, KllSketch> merged = new LinkedHashMap<>();
        for (Path shardDir : shardDirs) {
            Path sketchFile = shardDir.resolve("kll-sketches.json");
            if (!Files.isRegularFile(sketchFile)) {
                continue;
            }
            JsonNode root = COMPACT_JSON.readTree(Files.readString(sketchFile, StandardCharsets.UTF_8));
            if (!root.isObject()) continue;
            for (Map.Entry<String, JsonNode> entry : root.properties()) {
                String key = entry.getKey();
                JsonNode val = entry.getValue();
                String sketchJson = val.isString() ? val.asString() : COMPACT_JSON.writeValueAsString(val);
                KllSketch shardSketch = KllSketch.fromJson(sketchJson);
                merged.computeIfAbsent(key, _ -> new KllSketch(shardSketch.k())).merge(shardSketch);
            }
        }
        return merged;
    }

    static Map<String, Object> buildSketchSummaryDocument(Map<String, KllSketch> mergedSketches) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, KllSketch> e : mergedSketches.entrySet()) {
            KllSketch sk = e.getValue();
            Map<String, Object> info = new LinkedHashMap<>();
            info.put("count", sk.count());
            if (sk.count() > 0L) {
                double[] q = sk.quantiles(new double[]{0.10, 0.50, 0.90, 0.95, 0.99});
                info.put("min", sk.min());
                info.put("p10", q[0]);
                info.put("p50", q[1]);
                info.put("p90", q[2]);
                info.put("p95", q[3]);
                info.put("p99", q[4]);
                info.put("max", sk.max());
            }
            info.put("sketchJson", sk.toJson());
            out.put(e.getKey(), info);
        }
        return out;
    }

    static int consolidateDeltaTables(List<Path> shardDirs, Path outputDir) throws IOException {
        Map<String, TableDeltaPlan> byRelTable = new LinkedHashMap<>();
        for (int shardIdx = 0; shardIdx < shardDirs.size(); shardIdx++) {
            Path shardDir = shardDirs.get(shardIdx);
            Path searchRoot = Files.isDirectory(shardDir.resolve("delta")) ? shardDir.resolve("delta") : shardDir;
            List<Path> logDirs = findDeltaLogDirs(searchRoot);
            for (Path logDir : logDirs) {
                Path tableDir = logDir.getParent();
                if (tableDir == null) continue;
                String relTable = searchRoot.relativize(tableDir).toString().replace('\\', '/');
                Path commitZero = logDir.resolve(DeltaLogWriter.COMMIT_ZERO_FILE);
                if (!Files.isRegularFile(commitZero)) continue;

                TableDeltaPlan plan = byRelTable.computeIfAbsent(relTable, _ -> new TableDeltaPlan());
                collectShardDeltaCommit(shardIdx, tableDir, commitZero, plan);
            }
        }

        int consolidatedTables = 0;
        for (Map.Entry<String, TableDeltaPlan> entry : byRelTable.entrySet()) {
            String relTable = entry.getKey();
            TableDeltaPlan plan = entry.getValue();
            if (plan.metaData == null || plan.partCopies.isEmpty()) continue;

            Path outTableDir = outputDir.resolve(relTable).normalize();
            if (!outTableDir.startsWith(outputDir.toAbsolutePath().normalize())
                    && !outTableDir.startsWith(outputDir.normalize())) {
                throw new SecurityException("Delta table path escapes output directory: " + relTable);
            }
            Files.createDirectories(outTableDir);
            List<AddAction> consolidatedAdds = new ArrayList<>(plan.partCopies.size());
            for (PartCopy copy : plan.partCopies) {
                Path targetPart = outTableDir.resolve(copy.targetFileName());
                Files.copy(copy.sourceFile(), targetPart, StandardCopyOption.REPLACE_EXISTING);
                long size = Files.size(targetPart);
                consolidatedAdds.add(new AddAction(new AddFile(
                        copy.targetFileName(),
                        copy.partitionValues(),
                        size,
                        copy.modificationTime(),
                        true,
                        copy.statsJson()
                )));
            }

            long now = System.currentTimeMillis();
            StringBuilder ndjson = new StringBuilder(1024);
            ndjson.append(COMPACT_JSON.writeValueAsString(new CommitInfoAction(new CommitInfo(
                    now, "REDUCE_SHARDS", Map.of("mode", "Overwrite", "shardCount", Integer.toString(shardDirs.size())),
                    true, "sdg-studio/0.11.0")))).append('\n');
            ndjson.append(COMPACT_JSON.writeValueAsString(new ProtocolAction(
                    new Protocol(plan.minReaderVersion, plan.minWriterVersion)))).append('\n');
            ndjson.append(COMPACT_JSON.writeValueAsString(new MetaDataAction(new MetaData(
                    UUID.randomUUID().toString(),
                    plan.metaData.name(),
                    plan.metaData.format() != null ? plan.metaData.format() : new Format("parquet", Map.of()),
                    plan.metaData.schemaString(),
                    plan.metaData.partitionColumns() != null ? plan.metaData.partitionColumns() : List.of(),
                    plan.metaData.configuration() != null ? plan.metaData.configuration() : Map.of(),
                    now)))).append('\n');
            for (AddAction add : consolidatedAdds) {
                ndjson.append(COMPACT_JSON.writeValueAsString(add)).append('\n');
            }

            Path outLogDir = outTableDir.resolve(DeltaLogWriter.LOG_DIR_NAME);
            Files.createDirectories(outLogDir);
            Files.writeString(outLogDir.resolve(DeltaLogWriter.COMMIT_ZERO_FILE),
                    ndjson.toString(), StandardCharsets.UTF_8);
            consolidatedTables++;
        }
        return consolidatedTables;
    }

    private static List<Path> findDeltaLogDirs(Path root) throws IOException {
        if (!Files.isDirectory(root)) return List.of();
        try (Stream<Path> walk = Files.walk(root, 4)) {
            return walk.filter(Files::isDirectory)
                    .filter(p -> {
                        Path fn = p.getFileName();
                        return fn != null && DeltaLogWriter.LOG_DIR_NAME.equals(fn.toString());
                    })
                    .sorted()
                    .toList();
        }
    }

    private static void collectShardDeltaCommit(
            int shardIdx, Path tableDir, Path commitZero, TableDeltaPlan plan
    ) throws IOException {
        Path tableReal = tableDir.toRealPath();
        for (String line : Files.readAllLines(commitZero, StandardCharsets.UTF_8)) {
            if (line.isBlank()) continue;
            JsonNode node = COMPACT_JSON.readTree(line);
            if (node.has("protocol")) {
                Protocol p = COMPACT_JSON.treeToValue(node.get("protocol"), Protocol.class);
                plan.minReaderVersion = Math.max(plan.minReaderVersion, p.minReaderVersion());
                plan.minWriterVersion = Math.max(plan.minWriterVersion, p.minWriterVersion());
            } else if (node.has("metaData") && plan.metaData == null) {
                plan.metaData = COMPACT_JSON.treeToValue(node.get("metaData"), MetaData.class);
            } else if (node.has("add")) {
                AddFile add = COMPACT_JSON.treeToValue(node.get("add"), AddFile.class);
                Path srcPart = tableDir.resolve(add.path()).toRealPath();
                if (!srcPart.startsWith(tableReal) || !Files.isRegularFile(srcPart)) {
                    throw new SecurityException("Invalid Delta part path in " + commitZero + ": " + add.path());
                }
                String targetName = String.format(Locale.ROOT, "part-%05d-%s.parquet", shardIdx, UUID.randomUUID());
                plan.partCopies.add(new PartCopy(
                        srcPart, targetName,
                        add.partitionValues() != null ? add.partitionValues() : Map.of(),
                        add.modificationTime(), add.stats()));
            }
        }
    }

    private record PartCopy(
            Path sourceFile, String targetFileName, Map<String, String> partitionValues,
            long modificationTime, String statsJson
    ) {}

    private static final class TableDeltaPlan {
        int minReaderVersion = 1;
        int minWriterVersion = 2;
        MetaData metaData;
        final List<PartCopy> partCopies = new ArrayList<>();
    }

    private static final class TableMerge {
        final String tableName;
        final TableMode mode;
        long rowsGenerated;
        long deferredUpdates;
        final Map<String, Long> scenarioCounts = new LinkedHashMap<>();
        final Map<String, ColMerge> cols = new LinkedHashMap<>();

        TableMerge(String tableName, TableMode mode) {
            this.tableName = tableName;
            this.mode = mode;
        }

        void merge(TableQualityStats ts) {
            rowsGenerated += ts.rowsGenerated();
            deferredUpdates += ts.deferredUpdates();
            ts.scenarioCounts().forEach((k, v) -> scenarioCounts.merge(k, v, Long::sum));
            for (ColumnQualityStats cs : ts.columns()) {
                cols.computeIfAbsent(cs.column(), _ -> new ColMerge(cs.column())).merge(cs);
            }
        }

        TableQualityStats build() {
            return new TableQualityStats(
                    tableName, mode, rowsGenerated, deferredUpdates,
                    Map.copyOf(scenarioCounts),
                    cols.values().stream().map(ColMerge::build).toList());
        }
    }

    private static final class ColMerge {
        final String column;
        long nonNull;
        long nulls;
        long distinct;
        boolean distinctCapped;
        long edgeCases;
        String minVal;
        String maxVal;

        ColMerge(String column) {
            this.column = column;
        }

        void merge(ColumnQualityStats cs) {
            nonNull += cs.nonNullCount();
            nulls += cs.nullCount();
            edgeCases += cs.edgeCaseCount();
            distinct += cs.distinctCount();
            distinctCapped |= cs.distinctCapped();
            if (distinct >= 50_000L) {
                distinct = 50_000L;
                distinctCapped = true;
            }
            if (cs.minValue() != null && (minVal == null || compareStatStrings(cs.minValue(), minVal) < 0)) {
                minVal = cs.minValue();
            }
            if (cs.maxValue() != null && (maxVal == null || compareStatStrings(cs.maxValue(), maxVal) > 0)) {
                maxVal = cs.maxValue();
            }
        }

        ColumnQualityStats build() {
            long total = nonNull + nulls;
            double nullRate = total == 0 ? 0.0 : Math.round(((double) nulls / total) * 10000.0) / 10000.0;
            return new ColumnQualityStats(column, nonNull, nulls, nullRate, distinct, distinctCapped, edgeCases, minVal, maxVal);
        }

        private static int compareStatStrings(String a, String b) {
            try {
                return new BigDecimal(a).compareTo(new BigDecimal(b));
            } catch (NumberFormatException ignored) {
                return a.compareTo(b);
            }
        }
    }
}
