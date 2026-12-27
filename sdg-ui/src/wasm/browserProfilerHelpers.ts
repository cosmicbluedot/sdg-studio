import { formatTableId, type MaskStrategy, type PiiFinding, type TableDef } from '../types';
import { type EntropySource, sampleDiscreteGaussianForRho, type ZcdpBudgetLedger } from './browserCks20';

const SUPPRESSED_BUCKET = '__OTHER__';

export function escapeSqlLiteral(val: string): string {
  return val.replace(/'/g, "''");
}

export function escapeSqlIdent(ident: string): string {
  return `"${ident.replace(/"/g, '""')}"`;
}

export function round2(v: number): number {
  return Math.round(v * 100) / 100;
}

export function round4(v: number): number {
  return Math.round(v * 10000) / 10000;
}

export function clamp(v: number, lo: number, hi: number): number {
  return Math.min(hi, Math.max(lo, v));
}

export function classifyLogicalType(duckType: string): 'NUMERIC' | 'TEMPORAL' | 'BOOLEAN' | 'TEXT' {
  const upper = duckType.toUpperCase();
  if (
    upper.includes('INT') ||
    upper.includes('DECIMAL') ||
    upper.includes('NUMERIC') ||
    upper.includes('DOUBLE') ||
    upper.includes('FLOAT') ||
    upper.includes('REAL') ||
    upper.includes('HUGEINT')
  ) {
    return 'NUMERIC';
  }
  if (upper.includes('DATE') || upper.includes('TIME')) {
    return 'TEMPORAL';
  }
  if (upper.includes('BOOL')) {
    return 'BOOLEAN';
  }
  return 'TEXT';
}

export function detectPiiByNameAndSample(
  tableName: string,
  colName: string,
  logicalType: string,
  sampleStrings: string[]
): PiiFinding | null {
  const lower = colName.toLowerCase();
  let match: { strategy: MaskStrategy; category: string; sensitivity: 'HIGH' | 'MEDIUM'; reason: string } | null = null;

  if (lower.includes('ssn') || lower.includes('social_security') || lower.includes('tax_id')) {
    match = {
      strategy: 'SSN',
      category: 'GOVERNMENT_ID',
      sensitivity: 'HIGH',
      reason: 'Column name matches SSN/tax identifier',
    };
  } else if (lower.includes('email')) {
    match = {
      strategy: 'EMAIL',
      category: 'CONTACT',
      sensitivity: 'HIGH',
      reason: 'Column name matches email address',
    };
  } else if (lower.includes('phone') || lower.includes('mobile') || lower.includes('tel')) {
    match = {
      strategy: 'PHONE',
      category: 'CONTACT',
      sensitivity: 'MEDIUM',
      reason: 'Column name matches phone number',
    };
  } else if (lower.includes('card') && (lower.includes('num') || lower.includes('pan') || lower.includes('credit'))) {
    match = {
      strategy: 'CREDIT_CARD',
      category: 'FINANCIAL',
      sensitivity: 'HIGH',
      reason: 'Column name matches payment card number',
    };
  } else if (lower.includes('first_name') || lower === 'fname') {
    match = {
      strategy: 'FIRST_NAME',
      category: 'IDENTITY',
      sensitivity: 'MEDIUM',
      reason: 'Column name matches given name',
    };
  } else if (lower.includes('last_name') || lower === 'lname' || lower.includes('surname')) {
    match = {
      strategy: 'LAST_NAME',
      category: 'IDENTITY',
      sensitivity: 'MEDIUM',
      reason: 'Column name matches family name',
    };
  } else if (lower === 'name' || lower.includes('full_name') || lower.includes('customer_name')) {
    match = {
      strategy: 'FULL_NAME',
      category: 'IDENTITY',
      sensitivity: 'MEDIUM',
      reason: 'Column name matches personal name',
    };
  } else if (lower.includes('address') || lower.includes('street')) {
    match = {
      strategy: 'ADDRESS',
      category: 'LOCATION',
      sensitivity: 'MEDIUM',
      reason: 'Column name matches street address',
    };
  } else if (lower === 'zip' || lower.includes('postal')) {
    match = { strategy: 'ZIP', category: 'LOCATION', sensitivity: 'MEDIUM', reason: 'Column name matches postal code' };
  } else if (logicalType === 'TEMPORAL' && (lower.includes('birth') || lower === 'dob')) {
    match = {
      strategy: 'DATE_SHIFT',
      category: 'IDENTITY',
      sensitivity: 'HIGH',
      reason: 'Column name matches date of birth',
    };
  }

  let source: 'NAME' | 'CONTENT' | 'NAME_AND_CONTENT' = 'NAME';
  if (!match && logicalType === 'TEXT' && sampleStrings.length > 0) {
    const emailHits = sampleStrings.filter((s) => /^[^@\s]+@[^@\s]+\.[^@\s]+$/.test(s)).length;
    const ssnHits = sampleStrings.filter((s) => /^\d{3}-\d{2}-\d{4}$/.test(s)).length;
    if (ssnHits >= Math.max(1, Math.ceil(sampleStrings.length * 0.4))) {
      match = { strategy: 'SSN', category: 'GOVERNMENT_ID', sensitivity: 'HIGH', reason: 'Values match SSN pattern' };
      source = 'CONTENT';
    } else if (emailHits >= Math.max(1, Math.ceil(sampleStrings.length * 0.4))) {
      match = { strategy: 'EMAIL', category: 'CONTACT', sensitivity: 'HIGH', reason: 'Values match email pattern' };
      source = 'CONTENT';
    }
  }

  if (!match) return null;
  return {
    table: tableName,
    column: colName,
    strategy: match.strategy,
    category: match.category,
    sensitivity: match.sensitivity,
    confidence: source === 'CONTENT' ? 0.9 : 0.85,
    source,
    reason: match.reason,
    suggestedGeneratorType: match.strategy === 'DATE_SHIFT' ? 'DATE_RANGE' : 'FAKER',
    suggestedProvider: match.strategy,
  };
}

export function resolveTargetTableName(file: File, tables: TableDef[], override?: string | null): string {
  if (override?.trim()) return override.trim();
  const stem = file.name.replace(/\.(csv|parquet|pq)$/i, '');
  const lowerStem = stem.toLowerCase();
  const matched = tables.find(
    (t) => t.id.name.toLowerCase() === lowerStem || formatTableId(t.id).toLowerCase() === lowerStem
  );
  return matched ? formatTableId(matched.id) : stem;
}

export function sortedPercentile(sorted: readonly number[], p: number): number {
  if (sorted.length === 0) return 0;
  if (sorted.length === 1) return sorted[0];
  const clamped = clamp(p, 0, 1);
  const pos = clamped * (sorted.length - 1);
  const lo = Math.floor(pos);
  const hi = Math.min(sorted.length - 1, lo + 1);
  const frac = pos - lo;
  return sorted[lo] * (1 - frac) + sorted[hi] * frac;
}

export function shiftIsoDate(isoDate: string, deltaDays: number): string {
  const ms = Date.parse(`${isoDate.slice(0, 10)}T00:00:00Z`);
  if (!Number.isFinite(ms)) return isoDate.slice(0, 10);
  const shifted = new Date(ms + deltaDays * 86_400_000);
  return shifted.toISOString().slice(0, 10);
}

export function normalizeSeasonalWeights(
  counts: number[],
  dp: boolean,
  ledger: ZcdpBudgetLedger | null,
  rho: number,
  minRatio: number,
  entropy: EntropySource
): number[] | undefined {
  if (counts.length === 0) return undefined;
  const spent = dp && ledger ? ledger.spend('seasonal', rho) : 0;
  const vals = counts.map((c) => Math.max(0, dp ? c + sampleDiscreteGaussianForRho(1.0, spent, entropy) : c));
  const sum = vals.reduce((a, b) => a + b, 0);
  if (sum <= 0) return undefined;
  const mean = sum / vals.length;
  let minW = Number.POSITIVE_INFINITY;
  let maxW = 0;
  const out = vals.map((v) => {
    const w = round2(v / mean);
    if (w < minW) minW = w;
    if (w > maxW) maxW = w;
    return w;
  });
  if (maxW <= 0) return undefined;
  const ratio = minW > 0 ? maxW / minW : Number.POSITIVE_INFINITY;
  return ratio >= minRatio ? out : undefined;
}

export function suppressAndNoiseCategories(
  entries: Array<{ key: string; count: number }>,
  kThreshold: number,
  dp: boolean,
  ledger: ZcdpBudgetLedger | null,
  rho: number,
  entropy: EntropySource
): Record<string, number> | undefined {
  const k = Math.max(1, kThreshold);
  const grouped: Array<[string, number]> = [];
  let other = 0;
  for (const e of entries) {
    if (e.count < k) other += e.count;
    else grouped.push([e.key, e.count]);
  }
  if (other >= k) grouped.push([SUPPRESSED_BUCKET, other]);
  if (grouped.length === 0) return undefined;

  const spent = dp && ledger ? ledger.spend('categories', rho) : 0;
  const out: Record<string, number> = {};
  for (const [label, count] of grouped) {
    const released = Math.max(0, dp ? count + sampleDiscreteGaussianForRho(1.0, spent, entropy) : count);
    if (released > 0) {
      out[label] = released;
    }
  }
  return Object.keys(out).length > 0 ? out : undefined;
}
