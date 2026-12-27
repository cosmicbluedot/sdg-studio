import type { api } from '../../api';
import type { PiiPolicyReport } from '../../api/runsApi';
import {
  type CopyMaskResumeFields,
  type DataSourceConfig,
  type ExportFormat,
  type FpeColumnConfig,
  formatTableId,
  type MaskingConfig,
  type MaskStrategy,
  type ProjectConfig,
  type RunStatusResponse,
  resolveProjectScope,
  type TableDef,
} from '../../types';
import { isFpeStrategy, type SessionCreds } from './copyMaskConstants';
import { applyCopyMaskResumeOptions } from './copyMaskPayloadHelper';

export function buildDefaultMaskingConfig(chunkCommitSize?: number): MaskingConfig {
  return {
    fkMode: 'FK_COHERENT',
    revalidateConstraints: false,
    preserveSourceIds: true,
    defaultMaxRowsPerTable: 5000,
    batchCommitSize: chunkCommitSize ?? 2000,
    parallelism: 4,
    includedTables: [],
    tableWhereClauses: {},
    tableRowLimits: {},
    tables: {},
  };
}

export interface MigrationScopeResolution {
  ids: Set<string>;
  fkParentIds: Set<string>;
  isSubset: boolean;
}

export function resolveMigrationScope(
  scopedTables: TableDef[],
  effectiveIncludedTables: string[],
  fkMode?: MaskingConfig['fkMode']
): MigrationScopeResolution {
  if (effectiveIncludedTables.length === 0) {
    const allIds = new Set(scopedTables.map((t) => formatTableId(t.id)));
    return { ids: allIds, fkParentIds: new Set<string>(), isSubset: false };
  }
  const resolved = resolveProjectScope(scopedTables, effectiveIncludedTables);
  if ((fkMode ?? 'FK_COHERENT') === 'FK_COHERENT') {
    return { ids: resolved.corePlusFkIds, fkParentIds: resolved.fkDepIds, isSubset: true };
  }
  return { ids: resolved.coreIds, fkParentIds: new Set<string>(), isSubset: true };
}

export function countScopedPiiColumns(
  maskingTables: Record<string, Record<string, MaskStrategy>> | undefined,
  scope: MigrationScopeResolution
): number {
  return Object.entries(maskingTables ?? {})
    .filter(([tbl]) => !scope.isSubset || scope.ids.has(tbl))
    .reduce((sum, [, cols]) => sum + Object.keys(cols ?? {}).length, 0);
}

export function filterScopedPiiTables(
  scopedTables: TableDef[],
  search: string,
  filter: 'selected' | 'all' | 'pii' | 'blockers',
  maskingTables: Record<string, Record<string, MaskStrategy>> | undefined,
  scope: MigrationScopeResolution,
  blockerTableKeys?: Set<string>
): TableDef[] {
  const q = search.trim().toLowerCase();
  return scopedTables.filter((t) => {
    const fq = formatTableId(t.id);
    if (q && !fq.toLowerCase().includes(q)) return false;
    if (filter === 'selected' && !scope.ids.has(fq)) return false;
    if (filter === 'pii') return Object.keys(maskingTables?.[fq] ?? {}).length > 0;
    if (filter === 'blockers') return Boolean(blockerTableKeys?.has(fq.toUpperCase()));
    return true;
  });
}

export function mergeDetectedPiiMasks(
  existingTables: Record<string, Record<string, MaskStrategy>> | undefined,
  detected: { table: string; column: string; strategy: MaskStrategy }[],
  scope: MigrationScopeResolution
): { tables: Record<string, Record<string, MaskStrategy>>; scopedCount: number; addedCount: number } {
  const scopedDetected = scope.isSubset ? detected.filter((d) => scope.ids.has(d.table)) : detected;
  const nextTables: Record<string, Record<string, MaskStrategy>> = { ...(existingTables ?? {}) };
  let addedCount = 0;
  for (const d of scopedDetected) {
    nextTables[d.table] = { ...(nextTables[d.table] ?? {}) };
    if (!nextTables[d.table][d.column]) {
      nextTables[d.table][d.column] = d.strategy;
      addedCount++;
    }
  }
  return { tables: nextTables, scopedCount: scopedDetected.length, addedCount };
}

