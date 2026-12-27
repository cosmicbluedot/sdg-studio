import type { ChaosManifest } from './chaosAndPackTypes';
import type { RunApprovalMetadata, SubsetExecutionMode } from './opsTypes';
import type { PrivacyProfileEnvelope } from './privacyTypes';
import type { ProjectConfig } from './rulesTypes';
import type { DialectType, ExportFormat, TableMode, ValidationIssue } from './schemaTypes';

export type FkHandlingMode = 'FK_COHERENT' | 'DISABLE_TARGET_FKS' | 'IGNORE_FKS';

export interface FpeColumnConfig {
  tweak?: string | null;
  preservePrefix?: number | null;
  preserveSuffix?: number | null;
  preserveCheckDigit?: boolean | null;
  minValue?: number | null;
  maxValue?: number | null;
}

export type SubsetSampleMode = 'PERCENT' | 'ROW_COUNT' | 'WHERE_ONLY';

export interface SubsetConfig {
  enabled: boolean;
  anchorTable?: string | null;
  mode?: SubsetSampleMode;
  percent?: number | null;
  rowCount?: number | null;
  whereClause?: string | null;
  maxAnchorRows?: number | null;
  includeDownward?: boolean;
  includeUpward?: boolean;
  includeSelfRefAncestors?: boolean;
  maxDownwardDepth?: number | null;
  maxChildrenPerParent?: number | null;
  maxRowsPerTable?: number | null;
  fullCopyTables?: string[];
  excludedTables?: string[];
  seed?: number | null;
  executionMode?: SubsetExecutionMode;
}

export interface PlannedSubsetTable {
  table: string;
  role: 'ANCHOR' | 'DOWNWARD_CHILD' | 'UPWARD_PARENT' | 'DOWNWARD_AND_UPWARD' | 'FULL_COPY' | string;
  depth: number;
  hasPrimaryKey: boolean;
  primaryKeyColumns: string[];
  reason: string;
}

export interface SubsetTraversalEdge {
  fromTable: string;
  toTable: string;
  direction: 'DOWN' | 'UP' | 'SELF_UP' | string;
  fkColumns: string[];
  fkName: string;
  selfRef: boolean;
  logical: boolean;
}

export interface StaticSubsetPlan {
  anchorTable: string;
  mode: SubsetSampleMode;
  tables: PlannedSubsetTable[];
  edges: SubsetTraversalEdge[];
  warnings: string[];
  hasCycles: boolean;
  hasSelfReferences: boolean;
}

export interface SubsetEstimate {
  anchorTable: string;
  mode: SubsetSampleMode;
  tables: PlannedSubsetTable[];
  sourceRowCounts: Record<string, number>;
  selectedRowCounts: Record<string, number>;
  totalSourceRows: number;
  totalSelectedRows: number;
  reductionPct: number;
  truncatedTables: string[];
  warnings: string[];
  hasCycles: boolean;
  hasSelfReferences: boolean;
  zeroOrphanGuaranteed: boolean;
}

export interface FpePreviewRow {
  original: string;
  masked: string | null;
  decrypted: string | null;
  formatPreserved: boolean;
  roundTripOk: boolean;
  luhnValid?: boolean | null;
  ibanValid?: boolean | null;
}

export interface FpePreviewResponse {
  strategy: MaskStrategy;
  effectiveTweak?: string | null;
  reversible: boolean;
  collisionFreeInSample: boolean;
  rows: FpePreviewRow[];
}

export interface MaskingConfig {
  fkMode?: FkHandlingMode;
  revalidateConstraints?: boolean;
  preserveSourceIds?: boolean;
  defaultMaxRowsPerTable?: number;
  batchCommitSize?: number;
  parallelism?: number;
  seed?: number;
  includedTables?: string[];
  tableWhereClauses?: Record<string, string>;
  tableRowLimits?: Record<string, number>;
  tables?: Record<string, Record<string, MaskStrategy>>;
  fpeOptions?: Record<string, Record<string, FpeColumnConfig>>;
  subset?: SubsetConfig | null;
}

