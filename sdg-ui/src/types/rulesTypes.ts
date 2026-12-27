import type { ChaosConfig, HolidayCalendarConfig } from './chaosAndPackTypes';
import type { MaskingConfig } from './runAndMaskingTypes';
import type {
  DataSourceConfig,
  DialectType,
  GeneratorType,
  LogicalForeignKeyConfig,
  TableMode,
  ValidationIssue,
} from './schemaTypes';

export interface WeightedValue {
  value: string;
  weight: number;
}

export interface QuantilePoint {
  p: number;
  value: number;
}

export interface AnomalyWindowConfig {
  label?: string;
  startDate: string;
  endDate: string;
  multiplier?: number;
}

export type SeasonalPreset =
  'CUSTOM' | 'BUSINESS_HOURS' | 'MONTH_END_SURGE' | 'Q4_RETAIL' | 'WEEKEND_HEAVY' | 'GROWTH_TREND';

export interface SeasonalPatternConfig {
  preset?: SeasonalPreset;
  dayOfWeekWeights?: number[];
  hourOfDayWeights?: number[];
  monthOfYearWeights?: number[];
  trendPerYear?: number;
  monthEndBoost?: number;
  anomalyWindows?: AnomalyWindowConfig[];
}

export interface CorrelationPairConfig {
  columnA: string;
  columnB: string;
  r: number;
}

export interface WhatIfOverlayConfig {
  enabled?: boolean;
  shiftPct?: number;
  spreadMultiplier?: number;
  outlierRate?: number;
  outlierMinMultiplier?: number;
  outlierMaxMultiplier?: number;
}

export interface NullGroupConfig {
  name?: string;
  columns: string[];
  nullRate?: number;
  when?: string;
  inverseWhenFalse?: boolean;
}

export interface TimeSeriesDriftConfig {
  name?: string;
  column: string;
  partitionBy?: string;
  autocorrelation?: number;
  driftPerStep?: number;
  driftPctPerStep?: number;
  shockStdDev?: number;
  min?: number;
  max?: number;
  initialValue?: number;
  initialExpression?: string;
}

export interface CategoricalDependencyConfig {
  name?: string;
  givenColumns: string[];
  targetColumn: string;
  distributions: Record<string, WeightedValue[]>;
}

export interface OrderConstraintConfig {
  lowerColumn: string;
  upperColumn: string;
  strict?: boolean;
}

export interface LinkedColumnsConfig {
  name?: string;
  columns: string[];
  parentColumns?: string[];
  correlations: CorrelationPairConfig[];
  withinParentConsistency?: number;
  tailDegreesOfFreedom?: number;
  autoRepairMatrix?: boolean;
  orderConstraints?: OrderConstraintConfig[];
}

export interface BracketTier {
  upTo?: number | null;
  rate?: number;
  flatFee?: number;
}

export interface ConditionalBranchConfig {
  when: string;
  thenRule?: ColumnRuleConfig;
}

export interface WeightedVariantConfig {
  label?: string;
  weight?: number;
  rule?: ColumnRuleConfig;
}

export interface ColumnRuleConfig {
  template?: string;
  type?: GeneratorType;
  nullRate?: number;
  unique?: boolean;
  edgeCaseRate?: number;
  mask?: string;
  regex?: string;
  start?: number;
  step?: number;
  format?: string;
  minLength?: number;
  maxLength?: number;
  charset?: string;
  values?: WeightedValue[];
  min?: number;
  max?: number;
  scale?: number;
  distribution?:
    | 'UNIFORM'
    | 'NORMAL'
    | 'LOG_NORMAL'
    | 'EMPIRICAL'
    | 'POISSON'
    | 'NEGATIVE_BINOMIAL'
    | 'BETA'
    | 'PARETO'
    | 'EXPONENTIAL'
    | 'RECENT_WEIGHTED'
    | 'SEASONAL';
  mean?: number;
  stdDev?: number;
  median?: number;
  p10?: number;
  p90?: number;
  alpha?: number;
  beta?: number;
  dispersion?: number;
  zeroRate?: number;
  quantiles?: QuantilePoint[];
  whatIf?: WhatIfOverlayConfig;
  seasonalPattern?: SeasonalPatternConfig;
  startDate?: string;
  endDate?: string;
  businessDaysOnly?: boolean;
  afterColumn?: string;
  minDays?: number;
  maxDays?: number;
  asNumber?: boolean;
  payloadFormat?: string;
  payloadTemplate?: string;
  provider?: string;
  expression?: string;
  when?: string;
  thenRule?: ColumnRuleConfig;
  cases?: ConditionalBranchConfig[];
  elseRule?: ColumnRuleConfig;
  variants?: WeightedVariantConfig[];
  inputColumn?: string;
  brackets?: BracketTier[];
  constantValue?: string;
  customRuleType?: string | null;
  customRuleParams?: Record<string, unknown>;
}

