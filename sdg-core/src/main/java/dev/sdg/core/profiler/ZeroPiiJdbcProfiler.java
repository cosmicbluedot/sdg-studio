package dev.sdg.core.profiler;

import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.profiler.StatisticalProfile.*;
import dev.sdg.core.schema.*;
import dev.sdg.core.stats.DifferentialPrivacy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.*;

/**
 * Enterprise zero-PII JDBC profiler that computes bounded-sample statistical summaries and
 * pure-aggregate parent-child cardinality histograms without persisting or returning raw rows.
 * <p>
 * Safe across all supported SQL dialects (PostgreSQL, MySQL, SQL Server, Oracle, DB2 z/OS,
 * DB2 LUW, and H2/Generic): uses {@link Statement#setMaxRows(int)} + {@link Statement#setFetchSize(int)}
 * and best-effort read-only connections.
 */
public final class ZeroPiiJdbcProfiler {

    private static final Logger log = LoggerFactory.getLogger(ZeroPiiJdbcProfiler.class);

    public StatisticalProfile profileSchema(
            Connection connection,
            SchemaModel schema,
            PrivacySettings privacy
    ) throws SQLException {
        Objects.requireNonNull(connection, "connection must not be null");
        Objects.requireNonNull(schema, "schema must not be null");
        PrivacySettings effectivePrivacy = privacy == null ? PrivacySettings.defaults() : privacy;
        DatabaseDialect dialect = DialectRegistry.get(schema.dialect());

        boolean priorReadOnly = false;
        boolean changedReadOnly = false;
        try {
            priorReadOnly = connection.isReadOnly();
            if (!priorReadOnly) {
                connection.setReadOnly(true);
                changedReadOnly = true;
            }
        } catch (SQLException | UnsupportedOperationException ignored) {
            // Some drivers disallow setReadOnly mid-session; queries below are strictly SELECT
        }

        List<TableStatProfile> tables = new ArrayList<>();
        List<PiiFinding> allFindings = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        int totalSuppressed = 0;

        try {
            for (TableDef table : schema.allTables()) {
                String fqTable = dialect.formatTableName(table.id());
                long totalRows;
                try {
                    totalRows = queryLong(connection, "SELECT COUNT(*) FROM " + fqTable);
                } catch (SQLException e) {
                    log.debug("Skipping table {} during zero-PII profile: {}", table.id(), e.getMessage());
                    notes.add("Skipped table " + table.id().qualifiedName() + ": " + e.getMessage());
                    continue;
                }

                StatisticalAccumulator acc = new StatisticalAccumulator(table, effectivePrivacy);
                acc.setExactTotalRowCount(totalRows);
                List<ColumnDef> tracked = acc.trackedColumns();

                if (totalRows > 0 && !tracked.isEmpty()) {
                    StringBuilder colSql = new StringBuilder();
                    for (int i = 0; i < tracked.size(); i++) {
                        if (i > 0) colSql.append(", ");
                        colSql.append(dialect.quoteIdentifier(tracked.get(i).name()));
                    }
                    String sql = "SELECT " + colSql + " FROM " + fqTable;
                    int maxRows = effectivePrivacy.maxSampleRowsPerTable();
                    try (Statement st = connection.createStatement()) {
                        st.setMaxRows(maxRows);
                        try {
                            st.setFetchSize(Math.min(500, maxRows));
                        } catch (SQLException ignored) {
                            log.debug("JDBC driver ignored fetchSize hint for {}: {}", table.id(), ignored.getMessage());
                        }
                        try (ResultSet rs = st.executeQuery(sql)) {
                            Object[] rowBuf = new Object[tracked.size()];
                            while (rs.next()) {
                                for (int i = 0; i < tracked.size(); i++) {
                                    rowBuf[i] = readColumnSafe(rs, i + 1, tracked.get(i));
                                }
                                acc.addRow(rowBuf);
                            }
                        }
                    } catch (SQLException e) {
                        log.debug("Bounded scan failed for {}: {}", table.id(), e.getMessage());
                        notes.add("Bounded scan failed for " + table.id().qualifiedName() + ": " + e.getMessage());
                    }
                }

                List<CardinalityEstimate> cardinalities = totalRows > 0
                        ? profileCardinalities(connection, dialect, table, effectivePrivacy)
                        : List.of();

                StatisticalAccumulator.FinishedTable done = acc.finish(cardinalities);
                tables.add(done.profile());
                allFindings.addAll(done.piiFindings());
                totalSuppressed += done.suppressedHistograms();
            }
        } finally {
            if (changedReadOnly) {
                try { connection.setReadOnly(priorReadOnly); } catch (SQLException ignored) {}
            }
        }

        if (effectivePrivacy.differentialPrivacyEnabled()) {
            notes.add(String.format(Locale.ROOT,
                    "Differential privacy enabled (ε=%.2f, k=%d): counts and disjoint histogram bins use Laplace(1/ε) noise; quantiles use bounded domain-scaled perturbation with PAVA isotonic monotonicity.",
                    effectivePrivacy.effectiveEpsilon(), effectivePrivacy.kAnonymityThreshold()));
        } else {
            notes.add("k-anonymity threshold k=" + effectivePrivacy.kAnonymityThreshold()
                    + " applied; rare categories were suppressed.");
        }
        if (totalSuppressed > 0) {
            notes.add("Suppressed raw category histograms on " + totalSuppressed + " detected PII column(s).");
        }

        return new StatisticalProfile(
                StatisticalProfile.CURRENT_SCHEMA_VERSION,
                Instant.now().toString(),
                "JDBC",
                schema.dialect().name(),
                effectivePrivacy,
                tables,
                allFindings,
                notes
        );
    }

