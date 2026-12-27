package dev.sdg.core.plugin;

import dev.sdg.core.api.PublicApi;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.schema.SchemaModel;

import java.nio.file.Path;
import java.util.Map;

/**
 * Context passed to {@link RowSinkProvider#create(PluginSinkContext)} when instantiating a custom output sink.
 */
@PublicApi
public record PluginSinkContext(
        Path outputDir,
        String formatId,
        Map<String, String> options,
        SchemaModel schema,
        ProjectConfig config
) {
    public PluginSinkContext {
        options = options == null ? Map.of() : Map.copyOf(options);
    }
}