export interface LookupGroupConfig {
  csvFile: string;
  columnMapping: Record<string, string>;
  weightColumn?: string;
}

export interface Scd2Config {
  entityKeyColumn?: string;
  effectiveDateColumn: string;
  expirationDateColumn: string;
  currentFlagColumn?: string;
  currentFlagTrue?: string;
  currentFlagFalse?: string;
  openEndDate?: string;
  minVersions?: number;
  maxVersions?: number;
  startDate?: string;
}

export interface RollupRuleConfig {
  targetColumn: string;
  childTable: string;
  childColumn?: string;
  function: 'SUM' | 'COUNT' | 'MIN' | 'MAX' | 'AVG' | 'FIRST' | 'LAST';
  where?: string;
  orderByColumn?: string;
  childFkColumns?: string[];
}

export interface ParentCardinalityRuleConfig {
  name?: string;
  when?: string;
  minPerParent: number;
  maxPerParent: number;
  cardinalityDistribution?: 'UNIFORM' | 'POISSON' | 'NEGATIVE_BINOMIAL';
  cardinalityMean?: number;
  cardinalityDispersion?: number;
  columnOverrides?: Record<string, ColumnRuleConfig>;
}

export interface LifecycleStepConfig {
  name?: string;
  when?: string;
  minCount: number;
  maxCount: number;
  probability?: number;
  dayGapMin?: number;
  dayGapMax?: number;
  dayGapDistribution?: 'UNIFORM' | 'EXPONENTIAL' | 'LOG_NORMAL' | 'NORMAL';
  dayGapMedian?: number;
  dayGapP90?: number;
  columnOverrides?: Record<string, ColumnRuleConfig>;
}

export interface LifecycleChainConfig {
  parentTable?: string;
  sequenceColumn?: string;
  dateColumn?: string;
  anchorDateExpression?: string;
  businessDaysOnly?: boolean;
  steps: LifecycleStepConfig[];
}

export interface SiblingSplitConfig {
  name?: string;
  parentTable?: string;
  column: string;
  targetTotal?: number;
  targetTotalExpression?: string;
  scale?: number;
  minShare?: number;
  mode?: 'PARTITION' | 'BALANCED_PAIRS' | 'FX_BALANCED_PAIRS';
  when?: string;
  debitCreditColumn?: string;
  debitValue?: string;
  creditValue?: string;
  foreignAmountColumn?: string;
  fxRateColumn?: string;
  currencyColumn?: string;
  baseCurrency?: string;
}

export interface ExclusiveGroupConfig {
  name?: string;
  columns: string[];
  required?: boolean;
  weights?: number[];
}

export interface LogicalUniqueKeyConfig {
  name?: string;
  columns: string[];
  where?: string;
}

export interface RowInvariantConfig {
  name?: string;
  expression: string;
  maxRetries?: number;
}

export interface SelfRefHierarchyConfig {
  maxDepth?: number;
  rootRate?: number;
}

export type ScopedFkFallbackPolicy = 'NULL_IF_NULLABLE' | 'ANY_PARENT' | 'ERROR';