    private List<CardinalityEstimate> profileCardinalities(
            Connection connection,
            DatabaseDialect dialect,
            TableDef child,
            PrivacySettings privacy
    ) {
        if (child.foreignKeys().isEmpty()) return List.of();
        List<CardinalityEstimate> out = new ArrayList<>();
        String fqChild = dialect.formatTableName(child.id());
        SplittableRandom rng = new SplittableRandom(privacy.seed() ^ (child.id().qualifiedName().hashCode() * 31L));

        for (ForeignKeyDef fk : child.foreignKeys()) {
            if (fk.isSelfReference()) continue;
            StringBuilder fkCols = new StringBuilder();
            StringBuilder whereNotNull = new StringBuilder();
            for (int i = 0; i < fk.sourceColumns().size(); i++) {
                String q = dialect.quoteIdentifier(fk.sourceColumns().get(i));
                if (i > 0) {
                    fkCols.append(", ");
                    whereNotNull.append(" AND ");
                }
                fkCols.append(q);
                whereNotNull.append(q).append(" IS NOT NULL");
            }
            // Pure aggregate histogram of child counts per parent (no raw keys leave DB)
            String sql = "SELECT cnt, COUNT(*) FROM (SELECT " + fkCols + ", COUNT(*) AS cnt FROM "
                    + fqChild + " WHERE " + whereNotNull + " GROUP BY " + fkCols + ") sdg_card GROUP BY cnt";

            TreeMap<Integer, Long> hist = new TreeMap<>();
            try (Statement st = connection.createStatement(); ResultSet rs = st.executeQuery(sql)) {
                while (rs.next()) {
                    int cnt = rs.getInt(1);
                    long parents = rs.getLong(2);
                    if (cnt >= 0 && parents > 0) {
                        hist.merge(cnt, parents, Long::sum);
                    }
                }
            } catch (SQLException e) {
                log.debug("Cardinality profile skipped for {} -> {}: {}", child.id(), fk.targetTable(), e.getMessage());
                continue;
            }
            if (hist.isEmpty()) continue;

            long totalParents = 0L;
            double sum = 0.0;
            for (Map.Entry<Integer, Long> e : hist.entrySet()) {
                totalParents += e.getValue();
                sum += (double) e.getKey() * e.getValue();
            }
            if (totalParents == 0) continue;
            double mean = sum / totalParents;
            double sumSqDiff = 0.0;
            for (Map.Entry<Integer, Long> e : hist.entrySet()) {
                double diff = e.getKey() - mean;
                sumSqDiff += diff * diff * e.getValue();
            }
            double variance = sumSqDiff / totalParents;
            int min = hist.firstKey();
            int max = hist.lastKey();

            String recDist = "UNIFORM";
            Double dispersion = null;
            if (max > min && mean >= 0.2) {
                if (variance > mean * 1.35) {
                    recDist = "NEGATIVE_BINOMIAL";
                    dispersion = Math.round(Math.clamp((mean * mean) / (variance - mean), 0.1, 200.0) * 100.0) / 100.0;
                } else {
                    recDist = "POISSON";
                }
            }

            long releasedParents = privacy.differentialPrivacyEnabled()
                    ? Math.max(0L, Math.round(totalParents + DifferentialPrivacy.laplaceNoise(1.0, privacy.effectiveEpsilon(), rng)))
                    : totalParents;

            out.add(new CardinalityEstimate(
                    fk.targetTable().qualifiedName(),
                    fk.sourceColumns(),
                    min, max,
                    Math.round(mean * 100.0) / 100.0,
                    Math.round(variance * 100.0) / 100.0,
                    recDist,
                    dispersion,
                    releasedParents
            ));
        }
        return out;
    }

    private static Object readColumnSafe(ResultSet rs, int index, ColumnDef col) throws SQLException {
        return switch (col.logicalType()) {
            case DATE -> {
                java.sql.Date d = rs.getDate(index);
                yield d != null ? d.toLocalDate() : null;
            }
            case TIMESTAMP -> {
                java.sql.Timestamp ts = rs.getTimestamp(index);
                yield ts != null ? ts.toLocalDateTime() : null;
            }
            case STRING, CHAR, CLOB, UUID, JSON, XML -> rs.getString(index);
            default -> rs.getObject(index);
        };
    }

    private static long queryLong(Connection connection, String sql) throws SQLException {
        try (Statement st = connection.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getLong(1) : 0L;
        }
    }
}
