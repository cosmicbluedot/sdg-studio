package dev.sdg.core.config;

/**
 * Execution mode for a table during a generation run.
 */
public enum TableMode {
    /** Synthesize new rows according to schema constraints and rules. */
    GENERATE,
    /** Do not generate or insert rows (e.g., trigger-populated audit/history tables). */
    SKIP,
    /** Read existing keys from a live database without inserting (for shared reference/lookup tables). */
    EXISTING_DB,
    /** Load static reference rows from a CSV/JSON seed file in the workspace. */
    SEED_FILE
}
