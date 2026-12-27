package dev.sdg.core.vending;

import dev.sdg.core.api.PublicApi;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.ExistingKeyProvider;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.generator.QualityReport;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.generator.SyntheticDataGenerator;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Stateless, zero-JDBC, in-process synthetic slice vending engine supporting warm {@link ProjectSnapshot}
 * caching keyed by {@code (workspaceDir, configSha256, schemaHash)}, bounded payload collection,
 * and deterministic {@link RowSink} replay without any dependency on {@code sdg-exporters}.
 */
@PublicApi
public final class LocalSliceVendor {

    public static final int MAX_ROWS_PER_TABLE = 1_000;
    public static final int MAX_TOTAL_PAYLOAD_ROWS = 10_000;
    private static final int SNAPSHOT_CACHE_MAX = 128;

    public record ProjectSnapshot(
            Path workspaceDir,
            String configSha256,
            String schemaHash,
            String rawYaml,
            long defaultSeed,
            SchemaModel schema,
            GenerationPlan defaultPlan
    ) {}

    public record VendSliceResult(
            long seed,
            long durationMs,
            boolean qualityPassed,
            Map<String, List<String>> columns,
            Map<String, List<Map<String, Object>>> tables,
            Map<String, Integer> rowCounts,
            boolean truncated
    ) {}

    public record VendSliceRequest(
            Integer rowsPerTable,
            Long seed,
            List<String> subsetTables,
            boolean includeChildTables
    ) {
        public static VendSliceRequest defaults() {
            return new VendSliceRequest(1, null, List.of(), true);
        }
    }

    private record SnapshotKey(String workspaceKey, String configSha256, String schemaHash) {}

    private final SyntheticDataGenerator generator = new SyntheticDataGenerator();
    private final DependencyPlanner planner = new DependencyPlanner();
    private final ProjectConfigLoader configLoader = new ProjectConfigLoader();
    private final DdlSchemaParser ddlParser = new DdlSchemaParser();
    private final ConcurrentHashMap<SnapshotKey, ProjectSnapshot> snapshotCache = new ConcurrentHashMap<>();

    public ProjectSnapshot resolveSnapshot(Path projectOrWorkspaceDir) throws IOException {
        Objects.requireNonNull(projectOrWorkspaceDir, "projectOrWorkspaceDir must not be null");
        Path normalized = projectOrWorkspaceDir.toAbsolutePath().normalize();
        Path configFile;
        Path workspaceDir;
        if (Files.isRegularFile(normalized)) {
            configFile = normalized;
            workspaceDir = normalized.getParent() != null ? normalized.getParent() : Path.of(".").toAbsolutePath().normalize();
        } else {
            workspaceDir = normalized;
            configFile = workspaceDir.resolve("sdg-project.yaml");
        }
        if (!Files.isRegularFile(configFile)) {
            throw new IllegalArgumentException("Project configuration not found: " + configFile);
        }

        String rawYaml = Files.readString(configFile, StandardCharsets.UTF_8);
        String configSha = sha256Hex(rawYaml);
        ProjectConfig baseCfg = configLoader.parseYaml(rawYaml);
        List<Path> ddlPaths = resolveDdlPaths(workspaceDir, baseCfg);
        String schemaHash = computeFilesSchemaHash(baseCfg, ddlPaths);

        SnapshotKey key = new SnapshotKey(workspaceDir.toString(), configSha, schemaHash);
        ProjectSnapshot cached = snapshotCache.get(key);
        if (cached != null) {
            return cached;
        }

        DialectType dialect = baseCfg.getDialect() != null ? baseCfg.getDialect() : DialectType.GENERIC;
        SchemaModel rawSchema = ddlPaths.isEmpty()
                ? new SchemaModel(dialect, List.of())
                : ddlParser.parseFiles(ddlPaths, dialect);
        SchemaModel enriched = DependencyPlanner.enrichWithLogicalForeignKeys(rawSchema, baseCfg);
        GenerationPlan defaultPlan = planner.plan(enriched, baseCfg);
        ProjectSnapshot fresh = new ProjectSnapshot(
                workspaceDir, configSha, schemaHash, rawYaml, baseCfg.getSeed(), enriched, defaultPlan);
        cacheSnapshot(key, fresh);
        return fresh;
    }