export function buildAutoMaskPatch(
  existingTables: Record<string, Record<string, MaskStrategy>> | undefined,
  targets: { table: string; column: string; strategy: MaskStrategy }[]
): { tables: Record<string, Record<string, MaskStrategy>>; addedCount: number } {
  const nextTables: Record<string, Record<string, MaskStrategy>> = { ...(existingTables ?? {}) };
  let addedCount = 0;
  for (const item of targets) {
    nextTables[item.table] = { ...(nextTables[item.table] ?? {}) };
    if (!nextTables[item.table][item.column]) {
      nextTables[item.table][item.column] = item.strategy;
      addedCount++;
    }
  }
  return { tables: nextTables, addedCount };
}

const ARTIFACT_PREVIEW_MAX_BYTES = 65_536;
const ARTIFACT_PREVIEW_MAX_LINES = 250;

export interface FetchedArtifactPreview {
  path: string;
  content: string;
  truncated: boolean;
  serverTruncated?: boolean;
  totalBytes?: number | null;
  shownLines?: number;
}

export async function fetchRunArtifactPreview(runId: string, relPath: string): Promise<FetchedArtifactPreview> {
  const res = await fetch(
    `/api/v1/runs/${encodeURIComponent(runId)}/files/${relPath}?maxBytes=${ARTIFACT_PREVIEW_MAX_BYTES}`
  );
  if (!res.ok) throw new Error(`${res.status} ${res.statusText}`);
  const serverTruncated = res.headers?.get?.('X-SDG-Truncated') === 'true';
  const totalBytesRaw = res.headers?.get?.('X-SDG-Total-Bytes');
  const parsedTotal = totalBytesRaw ? Number(totalBytesRaw) : Number.NaN;
  const totalBytes = Number.isFinite(parsedTotal) && parsedTotal >= 0 ? parsedTotal : null;

  const text = await res.text();
  let lines = text.split('\n');
  if (serverTruncated && lines.length > 1) {
    // Drop the trailing partial line sliced at the 64 KB byte boundary
    lines = lines.slice(0, -1);
  }
  const lineTruncated = lines.length > ARTIFACT_PREVIEW_MAX_LINES;
  const shown = lineTruncated ? lines.slice(0, ARTIFACT_PREVIEW_MAX_LINES) : lines;
  const truncated = serverTruncated || lineTruncated;
  return {
    path: relPath,
    content: shown.join('\n'),
    truncated,
    serverTruncated,
    totalBytes,
    shownLines: shown.length,
  };
}

export function buildColumnMaskPatch(
  masking: MaskingConfig,
  tableFq: string,
  colName: string,
  strategy: MaskStrategy | null
): Pick<MaskingConfig, 'tables' | 'fpeOptions'> {
  const curTables = { ...(masking.tables ?? {}) };
  const curCols = { ...(curTables[tableFq] ?? {}) };
  if (strategy === null) delete curCols[colName];
  else curCols[colName] = strategy;
  if (Object.keys(curCols).length === 0) delete curTables[tableFq];
  else curTables[tableFq] = curCols;

  let nextFpe = masking.fpeOptions;
  if (!isFpeStrategy(strategy) && nextFpe?.[tableFq]?.[colName]) {
    const clonedFpe = { ...nextFpe };
    const cols = { ...clonedFpe[tableFq] };
    delete cols[colName];
    if (Object.keys(cols).length === 0) delete clonedFpe[tableFq];
    else clonedFpe[tableFq] = cols;
    nextFpe = clonedFpe;
  }
  return { tables: curTables, fpeOptions: nextFpe };
}

