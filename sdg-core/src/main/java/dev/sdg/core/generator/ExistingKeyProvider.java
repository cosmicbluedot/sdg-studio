package dev.sdg.core.generator;

import dev.sdg.core.schema.TableDef;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Callback supplying pre-existing rows/keys from a live database for tables configured as
 * {@code TableMode.EXISTING_DB} (e.g., static reference/lookup tables).
 */
@FunctionalInterface
public interface ExistingKeyProvider {

    ExistingKeyProvider EMPTY = (table, requiredColumns) -> List.of();

    List<Map<String, Object>> loadExistingKeys(TableDef table, Set<String> requiredColumns);
}
