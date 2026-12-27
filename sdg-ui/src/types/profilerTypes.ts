import type { PrivacyProfileEnvelope } from './privacyTypes';
import type { ProjectConfig } from './rulesTypes';
import type { MaskStrategy } from './runAndMaskingTypes';
import type { ValidationIssue } from './schemaTypes';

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

export interface JoinSketchEstimate {
  parentTable: string;
  fkColumns: string[];
  distinctChildFkValues: number;
  distinctParentPkValues: number;
  nullFkCount: number;
  matchedChildRowRatio: number;
  fanoutP50: number;
  fanoutP95: number;
  fanoutMax: number;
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
  joinSketches?: JoinSketchEstimate[];
}

export interface StatisticalProfile {
  schemaVersion: number;
  generatedAt: string;
  sourceKind: string;
  dialect?: string | null;
  privacy: PrivacySettings;
  tables: TableStatProfile[];
  piiFindings: PiiFinding[];
  joinSketches?: JoinSketchEstimate[];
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