    public ProjectSnapshot resolveSnapshot(Path workspaceDir, String rawYaml, SchemaModel schema) {
        Objects.requireNonNull(rawYaml, "rawYaml must not be null");
        Objects.requireNonNull(schema, "schema must not be null");
        String wsKey = workspaceDir != null ? workspaceDir.toAbsolutePath().normalize().toString() : "<memory>";
        String configSha = sha256Hex(rawYaml);
        String schemaHash = computeSchemaHash(schema);

        SnapshotKey key = new SnapshotKey(wsKey, configSha, schemaHash);
        ProjectSnapshot cached = snapshotCache.get(key);
        if (cached != null) {
            return cached;
        }

        ProjectConfig baseCfg = configLoader.parseYaml(rawYaml);
        GenerationPlan defaultPlan = planner.plan(schema, baseCfg);
        ProjectSnapshot fresh = new ProjectSnapshot(
                workspaceDir, configSha, schemaHash, rawYaml, baseCfg.getSeed(), schema, defaultPlan);
        cacheSnapshot(key, fresh);
        return fresh;
    }

    public ProjectSnapshot resolveSnapshot(SchemaModel schema, ProjectConfig config) {
        Objects.requireNonNull(schema, "schema must not be null");
        Objects.requireNonNull(config, "config must not be null");
        String rawYaml = configLoader.toYaml(config);
        return resolveSnapshot(null, rawYaml, schema);
    }

    public void evictSnapshot(Path workspaceDir) {
        if (workspaceDir == null) return;
        String wsKey = workspaceDir.toAbsolutePath().normalize().toString();
        snapshotCache.keySet().removeIf(k -> k.workspaceKey().equals(wsKey));
    }

    public void clearSnapshots() {
        snapshotCache.clear();
    }

    public ProjectConfig parseConfig(String rawYaml) {
        return configLoader.parseYaml(rawYaml);
    }

    public ProjectConfig prepareVendingConfig(
            ProjectSnapshot snap,
            long seed,
            int rowsPerTable,
            List<String> subsetTables,
            boolean includeChildren
    ) {
        Objects.requireNonNull(snap, "snap must not be null");
        ProjectConfig cfg = configLoader.parseYaml(snap.rawYaml());
        return applyVendingOverrides(cfg, snap.schema(), seed, rowsPerTable, subsetTables, includeChildren);
    }

    public ProjectConfig prepareVendingConfig(
            ProjectConfig baseCfg,
            SchemaModel schema,
            long seed,
            int rowsPerTable,
            List<String> subsetTables,
            boolean includeChildren
    ) {
        Objects.requireNonNull(baseCfg, "baseCfg must not be null");
        Objects.requireNonNull(schema, "schema must not be null");
        ProjectConfig cfg = configLoader.parseYaml(configLoader.toYaml(baseCfg));
        return applyVendingOverrides(cfg, schema, seed, rowsPerTable, subsetTables, includeChildren);
    }

    private static ProjectConfig applyVendingOverrides(
            ProjectConfig cfg,
            SchemaModel schema,
            long seed,
            int rowsPerTable,
            List<String> subsetTables,
            boolean includeChildren
    ) {
        int clampedRows = Math.clamp(rowsPerTable, 1, MAX_ROWS_PER_TABLE);
        cfg.setSeed(seed);
        cfg.setDefaultRows(clampedRows);
        if (subsetTables != null && !subsetTables.isEmpty()) {
            cfg.setSubsetTables(List.copyOf(subsetTables));
            cfg.setIncludeChildTables(includeChildren);
        }
        for (TableDef t : schema.allTables()) {
            var tc = cfg.findTableConfig(t.id()).orElse(null);
            if (tc != null && tc.getRows() != null && tc.getRows() > clampedRows) {
                tc.setRows(clampedRows);
            }
        }
        return cfg;
    }

    public GenerationPlan resolvePlan(ProjectSnapshot snap, ProjectConfig cfg, boolean hasSubsetOverride) {
        Objects.requireNonNull(snap, "snap must not be null");
        Objects.requireNonNull(cfg, "cfg must not be null");
        return hasSubsetOverride ? planner.plan(snap.schema(), cfg) : snap.defaultPlan();
    }

    public VendSliceResult vend(Path projectOrWorkspaceDir, VendSliceRequest request) throws IOException {
        ProjectSnapshot snap = resolveSnapshot(projectOrWorkspaceDir);
        VendSliceRequest req = request != null ? request : VendSliceRequest.defaults();
        long seed = req.seed() != null ? req.seed() : snap.defaultSeed();
        int rowsPerTable = Math.clamp(req.rowsPerTable() != null ? req.rowsPerTable() : 1, 1, MAX_ROWS_PER_TABLE);
        ProjectConfig cfg = prepareVendingConfig(
                snap, seed, rowsPerTable, req.subsetTables(), req.includeChildTables());
        return generatePayload(snap.schema(), cfg, snap.workspaceDir(), seed);
    }

