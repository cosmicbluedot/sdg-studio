package dev.sdg.core.plugin;

import dev.sdg.core.api.PublicApi;
import dev.sdg.core.generator.RowSink;

/**
 * SPI for custom streaming row output formats (e.g. Iceberg, Arrow, custom enterprise formats).
 */
@PublicApi
public interface RowSinkProvider {

    String formatId();

    String displayName();

    RowSink create(PluginSinkContext ctx);
}
