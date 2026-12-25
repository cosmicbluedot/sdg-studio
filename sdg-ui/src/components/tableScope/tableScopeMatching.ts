export function matchesWildcardOrSubstr(tableName: string, query: string): boolean {
  const q = query.trim();
  if (!q) return true;
  if (q.includes('*') || q.includes('?')) {
    const escaped = q
      .replace(/[.+^${}()|[\]\\]/g, '\\$&')
      .replace(/\*/g, '.*')
      .replace(/\?/g, '.');
    try {
      return new RegExp(`^${escaped}$`, 'i').test(tableName) || new RegExp(escaped, 'i').test(tableName);
    } catch {
      return tableName.toLowerCase().includes(q.toLowerCase());
    }
  }
  return tableName.toLowerCase().includes(q.toLowerCase());
}

export function matchPastedTableNames(
  pasteText: string,
  allTables: string[]
): { matched: string[]; unmatched: string[] } {
  const rawTokens = pasteText
    .split(/[\r\n,;\t\s]+/)
    .map((s) => s.replace(/["`[\]]/g, '').trim())
    .filter(Boolean);
  if (rawTokens.length === 0) return { matched: [], unmatched: [] };

  const byFull = new Map<string, string>();
  const byBare = new Map<string, string[]>();
  for (const t of allTables) {
    byFull.set(t.toUpperCase(), t);
    const bare = (t.includes('.') ? t.slice(t.indexOf('.') + 1) : t).toUpperCase();
    const arr = byBare.get(bare) ?? [];
    arr.push(t);
    byBare.set(bare, arr);
  }

  const matched: string[] = [];
  const matchedUpper = new Set<string>();
  const unmatched: string[] = [];

  for (const tok of rawTokens) {
    const upper = tok.toUpperCase();
    if (allTables.length === 0) {
      // Catalog not discovered yet: accept raw pasted names directly!
      if (!matchedUpper.has(upper)) {
        matchedUpper.add(upper);
        matched.push(tok);
      }
      continue;
    }
    const exact = byFull.get(upper);
    if (exact) {
      if (!matchedUpper.has(exact.toUpperCase())) {
        matchedUpper.add(exact.toUpperCase());
        matched.push(exact);
      }
    } else {
      const bareHits = byBare.get(upper);
      if (bareHits && bareHits.length > 0) {
        for (const h of bareHits) {
          if (!matchedUpper.has(h.toUpperCase())) {
            matchedUpper.add(h.toUpperCase());
            matched.push(h);
          }
        }
      } else {
        unmatched.push(tok);
      }
    }
  }
  return { matched, unmatched };
}
