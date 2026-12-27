/**
 * Types and interfaces for `@sdg-studio/test`.
 */
export type SliceFormat = 'JSON' | 'SQL' | 'CSV';
export interface SdgClientLike {
    vending: {
        vend(project: string, payload?: Record<string, unknown>, opts?: {
            idempotencyKey?: string;
            timeoutMs?: number;
        }): Promise<Record<string, unknown>>;
        checkout(project: string, slug: string, payload?: Record<string, unknown>, opts?: {
            idempotencyKey?: string;
            timeoutMs?: number;
        }): Promise<Record<string, unknown>>;
        release(project: string, leaseId: string, payload?: Record<string, unknown>): Promise<Record<string, unknown>>;
    };
}
export interface SdgSliceOptions {
    /** Project name on SDG Studio server (required in HTTP mode). */
    project?: string;
    /** Optional scenario slug on SDG Studio server (uses checkout/release lease flow). */
    scenario?: string;
    /** Local project YAML path or directory (default: `./sdg-project.yaml`). */
    projectFile?: string;
    /** Rows per root table (default: `1`). */
    rows?: number;
    /** Deterministic seed override. */
    seed?: number;
    /** Subset of table names to vend. */
    tables?: string[];
    /** Include child tables when `tables` is set (default: `true`). */
    includeChildren?: boolean;
    /** Output format (`JSON`, `SQL`, or `CSV`, default: `'JSON'`). */
    format?: SliceFormat;
    /** SDG Studio server URL (falls back to `SDG_URL`). */
    serverUrl?: string;
    /** SDG API key / PAT (falls back to `SDG_API_KEY`). */
    apiKey?: string;
    /** Lease TTL in seconds when using server scenario checkout. */
    ttlSeconds?: number;
    /** Burn lease on release instead of returning it to the pool. */
    burnAfterUse?: boolean;
    /** Skip DB rollback on lease release. */
    skipRollback?: boolean;
    /** Explicit path to `sdg` CLI binary (overrides `SDG_BIN` / `PATH`). */
    sdgBin?: string;
    /** Explicit path to `sdg-cli.jar` (overrides `SDG_CLI_JAR`). */
    sdgCliJar?: string;
    /** Optional pre-configured SdgClient instance for HTTP mode. */
    client?: SdgClientLike;
    /** Optional custom fetch implementation passed to `@sdg-studio/sdk`. */
    fetchImpl?: typeof fetch;
    /** Optional idempotency key for HTTP vending/checkout calls. */
    idempotencyKey?: string;
    /** Force local CLI mode even when `SDG_URL` is present in environment. */
    forceLocal?: boolean;
}
export interface SdgSliceData {
    mode: 'local' | 'http';
    vendId: string;
    leaseId?: string;
    project?: string;
    scenario?: string;
    seed: number;
    durationMs: number;
    format: SliceFormat;
    qualityPassed: boolean;
    truncated: boolean;
    servedFromPool: boolean;
    rowCounts: Record<string, number>;
    columns: Record<string, string[]>;
    tables: Record<string, Record<string, unknown>[]>;
    formattedText?: string | null;
    formattedFiles?: Record<string, string> | null;
    release?: () => Promise<void>;
}
export interface ForeignKeyExpectation {
    childTable: string;
    childColumns: string[];
    parentTable: string;
    parentColumns: string[];
    name?: string;
}
export interface ColumnPredicateExpectation {
    table: string;
    column: string;
    predicate: (value: unknown, row: Record<string, unknown>) => boolean;
    message?: string;
}
export interface SdgValidationOptions {
    /** Require `qualityPassed === true` (default: `true`). */
    requireQualityPassed?: boolean;
    /** Exact expected row counts by table name. */
    rowCounts?: Record<string, number>;
    /** Minimum expected row counts by table name. */
    minRows?: Record<string, number>;
    /** Columns that must not contain `null` or `undefined` values, keyed by table name. */
    notNull?: Record<string, string[]>;
    /** Foreign key referential integrity checks across tables in the slice. */
    foreignKeys?: ForeignKeyExpectation[];
    /** Custom per-column value predicates. */
    columnPredicates?: ColumnPredicateExpectation[];
}