export interface PreviewResponse {
  table: string;
  columns: string[];
  rows: Record<string, unknown>[];
}

export interface AssertionResult {
  name: string;
  table: string;
  passed: boolean;
  details: string;
}

export interface ColumnFidelity {
  table: string;
  column: string;
  distribution: string;
  sampleCount: number;
  targetMedian: number;
  observedMedian: number;
  targetP10: number;
  observedP10: number;
  targetP90: number;
  observedP90: number;
  ksDistance: number;
  fidelityScorePct: number;
  status: 'PASS' | 'DRIFT' | 'LOW_SAMPLE';
  binMin?: number | null;
  binMax?: number | null;
  targetBins?: number[] | null;
  observedBins?: number[] | null;
}

export interface CorrelationFidelity {
  table: string;
  ruleName: string;
  columnA: string;
  columnB: string;
  pairCount: number;
  targetR: number;
  observedR: number;
  fidelityScorePct: number;
  status: 'PASS' | 'DRIFT' | 'LOW_SAMPLE';
  tailDegreesOfFreedom?: number | null;
  observedJointTailPct?: number | null;
}

export interface CategoryShare {
  label: string;
  expectedPct: number;
  observedPct: number;
}

export interface CategoricalFidelity {
  table: string;
  column: string;
  sampleCount: number;
  totalVariationDistance: number;
  fidelityScorePct: number;
  status: 'PASS' | 'DRIFT' | 'LOW_SAMPLE';
  topExpected: string;
  topObserved: string;
  shares?: CategoryShare[];
}

export interface SeasonalFidelity {
  table: string;
  column: string;
  distribution: string;
  sampleCount: number;
  totalVariationDistance: number;
  fidelityScorePct: number;
  status: 'PASS' | 'DRIFT' | 'LOW_SAMPLE';
}

export interface RuleFidelity {
  table: string;
  ruleType:
    | 'NULL_GROUP'
    | 'TIME_SERIES'
    | 'CAT_DEP'
    | 'CARDINALITY'
    | 'DAY_LAG'
    | 'XOR_SPLIT'
    | 'COND_CARDINALITY'
    | 'LIFECYCLE'
    | 'STATE_MACHINE'
    | 'SIBLING_SPLIT'
    | string;
  ruleName: string;
  targetSummary: string;
  observedSummary: string;
  sampleCount: number;
  fidelityScorePct?: number | null;
  status: 'PASS' | 'DRIFT' | 'LOW_SAMPLE' | 'INFO';
}

export interface StatisticalFidelitySummary {
  overallScorePct: number | null;
  columnCurves: ColumnFidelity[];
  correlations: CorrelationFidelity[];
  categoricals?: CategoricalFidelity[];
  seasonals?: SeasonalFidelity[];
  rules?: RuleFidelity[];
  diagnostics: string[];
}

export interface QualityReport {
  projectName: string;
  seed: number;
  durationMs: number;
  totalRowsGenerated: number;
  rowsPerSecond: number;
  allForeignKeysVerified: boolean;
  tables: {
    table: string;
    mode: TableMode;
    rowsGenerated: number;
    deferredUpdates: number;
    scenarioCounts: Record<string, number>;
  }[];
  assertions?: AssertionResult[];
  allAssertionsPassed?: boolean;
  statisticalFidelity?: StatisticalFidelitySummary | null;
  chaosManifest?: ChaosManifest | null;
}

export interface DriverDialectStatus {
  dialect: DialectType;
  displayName: string;
  available: boolean;
  driverClass?: string | null;
  sampleJarHint: string;
  bulkLoaderCapability?: string;
}

export type BulkLoadMode = 'AUTO' | 'NATIVE_ONLY' | 'JDBC_BATCH';

export interface TableLoadStats {
  table: string;
  loader: string;
  rows: number;
  durationMs: number;
  rowsPerSecond: number;
  fallbackReason?: string | null;
}

export interface BulkLoadReport {
  requestedMode: BulkLoadMode;
  totalRows: number;
  durationMs: number;
  rowsPerSecond: number;
  tables: TableLoadStats[];
  notes: string[];
}

