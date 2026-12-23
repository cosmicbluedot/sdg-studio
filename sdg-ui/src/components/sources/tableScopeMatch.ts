import { formatSqlTableName, formatTableId, type TableDef } from '../../types';

export interface SchemaBucket {
  schema: string;
  count: number;
}

export interface BulkTablePasteResult {
  matched: string[];
  unmatched: string[];
}

/** Matches a table identifier against either substring or glob wildcards (* and ?). */
export function matchesTablePattern(target: string, rawQuery: string): boolean {
  const q = rawQuery.trim();
  if (!q) return true;
  if (q.includes('*') || q.includes('?')) {
    const escaped = q
      .replace(/[.+^${}()|[\]\\]/g, '\\$&')
      .replace(/\*/g, '.*')
      .replace(/\?/g, '.');
    try {
      const rx = new RegExp(escaped, 'i');
      return rx.test(target);
    } catch {
      return target.toLowerCase().includes(q.toLowerCase());
    }
  }
  return target.toLowerCase().includes(q.toLowerCase());
}

/** Returns sorted distinct schema names with table counts for dropdown filtering. */
export function extractDistinctSchemas(tables: readonly TableDef[]): SchemaBucket[] {
  const counts = new Map<string, number>();
  for (const t of tables) {
    const key = t.id.schema?.trim() || '(default)';
    counts.set(key, (counts.get(key) ?? 0) + 1);
  }
  return Array.from(counts.entries())
    .map(([schema, count]) => ({ schema, count }))
    .sort((a, b) => a.schema.localeCompare(b.schema));
}

/** Resolves pasted table names (ds::schema.table, schema.table, or bare table) against the loaded catalog. */
export function parseBulkTablePaste(rawText: string, tables: readonly TableDef[]): BulkTablePasteResult {
  const tokens = rawText
    .split(/[\r\n,;\t\s]+/)
    .map((s) => s.replace(/["`[\]]/g, '').trim())
    .filter(Boolean);
  if (tokens.length === 0) return { matched: [], unmatched: [] };

  const byFull = new Map<string, string>();
  const bySql = new Map<string, string[]>();
  const byBare = new Map<string, string[]>();

  for (const t of tables) {
    const fq = formatTableId(t.id);
    const sql = formatSqlTableName(t.id);
    byFull.set(fq.toLowerCase(), fq);

    const sqlKey = sql.toLowerCase();
    const sqlArr = bySql.get(sqlKey) ?? [];
    sqlArr.push(fq);
    bySql.set(sqlKey, sqlArr);

    const bareKey = t.id.name.toLowerCase();
    const bareArr = byBare.get(bareKey) ?? [];
    bareArr.push(fq);
    byBare.set(bareKey, bareArr);
  }

  const matched: string[] = [];
  const seen = new Set<string>();
  const unmatched: string[] = [];

  for (const tok of tokens) {
    const lower = tok.toLowerCase();
    const exact = byFull.get(lower);
    if (exact) {
      if (!seen.has(exact)) {
        seen.add(exact);
        matched.push(exact);
      }
      continue;
    }
    const hits = bySql.get(lower) ?? byBare.get(lower);
    if (hits && hits.length > 0) {
      for (const h of hits) {
        if (!seen.has(h)) {
          seen.add(h);
          matched.push(h);
        }
      }
    } else {
      unmatched.push(tok);
    }
  }

  return { matched, unmatched };
}
