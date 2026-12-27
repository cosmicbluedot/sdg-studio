package dev.sdg.exporters.copymask;

import dev.sdg.core.config.MaskingConfig;
import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.TableDef;
import dev.sdg.exporters.JdbcCopyAndMaskRunner.CopyMaskOptions;
import dev.sdg.exporters.subset.SubsetSqlSupport;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Coordinates preflight planning for Copy-and-Mask runs:
 * <ul>
 *   <li>Determines when parent-key tracking ({@code copiedKeyValues}) can be safely skipped.</li>
 *   <li>Validates {@code --resume} checkpoints (schema fingerprint + PK availability for {@code IN_PROGRESS}).</li>
 *   <li>Serializes and parses composite lexicographical PK cursors.</li>
 * </ul>
 */
public final class CopyMaskPreflightPlanner {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final TypeReference<List<String>> LIST_STRING_TYPE = new TypeReference<>() {};

    public enum ResumeAction {
        FRESH_COPY,
        SKIP_COMPLETED,
        RESUME_CURSOR
    }

    public record ResumePlan(
            ResumeAction action,
            List<Object> pkCursor,
            long priorRowsCopied,
            String priorWatermark
    ) {}

    private CopyMaskPreflightPlanner() {}

    /**
     * In {@code FK_COHERENT} mode, parent key tracking MAY ONLY be skipped when no subsetting,
     * row limits, {@code WHERE} clauses, or incremental watermarks apply to any parent table in
     * {@code scopedTables}.
     */
    public static boolean requiresParentKeyTracking(
            List<TableDef> scopedTables,
            CopyMaskOptions opts,
            boolean hasSubset,
            boolean hasWhereLookup,
            boolean hasLimitLookup
    ) {
        if (opts.fkMode() != MaskingConfig.FkHandlingMode.FK_COHERENT) {
            return false;
        }
        if (hasSubset) {
            return false; // Exact PK sets already resolved by RelationalSubsetResolver
        }
        if (opts.defaultMaxRowsPerTable() > 0 || hasWhereLookup || hasLimitLookup) {
            return true;
        }
        if (opts.incrementalColumn() != null && !opts.incrementalColumn().isBlank()) {
            return true;
        }
        if (opts.tableWatermarks() != null && !opts.tableWatermarks().isEmpty()) {
            return true;
        }
        // Even if defaultMaxRowsPerTable == 0, check per-table limits or where clauses
        for (Integer lim : opts.tableRowLimits().values()) {
            if (lim != null && lim > 0) return true;
        }
        for (String w : opts.tableWhereClauses().values()) {
            if (w != null && !w.isBlank()) return true;
        }
        return false;
    }

    public static ResumePlan planResumeForTable(
            CopyMaskCheckpointStore store,
            String resumeRunId,
            TableDef table,
            boolean recreateNoPk
    ) {
        if (store == null || resumeRunId == null || resumeRunId.isBlank()) {
            return new ResumePlan(ResumeAction.FRESH_COPY, List.of(), 0L, null);
        }
        Optional<CopyMaskCheckpointStore.TableCheckpoint> cpOpt = store.load(resumeRunId, table.id().qualifiedName());
        if (cpOpt.isEmpty()) {
            return new ResumePlan(ResumeAction.FRESH_COPY, List.of(), 0L, null);
        }
        CopyMaskCheckpointStore.TableCheckpoint cp = cpOpt.get();
        String currentFp = CopyMaskCheckpointStore.computeSchemaFingerprint(table);
        if (cp.schemaFingerprint() != null && !cp.schemaFingerprint().equals(currentFp)) {
            throw new IllegalStateException("Schema fingerprint mismatch on --resume for table "
                    + table.id().qualifiedName() + " (expected " + cp.schemaFingerprint()
                    + ", current " + currentFp + ").");
        }
        if (cp.tableStatus() == CopyMaskCheckpointStore.TableStatus.COMPLETED) {
            return new ResumePlan(ResumeAction.SKIP_COMPLETED, List.of(), cp.rowsCopied(), cp.lastWatermark());
        }
        if (cp.tableStatus() == CopyMaskCheckpointStore.TableStatus.IN_PROGRESS) {
            if (table.primaryKeyColumns().isEmpty()) {
                if (recreateNoPk) {
                    return new ResumePlan(ResumeAction.FRESH_COPY, List.of(), 0L, null);
                }
                throw new IllegalStateException("Cannot --resume IN_PROGRESS table without PRIMARY KEY: "
                        + table.id().qualifiedName() + " (pass --resume-recreate-no-pk to re-copy from scratch).");
            }
            if (cp.lastPkCursor() == null || cp.lastPkCursor().isBlank()) {
                return new ResumePlan(ResumeAction.FRESH_COPY, List.of(), 0L, null);
            }
            List<ColumnDef> pkDefs = SubsetSqlSupport.resolveColumnDefs(table, table.primaryKeyColumns());
            List<Object> cursor = decodePkCursorJson(pkDefs, cp.lastPkCursor());
            return new ResumePlan(ResumeAction.RESUME_CURSOR, cursor, cp.rowsCopied(), cp.lastWatermark());
        }
        return new ResumePlan(ResumeAction.FRESH_COPY, List.of(), 0L, null);
    }

    public static String encodePkCursorJson(List<Object> pkValues) {
        if (pkValues == null || pkValues.isEmpty()) {
            return null;
        }
        List<String> encoded = new ArrayList<>(pkValues.size());
        for (Object v : pkValues) {
            encoded.add(WatermarkDeltaPlanner.formatWatermarkValue(v));
        }
        return MAPPER.writeValueAsString(encoded);
    }

    public static List<Object> decodePkCursorJson(List<ColumnDef> pkDefs, String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        List<String> rawList = MAPPER.readValue(json, LIST_STRING_TYPE);
        if (rawList.size() != pkDefs.size()) {
            throw new IllegalStateException("Checkpoint PK cursor column count mismatch: expected "
                    + pkDefs.size() + " but found " + rawList.size());
        }
        List<Object> typed = new ArrayList<>(pkDefs.size());
        for (int i = 0; i < pkDefs.size(); i++) {
            typed.add(WatermarkDeltaPlanner.parseTypedValue(rawList.get(i), pkDefs.get(i)));
        }
        return typed;
    }

    public static String appendCursorPredicate(
            DatabaseDialect dialect,
            List<ColumnDef> pkDefs,
            String baseWhere
    ) {
        String cursorPred = SubsetSqlSupport.buildLexicographicalCursorPredicate(dialect, pkDefs);
        if (baseWhere == null || baseWhere.isBlank()) {
            return cursorPred;
        }
        return "(" + baseWhere + ") AND (" + cursorPred + ")";
    }
}
