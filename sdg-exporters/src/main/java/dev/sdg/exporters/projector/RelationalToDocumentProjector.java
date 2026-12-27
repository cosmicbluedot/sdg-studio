package dev.sdg.exporters.projector;

import dev.sdg.core.config.TableMode;
import dev.sdg.core.config.TargetProjectionConfig;
import dev.sdg.core.config.TargetProjectionConfig.ProjectionType;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ForeignKeyDef;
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
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Zero-driver relational-to-document projector emitting hierarchical NDJSON documents
 * ({@code documents/<root_table>.ndjson}) or Elasticsearch {@code _bulk} + mapping files
 * ({@code elasticsearch/<index>.bulk.ndjson} and {@code <index>.mapping.json}).
 * <p>
 * Runs single-stream parent-first ({@code supportsParallelComponents() == false}) and bounds heap
 * memory at {@code maxBufferedParentRows} by spilling overflow root documents into hash-partitioned
 * temp files cleaned up on {@link #close()}.
 */
public final class RelationalToDocumentProjector implements RowSink, AutoCloseable {

    public static final int DEFAULT_MAX_BUFFERED_PARENT_ROWS = 50_000;
    public static final int DEFAULT_MAX_EMBEDDED_CHILDREN = 100;
    private static final int SPILL_BUCKETS = 32;
    private static final ObjectMapper JSON = JsonMapper.builder().build();

    private final Path baseOutputDir;
    private final ProjectionType projectionType;
    private final int maxBufferedParentRows;
    private final int defaultMaxEmbeddedChildren;
    private final String indexPrefix;
    private final TargetProjectionConfig explicitConfig;
    private final Map<String, RootState> rootsByName = new LinkedHashMap<>();

    private Path spillTempRoot;
    private TableDef activeTable;
    private RootState activeRoot;
    private ChildBinding activeChildBinding;
    private boolean flushed;

    public RelationalToDocumentProjector(Path outputDir, ProjectionType projectionType) throws IOException {
        this(outputDir, projectionType, null, DEFAULT_MAX_BUFFERED_PARENT_ROWS, DEFAULT_MAX_EMBEDDED_CHILDREN);
    }

    public RelationalToDocumentProjector(Path outputDir, TargetProjectionConfig config) throws IOException {
        this(outputDir, config != null ? config.getType() : ProjectionType.DOCUMENT_NDJSON, config,
                DEFAULT_MAX_BUFFERED_PARENT_ROWS,
                config != null && config.getMaxEmbeddedChildren() != null
                        ? config.getMaxEmbeddedChildren() : DEFAULT_MAX_EMBEDDED_CHILDREN);
    }

    public RelationalToDocumentProjector(
            Path outputDir,
            ProjectionType projectionType,
            TargetProjectionConfig explicitConfig,
            int maxBufferedParentRows,
            int maxEmbeddedChildren
    ) throws IOException {
        Objects.requireNonNull(outputDir, "outputDir must not be null");
        if (projectionType == ProjectionType.CDC_DEBEZIUM) {
            throw new IllegalArgumentException("Use DebeziumCdcRowSink for CDC_DEBEZIUM projections.");
        }
        this.projectionType = projectionType == null ? ProjectionType.DOCUMENT_NDJSON : projectionType;
        this.baseOutputDir = outputDir.resolve(
                this.projectionType == ProjectionType.ELASTICSEARCH_BULK ? "elasticsearch" : "documents");
        this.explicitConfig = explicitConfig;
        this.maxBufferedParentRows = Math.max(1, maxBufferedParentRows);
        this.defaultMaxEmbeddedChildren = Math.max(1, maxEmbeddedChildren);
        this.indexPrefix = explicitConfig != null && explicitConfig.getIndexPrefix() != null
                && !explicitConfig.getIndexPrefix().isBlank()
                ? explicitConfig.getIndexPrefix().trim() : null;
        Files.createDirectories(this.baseOutputDir);
    }

    @Override
    public boolean supportsParallelComponents() {
        return false;
    }

    @Override
    public void onTableStart(TableDef table, TableMode mode) {
        if (mode == TableMode.SKIP || mode == TableMode.EXISTING_DB) {
            activeTable = null;
            activeRoot = null;
            activeChildBinding = null;
            return;
        }
        flushed = false;
        activeTable = table;
        activeRoot = null;
        activeChildBinding = null;

        if (explicitConfig != null && explicitConfig.getRootTable() != null && !explicitConfig.getRootTable().isBlank()) {
            if (matchesTableName(table.id(), explicitConfig.getRootTable())) {
                activeRoot = getOrCreateRoot(table);
                return;
            }
            ChildBinding cb = resolveChildBinding(table, explicitConfig.getEmbedChildren());
            if (cb != null) {
                activeChildBinding = cb;
            }
            return;
        }

        ChildBinding inferred = resolveChildBinding(table, List.of());
        if (inferred != null) {
            activeChildBinding = inferred;
        } else {
            activeRoot = getOrCreateRoot(table);
        }
    }

    @Override
    public void onRow(GeneratedRow row) {
        if (activeTable == null) return;
        try {
            if (activeRoot != null) {
                String pkKey = extractKeyString(activeTable.primaryKeyColumns(), row, row.rowIndex());
                Map<String, Object> doc = buildCleanRowMap(activeTable, row);
                if (activeRoot.inMemoryDocs.size() < maxBufferedParentRows
                        || activeRoot.inMemoryDocs.containsKey(pkKey)) {
                    activeRoot.inMemoryDocs.put(pkKey, doc);
                } else {
                    spillRootDoc(activeRoot, pkKey, doc);
                }
            } else if (activeChildBinding != null) {
                RootState parent = activeChildBinding.parentRoot;
                String parentPk = extractKeyString(activeChildBinding.fk.sourceColumns(), row, -1L);
                if (parentPk == null) return;
                Map<String, Object> childDoc = buildCleanRowMap(activeTable, row);
                Map<String, Object> inMemParent = parent.inMemoryDocs.get(parentPk);
                if (inMemParent != null) {
                    attachChild(inMemParent, activeChildBinding.childArrayField, childDoc, parent.maxEmbeddedChildren);
                } else if (parent.spilledBuckets.contains(bucketFor(parentPk))) {
                    spillChildDoc(parent, parentPk, activeChildBinding.childArrayField, childDoc);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void onDeferredUpdate(TableId tableId, Map<String, Object> pkValues, Map<String, Object> fkUpdates) {
        if (pkValues == null || pkValues.isEmpty() || fkUpdates == null || fkUpdates.isEmpty()) return;
        RootState root = findRootByTableId(tableId);
        if (root == null) return;
        String pkKey = extractKeyFromMap(root.table.primaryKeyColumns(), pkValues);
        if (pkKey == null) return;
        Map<String, Object> doc = root.inMemoryDocs.get(pkKey);
        if (doc != null) {
            for (Map.Entry<String, Object> e : fkUpdates.entrySet()) {
                doc.put(e.getKey(), DocumentProjectorSupport.toJsonCompatibleValue(e.getValue()));
            }
        }
    }

    @Override
    public void flush() {
        if (flushed) return;
        try {
            flushAllRoots();
            flushed = true;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void close() throws IOException {
        try {
            flush();
            for (RootState root : rootsByName.values()) {
                root.closeSpillWriters();
            }
        } finally {
            DocumentProjectorSupport.deleteDirectoryQuietly(spillTempRoot);
            spillTempRoot = null;
            rootsByName.clear();
        }
    }

    private void flushAllRoots() throws IOException {
        for (RootState root : rootsByName.values()) {
            root.closeSpillWriters();
            String baseName = resolveOutputName(root.table.id());
            if (projectionType == ProjectionType.ELASTICSEARCH_BULK) {
                Path bulkFile = baseOutputDir.resolve(baseName + ".bulk.ndjson");
                Path mappingFile = baseOutputDir.resolve(baseName + ".mapping.json");
                DocumentProjectorSupport.writeMappingFile(mappingFile, root.table, root.embeddedChildTables);
                try (BufferedWriter out = Files.newBufferedWriter(bulkFile, StandardCharsets.UTF_8)) {
                    writeDocuments(root, baseName, out, true);
                }
            } else {
                Path docFile = baseOutputDir.resolve(baseName + ".ndjson");
                try (BufferedWriter out = Files.newBufferedWriter(docFile, StandardCharsets.UTF_8)) {
                    writeDocuments(root, baseName, out, false);
                }
            }
        }
    }

    private void writeDocuments(RootState root, String indexName, BufferedWriter out, boolean esBulk) throws IOException {
        for (Map.Entry<String, Map<String, Object>> entry : root.inMemoryDocs.entrySet()) {
            writeSingleDocument(indexName, entry.getKey(), entry.getValue(), out, esBulk);
        }
        root.inMemoryDocs.clear();

        if (root.spillDir == null || root.spilledBuckets.isEmpty()) {
            return;
        }
        for (int bucket : root.spilledBuckets) {
            Path rootBucketFile = root.spillDir.resolve("bucket_" + bucket + ".roots.ndjson");
            if (!Files.exists(rootBucketFile)) continue;
            Map<String, Map<String, Object>> bucketDocs = new LinkedHashMap<>();
            try (BufferedReader br = Files.newBufferedReader(rootBucketFile, StandardCharsets.UTF_8)) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.isBlank()) continue;
                    @SuppressWarnings("unchecked")
                    Map<String, Object> rec = JSON.readValue(line, Map.class);
                    String pk = String.valueOf(rec.get("_pk"));
                    @SuppressWarnings("unchecked")
                    Map<String, Object> doc = (Map<String, Object>) rec.get("doc");
                    bucketDocs.put(pk, doc);
                }
            }
            Path childBucketFile = root.spillDir.resolve("bucket_" + bucket + ".children.ndjson");
            if (Files.exists(childBucketFile)) {
                try (BufferedReader br = Files.newBufferedReader(childBucketFile, StandardCharsets.UTF_8)) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        if (line.isBlank()) continue;
                        @SuppressWarnings("unchecked")
                        Map<String, Object> rec = JSON.readValue(line, Map.class);
                        String parentPk = String.valueOf(rec.get("_parentPk"));
                        String field = String.valueOf(rec.get("field"));
                        @SuppressWarnings("unchecked")
                        Map<String, Object> childDoc = (Map<String, Object>) rec.get("child");
                        Map<String, Object> parent = bucketDocs.get(parentPk);
                        if (parent != null) {
                            attachChild(parent, field, childDoc, root.maxEmbeddedChildren);
                        }
                    }
                }
            }
            for (Map.Entry<String, Map<String, Object>> entry : bucketDocs.entrySet()) {
                writeSingleDocument(indexName, entry.getKey(), entry.getValue(), out, esBulk);
            }
        }
    }

    private static void writeSingleDocument(
            String indexName, String pk, Map<String, Object> doc, BufferedWriter out, boolean esBulk
    ) throws IOException {
        if (esBulk) {
            Map<String, Object> action = Map.of("index", Map.of("_index", indexName, "_id", pk));
            out.write(JSON.writeValueAsString(action));
            out.newLine();
        }
        out.write(JSON.writeValueAsString(doc));
        out.newLine();
    }

    @SuppressWarnings("unchecked")
    private static void attachChild(
            Map<String, Object> parentDoc, String childField, Map<String, Object> childDoc, int maxChildren
    ) {
        List<Object> arr = (List<Object>) parentDoc.computeIfAbsent(childField, _ -> new ArrayList<>());
        if (arr.size() < maxChildren) {
            arr.add(childDoc);
        } else {
            long prev = parentDoc.get("_overflowChildCount") instanceof Number n ? n.longValue() : 0L;
            parentDoc.put("_overflowChildCount", prev + 1L);
        }
    }

    private void spillRootDoc(RootState root, String pkKey, Map<String, Object> doc) throws IOException {
        ensureSpillDir(root);
        int bucket = bucketFor(pkKey);
        root.spilledBuckets.add(bucket);
        BufferedWriter w = root.rootSpillWriter(bucket);
        w.write(JSON.writeValueAsString(Map.of("_pk", pkKey, "doc", doc)));
        w.newLine();
    }

    private void spillChildDoc(
            RootState parent, String parentPk, String childField, Map<String, Object> childDoc
    ) throws IOException {
        ensureSpillDir(parent);
        int bucket = bucketFor(parentPk);
        BufferedWriter w = parent.childSpillWriter(bucket);
        w.write(JSON.writeValueAsString(Map.of("_parentPk", parentPk, "field", childField, "child", childDoc)));
        w.newLine();
    }

    private void ensureSpillDir(RootState root) throws IOException {
        if (spillTempRoot == null) {
            spillTempRoot = Files.createTempDirectory("sdg-doc-proj-");
        }
        if (root.spillDir == null) {
            root.spillDir = spillTempRoot.resolve(DocumentProjectorSupport.sanitizeSegment(root.table.id().sqlName()));
            Files.createDirectories(root.spillDir);
        }
    }

    private RootState getOrCreateRoot(TableDef table) {
        String key = table.id().qualifiedName().toUpperCase(Locale.ROOT);
        int maxChild = explicitConfig != null && explicitConfig.getMaxEmbeddedChildren() != null
                ? explicitConfig.getMaxEmbeddedChildren() : defaultMaxEmbeddedChildren;
        return rootsByName.computeIfAbsent(key, _ -> new RootState(table, maxChild));
    }

    private RootState findRootByTableId(TableId tableId) {
        RootState exact = rootsByName.get(tableId.qualifiedName().toUpperCase(Locale.ROOT));
        if (exact != null) return exact;
        for (RootState rs : rootsByName.values()) {
            if (rs.table.id().sqlName().equalsIgnoreCase(tableId.sqlName())
                    || rs.table.id().name().equalsIgnoreCase(tableId.name())) {
                return rs;
            }
        }
        return null;
    }

    private ChildBinding resolveChildBinding(TableDef table, List<String> allowedChildren) {
        if (!allowedChildren.isEmpty()) {
            boolean listed = allowedChildren.stream().anyMatch(c -> matchesTableName(table.id(), c));
            if (!listed) return null;
        }
        for (ForeignKeyDef fk : table.foreignKeys()) {
            if (fk.isSelfReference()) continue;
            RootState parent = findRootByTableId(fk.targetTable());
            if (parent != null) {
                String childField = DocumentProjectorSupport.sanitizeSegment(table.id().name());
                parent.embeddedChildTables.putIfAbsent(childField, table);
                return new ChildBinding(parent, fk, childField);
            }
        }
        return null;
    }

    private String resolveOutputName(TableId id) {
        String tbl = DocumentProjectorSupport.sanitizeSegment(id.sqlName());
        if (projectionType == ProjectionType.ELASTICSEARCH_BULK && indexPrefix != null) {
            return DocumentProjectorSupport.sanitizeSegment(indexPrefix) + "_" + tbl;
        }
        return tbl;
    }

    private static boolean matchesTableName(TableId id, String candidate) {
        if (candidate == null || candidate.isBlank()) return false;
        String c = candidate.trim();
        return id.qualifiedName().equalsIgnoreCase(c)
                || id.sqlName().equalsIgnoreCase(c)
                || id.name().equalsIgnoreCase(c);
    }

    private static Map<String, Object> buildCleanRowMap(TableDef table, GeneratedRow row) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (ColumnDef col : table.generatableColumns()) {
            out.put(col.name(), DocumentProjectorSupport.toJsonCompatibleValue(row.get(col.name())));
        }
        return out;
    }

    private static String extractKeyString(List<String> cols, GeneratedRow row, long fallbackRowIdx) {
        if (cols == null || cols.isEmpty()) {
            return fallbackRowIdx >= 0 ? "__row_" + fallbackRowIdx : null;
        }
        if (cols.size() == 1) {
            Object v = row.get(cols.getFirst());
            return v != null ? String.valueOf(v) : (fallbackRowIdx >= 0 ? "__row_" + fallbackRowIdx : null);
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cols.size(); i++) {
            Object v = row.get(cols.get(i));
            if (v == null) return fallbackRowIdx >= 0 ? "__row_" + fallbackRowIdx : null;
            if (i > 0) sb.append('|');
            sb.append(v);
        }
        return sb.toString();
    }

    private static String extractKeyFromMap(List<String> cols, Map<String, Object> pkValues) {
        if (cols == null || cols.isEmpty()) return null;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cols.size(); i++) {
            Object v = pkValues.get(cols.get(i));
            if (v == null) return null;
            if (i > 0) sb.append('|');
            sb.append(v);
        }
        return sb.toString();
    }

    private static int bucketFor(String pkKey) {
        return Math.floorMod(pkKey.hashCode(), SPILL_BUCKETS);
    }

    private record ChildBinding(RootState parentRoot, ForeignKeyDef fk, String childArrayField) {}

    private static final class RootState {
        final TableDef table;
        final int maxEmbeddedChildren;
        final Map<String, Map<String, Object>> inMemoryDocs = new LinkedHashMap<>();
        final Map<String, TableDef> embeddedChildTables = new LinkedHashMap<>();
        final Set<Integer> spilledBuckets = new LinkedHashSet<>();
        final Map<Integer, BufferedWriter> rootSpillWriters = new LinkedHashMap<>();
        final Map<Integer, BufferedWriter> childSpillWriters = new LinkedHashMap<>();
        Path spillDir;

        RootState(TableDef table, int maxEmbeddedChildren) {
            this.table = table;
            this.maxEmbeddedChildren = maxEmbeddedChildren;
        }

        BufferedWriter rootSpillWriter(int bucket) throws IOException {
            BufferedWriter existing = rootSpillWriters.get(bucket);
            if (existing != null) return existing;
            Path f = spillDir.resolve("bucket_" + bucket + ".roots.ndjson");
            BufferedWriter w = Files.newBufferedWriter(f, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            rootSpillWriters.put(bucket, w);
            return w;
        }

        BufferedWriter childSpillWriter(int bucket) throws IOException {
            BufferedWriter existing = childSpillWriters.get(bucket);
            if (existing != null) return existing;
            Path f = spillDir.resolve("bucket_" + bucket + ".children.ndjson");
            BufferedWriter w = Files.newBufferedWriter(f, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            childSpillWriters.put(bucket, w);
            return w;
        }

        void closeSpillWriters() throws IOException {
            for (BufferedWriter w : rootSpillWriters.values()) w.close();
            rootSpillWriters.clear();
            for (BufferedWriter w : childSpillWriters.values()) w.close();
            childSpillWriters.clear();
        }
    }
}
