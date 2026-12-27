package dev.sdg.core.plugin;

import dev.sdg.core.api.PublicApi;
import dev.sdg.core.dialect.DialectId;

import java.util.Map;

/**
 * SPI for dialect-specific high-speed JDBC bulk writers.
 */
@PublicApi
public interface BulkWriterProvider {

    DialectId dialectId();

    boolean supports(DialectId id, Map<String, String> options);

    AutoCloseable createWriter(PluginWriterContext ctx);
}
