package dev.sdg.core.plugin;

import dev.sdg.core.api.PublicApi;

import java.util.Map;

/**
 * SPI for custom deterministic column value generators invoked via {@code GeneratorType.CUSTOM}.
 */
@PublicApi
public interface CustomRuleProvider {

    String ruleType();

    Object generateValue(Map<String, Object> ruleParams, Map<String, Object> rowValues, long randomSeed);
}
