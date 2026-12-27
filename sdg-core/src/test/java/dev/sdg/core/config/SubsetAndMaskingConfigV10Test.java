package dev.sdg.core.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class SubsetAndMaskingConfigV10Test {

    @Test
    void subsetAndMaskingExecutionConfigsProvideSafeDefaultsAndYamlRoundTrip(@TempDir Path tempDir) throws Exception {
        SubsetConfig sub = new SubsetConfig();
        assertThat(sub.getExecutionMode()).isEqualTo(SubsetConfig.SubsetExecutionMode.AUTO);
        assertThat(sub.effectiveSpillThresholdKeys()).isEqualTo(250_000);
        assertThat(sub.isUseCatalogRowEstimates()).isTrue();

        sub.setExecutionMode(SubsetConfig.SubsetExecutionMode.OUT_OF_CORE);
        sub.setSpillThresholdKeys(50_000);
        sub.setUseCatalogRowEstimates(false);
        assertThat(sub.getExecutionMode()).isEqualTo(SubsetConfig.SubsetExecutionMode.OUT_OF_CORE);
        assertThat(sub.effectiveSpillThresholdKeys()).isEqualTo(50_000);
        assertThat(sub.isUseCatalogRowEstimates()).isFalse();

        sub.setExecutionMode(null);
        sub.setSpillThresholdKeys(0);
        sub.setUseCatalogRowEstimates(null);
        assertThat(sub.getExecutionMode()).isEqualTo(SubsetConfig.SubsetExecutionMode.AUTO);
        assertThat(sub.effectiveSpillThresholdKeys()).isEqualTo(250_000);
        assertThat(sub.isUseCatalogRowEstimates()).isTrue();

        MaskingConfig.WatermarkConfig wm = new MaskingConfig.WatermarkConfig();
        wm.setColumn("  updated_at ");
        wm.setSince(" 2026-01-01T00:00:00 ");
        wm.setUntil("  ");
        assertThat(wm.getColumn()).isEqualTo("updated_at");
        assertThat(wm.getSince()).isEqualTo("2026-01-01T00:00:00");
        assertThat(wm.getUntil()).isNull();

        MaskingConfig.CopyMaskExecutionConfig exec = new MaskingConfig.CopyMaskExecutionConfig();
        assertThat(exec.effectiveCheckpointIntervalRows()).isEqualTo(50_000);
        assertThat(exec.effectiveQueryTimeoutSeconds()).isZero();
        assertThat(exec.effectiveDeleteChunkSize()).isEqualTo(50_000);
        assertThat(exec.isResumeRecreateNoPk()).isFalse();
        assertThat(exec.isUpsertOnResume()).isTrue();

        exec.setCheckpointDir("  ./checkpoints ");
        exec.setCheckpointIntervalRows(10_000);
        exec.setQueryTimeoutSeconds(120);
        exec.setDeleteChunkSize(25_000);
        exec.setIncrementalColumn(" modified_at ");
        exec.setSince(" AUTO ");
        exec.setUntil(" 2026-12-31 ");
        exec.setTableWatermarks(Map.of("orders", wm));
        exec.setResumeRecreateNoPk(true);
        exec.setUpsertOnResume(false);

        MaskingConfig masking = new MaskingConfig();
        masking.setSubset(sub);
        masking.setExecution(exec);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setName("v10-config-test");
        cfg.setMasking(masking);

        Path yaml = tempDir.resolve("sdg-project.yaml");
        ProjectConfigLoader loader = new ProjectConfigLoader();
        loader.save(cfg, yaml);
        ProjectConfig reloaded = loader.load(yaml);

        assertThat(reloaded.getMasking().getExecution().getCheckpointDir()).isEqualTo("./checkpoints");
        assertThat(reloaded.getMasking().getExecution().effectiveCheckpointIntervalRows()).isEqualTo(10_000);
        assertThat(reloaded.getMasking().getExecution().effectiveQueryTimeoutSeconds()).isEqualTo(120);
        assertThat(reloaded.getMasking().getExecution().effectiveDeleteChunkSize()).isEqualTo(25_000);
        assertThat(reloaded.getMasking().getExecution().getIncrementalColumn()).isEqualTo("modified_at");
        assertThat(reloaded.getMasking().getExecution().getSince()).isEqualTo("AUTO");
        assertThat(reloaded.getMasking().getExecution().getTableWatermarks()).containsKey("orders");
        assertThat(reloaded.getMasking().getExecution().isResumeRecreateNoPk()).isTrue();
        assertThat(reloaded.getMasking().getExecution().isUpsertOnResume()).isFalse();
    }
}