export interface DriversResponse {
  dialects: DriverDialectStatus[];
  uploadedJars: string[];
}

export interface ExportedFileInfo {
  path: string;
  category: string;
  sizeBytes: number;
}

export interface JdbcTargetSpec {
  jdbcUrl: string;
  username: string;
  password: string;
  loadMode: 'APPEND' | 'CLEAN_AND_LOAD';
  allowProdOverride?: boolean;
  bulkLoadMode?: BulkLoadMode;
  allowLocalInfile?: boolean;
  provisionMissingTables?: boolean;
}

export interface RunStatusResponse extends RunApprovalMetadata {
  runId: string;
  workspace: string;
  triggeredBy?: string;
  status: string;
  startedAt: string;
  finishedAt: string | null;
  formats: ExportFormat[];
  currentTable: string | null;
  rowsEmitted: number;
  estimatedTargetRows?: number;
  completedTables?: number;
  totalTables?: number;
  hasManifest: boolean;
  manifestDataSources?: string[];
  exportedFiles: string[];
  fileDetails?: ExportedFileInfo[];
  qualityReport: QualityReport | null;
  postLoadCounts?: Record<string, number>;
  copyMaskAudit?: CopyMaskAudit | null;
  bulkLoadReport?: BulkLoadReport | null;
  chaosManifest?: ChaosManifest | null;
  error: string | null;
}

export type MaskStrategy =
  | 'FIRST_NAME'
  | 'LAST_NAME'
  | 'FULL_NAME'
  | 'EMAIL'
  | 'EMAIL_PRESERVE_DOMAIN'
  | 'PHONE'
  | 'SSN'
  | 'ADDRESS'
  | 'CITY'
  | 'ZIP'
  | 'COMPANY'
  | 'ACCOUNT_CODE'
  | 'CREDIT_CARD'
  | 'DATE_SHIFT'
  | 'NUMERIC_NOISE'
  | 'NULLIFY'
  | 'CONSTANT'
  | 'TEXT_REDACT'
  | 'HASH_PRESERVE_FORMAT'
  | 'FPE_FORMAT'
  | 'FPE_CREDIT_CARD'
  | 'FPE_SSN'
  | 'FPE_IBAN'
  | 'FPE_INTEGER';

export interface DetectedPiiColumn {
  table: string;
  column: string;
  strategy: MaskStrategy;
}

export interface GraphPreviewResponse {
  tables: PreviewResponse[];
}

export interface CopyMaskAudit {
  totalRowsCopied: number;
  totalValuesMasked: number;
  piiLeakChecksFailed: number;
  durationMs?: number;
  rowsPerSecond?: number;
  parallelismUsed?: number;
  fkMode: FkHandlingMode;
  rowsByTable: Record<string, number>;
  maskedColumns: string[];
  warnings: string[];
  bulkLoadReport?: BulkLoadReport | null;
}

export interface CopyMaskResponse {
  runId: string;
  totalRowsCopied: number;
  totalValuesMasked: number;
  piiLeakChecksFailed: number;
  durationMs?: number;
  rowsPerSecond?: number;
  parallelismUsed?: number;
  fkMode: FkHandlingMode;
  rowsByTable: Record<string, number>;
  maskedColumns: string[];
  warnings: string[];
  exportedFiles: string[];
  bulkLoadReport?: BulkLoadReport | null;
}

export interface CopyMaskTablePreview {
  table: string;
  columns: string[];
  maskedColumns: string[];
  maskedRows: Record<string, unknown>[];
  sourcePreviewed: number;
  piiLeaksDetected: number;
  targetTableExists: boolean;
  targetWarnings: string[];
}

export interface CopyMaskDryRunPreview {
  fkMode: FkHandlingMode;
  targetChecked: boolean;
  zeroPiiLeakVerified: boolean;
  plannedFkStatements: string[];
  tables: CopyMaskTablePreview[];
}

export function isCopyMaskRun(run: RunStatusResponse): boolean {
  return Boolean(run.copyMaskAudit) || run.runId.startsWith('mask-');
}

