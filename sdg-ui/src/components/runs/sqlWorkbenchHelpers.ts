import type { AssertionConfig, BusinessInvariantConfig, ProjectConfig } from '../../types';

export const LARGE_REMOTE_ARTIFACT_BYTES = 250 * 1024 * 1024;
export const MAX_REMOTE_SELECT_STAR_LIMIT = 1000;

export function escapeSqlLiteral(val: string): string {
  return val.replace(/'/g, "''");
}

export function escapeSqlIdent(ident: string): string {
  return `"${ident.replace(/"/g, '""')}"`;
}

export function deriveViewName(filePath: string): string {
  const base = filePath.split('/').pop() ?? filePath;
  const stem = base.replace(/\.(parquet|pq|csv)$/i, '');
  const sanitized = stem.replace(/[^A-Za-z0-9_]/g, '_').replace(/^_+/, '');
  if (!sanitized) return 'artifact_data';
  return /^[0-9]/.test(sanitized) ? `t_${sanitized}` : sanitized;
}

/**
 * Assigns unique SQL view names across all queryable artifacts in a run so exporting both
 * `orders.parquet` and `orders.csv` never collides or skips the second file.
 */
export function assignArtifactViewNames(paths: readonly string[]): Map<string, string> {
  const baseCounts = new Map<string, number>();
  const bases = paths.map((p) => {
    const b = deriveViewName(p);
    baseCounts.set(b, (baseCounts.get(b) ?? 0) + 1);
    return b;
  });

  const used = new Set<string>();
  const mapping = new Map<string, string>();
  paths.forEach((p, idx) => {
    const base = bases[idx];
    let candidate = base;
    if ((baseCounts.get(base) ?? 0) > 1 && used.has(candidate)) {
      const extMatch = /\.(parquet|pq|csv)$/i.exec(p);
      const ext = extMatch ? extMatch[1].toLowerCase() : '';
      candidate = ext ? `${base}_${ext}` : `${base}_${idx + 1}`;
      let suffix = 2;
      while (used.has(candidate)) {
        candidate = `${base}_${suffix}`;
        suffix += 1;
      }
    }
    used.add(candidate);
    mapping.set(p, candidate);
  });
  return mapping;
}

export function buildArtifactDownloadUrl(runId: string, filePath: string): string {
  const encodedPath = filePath
    .split('/')
    .filter(Boolean)
    .map((seg) => encodeURIComponent(seg))
    .join('/');
  return `/api/v1/runs/${encodeURIComponent(runId)}/files/${encodedPath}`;
}

export function buildRegisterViewSql(viewName: string, virtualName: string, filePath: string): string {
  const isParquet = /\.(parquet|pq)$/i.test(filePath);
  const reader = isParquet
    ? `read_parquet('${escapeSqlLiteral(virtualName)}')`
    : `read_csv_auto('${escapeSqlLiteral(virtualName)}', header=true)`;
  return `CREATE OR REPLACE TEMP VIEW ${escapeSqlIdent(viewName)} AS SELECT * FROM ${reader};`;
}

/**
 * Strips SQL comments and single-quoted literals so structural SELECT * / LIMIT guards
 * cannot be fooled by strings or comments.
 */
function stripSqlCommentsAndLiterals(sql: string): string {
  return sql
    .replace(/--[^\r\n]*/g, ' ')
    .replace(/\/\*[\s\S]*?\*\//g, ' ')
    .replace(/'(?:''|[^'])*'/g, "''");
}

export function validateSqlForRemoteSize(
  sql: string,
  maxRemoteFileBytes: number
): { allowed: boolean; reason?: string } {
  const trimmed = sql.trim();
  if (!trimmed) {
    return { allowed: false, reason: 'Enter a SQL query to execute.' };
  }
  if (maxRemoteFileBytes <= LARGE_REMOTE_ARTIFACT_BYTES) {
    return { allowed: true };
  }

  const normalized = stripSqlCommentsAndLiterals(trimmed);
  const hasSelectStar = /\bSELECT\s+(?:ALL\s+|DISTINCT\s+)?(?:\*|[A-Za-z_][A-Za-z0-9_]*\s*\.\s*\*)/i.test(normalized);
  if (!hasSelectStar) {
    return { allowed: true };
  }

  const limitMatch = /\bLIMIT\s+(\d+)\b/i.exec(normalized);
  if (!limitMatch) {
    return {
      allowed: false,
      reason: `Remote artifact exceeds 250 MB: add explicit column projection or LIMIT <= ${MAX_REMOTE_SELECT_STAR_LIMIT} when using SELECT *.`,
    };
  }
  const limitVal = Number(limitMatch[1]);
  if (!Number.isFinite(limitVal) || limitVal <= 0 || limitVal > MAX_REMOTE_SELECT_STAR_LIMIT) {
    return {
      allowed: false,
      reason: `Remote artifact exceeds 250 MB: SELECT * LIMIT (${limitVal}) must be between 1 and ${MAX_REMOTE_SELECT_STAR_LIMIT}.`,
    };
  }
  return { allowed: true };
}

export type PromotedGateSpec =
  | {
      kind: 'ASSERTION_ROW_RANGE';
      name: string;
      table: string;
      minRows?: number;
      maxRows?: number;
    }
  | {
      kind: 'ASSERTION_MAX_NULL_RATE';
      name: string;
      table: string;
      column: string;
      maxNullRate: number;
    }
  | {
      kind: 'ASSERTION_MIN_DISTINCT';
      name: string;
      table: string;
      column: string;
      minDistinct: number;
    }
  | {
      kind: 'ROW_PREDICATE';
      name: string;
      table: string;
      expression: string;
      when?: string;
    };

export function applyPromotedGateToConfig(config: ProjectConfig, spec: PromotedGateSpec): ProjectConfig {
  if (spec.kind === 'ROW_PREDICATE') {
    const invariant: BusinessInvariantConfig = {
      name: spec.name.trim() || `${spec.table}_row_predicate`,
      type: 'ROW_PREDICATE',
      table: spec.table,
      expression: spec.expression.trim(),
      ...(spec.when?.trim() ? { when: spec.when.trim() } : {}),
    };
    return {
      ...config,
      invariants: [...(config.invariants ?? []), invariant],
    };
  }

  let assertion: AssertionConfig;
  if (spec.kind === 'ASSERTION_ROW_RANGE') {
    assertion = {
      name: spec.name.trim() || `${spec.table}_row_bounds`,
      table: spec.table,
      ...(spec.minRows !== undefined ? { minRows: spec.minRows } : {}),
      ...(spec.maxRows !== undefined ? { maxRows: spec.maxRows } : {}),
    };
  } else if (spec.kind === 'ASSERTION_MAX_NULL_RATE') {
    assertion = {
      name: spec.name.trim() || `${spec.table}_${spec.column}_null_rate`,
      table: spec.table,
      column: spec.column,
      maxNullRate: spec.maxNullRate,
    };
  } else {
    assertion = {
      name: spec.name.trim() || `${spec.table}_${spec.column}_min_distinct`,
      table: spec.table,
      column: spec.column,
      minDistinct: spec.minDistinct,
    };
  }

  return {
    ...config,
    assertions: [...(config.assertions ?? []), assertion],
  };
}
