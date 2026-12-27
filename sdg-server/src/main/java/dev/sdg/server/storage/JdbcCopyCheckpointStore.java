package dev.sdg.server.storage;

import dev.sdg.exporters.copymask.CopyMaskCheckpointStore;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * JDBC implementation of {@link CopyMaskCheckpointStore} backed by {@code sdg_copy_checkpoints}.
 * Portable across PostgreSQL, MySQL 8+, SQL Server, DB2, Oracle, and H2.
 */
public class JdbcCopyCheckpointStore implements CopyMaskCheckpointStore {

    private final JdbcClient jdbc;
    private final boolean useAnsiFetch;

    public JdbcCopyCheckpointStore(JdbcClient jdbc) {
        this(jdbc, false);
    }

    public JdbcCopyCheckpointStore(JdbcClient jdbc, boolean useAnsiFetch) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc must not be null");
        this.useAnsiFetch = useAnsiFetch;
    }

    @Override
    public void save(TableCheckpoint cp) {
        long updatedMs = (cp.updatedAt() != null ? cp.updatedAt() : Instant.now()).toEpochMilli();
        String status = cp.tableStatus() != null ? cp.tableStatus().name() : TableStatus.PENDING.name();
        int updated = jdbc.sql("""
                UPDATE sdg_copy_checkpoints
                SET table_status = :status,
                    last_pk_cursor = :lastPkCursor,
                    last_watermark = :lastWatermark,
                    rows_copied = :rowsCopied,
                    schema_fingerprint = :schemaFingerprint,
                    updated_at = :updatedAt
                WHERE run_id = :runId AND table_name = :tableName
                """)
                .param("status", status)
                .param("lastPkCursor", cp.lastPkCursor())
                .param("lastWatermark", cp.lastWatermark())
                .param("rowsCopied", cp.rowsCopied())
                .param("schemaFingerprint", cp.schemaFingerprint())
                .param("updatedAt", updatedMs)
                .param("runId", cp.runId())
                .param("tableName", cp.tableName())
                .update();
        if (updated == 0) {
            jdbc.sql("""
                    INSERT INTO sdg_copy_checkpoints
                      (run_id, table_name, table_status, last_pk_cursor, last_watermark,
                       rows_copied, schema_fingerprint, updated_at)
                    VALUES
                      (:runId, :tableName, :status, :lastPkCursor, :lastWatermark,
                       :rowsCopied, :schemaFingerprint, :updatedAt)
                    """)
                    .param("runId", cp.runId())
                    .param("tableName", cp.tableName())
                    .param("status", status)
                    .param("lastPkCursor", cp.lastPkCursor())
                    .param("lastWatermark", cp.lastWatermark())
                    .param("rowsCopied", cp.rowsCopied())
                    .param("schemaFingerprint", cp.schemaFingerprint())
                    .param("updatedAt", updatedMs)
                    .update();
        }
    }

    @Override
    public Optional<TableCheckpoint> load(String runId, String tableName) {
        return jdbc.sql("""
                SELECT run_id, table_name, table_status, last_pk_cursor, last_watermark,
                       rows_copied, schema_fingerprint, updated_at
                FROM sdg_copy_checkpoints
                WHERE run_id = :runId AND table_name = :tableName
                """)
                .param("runId", runId)
                .param("tableName", tableName)
                .query((rs, _) -> mapRow(rs))
                .optional();
    }

    @Override
    public List<TableCheckpoint> loadAll(String runId) {
        return jdbc.sql("""
                SELECT run_id, table_name, table_status, last_pk_cursor, last_watermark,
                       rows_copied, schema_fingerprint, updated_at
                FROM sdg_copy_checkpoints
                WHERE run_id = :runId
                ORDER BY table_name ASC
                """)
                .param("runId", runId)
                .query((rs, _) -> mapRow(rs))
                .list();
    }

    @Override
    public Optional<TableCheckpoint> findLatestCompleted(String tableName) {
        String sql = """
                SELECT run_id, table_name, table_status, last_pk_cursor, last_watermark,
                       rows_copied, schema_fingerprint, updated_at
                FROM sdg_copy_checkpoints
                WHERE table_name = :tableName AND table_status = 'COMPLETED'
                ORDER BY updated_at DESC
                """ + PageResponse.sqlLimitOffsetClause(useAnsiFetch);
        return jdbc.sql(sql)
                .param("tableName", tableName)
                .param("limit", 1)
                .param("offset", 0)
                .query((rs, _) -> mapRow(rs))
                .optional();
    }

    private static TableCheckpoint mapRow(ResultSet rs) throws SQLException {
        return new TableCheckpoint(
                rs.getString("run_id"),
                rs.getString("table_name"),
                TableStatus.valueOf(rs.getString("table_status")),
                rs.getString("last_pk_cursor"),
                rs.getString("last_watermark"),
                rs.getLong("rows_copied"),
                rs.getString("schema_fingerprint"),
                Instant.ofEpochMilli(rs.getLong("updated_at"))
        );
    }
}
