package dev.sdg.core.plugin;

import dev.sdg.core.api.PublicApi;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.schema.SchemaModel;

import java.util.Map;
import java.util.Objects;

/**
 * Context passed to {@link BulkWriterProvider#createWriter(PluginWriterContext)} for external bulk loaders.
 */
@PublicApi
public record PluginWriterContext(
        DialectId dialectId,
        String jdbcUrl,
        String username,
        String password,
        SchemaModel schema,
        ProjectConfig config,
        Map<String, String> options
) {
    public PluginWriterContext {
        dialectId = Objects.requireNonNull(dialectId, "dialectId must not be null");
        options = options == null ? Map.of() : Map.copyOf(options);
    }
}
