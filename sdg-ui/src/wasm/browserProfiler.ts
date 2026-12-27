import type {
  ColumnStatProfile,
  PiiFinding,
  PrivacySettings,
  StatisticalProfile,
  TableDef,
  TableStatProfile,
} from '../types';
import {
  createSeededEntropySource,
  type EntropySource,
  estimateJointExpQuantilesWithDpBounds,
  sampleDiscreteGaussianForRho,
  webCryptoEntropySource,
  ZcdpBudgetLedger,
} from './browserCks20';
import {
  clamp,
  classifyLogicalType,
  detectPiiByNameAndSample,
  escapeSqlIdent,
  escapeSqlLiteral,
  normalizeSeasonalWeights,
  resolveTargetTableName,
  round4,
  shiftIsoDate,
  sortedPercentile,
  suppressAndNoiseCategories,
} from './browserProfilerHelpers';
import type { DuckDbQueryRunner } from './duckdbWorkerClient';

export const LARGE_FILE_SAMPLE_THRESHOLD_BYTES = 250 * 1024 * 1024;
export const BROWSER_PRIVACY_ALGORITHM_VERSION = 'zcdp-cks20-v1';
const QUANTILE_GRID = [0.0, 0.01, 0.05, 0.1, 0.2, 0.3, 0.4, 0.5, 0.6, 0.7, 0.8, 0.9, 0.95, 0.99, 1.0];

export interface BrowserProfileRequest {
  files: File[];
  privacy: PrivacySettings;
  tables: TableDef[];
  targetTable?: string | null;
  runner?: DuckDbQueryRunner;
  entropy?: EntropySource;
}

/**
 * Runs 100% in-browser zero-upload profiling on local CSV and Parquet files via DuckDB-WASM
 * and WebCrypto CKS20 / JointExpQuantiles zCDP mechanisms. Zero raw rows leave the browser.
 */
