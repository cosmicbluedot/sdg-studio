package dev.sdg.core.profiler;

import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.profiler.StatisticalProfile.JoinSketchEstimate;
import dev.sdg.core.profiler.StatisticalProfile.PrivacySettings;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.stats.DiscreteGaussianSampler.EntropySource;
import dev.sdg.core.stats.ZcdpBudgetLedger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Pure-aggregate cross-table join-sketch profiler computing distinct key cardinalities,
 * null FK counts, matched child ratios, and fanout quantiles without exporting raw keys.
 */
final class JoinSketchProfiler {

    private static final Logger log = LoggerFactory.getLogger(JoinSketchProfiler.class);

    private JoinSketchProfiler() {}

    static List<JoinSketchEstimate> profileJoinSketches(
            Connection connection,
            DatabaseDialect dialect,
            TableDef child,
            long totalChildRows,
            PrivacySettings privacy,
            ZcdpBudgetLedger ledger,
            double joinSketchRho,
            int nonSelfFkCount,
            Map<ForeignKeyDef, TreeMap<Integer, Long>> fanoutHistogramsByFk,
            EntropySource entropy
    ) {
        if (child.foreignKeys().isEmpty() || nonSelfFkCount <= 0) {
            return List.of();
        }
        List<JoinSketchEstimate> out = new ArrayList<>();
        String fqChild = dialect.formatTableName(child.id());
        boolean dp = privacy.differentialPrivacyEnabled();
        double perFkRho = dp ? joinSketchRho / Math.max(1, nonSelfFkCount) : 0.0;

        for (ForeignKeyDef fk : child.foreignKeys()) {
            if (fk.isSelfReference()) {
                continue;
            }
            String fqParent = dialect.formatTableName(fk.targetTable());
            List<String> srcCols = fk.sourceColumns();
            List<String> tgtCols = fk.targetColumns();

            StringBuilder fkCols = new StringBuilder();
            StringBuilder fkNotNull = new StringBuilder();
            StringBuilder fkAnyNull = new StringBuilder();
            StringBuilder pkCols = new StringBuilder();
            StringBuilder pkNotNull = new StringBuilder();
            StringBuilder joinPred = new StringBuilder();
            for (int i = 0; i < srcCols.size(); i++) {
                String qSrc = dialect.quoteIdentifier(srcCols.get(i));
                String qTgt = dialect.quoteIdentifier(tgtCols.get(i));
                if (i > 0) {
                    fkCols.append(", ");
                    fkNotNull.append(" AND ");
                    fkAnyNull.append(" OR ");
                    pkCols.append(", ");
                    pkNotNull.append(" AND ");
                    joinPred.append(" AND ");
                }
                fkCols.append(qSrc);
                fkNotNull.append(qSrc).append(" IS NOT NULL");
                fkAnyNull.append(qSrc).append(" IS NULL");
                pkCols.append(qTgt);
                pkNotNull.append(qTgt).append(" IS NOT NULL");
                joinPred.append("c.").append(qSrc).append(" = p.").append(qTgt);
            }

            long rawDistinctChildFk;
            long rawNullFk;
            try {
                rawDistinctChildFk = queryLong(connection,
                        "SELECT COUNT(*) FROM (SELECT DISTINCT " + fkCols + " FROM " + fqChild
                                + " WHERE " + fkNotNull + ") sdg_jfk");
                rawNullFk = queryLong(connection,
                        "SELECT COUNT(*) FROM " + fqChild + " WHERE " + fkAnyNull);
            } catch (SQLException e) {
                log.debug("Join-sketch child query skipped for {} -> {}: {}", child.id(), fk.targetTable(), e.getMessage());
                continue;
            }

            long rawDistinctParentPk = 0L;
            long rawMatchedChildRows = 0L;
            try {
                rawDistinctParentPk = queryLong(connection,
                        "SELECT COUNT(*) FROM (SELECT DISTINCT " + pkCols + " FROM " + fqParent
                                + " WHERE " + pkNotNull + ") sdg_jpk");
                StringBuilder qualifiedNotNull = new StringBuilder();
                for (int i = 0; i < srcCols.size(); i++) {
                    if (i > 0) qualifiedNotNull.append(" AND ");
                    qualifiedNotNull.append("c.").append(dialect.quoteIdentifier(srcCols.get(i))).append(" IS NOT NULL");
                }
                rawMatchedChildRows = queryLong(connection,
                        "SELECT COUNT(*) FROM " + fqChild + " c WHERE " + qualifiedNotNull
                                + " AND EXISTS (SELECT 1 FROM " + fqParent + " p WHERE " + joinPred + ")");
            } catch (SQLException e) {
                log.debug("Join-sketch parent query fallback for {} -> {}: {}", child.id(), fk.targetTable(), e.getMessage());
            }

            TreeMap<Integer, Long> hist = fanoutHistogramsByFk != null ? fanoutHistogramsByFk.get(fk) : null;
            long totalParents = 0L;
            if (hist != null) {
                for (long p : hist.values()) {
                    totalParents += p;
                }
            }

            long releasedChildFk;
            long releasedParentPk;
            long releasedNullFk;
            double releasedRatio;
            double fanoutP50 = 0.0;
            double fanoutP95 = 0.0;
            double fanoutMax = 0.0;

            double rawRatio = totalChildRows > 0 ? (double) rawMatchedChildRows / totalChildRows : 0.0;
            if (dp) {
                String fkLabel = child.id().qualifiedName() + ".join." + fk.targetTable().qualifiedName();
                releasedChildFk = PrivacyReleaseSupport.noisedCount(
                        rawDistinctChildFk, ledger, perFkRho * 0.15, fkLabel + ".childFk", entropy);
                releasedParentPk = PrivacyReleaseSupport.noisedCount(
                        rawDistinctParentPk, ledger, perFkRho * 0.15, fkLabel + ".parentPk", entropy);
                releasedNullFk = PrivacyReleaseSupport.noisedCount(
                        rawNullFk, ledger, perFkRho * 0.15, fkLabel + ".nullFk", entropy);
                releasedRatio = PrivacyReleaseSupport.releaseRate(
                        rawRatio, Math.max(1L, totalChildRows), true, ledger,
                        perFkRho * 0.15, fkLabel + ".matchRatio", entropy);

                if (hist != null && !hist.isEmpty() && totalParents > 0L) {
                    double[] expanded = ZeroPiiJdbcProfiler.expandSortedHistogram(hist, totalParents);
                    double[] qFanout = PrivacyReleaseSupport.privatizeQuantiles(
                            expanded, new double[]{0.50, 0.95, 1.0}, true,
                            privacy.kAnonymityThreshold(), ledger, perFkRho * 0.40, fkLabel + ".fanout", entropy);
                    fanoutP50 = PrivacyReleaseSupport.round2(Math.max(0.0, qFanout[0]));
                    fanoutP95 = PrivacyReleaseSupport.round2(Math.max(fanoutP50, qFanout[1]));
                    fanoutMax = PrivacyReleaseSupport.round2(Math.max(fanoutP95, qFanout[2]));
                }
            } else {
                releasedChildFk = rawDistinctChildFk;
                releasedParentPk = rawDistinctParentPk;
                releasedNullFk = rawNullFk;
                releasedRatio = PrivacyReleaseSupport.round4(Math.clamp(rawRatio, 0.0, 1.0));
                if (hist != null && !hist.isEmpty() && totalParents > 0L) {
                    fanoutP50 = PrivacyReleaseSupport.round2(percentileFromHistogram(hist, totalParents, 0.50));
                    fanoutP95 = PrivacyReleaseSupport.round2(percentileFromHistogram(hist, totalParents, 0.95));
                    fanoutMax = PrivacyReleaseSupport.round2(hist.lastKey());
                }
            }

            out.add(new JoinSketchEstimate(
                    fk.targetTable().qualifiedName(),
                    srcCols,
                    releasedChildFk,
                    releasedParentPk,
                    releasedNullFk,
                    releasedRatio,
                    fanoutP50,
                    fanoutP95,
                    fanoutMax
            ));
        }
        return List.copyOf(out);
    }

    private static double percentileFromHistogram(TreeMap<Integer, Long> hist, long total, double p) {
        if (hist.isEmpty() || total <= 0L) {
            return 0.0;
        }
        double target = Math.clamp(p, 0.0, 1.0) * total;
        long cum = 0L;
        for (Map.Entry<Integer, Long> e : hist.entrySet()) {
            cum += e.getValue();
            if (cum >= target) {
                return e.getKey();
            }
        }
        return hist.lastKey();
    }

    private static long queryLong(Connection connection, String sql) throws SQLException {
        try (Statement st = connection.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getLong(1) : 0L;
        }
    }
}
