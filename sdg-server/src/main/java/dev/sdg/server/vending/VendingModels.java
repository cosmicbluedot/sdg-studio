package dev.sdg.server.vending;

import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.exporters.BulkLoadMode;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Domain records and REST DTOs for the Phase 4 Test Data Vending API &amp; TTL-leased pool engine.
 */
public final class VendingModels {

    private VendingModels() {}

    public enum OutputFormat {
        JSON, SQL, CSV;

        public static OutputFormat parseOrDefault(String raw, OutputFormat fallback) {
            if (raw == null || raw.isBlank()) return fallback;
            return valueOf(raw.trim().toUpperCase(Locale.ROOT));
        }
    }

    public enum SeedMode {
        SEQUENTIAL, RANDOM, FIXED;

        public static SeedMode parseOrDefault(String raw, SeedMode fallback) {
            if (raw == null || raw.isBlank()) return fallback;
            return valueOf(raw.trim().toUpperCase(Locale.ROOT));
        }
    }

    public enum LeaseStatus {
        AVAILABLE,
        CHECKED_OUT,
        CONSUMED,
        EXPIRED_PENDING_ROLLBACK
    }

    public record VendingScenario(
            String scenarioId,
            String projectName,
            String slug,
            String displayName,
            String description,
            List<String> subsetTables,
            boolean includeChildren,
            int rowsPerTable,
            OutputFormat outputFormat,
            SeedMode seedMode,
            Long fixedSeed,
            long nextSeedSeq,
            int defaultTtlSeconds,
            boolean burnAfterUse,
            int poolTargetSize,
            boolean autoReplenish,
            String createdBy,
            Instant createdAt,
            Instant updatedAt
    ) {}

    public record PoolCounts(
            int available,
            int checkedOut,
            int consumed,
            int expiredPendingRollback
    ) {
        public int total() {
            return available + checkedOut + consumed + expiredPendingRollback;
        }

        public static final PoolCounts EMPTY = new PoolCounts(0, 0, 0, 0);
    }

    public record ScenarioSummary(
            VendingScenario scenario,
            PoolCounts counts
    ) {}

    public record VendPayload(
            long seed,
            long durationMs,
            boolean qualityPassed,
            Map<String, List<String>> columns,
            Map<String, List<Map<String, Object>>> tables,
            Map<String, Integer> rowCounts,
            boolean truncated
    ) {}

    /**
     * Persisted pool entry / active lease (includes serialized {@code payloadJson}).
     */
    public record StoredLease(
            String leaseId,
            String scenarioId,
            String projectName,
            LeaseStatus status,
            long seed,
            String payloadJson,
            Map<String, Integer> rowCounts,
            String holder,
            String idempotencyKey,
            String manifestRunId,
            Instant createdAt,
            Instant checkedOutAt,
            Instant expiresAt
    ) {
        public LeaseView toView(String scenarioSlug) {
            return new LeaseView(
                    leaseId, scenarioId, scenarioSlug, projectName, status, seed,
                    rowCounts, holder, manifestRunId, createdAt, checkedOutAt, expiresAt
            );
        }
    }

    /**
     * Lightweight lease metadata returned by list/status endpoints (omits full payload JSON).
     */
    public record LeaseView(
            String leaseId,
            String scenarioId,
            String scenarioSlug,
            String projectName,
            LeaseStatus status,
            long seed,
            Map<String, Integer> rowCounts,
            String holder,
            String manifestRunId,
            Instant createdAt,
            Instant checkedOutAt,
            Instant expiresAt
    ) {}

    /**
     * Strictly per-request ephemeral target DB credentials (never persisted to disk or database).
     */
    public record EphemeralJdbcTarget(
            String jdbcUrl,
            String username,
            String password,
            DialectId dialect,
            Boolean allowProdOverride,
            BulkLoadMode bulkLoadMode,
            Boolean allowLocalInfile
    ) {
        public EphemeralJdbcTarget(
                String jdbcUrl, String username, String password, DialectType dialect,
                Boolean allowProdOverride, BulkLoadMode bulkLoadMode, Boolean allowLocalInfile
        ) {
            this(jdbcUrl, username, password, dialect != null ? DialectId.from(dialect) : null,
                    allowProdOverride, bulkLoadMode, allowLocalInfile);
        }
    }

    public record VendRequest(
            Integer rowsPerTable,
            Long seed,
            List<String> subsetTables,
            Boolean includeChildTables,
            OutputFormat format
    ) {}

    public record VendResponse(
            String vendId,
            String workspace,
            long seed,
            long durationMs,
            OutputFormat format,
            boolean qualityPassed,
            boolean truncated,
            boolean replayedFromIdempotencyKey,
            Map<String, Integer> rowCounts,
            Map<String, List<String>> columns,
            Map<String, List<Map<String, Object>>> tables,
            String formattedText,
            Map<String, String> formattedFiles
    ) {}

    public record SaveScenarioRequest(
            String slug,
            String displayName,
            String description,
            List<String> subsetTables,
            Boolean includeChildren,
            Integer rowsPerTable,
            OutputFormat outputFormat,
            SeedMode seedMode,
            Long fixedSeed,
            Integer defaultTtlSeconds,
            Boolean burnAfterUse,
            Integer poolTargetSize,
            Boolean autoReplenish
    ) {}

    public record CheckoutRequest(
            String holder,
            Integer ttlSeconds,
            OutputFormat format,
            EphemeralJdbcTarget targetJdbc
    ) {}

    public record CheckoutResponse(
            LeaseView lease,
            boolean replayedFromIdempotencyKey,
            boolean servedFromPool,
            OutputFormat format,
            boolean qualityPassed,
            boolean truncated,
            Map<String, List<String>> columns,
            Map<String, List<Map<String, Object>>> tables,
            String formattedText,
            Map<String, String> formattedFiles
    ) {}

    public record RenewRequest(Integer ttlSeconds) {}

    public record ReleaseRequest(
            Boolean burn,
            Boolean skipRollback,
            EphemeralJdbcTarget targetJdbc
    ) {}

    public record ReleaseResponse(
            LeaseView lease,
            long rolledBackRows,
            String message
    ) {}

    public record RefillRequest(Integer count) {}

    public record RefillResponse(
            String scenarioSlug,
            int added,
            PoolCounts counts
    ) {}
}
