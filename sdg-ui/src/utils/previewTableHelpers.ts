/** Shared pure helpers for live preview & SQL view synthesis preview tables. */

export function formatCellValue(value: unknown): string {
  if (value === null || value === undefined) return '';
  if (typeof value === 'object') {
    try {
      return JSON.stringify(value);
    } catch {
      return String(value);
    }
  }
  return String(value);
}

export function truncateCellText(text: string, maxLen = 44): { display: string; truncated: boolean } {
  if (text.length <= maxLen) return { display: text, truncated: false };
  return { display: `${text.slice(0, maxLen - 1)}…`, truncated: true };
}

function escapeCsvField(raw: string): string {
  if (raw.includes('"') || raw.includes(',') || raw.includes('\n') || raw.includes('\r')) {
    return `"${raw.replaceAll('"', '""')}"`;
  }
  return raw;
}

export function serializeRowsToCsv(columns: readonly string[], rows: readonly Record<string, unknown>[]): string {
  const header = columns.map(escapeCsvField).join(',');
  const lines = rows.map((row) => columns.map((col) => escapeCsvField(formatCellValue(row[col]))).join(','));
  return [header, ...lines].join('\n');
}

export function serializeRowsToJson(rows: readonly Record<string, unknown>[]): string {
  return JSON.stringify(rows, null, 2);
}

export function nextRandomSeed(current?: number): number {
  let candidate = Math.floor(Math.random() * 999_999) + 1;
  if (candidate === current) candidate += 1;
  return candidate;
}
