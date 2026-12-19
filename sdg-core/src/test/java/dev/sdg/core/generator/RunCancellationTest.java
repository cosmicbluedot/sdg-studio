package dev.sdg.core.generator;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.schema.SchemaModel;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RunCancellationTest {

    @Test
    void stopsGenerationCooperativelyAsSoonAsCancelled() {
        SchemaModel schema = new DdlSchemaParser().parse(
                "CREATE TABLE events (id INT PRIMARY KEY, label VARCHAR(64));",
                DialectType.POSTGRESQL
        );
        ProjectConfig cfg = new ProjectConfig();
        cfg.setName("cancel-test");
        cfg.setDialect(DialectType.POSTGRESQL);
        cfg.setSeed(42L);
        cfg.setDefaultRows(50_000);

        AtomicBoolean cancelled = new AtomicBoolean(false);
        AtomicInteger seen = new AtomicInteger(0);
        RowSink sink = row -> {
            if (seen.incrementAndGet() >= 10) {
                cancelled.set(true);
            }
        };

        assertThatThrownBy(() -> new SyntheticDataGenerator().generate(
                schema, cfg, sink, null, ExistingKeyProvider.EMPTY, cancelled::get))
                .isInstanceOf(RunCancelledException.class);
        assertThat(seen.get()).isEqualTo(10);
    }
}
