import type { PiiColumnFinding, PiiPolicyReport } from '../../api/runsApi';
import type { MaskStrategy } from '../../types';
import { isFpeStrategy } from './copyMaskConstants';

export interface AutoMaskFindingTarget {
  table: string;
  column: string;
  strategy: MaskStrategy;
}

export type PiiBucketKey = 'direct' | 'quasi' | 'financial' | 'other';

export const PII_BUCKETS: { key: PiiBucketKey; label: string; hint: string }[] = [
  { key: 'direct', label: 'Direct IDs', hint: 'SSN, Email, Phone, Name' },
  { key: 'quasi', label: 'Quasi-IDs', hint: 'DOB, ZIP, Address, IP' },
  { key: 'financial', label: 'Financial', hint: 'Card, IBAN, Account, Routing' },
  { key: 'other', label: 'Other / Free-Text', hint: 'Org, Free-Text & Custom PII' },
];

export interface BucketCounts {
  unmasked: number;
  fpe: number;
  hmac: number;
  masked: number;
  exempted: number;
}

export interface MatrixTableRow {
  tableKey: string;
  displayLabel: string;
  buckets: Record<PiiBucketKey, PiiColumnFinding[]>;
  driftFindings: PiiColumnFinding[];
}

export function classifyPiiBucket(category: string | null | undefined): PiiBucketKey | null {
  const norm = (category ?? '').trim().toUpperCase();
  if (!norm) return 'other';
  if (norm === 'FOREIGN_KEY_COHERENCE') return null;
  if (norm === 'ORGANIZATION' || norm === 'COMPANY') return 'other';

  if (
    norm === 'PERSONAL_NAME' ||
    norm === 'EMAIL_ADDRESS' ||
    norm === 'PHONE_NUMBER' ||
    norm === 'GOVERNMENT_ID' ||
    /SSN|EMAIL|PHONE|NAME|PASSPORT|TAX_ID|DIRECT/.test(norm)
  ) {
    return 'direct';
  }

  if (
    norm === 'PHYSICAL_ADDRESS' ||
    norm === 'DATE_OF_BIRTH' ||
    norm === 'IP' ||
    /DOB|BIRTH|ZIP|POSTAL|ADDRESS|CITY|IP_ADDR|QUASI/.test(norm)
  ) {
    return 'quasi';
  }

  if (
    norm === 'FINANCIAL_IDENTIFIER' ||
    norm === 'COMPENSATION_DATA' ||
    /CREDIT|CARD|IBAN|ACCOUNT|ROUTING|BANK|FINANC|PAYMENT/.test(norm)
  ) {
    return 'financial';
  }

  return 'other';
}

export function resolveMatrixTableKey(findingTable: string, knownTables: string[]): string {
  const upper = findingTable.trim().toUpperCase();
  const exact = knownTables.find((t) => t.toUpperCase() === upper);
  if (exact) return exact;
  const stripped = upper.includes('::') ? upper.slice(upper.indexOf('::') + 2) : upper;
  const bySuffix = knownTables.find((t) => {
    const tu = t.toUpperCase();
    const ts = tu.includes('::') ? tu.slice(tu.indexOf('::') + 2) : tu;
    return ts === stripped || ts.endsWith(`.${stripped}`);
  });
  return bySuffix ?? findingTable;
}

export function formatMatrixTableLabel(tableName: string): string {
  const idx = tableName.indexOf('::');
  return idx >= 0 ? tableName.slice(idx + 2) : tableName;
}

export function summarizeBucket(findings: PiiColumnFinding[]): BucketCounts {
  const counts: BucketCounts = { unmasked: 0, fpe: 0, hmac: 0, masked: 0, exempted: 0 };
  for (const f of findings) {
    if (f.status === 'UNMASKED_BLOCKER') counts.unmasked++;
    else if (f.status === 'MASKED_FPE') counts.fpe++;
    else if (f.status === 'MASKED_HMAC') counts.hmac++;
    else if (f.status === 'MASKED_SYNTHETIC') counts.masked++;
    else if (f.status === 'EXEMPTED') counts.exempted++;
    else if (f.status === 'FK_DRIFT_WARNING') {
      const strat = f.configuredStrategy as MaskStrategy | null | undefined;
      if (isFpeStrategy(strat)) counts.fpe++;
      else if (strat === 'HASH_PRESERVE_FORMAT' || strat === 'ACCOUNT_CODE') counts.hmac++;
      else if (strat) counts.masked++;
      else if (f.exempted) counts.exempted++;
    }
  }
  return counts;
}

export function formatBucketTooltip(findings: PiiColumnFinding[]): string {
  return findings
    .map((f) => {
      if (f.status === 'UNMASKED_BLOCKER') {
        return `${f.column}: Unmasked (suggested ${f.detectedStrategy ?? 'mask'})`;
      }
      if (f.status === 'EXEMPTED') {
        return `${f.column}: Exempted${f.exemptionReason ? ` (${f.exemptionReason})` : ''}`;
      }
      return `${f.column}: ${f.configuredStrategy ?? f.status}`;
    })
    .join(' · ');
}

export function buildMatrixRows(report: PiiPolicyReport | null, knownTables: string[]): MatrixTableRow[] {
  if (!report || !Array.isArray(report.findings) || report.findings.length === 0) return [];
  const byTable = new Map<string, MatrixTableRow>();
  for (const finding of report.findings) {
    const tableKey = resolveMatrixTableKey(finding.table, knownTables);
    let row = byTable.get(tableKey);
    if (!row) {
      row = {
        tableKey,
        displayLabel: formatMatrixTableLabel(tableKey),
        buckets: { direct: [], quasi: [], financial: [], other: [] },
        driftFindings: [],
      };
      byTable.set(tableKey, row);
    }
    const bucket = classifyPiiBucket(finding.piiCategory);
    if (bucket) row.buckets[bucket].push(finding);
    if (finding.fkCoherenceDrift || finding.status === 'FK_DRIFT_WARNING') {
      row.driftFindings.push(finding);
    }
  }
  return Array.from(byTable.values());
}

export function extractAutoMaskTargets(report: PiiPolicyReport | null, knownTables: string[]): AutoMaskFindingTarget[] {
  if (!report || !Array.isArray(report.findings)) return [];
  return report.findings
    .filter((f) => f.status === 'UNMASKED_BLOCKER' && Boolean(f.detectedStrategy))
    .map((f) => ({
      table: resolveMatrixTableKey(f.table, knownTables),
      column: f.column,
      strategy: f.detectedStrategy as MaskStrategy,
    }));
}
