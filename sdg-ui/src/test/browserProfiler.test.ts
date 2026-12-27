import { describe, expect, it, vi } from 'vitest';
import { createSeededEntropySource } from '../wasm/browserCks20';
import { LARGE_FILE_SAMPLE_THRESHOLD_BYTES, profileFilesInBrowser } from '../wasm/browserProfiler';
import {
  classifyLogicalType,
  detectPiiByNameAndSample,
  resolveTargetTableName,
  shiftIsoDate,
  sortedPercentile,
} from '../wasm/browserProfilerHelpers';
import type { DuckDbQueryRunner } from '../wasm/duckdbWorkerClient';
import type { PrivacySettings, TableDef } from '../types';

const TABLES: TableDef[] = [
  {
    id: { dataSource: null, schema: 'PUBLIC', name: 'ORDERS' },
    columns: [],
    primaryKeyColumns: ['ORDER_ID'],
    foreignKeys: [],
    checkConstraints: [],
  },
];

const DP_PRIVACY: PrivacySettings = {
  differentialPrivacyEnabled: true,
  epsilon: 2.0,
  kAnonymityThreshold: 5,
  maxEnumCardinality: 25,
  maxSampleRowsPerTable: 5000,
  suppressPiiHistograms: true,
  seed: 42,
};

function makeMockRunner(executedSqls: string[], droppedFiles: string[]): DuckDbQueryRunner {
  return {
    registerLocalFile: vi.fn().mockResolvedValue(undefined),
    registerRemoteArtifact: vi.fn(),
    dropFile: vi.fn(async (name) => {
      droppedFiles.push(name);
    }),
    exec: vi.fn(async (sql) => {
      executedSqls.push(sql);
    }),
    queryRows: vi.fn(async (sql) => {
      executedSqls.push(sql);
      if (sql.includes('SELECT COUNT(*) AS cnt')) {
        return { columns: ['cnt'], rows: [{ cnt: 120 }] };
      }
      if (sql.startsWith('DESCRIBE SELECT')) {
        return {
          columns: ['column_name', 'column_type'],
          rows: [
            { column_name: 'AMOUNT', column_type: 'DECIMAL(12,2)' },
            { column_name: 'STATUS', column_type: 'VARCHAR' },
            { column_name: 'CUSTOMER_EMAIL', column_type: 'VARCHAR' },
            { column_name: 'DOB', column_type: 'DATE' },
            { column_name: 'ORDER_DATE', column_type: 'TIMESTAMP' },
          ],
        };
      }
      if (sql.includes('AS nn')) {
        return { columns: ['nn', 'dc'], rows: [{ nn: 100, dc: 10 }] };
      }
      if (sql.includes('AS VARCHAR) AS v')) {
        if (sql.includes('"CUSTOMER_EMAIL"')) {
          return { columns: ['v'], rows: [{ v: 'alice@example.com' }, { v: 'bob@example.com' }] };
        }
        return { columns: ['v'], rows: [{ v: 'PAID' }, { v: 'PENDING' }] };
      }
      if (sql.includes('CAST("AMOUNT" AS DOUBLE)')) {
        return {
          columns: ['v'],
          rows: Array.from({ length: 40 }, (_, i) => ({ v: (i + 1) * 10 })),
        };
      }
      if (sql.includes('AS mn')) {
        return { columns: ['mn', 'mx'], rows: [{ mn: '1980-03-14', mx: '1995-11-22' }] };
      }
      if (sql.includes('EXTRACT(ISODOW')) {
        return {
          columns: ['d', 'cnt'],
          rows: [
            { d: 1, cnt: 50 },
            { d: 2, cnt: 5 },
          ],
        };
      }
      if (sql.includes('EXTRACT(MONTH')) {
        return {
          columns: ['m', 'cnt'],
          rows: [
            { m: 1, cnt: 60 },
            { m: 6, cnt: 4 },
          ],
        };
      }
      if (sql.includes('GROUP BY 1 ORDER BY cnt DESC')) {
        return {
          columns: ['k', 'cnt'],
          rows: [
            { k: 'PAID', cnt: 90 },
            { k: 'PENDING', cnt: 28 },
            { k: 'RARE_ONE', cnt: 2 },
          ],
        };
      }
      return { columns: [], rows: [] };
    }),
    queryPaged: vi.fn(),
    terminate: vi.fn(),
  };
}