export interface ScopedForeignKeyConfig {
  name?: string;
  fkColumns: string[];
  matchColumn: string;
  localColumn: string;
  fallbackPolicy?: ScopedFkFallbackPolicy;
}

export interface StateMachineTransitionConfig {
  to: string;
  weight?: number;
  when?: string;
}

export interface StateMachineStateConfig {
  name: string;
  terminal?: boolean;
  dayGapMin?: number;
  dayGapMax?: number;
  dayGapDistribution?: 'UNIFORM' | 'EXPONENTIAL' | 'LOG_NORMAL' | 'NORMAL';
  dayGapMedian?: number;
  dayGapP90?: number;
  columnOverrides?: Record<string, ColumnRuleConfig>;
  transitions?: StateMachineTransitionConfig[];
}

export interface StateMachineConfig {
  name?: string;
  parentTable?: string;
  stateColumn: string;
  sequenceColumn?: string;
  dateColumn?: string;
  anchorDateExpression?: string;
  businessDaysOnly?: boolean;
  initialState: string;
  maxTransitions?: number;
  maxVisitsPerState?: number;
  states: StateMachineStateConfig[];
}

export interface NonOverlappingRangeConfig {
  name?: string;
  parentTable?: string;
  partitionColumns?: string[];
  startColumn: string;
  endColumn: string;
  anchorDateExpression?: string;
  maxEndDateExpression?: string;
  minDurationDays?: number;
  maxDurationDays?: number;
  minGapDays?: number;
  maxGapDays?: number;
  contiguous?: boolean;
  businessDaysOnly?: boolean;
  maxConcurrent?: number;
  blackoutDates?: string[];
}

export type BusinessInvariantType =
  | 'ROW_PREDICATE'
  | 'PARENT_CHILD_CARDINALITY'
  | 'LIFECYCLE_ORDER'
  | 'SIBLING_SUM'
  | 'LOGICAL_UNIQUE'
  | 'EXCLUSIVE_GROUP'
  | 'SCOPED_FK'
  | 'STATE_MACHINE'
  | 'NON_OVERLAPPING_RANGE';

export interface BusinessInvariantConfig {
  name?: string;
  type: BusinessInvariantType;
  table: string;
  childTable?: string;
  fkColumns?: string[];
  when?: string;
  expression?: string;
  minCount?: number;
  maxCount?: number;
  orderByColumn?: string;
  firstMatchExpression?: string;
  lastMatchExpression?: string;
  monotonicDateColumn?: string;
  sumColumn?: string;
  expectedTotal?: number;
  expectedTotalExpression?: string;
  tolerance?: number;
  columns?: string[];
  required?: boolean;
  matchColumn?: string;
  localColumn?: string;
  stateColumn?: string;
  initialState?: string;
  terminalStates?: string[];
  allowedTransitions?: Record<string, string[]>;
  startColumn?: string;
  endColumn?: string;
  maxConcurrent?: number;
}

export interface RuleSuggestion {
  table: string;
  target: string;
  category: string;
  summary: string;
}

export interface SmartRuleSuggestionResult {
  suggestedConfig: ProjectConfig;
  suggestions: RuleSuggestion[];
}

export interface AssertionConfig {
  name?: string;
  table: string;
  column?: string;
  minRows?: number;
  maxRows?: number;
  maxNullRate?: number;
  minDistinct?: number;
  maxSlicedWasserstein?: number;
}

export type TargetProjectionType = 'CDC_DEBEZIUM' | 'DOCUMENT_NDJSON' | 'ELASTICSEARCH_BULK';

export interface TargetProjectionConfig {
  id: string;
  type: TargetProjectionType;
  rootTable?: string | null;
  embedChildren?: string[];
  maxEmbeddedChildren?: number | null;
  topicPrefix?: string | null;
  indexPrefix?: string | null;
  emitDeleteEvents?: boolean;
  deleteEventRate?: number | null;
  emitSchemaEnvelope?: boolean;
}