    public VendSliceResult vend(SchemaModel schema, ProjectConfig config, VendSliceRequest request) throws IOException {
        ProjectSnapshot snap = resolveSnapshot(schema, config);
        VendSliceRequest req = request != null ? request : VendSliceRequest.defaults();
        long seed = req.seed() != null ? req.seed() : snap.defaultSeed();
        int rowsPerTable = Math.clamp(req.rowsPerTable() != null ? req.rowsPerTable() : 1, 1, MAX_ROWS_PER_TABLE);
        ProjectConfig cfg = prepareVendingConfig(
                snap, seed, rowsPerTable, req.subsetTables(), req.includeChildTables());
        return generatePayload(snap.schema(), cfg, null, seed);
    }

    public VendSliceResult generatePayload(
            SchemaModel schema,
            ProjectConfig cfg,
            Path workspaceDir,
            long seed
    ) throws IOException {
        long start = System.nanoTime();
        Map<String, List<String>> colsByTable = new LinkedHashMap<>();
        Map<String, List<Map<String, Object>>> rowsByTable = new LinkedHashMap<>();
        AtomicInteger total = new AtomicInteger();
        AtomicBoolean truncated = new AtomicBoolean();

        RowSink collector = new RowSink() {
            @Override
            public void onTableStart(TableDef table, TableMode mode) {
                if (mode == TableMode.SKIP || mode == TableMode.EXISTING_DB) return;
                String key = table.id().qualifiedName();
                colsByTable.put(key, table.generatableColumns().stream().map(ColumnDef::name).toList());
                rowsByTable.put(key, new ArrayList<>());
            }

            @Override
            public void onRow(GeneratedRow row) {
                if (total.get() >= MAX_TOTAL_PAYLOAD_ROWS) {
                    truncated.set(true);
                    return;
                }
                List<Map<String, Object>> bucket = rowsByTable.get(row.tableId().qualifiedName());
                if (bucket != null) {
                    bucket.add(new LinkedHashMap<>(row.values()));
                    total.incrementAndGet();
                }
            }

            @Override
            public void onDeferredUpdate(TableId tableId, Map<String, Object> pkValues, Map<String, Object> updates) {
                List<Map<String, Object>> bucket = rowsByTable.get(tableId.qualifiedName());
                if (bucket == null || pkValues == null || updates == null) return;
                for (Map<String, Object> r : bucket) {
                    boolean match = pkValues.entrySet().stream()
                            .allMatch(pk -> Objects.equals(r.get(pk.getKey()), pk.getValue()));
                    if (match) {
                        r.putAll(updates);
                        break;
                    }
                }
            }
        };

        QualityReport report = generator.generate(
                schema, cfg, collector, workspaceDir, ExistingKeyProvider.EMPTY);
        long elapsedMs = (System.nanoTime() - start) / 1_000_000L;

        Map<String, Integer> rowCounts = new LinkedHashMap<>();
        rowsByTable.forEach((k, v) -> rowCounts.put(k, v.size()));
        return new VendSliceResult(seed, elapsedMs, report.allAssertionsPassed(),
                colsByTable, rowsByTable, rowCounts, truncated.get());
    }

    public static long replayIntoSink(
            GenerationPlan plan,
            VendSliceResult payload,
            SchemaModel schema,
            RowSink sink,
            boolean coerceTypes
    ) {
        Objects.requireNonNull(plan, "plan must not be null");
        Objects.requireNonNull(payload, "payload must not be null");
        Objects.requireNonNull(sink, "sink must not be null");

        long count = 0L;
        for (TablePlan tp : plan.insertOrder()) {
            if (tp.mode() == TableMode.SKIP || tp.mode() == TableMode.EXISTING_DB) continue;
            TableDef table = tp.table();
            if (table == null) {
                continue;
            }
            if (schema != null) {
                table = schema.findTable(table.id()).orElse(table);
            }
            List<Map<String, Object>> rows = payload.tables().get(table.id().qualifiedName());
            if (rows == null || rows.isEmpty()) continue;
            sink.onTableStart(table, tp.mode());
            long idx = 0L;
            for (Map<String, Object> raw : rows) {
                Map<String, Object> values = coerceTypes ? coerceRow(table, raw) : raw;
                sink.onRow(new GeneratedRow(table.id(), idx++, values, null));
                count++;
            }
            sink.onTableEnd(table, idx);
        }
        return count;
    }