describe('browserProfiler 0-byte-upload DuckDB-WASM + CKS20 profiler', () => {
  it('profiles local CSV with CLIENT_SELF_ATTESTED_ZCDP, suppresses PII histograms, and cleans up files', async () => {
    const executed: string[] = [];
    const dropped: string[] = [];
    const runner = makeMockRunner(executed, dropped);
    const csvFile = new File(['AMOUNT,STATUS,CUSTOMER_EMAIL,DOB,ORDER_DATE\n'], 'orders.csv', { type: 'text/csv' });

    const profile = await profileFilesInBrowser({
      files: [csvFile],
      privacy: DP_PRIVACY,
      tables: TABLES,
      runner,
      entropy: createSeededEntropySource(20260401),
    });

    expect(profile.sourceKind).toBe('BROWSER_WASM');
    expect(
      executed.some((s) => s.includes("read_csv_auto('local_0_orders.csv', header=true, sample_size=20480)"))
    ).toBe(true);
    expect(profile.privacyEnvelope?.trustTier).toBe('CLIENT_SELF_ATTESTED_ZCDP');
    expect(profile.privacyEnvelope?.algorithmVersion).toBe('zcdp-cks20-v1');
    expect(profile.privacyEnvelope?.zcdpReceipt?.queryCount).toBeGreaterThan(0);
    expect(profile.privacyEnvelope?.zcdpReceipt?.rhoSpent).toBeLessThanOrEqual(
      profile.privacyEnvelope?.zcdpReceipt?.rhoTotal ?? 0
    );

    expect(profile.tables).toHaveLength(1);
    const tbl = profile.tables[0];
    expect(tbl.table).toBe('PUBLIC.ORDERS');

    const amtCol = tbl.columns.find((c) => c.column === 'AMOUNT');
    expect(amtCol?.logicalType).toBe('NUMERIC');
    expect(amtCol?.quantiles).toHaveLength(15);

    const statusCol = tbl.columns.find((c) => c.column === 'STATUS');
    expect(statusCol?.histogramSuppressed).toBe(false);
    expect(statusCol?.categoryCounts).toBeDefined();
    expect(statusCol?.categoryCounts?.RARE_ONE).toBeUndefined();

    const emailCol = tbl.columns.find((c) => c.column === 'CUSTOMER_EMAIL');
    expect(emailCol?.detectedPiiStrategy).toBe('EMAIL');
    expect(emailCol?.histogramSuppressed).toBe(true);
    expect(emailCol?.categoryCounts).toBeUndefined();

    const dobCol = tbl.columns.find((c) => c.column === 'DOB');
    expect(dobCol?.minDate).toBe('1980-01-01');
    expect(dobCol?.maxDate).toBe('1995-12-31');

    expect(dropped).toHaveLength(1);
  });

  it('profiles >250 MB Parquet files with USING SAMPLE and supports NON_DP_SUMMARY mode', async () => {
    const executed: string[] = [];
    const dropped: string[] = [];
    const runner = makeMockRunner(executed, dropped);
    const pqFile = new File([new Uint8Array([0x50, 0x41, 0x52, 0x31])], 'big_orders.parquet', {
      type: 'application/octet-stream',
    });
    Object.defineProperty(pqFile, 'size', { value: LARGE_FILE_SAMPLE_THRESHOLD_BYTES + 1024 });

    const profile = await profileFilesInBrowser({
      files: [pqFile],
      privacy: { ...DP_PRIVACY, differentialPrivacyEnabled: false },
      tables: TABLES,
      targetTable: 'PUBLIC.ORDERS',
      runner,
    });

    expect(profile.privacyEnvelope?.trustTier).toBe('NON_DP_SUMMARY');
    expect(profile.privacyEnvelope?.zcdpReceipt).toBeNull();
    expect(executed.some((s) => s.includes('read_parquet') && s.includes('USING SAMPLE'))).toBe(true);
    expect(profile.notes.some((n) => n.includes('USING SAMPLE'))).toBe(true);
    expect(dropped).toHaveLength(1);
  });

  it('rejects empty file list and drops file on query failure', async () => {
    await expect(profileFilesInBrowser({ files: [], privacy: DP_PRIVACY, tables: TABLES })).rejects.toThrow(
      /Select at least one/
    );

    const dropped: string[] = [];
    const failingRunner: DuckDbQueryRunner = {
      ...makeMockRunner([], dropped),
      queryRows: vi.fn().mockRejectedValue(new Error('Malformed CSV')),
    };
    const badFile = new File(['bad'], 'bad.csv', { type: 'text/csv' });
    await expect(
      profileFilesInBrowser({ files: [badFile], privacy: DP_PRIVACY, tables: TABLES, runner: failingRunner })
    ).rejects.toThrow(/Malformed CSV/);
    expect(dropped).toHaveLength(1);
  });

  it('covers browserProfilerHelpers type classification, PII patterns, percentiles, and date shifts', () => {
    expect(classifyLogicalType('INTEGER')).toBe('NUMERIC');
    expect(classifyLogicalType('TIMESTAMP')).toBe('TEMPORAL');
    expect(classifyLogicalType('BOOLEAN')).toBe('BOOLEAN');
    expect(classifyLogicalType('VARCHAR')).toBe('TEXT');

    expect(detectPiiByNameAndSample('T', 'ssn', 'TEXT', [])?.strategy).toBe('SSN');
    expect(detectPiiByNameAndSample('T', 'phone_num', 'TEXT', [])?.strategy).toBe('PHONE');
    expect(detectPiiByNameAndSample('T', 'credit_card_num', 'TEXT', [])?.strategy).toBe('CREDIT_CARD');
    expect(detectPiiByNameAndSample('T', 'first_name', 'TEXT', [])?.strategy).toBe('FIRST_NAME');
    expect(detectPiiByNameAndSample('T', 'last_name', 'TEXT', [])?.strategy).toBe('LAST_NAME');
    expect(detectPiiByNameAndSample('T', 'full_name', 'TEXT', [])?.strategy).toBe('FULL_NAME');
    expect(detectPiiByNameAndSample('T', 'street_address', 'TEXT', [])?.strategy).toBe('ADDRESS');
    expect(detectPiiByNameAndSample('T', 'postal_code', 'TEXT', [])?.strategy).toBe('ZIP');
    expect(detectPiiByNameAndSample('T', 'col_x', 'TEXT', ['123-45-6789'])?.strategy).toBe('SSN');
    expect(detectPiiByNameAndSample('T', 'col_y', 'TEXT', ['plain'])).toBeNull();

    expect(resolveTargetTableName(new File([''], 'unknown_tbl.csv'), TABLES)).toBe('unknown_tbl');
    expect(sortedPercentile([], 0.5)).toBe(0);
    expect(sortedPercentile([42], 0.5)).toBe(42);
    expect(shiftIsoDate('2026-01-15', 3)).toBe('2026-01-18');
  });
});