export function formatRunTitle(run: RunStatusResponse, sequenceNumber?: number): string {
  const base = isCopyMaskRun(run) ? 'Copy & Mask' : 'Synthetic Generate';
  return sequenceNumber != null ? `${base} #${sequenceNumber}` : `${base} Run`;
}

// --- Zero-PII Profiler & Auto-PII ---

export interface PrivacySettings {
  differentialPrivacyEnabled: boolean;
  epsilon?: number | null;
  kAnonymityThreshold: number;
  maxEnumCardinality: number;
  maxSampleRowsPerTable: number;
  suppressPiiHistograms: boolean;
  seed: number;
}

export interface PiiFinding {
  table: string;
  column: string;
  strategy: MaskStrategy;
  category: string;
  sensitivity: 'HIGH' | 'MEDIUM' | 'LOW' | string;
  confidence: number;
  source: 'NAME' | 'CONTENT' | 'NAME_AND_CONTENT' | string;
  reason: string;
  suggestedGeneratorType?: string | null;
  suggestedProvider?: string | null;
}

export interface ColumnStatProfile {
  column: string;
  logicalType: string;
  nonNullCount: number;
  nullRate: number;
  distinctCount: number;
  zeroRate?: number | null;
  min?: number | null;
  max?: number | null;
  mean?: number | null;
  stdDev?: number | null;
  quantiles?: { p: number; value: number }[] | null;
  recommendedDistribution?: string | null;
  fitScorePct?: number | null;
  categoryCounts?: Record<string, number> | null;
  minDate?: string | null;
  maxDate?: string | null;
  dayOfWeekWeights?: number[] | null;
  monthOfYearWeights?: number[] | null;
  hourOfDayWeights?: number[] | null;
  detectedPiiStrategy?: string | null;
  histogramSuppressed: boolean;
}

export interface TableStatProfile {
  table: string;
  rowCount: number;
  profiledRows: number;
  columns: ColumnStatProfile[];
  correlations: { columnA: string; columnB: string; r: number; pairCount: number; crossTable: boolean }[];
  nullGroups: { columns: string[]; coNullRate: number; jaccard: number; support: number }[];
  cardinalities: {
    parentTable: string;
    fkColumns: string[];
    min: number;
    max: number;
    mean: number;
    variance: number;
    recommendedDistribution: string;
    dispersion?: number | null;
    parentCount: number;
  }[];
  categoricalDeps: {
    givenColumns: string[];
    targetColumn: string;
    conditionalCounts: Record<string, Record<string, number>>;
    cramersV: number;
    support: number;
  }[];
  timeSeries: {
    column: string;
    partitionBy?: string | null;
    lag1Autocorrelation: number;
    meanDelta: number;
    shockStdDev: number;
    pairCount: number;
  }[];
}

export interface StatisticalProfile {
  schemaVersion: number;
  generatedAt: string;
  sourceKind: string;
  dialect?: string | null;
  privacy: PrivacySettings;
  tables: TableStatProfile[];
  piiFindings: PiiFinding[];
  notes: string[];
  privacyEnvelope?: PrivacyProfileEnvelope | null;
}

export interface ProfileApplyOptions {
  applyCurves: boolean;
  applyCategories: boolean;
  applyNullRates: boolean;
  applySeasonality: boolean;
  applyCorrelations: boolean;
  applyNullGroups: boolean;
  applyCardinalities: boolean;
  applyCategoricalDeps: boolean;
  applyTimeSeries: boolean;
  applyAutoPii: boolean;
  applyMaskingPolicy: boolean;
  overwriteExisting: boolean;
}

export interface ApplyProfileResult {
  updatedConfig: ProjectConfig;
  countsByKind: Record<string, number>;
  appliedSummaries: string[];
  remainingIssues: ValidationIssue[];
}

export interface ProfileResponse {
  profile: StatisticalProfile;
  applyResult: ApplyProfileResult;
  saved: boolean;
}

export interface AutoPiiResponse {
  config: ProjectConfig;
  generationRulesAdded: number;
  maskingRulesAdded: number;
  details: string[];
  issues: ValidationIssue[];
}