    private void cacheSnapshot(SnapshotKey key, ProjectSnapshot snapshot) {
        if (snapshotCache.size() >= SNAPSHOT_CACHE_MAX) {
            snapshotCache.clear();
        }
        snapshotCache.put(key, snapshot);
    }

    private static List<Path> resolveDdlPaths(Path workspaceDir, ProjectConfig cfg) {
        List<String> files = cfg.getDdlFiles();
        if (files == null || files.isEmpty()) {
            Path defaultSchema = workspaceDir.resolve("schema.sql");
            return Files.isRegularFile(defaultSchema) ? List.of(defaultSchema) : List.of();
        }
        List<Path> resolved = new ArrayList<>(files.size());
        for (String rel : files) {
            if (rel == null || rel.isBlank()) continue;
            Path p = Path.of(rel.trim());
            Path candidate = p.isAbsolute() ? p.normalize() : workspaceDir.resolve(p).normalize();
            if (!Files.isRegularFile(candidate)) {
                throw new IllegalArgumentException("DDL file not found: " + candidate);
            }
            resolved.add(candidate);
        }
        return resolved;
    }

    private static String computeFilesSchemaHash(ProjectConfig cfg, List<Path> ddlPaths) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            DialectType dialect = cfg.getDialect() != null ? cfg.getDialect() : DialectType.GENERIC;
            md.update(dialect.name().getBytes(StandardCharsets.UTF_8));
            for (Path p : ddlPaths) {
                md.update((byte) '\n');
                md.update(p.toString().getBytes(StandardCharsets.UTF_8));
                md.update((byte) ':');
                md.update(Files.readAllBytes(p));
            }
            if (cfg.getLogicalForeignKeys() != null) {
                for (ProjectConfig.LogicalForeignKeyConfig lfk : cfg.getLogicalForeignKeys()) {
                    md.update((byte) '\n');
                    md.update(String.valueOf(lfk.getSourceTable()).getBytes(StandardCharsets.UTF_8));
                    md.update(String.valueOf(lfk.getSourceColumns()).getBytes(StandardCharsets.UTF_8));
                    md.update(String.valueOf(lfk.getTargetTable()).getBytes(StandardCharsets.UTF_8));
                    md.update(String.valueOf(lfk.getTargetColumns()).getBytes(StandardCharsets.UTF_8));
                }
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String computeSchemaHash(SchemaModel schema) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(schema.dialect().name().getBytes(StandardCharsets.UTF_8));
            for (TableDef t : schema.allTables()) {
                md.update((byte) '|');
                md.update(t.id().canonicalKey().getBytes(StandardCharsets.UTF_8));
                for (ColumnDef c : t.columns()) {
                    md.update((byte) ',');
                    md.update(c.name().getBytes(StandardCharsets.UTF_8));
                    md.update((byte) ':');
                    md.update(c.logicalType().name().getBytes(StandardCharsets.UTF_8));
                    md.update((byte) ':');
                    md.update(c.nullable() ? (byte) '1' : (byte) '0');
                }
                for (ForeignKeyDef fk : t.foreignKeys()) {
                    md.update((byte) '>');
                    md.update(fk.targetTable().canonicalKey().getBytes(StandardCharsets.UTF_8));
                    md.update(fk.sourceColumns().toString().getBytes(StandardCharsets.UTF_8));
                }
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String sha256Hex(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest((text == null ? "" : text).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static Map<String, Object> coerceRow(TableDef table, Map<String, Object> raw) {
        Map<String, Object> out = new LinkedHashMap<>(raw.size());
        for (Map.Entry<String, Object> e : raw.entrySet()) {
            ColumnDef col = table.findColumn(e.getKey()).orElse(null);
            out.put(e.getKey(), coerceValue(e.getValue(), col));
        }
        return out;
    }

    private static Object coerceValue(Object val, ColumnDef col) {
        if (val == null || col == null) return val;
        if (val instanceof String s) {
            try {
                return switch (col.logicalType()) {
                    case DATE -> LocalDate.parse(s.length() > 10 ? s.substring(0, 10) : s);
                    case TIME -> LocalTime.parse(s);
                    case TIMESTAMP -> LocalDateTime.parse(s.replace(' ', 'T'));
                    case DECIMAL -> new BigDecimal(s);
                    case BINARY -> Base64.getDecoder().decode(s);
                    default -> s;
                };
            } catch (Exception ignored) {
                return s;
            }
        }
        return val;
    }
}