export function buildColumnFpePatch(
  masking: MaskingConfig,
  tableFq: string,
  colName: string,
  cfg: FpeColumnConfig | null
): Pick<MaskingConfig, 'fpeOptions'> {
  const cur = { ...(masking.fpeOptions ?? {}) };
  const cols = { ...(cur[tableFq] ?? {}) };
  if (cfg === null) delete cols[colName];
  else cols[colName] = cfg;
  if (Object.keys(cols).length === 0) delete cur[tableFq];
  else cur[tableFq] = cols;
  return { fpeOptions: cur };
}

export function buildClearTableMasksPatch(
  masking: MaskingConfig,
  tableFq: string
): Pick<MaskingConfig, 'tables' | 'fpeOptions'> {
  const next = { ...(masking.tables ?? {}) };
  delete next[tableFq];
  const nextFpe = { ...(masking.fpeOptions ?? {}) };
  delete nextFpe[tableFq];
  return { tables: next, fpeOptions: nextFpe };
}

export interface DryRunRequestParams {
  effectiveSources: DataSourceConfig[];
  multiDataSource: boolean;
  creds: SessionCreds;
  formats: ExportFormat[];
  masking: MaskingConfig;
  config: ProjectConfig;
  maskSecret: string;
  effectiveIncludedTables: string[];
}

export function buildDryRunPreviewRequest({
  effectiveSources,
  multiDataSource,
  creds,
  formats,
  masking,
  config,
  maskSecret,
  effectiveIncludedTables,
}: DryRunRequestParams): Parameters<typeof api.previewCopyAndMask>[1] {
  const dsObj = effectiveSources.find((d) => d.id === creds.sourceDsId);
  return {
    sourceDataSourceId: multiDataSource ? creds.sourceDsId : undefined,
    sourceJdbcUrl: creds.sourceUrl.trim(),
    sourceUsername: creds.sourceUser,
    sourcePassword: creds.sourcePass,
    sourceDialect: dsObj?.dialect,
    targetJdbcUrl: formats.includes('JDBC') && creds.targetUrl.trim() ? creds.targetUrl.trim() : undefined,
    targetUsername: creds.targetUser,
    targetPassword: creds.targetPass,
    fkMode: masking.fkMode ?? 'FK_COHERENT',
    seed: masking.seed ?? config.seed,
    maskSecret: maskSecret || undefined,
    sampleRows: 5,
    includedTables: effectiveIncludedTables,
    tableWhereClauses: masking.tableWhereClauses,
    masksByTable: masking.tables,
    subset: masking.subset ?? undefined,
    fpeOptions: masking.fpeOptions,
  };
}

export interface StartMigrationRequestParams extends DryRunRequestParams {
  pluginFormats?: string[];
  allowProdOverride: boolean;
  allowSameDatabase: boolean;
  bulkLoadMode: 'AUTO' | 'NATIVE_ONLY' | 'JDBC_BATCH';
  allowLocalInfile: boolean;
  generateBulkScripts: boolean;
  resumeOptions?: CopyMaskResumeFields;
}

