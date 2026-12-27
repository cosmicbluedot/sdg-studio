package dev.sdg.cli;

import dev.sdg.cli.cmd.McpModels;
import dev.sdg.core.compiler.RuleNlCompiler;
import dev.sdg.core.config.*;
import dev.sdg.core.dialect.DialectCapabilities;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.packs.*;
import dev.sdg.core.profiler.StatisticalProfile;
import dev.sdg.core.schema.ColumnTypeSpec;
import dev.sdg.core.schema.SchemaDiff;
import dev.sdg.core.schema.SchemaDriftAnalyzer;
import dev.sdg.core.schema.SchemaDriftHealer;
import dev.sdg.core.schema.TableId;
import dev.sdg.core.stats.KllSketch;
import dev.sdg.core.stats.StatisticalFidelityMonitor;
import dev.sdg.core.vending.LocalSliceVendor;
import dev.sdg.exporters.JdbcCopyAndMaskRunner;
import dev.sdg.exporters.LocalSliceFormatter;
import dev.sdg.exporters.RelationalSubsetResolver;
import dev.sdg.exporters.copymask.CopyMaskCheckpointStore;
import dev.sdg.exporters.copymask.FileCheckpointStore;
import dev.sdg.exporters.delta.DeltaActionModels;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.InputStream;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Ensures every Jackson-serialized configuration POJO (including nested static classes) stays
 * registered in GraalVM native-image {@code reflect-config.json} so native CLI builds never fail
 * at runtime when deserializing {@code sdg-project.yaml}.
 */
class NativeReflectConfigCoverageTest {

    @Test
    void everyConfigModelAndNestedClassIsRegisteredAndLoadable() throws Exception {
        Set<String> registered = new HashSet<>();
        try (InputStream in = getClass().getResourceAsStream(
                "/META-INF/native-image/dev.sdg/sdg-models/reflect-config.json")) {
            assertThat(in).as("reflect-config.json must be on sdg-cli classpath").isNotNull();
            JsonNode arr = JsonMapper.builder().build().readTree(in);
            assertThat(arr.isArray()).isTrue();
            for (JsonNode entry : arr) {
                String name = entry.get("name").asString();
                registered.add(name);
                // Verify zero typos or stale class names in reflect-config.json
                Class.forName(name, false, getClass().getClassLoader());
            }
        }

        List<Class<?>> roots = List.of(
                ProjectConfig.class,
                TableConfig.class,
                ColumnRuleConfig.class,
                DataSourceConfig.class,
                MaskingConfig.class,
                FpeColumnConfig.class,
                SubsetConfig.class,
                BusinessInvariantConfig.class,
                LifecycleChainConfig.class,
                StateMachineConfig.class,
                ParentCardinalityRuleConfig.class,
                SiblingSplitConfig.class,
                ExclusiveGroupConfig.class,
                LogicalUniqueKeyConfig.class,
                RowInvariantConfig.class,
                SelfRefHierarchyConfig.class,
                ScopedForeignKeyConfig.class,
                NonOverlappingRangeConfig.class,
                LinkedColumnsConfig.class,
                NullGroupConfig.class,
                TimeSeriesDriftConfig.class,
                CategoricalDependencyConfig.class,
                SeasonalPatternConfig.class,
                HolidayCalendarConfig.class,
                ChaosConfig.class,
                LedgerAccumulatorConfig.class,
                DagEdgeConfig.class,
                DomainPack.class,
                DomainPackId.class,
                RuleNlCompiler.class,
                LocalSliceVendor.class,
                LocalSliceFormatter.class,
                SchemaDriftHealer.class,
                SchemaDriftAnalyzer.class,
                SchemaDiff.class,
                TableId.class,
                McpModels.class,
                CopyMaskCheckpointStore.class,
                FileCheckpointStore.class,
                RelationalSubsetResolver.SubsetEstimate.class,
                JdbcCopyAndMaskRunner.CopyMaskSummary.class,
                TargetProjectionConfig.class,
                DialectId.class,
                DialectCapabilities.class,
                ColumnTypeSpec.class,
                StatisticalProfile.class,
                StatisticalFidelityMonitor.FidelitySummary.class,
                StatisticalFidelityMonitor.SlicedWassersteinFidelity.class,
                KllSketch.class,
                DeltaActionModels.class,
                DialectIdConverter.class
        );

        List<String> missing = new ArrayList<>();
        for (Class<?> root : roots) {
            if (!registered.contains(root.getName())) {
                missing.add(root.getName());
            }
            for (Class<?> nested : root.getDeclaredClasses()) {
                if (Modifier.isPublic(nested.getModifiers()) && !registered.contains(nested.getName())) {
                    missing.add(nested.getName());
                }
            }
        }
        assertThat(missing)
                .as("Missing public config model class(es) in GraalVM reflect-config.json")
                .isEmpty();
        assertThat(registered)
                .as("KllSketch$Snapshot private Jackson serialization record must be registered in reflect-config.json")
                .contains("dev.sdg.core.stats.KllSketch$Snapshot");
    }
}
