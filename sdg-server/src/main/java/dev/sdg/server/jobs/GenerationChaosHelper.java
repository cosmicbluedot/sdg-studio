package dev.sdg.server.jobs;

import dev.sdg.core.config.ChaosConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.exporters.ExportFormat;
import dev.sdg.exporters.JdbcChaosGuard;
import dev.sdg.server.ApiDtos;

import java.util.List;

/**
 * Helper validating run-scoped {@link ChaosConfig} overrides and enforcing {@link JdbcChaosGuard}
 * for {@link GenerationOrchestrator} while keeping the orchestrator well below the LOC ceiling.
 */
final class GenerationChaosHelper {

    private GenerationChaosHelper() {}

    static void validateChaosRequest(ApiDtos.GenerateRequest req) {
        if (req == null || req.chaosConfig() == null) {
            return;
        }
        ChaosConfig chaos = req.chaosConfig();
        if (!Double.isFinite(chaos.getRate()) || chaos.getRate() < 0.0 || chaos.getRate() > 0.5) {
            throw new IllegalArgumentException("chaosConfig.rate must be between 0.0 and 0.5");
        }
        if (chaos.getMaxInjections() != null && chaos.getMaxInjections() < 1) {
            throw new IllegalArgumentException("chaosConfig.maxInjections must be >= 1");
        }
        boolean hasJdbc = (req.formats() != null && req.formats().contains(ExportFormat.JDBC))
                || (req.jdbcTargets() != null && !req.jdbcTargets().isEmpty());
        JdbcChaosGuard.assertSafeForJdbc(chaos, hasJdbc);
    }

    static void assertSafeForJdbc(ProjectConfig cfg, List<ExportFormat> formats) {
        boolean hasJdbc = formats != null && formats.contains(ExportFormat.JDBC);
        JdbcChaosGuard.assertSafeForJdbc(cfg != null ? cfg.getChaos() : null, hasJdbc);
    }

    static ChaosConfig resolveChaos(ProjectConfig cfg) {
        return cfg != null ? cfg.getChaos() : null;
    }
}