export async function profileFilesInBrowser(req: BrowserProfileRequest): Promise<StatisticalProfile> {
  if (req.files.length === 0) {
    throw new Error('Select at least one .csv or .parquet file to profile in-browser.');
  }
  const runner = req.runner ?? (await import('./duckdbWorkerClient')).getDuckDbWorkerClient();
  const dp = req.privacy.differentialPrivacyEnabled;
  const epsilon = clamp(req.privacy.epsilon ?? 2.0, 0.1, 100.0);
  const kThreshold = Math.max(1, req.privacy.kAnonymityThreshold);
  const maxEnum = clamp(req.privacy.maxEnumCardinality || 25, 2, 100);
  const maxSampleRows = clamp(req.privacy.maxSampleRowsPerTable || 5000, 50, 25_000);

  let entropy: EntropySource;
  if (req.entropy) {
    entropy = req.entropy;
  } else if (typeof globalThis.crypto?.getRandomValues === 'function') {
    entropy = webCryptoEntropySource();
  } else {
    entropy = createSeededEntropySource(req.privacy.seed ?? 42);
  }

  const ledger = dp ? ZcdpBudgetLedger.fromEpsilon(epsilon) : null;
  const rhoPerTable = ledger ? ledger.rhoTotal / req.files.length : 0;

  const tableProfiles: TableStatProfile[] = [];
  const piiFindings: PiiFinding[] = [];
  const notes: string[] = ['Profiled 100% in-browser via air-gapped DuckDB-WASM (0 raw bytes uploaded).'];

  for (let fi = 0; fi < req.files.length; fi++) {
    const file = req.files[fi];
    const isParquet = /\.(parquet|pq)$/i.test(file.name);
    const virtualName = `local_${fi}_${file.name.replace(/[^A-Za-z0-9._-]/g, '_')}`;
    const viewName = `sdg_prof_tbl_${fi}`;
    const sampleViewName = `sdg_prof_smp_${fi}`;
    const tableName = resolveTargetTableName(file, req.tables, req.files.length === 1 ? req.targetTable : null);

    await runner.registerLocalFile(virtualName, file);
    try {
      const readerExpr = isParquet
        ? `read_parquet('${escapeSqlLiteral(virtualName)}')`
        : `read_csv_auto('${escapeSqlLiteral(virtualName)}', header=true, sample_size=20480)`;
      const largeSampling = file.size > LARGE_FILE_SAMPLE_THRESHOLD_BYTES;
      if (largeSampling) {
        notes.push(
          `Applied reservoir USING SAMPLE (${maxSampleRows.toLocaleString()} rows) to ${file.name} (> 250 MB).`
        );
      }
      const sourceExpr = largeSampling
        ? `(SELECT * FROM ${readerExpr} USING SAMPLE ${maxSampleRows} ROWS (reservoir))`
        : readerExpr;

      await runner.exec(`CREATE OR REPLACE TEMP VIEW ${viewName} AS SELECT * FROM ${sourceExpr}`);

      const countRes = await runner.queryRows(`SELECT COUNT(*) AS cnt FROM ${viewName}`, 1);
      const rawRowCount = Number(countRes.rows[0]?.cnt ?? 0);
      const sampleClause = rawRowCount > maxSampleRows ? ` USING SAMPLE ${maxSampleRows} ROWS (reservoir)` : '';
      await runner.exec(`CREATE OR REPLACE TEMP VIEW ${sampleViewName} AS SELECT * FROM ${viewName}${sampleClause}`);
      const smpCountRes = await runner.queryRows(`SELECT COUNT(*) AS cnt FROM ${sampleViewName}`, 1);
      const observedSampleRows = Number(smpCountRes.rows[0]?.cnt ?? rawRowCount);

      const descRes = await runner.queryRows(`DESCRIBE SELECT * FROM ${viewName}`, 500);
      const cols = descRes.rows.map((r) => ({
        name: String(r.column_name ?? ''),
        type: String(r.column_type ?? 'VARCHAR'),
      }));

      const tableRhoRowCount = rhoPerTable * 0.08;
      const releasedRowCount =
        dp && ledger
          ? Math.max(
              0,
              rawRowCount +
                sampleDiscreteGaussianForRho(1.0, ledger.spend(`${tableName}.rows`, tableRhoRowCount), entropy)
            )
          : rawRowCount;

      const colCountSafe = Math.max(1, cols.length);
      const colRhoBudget = (rhoPerTable * 0.9) / colCountSafe;
      const columnProfiles: ColumnStatProfile[] = [];

      for (const col of cols) {
        const colIdent = escapeSqlIdent(col.name);
        const logicalType = classifyLogicalType(col.type);

        const statsRes = await runner.queryRows(
          `SELECT COUNT(${colIdent}) AS nn, COUNT(DISTINCT ${colIdent}) AS dc FROM ${sampleViewName}`,
          1
        );
        const rawNonNull = Number(statsRes.rows[0]?.nn ?? 0);
        const rawDistinct = Number(statsRes.rows[0]?.dc ?? 0);

        const releasedNonNull =
          dp && ledger
            ? Math.min(
                releasedRowCount,
                Math.max(
                  0,
                  rawNonNull +
                    sampleDiscreteGaussianForRho(1.0, ledger.spend(`${col.name}.nn`, colRhoBudget * 0.1), entropy)
                )
              )
            : rawNonNull;

        const rawNullRate =
          observedSampleRows > 0 ? clamp((observedSampleRows - rawNonNull) / observedSampleRows, 0, 1) : 0;
        let nullRate = rawNullRate;
        if (dp && ledger && observedSampleRows > 0) {
          const spent = ledger.spend(`${col.name}.nr`, colRhoBudget * 0.1);
          const noisyNum =
            Math.round(rawNullRate * observedSampleRows) + sampleDiscreteGaussianForRho(1.0, spent, entropy);
          nullRate = clamp(noisyNum / observedSampleRows, 0, 1);
        }
        nullRate = round4(nullRate);

        const releasedDistinct =
          dp && ledger
            ? Math.max(
                0,
                rawDistinct +
                  sampleDiscreteGaussianForRho(1.0, ledger.spend(`${col.name}.dc`, colRhoBudget * 0.1), entropy)
              )
            : rawDistinct;

        let sampleStrings: string[] = [];
        if (logicalType === 'TEXT') {
          const smpStrRes = await runner.queryRows(
            `SELECT CAST(${colIdent} AS VARCHAR) AS v FROM ${sampleViewName} WHERE ${colIdent} IS NOT NULL LIMIT 25`,
            25
          );
          sampleStrings = smpStrRes.rows.map((r) => String(r.v ?? ''));
        }
        const finding = detectPiiByNameAndSample(tableName, col.name, logicalType, sampleStrings);
        sampleStrings = [];
        if (finding) piiFindings.push(finding);

        let zeroRate: number | undefined;
        let minVal: number | undefined;
        let maxVal: number | undefined;
        let meanVal: number | undefined;
        let stdDevVal: number | undefined;
        let quantiles: { p: number; value: number }[] | undefined;
        let categoryCounts: Record<string, number> | undefined;
        let minDate: string | undefined;
        let maxDate: string | undefined;
        let dayOfWeekWeights: number[] | undefined;
        let monthOfYearWeights: number[] | undefined;
        let histogramSuppressed = false;

        if (logicalType === 'NUMERIC' && rawNonNull > 0) {
          const numRes = await runner.queryRows(
            `SELECT CAST(${colIdent} AS DOUBLE) AS v FROM ${sampleViewName} WHERE ${colIdent} IS NOT NULL LIMIT ${maxSampleRows}`,
            maxSampleRows
          );
          const nums = numRes.rows.map((r) => Number(r.v)).filter((v) => Number.isFinite(v));
          if (nums.length > 0) {
            const zeros = nums.filter((v) => v === 0).length;
            const rawZr = zeros / nums.length;
            if (dp && ledger) {
              const zSpent = ledger.spend(`${col.name}.zr`, colRhoBudget * 0.15);
              zeroRate = round4(
                clamp((zeros + sampleDiscreteGaussianForRho(1.0, zSpent, entropy)) / nums.length, 0, 1)
              );
            } else {
              zeroRate = round4(rawZr);
            }
            const hurdle = rawZr >= 0.15 && rawZr < 1.0;
            const active = (hurdle ? nums.filter((v) => v !== 0) : nums).sort((a, b) => a - b);
            if (active.length >= 2) {
              let qVals: number[];
              if (dp && ledger) {
                const qSpent = ledger.spend(`${col.name}.q`, colRhoBudget * 0.5);
                qVals = estimateJointExpQuantilesWithDpBounds(
                  active,
                  QUANTILE_GRID,
                  false,
                  kThreshold,
                  qSpent,
                  entropy
                );
              } else {
                qVals = QUANTILE_GRID.map((q) => sortedPercentile(active, q));
              }
              quantiles = QUANTILE_GRID.map((p, idx) => ({ p, value: round4(qVals[idx]) }));
              minVal = round4(qVals[0]);
              maxVal = round4(qVals[qVals.length - 1]);
              if (dp) {
                const sum = qVals.reduce((a, b) => a + b, 0);
                const mean = sum / qVals.length;
                const sumSq = qVals.reduce((a, b) => a + b * b, 0);
                meanVal = round4(mean);
                stdDevVal = round4(Math.sqrt(Math.max(0, sumSq / qVals.length - mean * mean)));
              } else {
                const sum = nums.reduce((a, b) => a + b, 0);
                const mean = sum / nums.length;
                const varSum = nums.reduce((a, b) => a + (b - mean) * (b - mean), 0);
                meanVal = round4(mean);
                stdDevVal = round4(nums.length > 1 ? Math.sqrt(varSum / (nums.length - 1)) : 0);
              }
            }
          }
        } else if (logicalType === 'TEMPORAL' && rawNonNull > 0) {
          const dtRes = await runner.queryRows(
            `SELECT CAST(MIN(${colIdent}) AS VARCHAR) AS mn, CAST(MAX(${colIdent}) AS VARCHAR) AS mx FROM ${sampleViewName} WHERE ${colIdent} IS NOT NULL`,
            1
          );
          const rawMin = dtRes.rows[0]?.mn ? String(dtRes.rows[0].mn).slice(0, 10) : null;
          const rawMax = dtRes.rows[0]?.mx ? String(dtRes.rows[0].mx).slice(0, 10) : null;
          if (rawMin && rawMax) {
            if (finding?.strategy === 'DATE_SHIFT') {
              minDate = `${rawMin.slice(0, 4)}-01-01`;
              maxDate = `${rawMax.slice(0, 4)}-12-31`;
            } else if (dp && ledger) {
              const s1 = clamp(
                sampleDiscreteGaussianForRho(1.0, ledger.spend(`${col.name}.dmin`, colRhoBudget * 0.12), entropy),
                -14,
                14
              );
              const s2 = clamp(
                sampleDiscreteGaussianForRho(1.0, ledger.spend(`${col.name}.dmax`, colRhoBudget * 0.12), entropy),
                -14,
                14
              );
              minDate = shiftIsoDate(rawMin, s1);
              maxDate = shiftIsoDate(rawMax, s2);
              if (maxDate < minDate) maxDate = minDate;
            } else {
              minDate = rawMin;
              maxDate = rawMax;
            }
          }
          if (rawNonNull >= 50) {
            const dowRes = await runner.queryRows(
              `SELECT EXTRACT(ISODOW FROM ${colIdent}) AS d, COUNT(*) AS cnt FROM ${sampleViewName} WHERE ${colIdent} IS NOT NULL GROUP BY 1`,
              10
            );
            const dowCounts = new Array<number>(7).fill(0);
            for (const r of dowRes.rows) {
              const idx = Number(r.d) - 1;
              if (idx >= 0 && idx < 7) dowCounts[idx] = Number(r.cnt ?? 0);
            }
            dayOfWeekWeights = normalizeSeasonalWeights(dowCounts, dp, ledger, colRhoBudget * 0.15, 1.25, entropy);

            const moRes = await runner.queryRows(
              `SELECT EXTRACT(MONTH FROM ${colIdent}) AS m, COUNT(*) AS cnt FROM ${sampleViewName} WHERE ${colIdent} IS NOT NULL GROUP BY 1`,
              15
            );
            const moCounts = new Array<number>(12).fill(0);
            for (const r of moRes.rows) {
              const idx = Number(r.m) - 1;
              if (idx >= 0 && idx < 12) moCounts[idx] = Number(r.cnt ?? 0);
            }
            monthOfYearWeights = normalizeSeasonalWeights(moCounts, dp, ledger, colRhoBudget * 0.15, 1.25, entropy);
          }
        } else if ((logicalType === 'TEXT' || logicalType === 'BOOLEAN') && rawNonNull > 0) {
          if (finding && req.privacy.suppressPiiHistograms) {
            histogramSuppressed = true;
            categoryCounts = undefined;
          } else if (rawDistinct <= maxEnum) {
            const catRes = await runner.queryRows(
              `SELECT CAST(${colIdent} AS VARCHAR) AS k, COUNT(*) AS cnt FROM ${sampleViewName} WHERE ${colIdent} IS NOT NULL GROUP BY 1 ORDER BY cnt DESC LIMIT ${maxEnum + 5}`,
              maxEnum + 5
            );
            const entries = catRes.rows.map((r) => ({ key: String(r.k ?? ''), count: Number(r.cnt ?? 0) }));
            categoryCounts = suppressAndNoiseCategories(entries, kThreshold, dp, ledger, colRhoBudget * 0.65, entropy);
          } else {
            histogramSuppressed = true;
            categoryCounts = undefined;
          }
        }

        columnProfiles.push({
          column: col.name,
          logicalType,
          nonNullCount: releasedNonNull,
          nullRate,
          distinctCount: releasedDistinct,
          zeroRate,
          min: minVal,
          max: maxVal,
          mean: meanVal,
          stdDev: stdDevVal,
          quantiles,
          categoryCounts: histogramSuppressed ? undefined : categoryCounts,
          minDate,
          maxDate,
          dayOfWeekWeights,
          monthOfYearWeights,
          detectedPiiStrategy: finding?.strategy ?? null,
          histogramSuppressed,
        });
      }

      tableProfiles.push({
        table: tableName,
        rowCount: releasedRowCount,
        profiledRows: observedSampleRows,
        columns: columnProfiles,
        correlations: [],
        nullGroups: [],
        cardinalities: [],
        categoricalDeps: [],
        timeSeries: [],
      });
    } finally {
      await runner.exec(`DROP VIEW IF EXISTS ${sampleViewName}`).catch(() => {});
      await runner.exec(`DROP VIEW IF EXISTS ${viewName}`).catch(() => {});
      await runner.dropFile(virtualName).catch(() => {});
    }
  }

  return {
    schemaVersion: 1,
    generatedAt: new Date().toISOString(),
    sourceKind: 'BROWSER_WASM',
    privacy: req.privacy,
    tables: tableProfiles,
    piiFindings,
    notes,
    privacyEnvelope:
      dp && ledger
        ? {
            trustTier: 'CLIENT_SELF_ATTESTED_ZCDP',
            zcdpReceipt: ledger.receipt(),
            algorithmVersion: BROWSER_PRIVACY_ALGORITHM_VERSION,
          }
        : {
            trustTier: 'NON_DP_SUMMARY',
            zcdpReceipt: null,
            algorithmVersion: BROWSER_PRIVACY_ALGORITHM_VERSION,
          },
  };
}