export interface LedgerAccumulatorConfig {
  name?: string;
  parentTable?: string;
  partitionColumns?: string[];
  deltaColumn: string;
  balanceBeforeColumn?: string;
  balanceAfterColumn: string;
  initialBalance?: number;
  initialBalanceExpression?: string;
  minBalance?: number;
  minBalanceExpression?: string;
  maxBalance?: number;
  maxBalanceExpression?: string;
  scale?: number;
  deltaMin?: number;
  deltaMax?: number;
}

export interface DagEdgeConfig {
  name?: string;
  sourceColumn: string;
  targetColumn: string;
  enforceAcyclic?: boolean;
  allowDuplicateEdges?: boolean;
  maxInDegree?: number;
  maxOutDegree?: number;
}

export interface PolymorphicTargetConfig {
  table: string;
  column: string;
}

export interface PolymorphicForeignKeyConfig {
  discriminatorColumn: string;
  targetColumn: string;
  matchColumn?: string;
  localColumn?: string;
  weights?: Record<string, number>;
  targets: Record<string, PolymorphicTargetConfig>;
}

export interface TableConfig {
  mode?: TableMode;
  rows?: number;
  parentTable?: string;
  minPerParent?: number;
  maxPerParent?: number;
  cardinalityDistribution?: 'UNIFORM' | 'POISSON' | 'NEGATIVE_BINOMIAL';
  cardinalityMean?: number;
  cardinalityDispersion?: number;
  fkDistribution?: 'UNIFORM' | 'ZIPF';
  seedFile?: string;
  correlatedGroups?: { type: string; columns: Record<string, string> }[];
  scenarios?: { name: string; count: number; columnOverrides: Record<string, ColumnRuleConfig> }[];
  rollups?: RollupRuleConfig[];
  lookupGroups?: LookupGroupConfig[];
  scd2?: Scd2Config;
  parentCardinalityRules?: ParentCardinalityRuleConfig[];
  lifecycleChain?: LifecycleChainConfig;
  siblingSplits?: SiblingSplitConfig[];
  exclusiveGroups?: ExclusiveGroupConfig[];
  logicalUniqueKeys?: LogicalUniqueKeyConfig[];
  rowInvariants?: RowInvariantConfig[];
  selfRefHierarchy?: SelfRefHierarchyConfig;
  scopedForeignKeys?: ScopedForeignKeyConfig[];
  stateMachine?: StateMachineConfig;
  nonOverlappingRanges?: NonOverlappingRangeConfig[];
  linkedColumns?: LinkedColumnsConfig[];
  nullGroups?: NullGroupConfig[];
  timeSeriesDrifts?: TimeSeriesDriftConfig[];
  categoricalDependencies?: CategoricalDependencyConfig[];
  polymorphicForeignKeys?: PolymorphicForeignKeyConfig[];
  stateAccumulators?: LedgerAccumulatorConfig[];
  dagEdges?: DagEdgeConfig[];
  columns?: Record<string, ColumnRuleConfig>;
}

export interface ProjectConfig {
  schemaVersion?: string;
  name: string;
  dialect: DialectType;
  locale?: string;
  referenceDate?: string;
  seed: number;
  defaultRows: number;
  edgeCaseRate: number;
  chunkCommitSize: number;
  ddlFiles: string[];
  dataSources?: DataSourceConfig[];
  logicalForeignKeys?: LogicalForeignKeyConfig[];
  projectTables?: string[];
  subsetTables?: string[];
  includeChildTables?: boolean;
  templates?: Record<string, ColumnRuleConfig>;
  templateColumnPatterns?: Record<string, string>;
  assertions?: AssertionConfig[];
  invariants?: BusinessInvariantConfig[];
  targetProjections?: TargetProjectionConfig[];
  masking?: MaskingConfig;
  holidayCalendar?: HolidayCalendarConfig;
  chaos?: ChaosConfig;
  tables: Record<string, TableConfig>;
}

export interface DriftHealResult {
  healedConfig: ProjectConfig;
  actionsTaken: string[];
  remainingIssues: ValidationIssue[];
}
