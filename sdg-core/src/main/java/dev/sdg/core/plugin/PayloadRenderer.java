package dev.sdg.core.plugin;

import dev.sdg.core.api.PublicApi;

import java.util.Map;

/**
 * SPI for custom payload template renderers (e.g. Protobuf JSON, Avro, HL7, FIX, custom EDI).
 */
@PublicApi
public interface PayloadRenderer {

    String rendererId();

    String render(String template, Map<String, Object> rowValues, Map<String, Object> params);
}
