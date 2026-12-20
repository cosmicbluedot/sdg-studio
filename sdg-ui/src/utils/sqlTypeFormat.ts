/**
 * Formats a column's SQL type without duplicating length/precision when rawSqlType already includes parentheses
 * (e.g., normalizes "VARCHAR (16)" -> "varchar(16)" instead of "varchar (16)(16)").
 */
export function formatSqlType(
  col: {
    rawSqlType?: string | null;
    length?: number | null;
    precision?: number | null;
    scale?: number | null;
  },
  opts?: { lowercase?: boolean }
): string {
  const raw = (col.rawSqlType ?? '')
    .trim()
    .replace(/\s+\(/g, '(')
    .replace(/\s*,\s*/g, ', ');
  let formatted = raw;
  if (raw && !raw.includes('(')) {
    if (col.precision != null && col.precision > 0) {
      formatted =
        col.scale != null && col.scale > 0 ? `${raw}(${col.precision}, ${col.scale})` : `${raw}(${col.precision})`;
    } else if (col.length != null && col.length > 0) {
      formatted = `${raw}(${col.length})`;
    }
  }
  return opts?.lowercase ? formatted.toLowerCase() : formatted;
}