export function buildStartMigrationRequest({
  effectiveSources,
  multiDataSource,
  creds,
  formats,
  pluginFormats,
  masking,
  config,
  maskSecret,
  effectiveIncludedTables,
  allowProdOverride,
  allowSameDatabase,
  bulkLoadMode,
  allowLocalInfile,
  generateBulkScripts,
  resumeOptions,
}: StartMigrationRequestParams): Parameters<typeof api.startCopyAndMask>[1] {
  const dsObj = effectiveSources.find((d) => d.id === creds.sourceDsId);
  return applyCopyMaskResumeOptions(
    {
      sourceDataSourceId: multiDataSource ? creds.sourceDsId : undefined,
      sourceJdbcUrl: creds.sourceUrl.trim(),
      sourceUsername: creds.sourceUser,
      sourcePassword: creds.sourcePass,
      sourceDialect: dsObj?.dialect,
      targetJdbcUrl: formats.includes('JDBC') ? creds.targetUrl.trim() : undefined,
      targetUsername: creds.targetUser,
      targetPassword: creds.targetPass,
      targetLoadMode: creds.targetLoadMode,
      allowProdOverride,
      allowSameDatabase,
      fkMode: masking.fkMode ?? 'FK_COHERENT',
      revalidateConstraints: Boolean(masking.revalidateConstraints),
      preserveSourceIds: masking.preserveSourceIds ?? true,
      formats,
      pluginFormats: pluginFormats && pluginFormats.length > 0 ? pluginFormats : undefined,
      seed: masking.seed ?? config.seed,
      maskSecret: maskSecret || undefined,
      maxRowsPerTable: masking.defaultMaxRowsPerTable ?? 5000,
      batchCommitSize: masking.batchCommitSize ?? config.chunkCommitSize ?? 2000,
      parallelism: masking.parallelism ?? 4,
      includedTables: effectiveIncludedTables,
      tableWhereClauses: masking.tableWhereClauses,
      tableRowLimits: masking.tableRowLimits,
      masksByTable: masking.tables,
      subset: masking.subset ?? undefined,
      fpeOptions: masking.fpeOptions,
      bulkLoadMode: formats.includes('JDBC') ? bulkLoadMode : undefined,
      allowLocalInfile: formats.includes('JDBC') ? allowLocalInfile : undefined,
      generateBulkScripts: formats.includes('CSV') && generateBulkScripts ? true : undefined,
    },
    resumeOptions
  );
}

export function validateMigrationLaunch(
  creds: SessionCreds,
  formats: ExportFormat[],
  policyReport?: PiiPolicyReport | null,
  pluginFormats?: string[]
): { title: string; message: string } | null {
  if (!creds.sourceUrl.trim()) {
    return { title: 'Source JDBC URL required', message: 'Enter a Source JDBC URL in Step 1.' };
  }
  if (formats.length === 0 && (pluginFormats?.length ?? 0) === 0) {
    return { title: 'Select Output Format', message: 'Pick at least one output format.' };
  }
  if (formats.includes('JDBC') && !creds.targetUrl.trim()) {
    return { title: 'Target JDBC URL required', message: 'Enter a Target Dev/QA JDBC URL in Step 1.' };
  }
  const unmaskedBlockers = policyReport?.unmaskedBlockers ?? 0;
  if (unmaskedBlockers > 0) {
    return {
      title: 'PII Policy Gate blocked launch',
      message: `Mask or exempt ${unmaskedBlockers} detected PII column${unmaskedBlockers === 1 ? '' : 's'} to unlock launch.`,
    };
  }
  return null;
}

export function formatMigrationTerminalNotice(
  update: RunStatusResponse
): { title: string; message: string; color: 'teal' | 'red' | 'gray' } | null {
  if (update.status === 'CANCELLED') {
    return {
      title: 'Migration Cancelled',
      message: `Run ${update.runId} was cancelled.`,
      color: 'gray',
    };
  }
  if (update.status !== 'COMPLETED' && update.status !== 'FAILED') return null;
  return {
    title: update.status === 'COMPLETED' ? 'Migration Complete' : 'Migration Failed',
    message:
      update.status === 'COMPLETED'
        ? `Copied ${(update.copyMaskAudit?.totalRowsCopied ?? update.rowsEmitted).toLocaleString()} rows & masked ${(update.copyMaskAudit?.totalValuesMasked ?? 0).toLocaleString()} PII values.`
        : (update.error ?? 'Unknown error'),
    color: update.status === 'COMPLETED' ? 'teal' : 'red',
  };
}

export function buildRollbackRequest(
  creds: SessionCreds,
  multiDataSource: boolean
): Parameters<typeof api.rollbackRun>[1] {
  const dsKey = multiDataSource ? creds.sourceDsId : 'default';
  return {
    jdbcUrl: creds.targetUrl.trim(),
    username: creds.targetUser,
    password: creds.targetPass,
    jdbcTargets: {
      [dsKey]: {
        jdbcUrl: creds.targetUrl.trim(),
        username: creds.targetUser,
        password: creds.targetPass,
        loadMode: creds.targetLoadMode,
      },
    },
  };
}
