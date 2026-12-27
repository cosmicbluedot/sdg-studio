package dev.sdg.exporters.copymask;

import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.TableDef;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

/**
 * Persistent checkpoint ledger for resumable and incremental Copy-and-Mask executions.
 */
public interface CopyMaskCheckpointStore {

    enum TableStatus {
        PENDING,
        IN_PROGRESS,
        COMPLETED
    }

    record TableCheckpoint(
            String runId,
            String tableName,
            TableStatus tableStatus,
            String lastPkCursor,
            String lastWatermark,
            long rowsCopied,
            String schemaFingerprint,
            Instant updatedAt
    ) {}

    void save(TableCheckpoint checkpoint);

    Optional<TableCheckpoint> load(String runId, String tableName);

    List<TableCheckpoint> loadAll(String runId);

    /**
     * Resolves the most recent {@link TableStatus#COMPLETED} checkpoint for {@code tableName}
     * (never returning {@link TableStatus#IN_PROGRESS} or {@link TableStatus#PENDING} entries).
     */
    Optional<TableCheckpoint> findLatestCompleted(String tableName);

    /**
     * Computes a deterministic SHA-256 fingerprint of a table's columns, types, nullability,
     * and primary key definition so incompatible schema drift is detected before {@code --resume}.
     */
    static String computeSchemaFingerprint(TableDef table) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(table.id().qualifiedName().getBytes(StandardCharsets.UTF_8));
            md.update((byte) '|');
            for (ColumnDef col : table.columns()) {
                md.update(col.name().getBytes(StandardCharsets.UTF_8));
                md.update((byte) ':');
                md.update((col.logicalType() != null ? col.logicalType().name() : "STRING").getBytes(StandardCharsets.UTF_8));
                md.update((byte) ':');
                md.update((byte) (col.nullable() ? '1' : '0'));
                md.update((byte) ';');
            }
            md.update((byte) '|');
            for (String pk : table.primaryKeyColumns()) {
                md.update(pk.getBytes(StandardCharsets.UTF_8));
                md.update((byte) ',');
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
