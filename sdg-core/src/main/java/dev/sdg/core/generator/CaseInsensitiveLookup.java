package dev.sdg.core.generator;

/**
 * Package-private marker for row {@link java.util.Map} implementations that already maintain an
 * O(1) case-insensitive column index, avoiding per-row {@link CaseInsensitiveRowView} hash-map
 * copies and linear {@code entrySet()} scans.
 */
interface CaseInsensitiveLookup {
    Object getIgnoreCase(String key);

    boolean containsKeyIgnoreCase(String key);
}
