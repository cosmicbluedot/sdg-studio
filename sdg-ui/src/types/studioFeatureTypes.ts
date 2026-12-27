import type { ProjectConfig, TableConfig } from './rulesTypes';
import type { DialectType, ValidationIssue } from './schemaTypes';

// --- Live 25-Row In-Memory Preview ---

export interface LivePreviewRequest {
  draftConfig?: ProjectConfig | null;
  focusTable?: string | null;
  seed?: number | null;
  rows?: number | null;
  subsetTables?: string[] | null;
  includeChildTables?: boolean | null;
}

export interface ColumnRuleHighlight {
  column: string;
  generatorType: string;
  foreignKey: boolean;
  primaryKey: boolean;
  hasMask: boolean;
  hasCheckConstraint: boolean;
}

export interface TablePreviewData {
  table: string;
  mode: string;
  columns: string[];
  columnHighlights: ColumnRuleHighlight[];
  rows: Record<string, unknown>[];
  totalGenerated: number;
  truncated: boolean;
}

export interface AssertionPreviewStatus {
  name: string;
  table: string | null;
  column: string | null;
  passed: boolean;
  detail: string | null;
}

export interface PreviewViolation {
  table: string;
  rowIndex: number;
  column?: string | null;
  ruleId: string;
  ruleKind: string;
  message: string;
  fkParentTable?: string | null;
  fkParentRowIndex?: number | null;
}

export interface LivePreviewResult {
  seed: number;
  durationMs: number;
  timedOut: boolean;
  warnings: string[];
  tables: TablePreviewData[];
  assertions: AssertionPreviewStatus[];
  totalInvariantsChecked: number;
  totalInvariantViolations: number;
  violations?: PreviewViolation[];
}

export interface MicroPreviewRequest {
  focusTable: string;
  tableConfigOverride?: TableConfig | null;
  includeSavedBaseline?: boolean;
  draftConfig?: ProjectConfig | null;
  seed?: number | null;
  rows?: number | null;
}

export interface MicroPreviewResult {
  focusTable: string;
  seed: number;
  durationMs: number;
  columns: string[];
  columnHighlights: ColumnRuleHighlight[];
  beforeRows: Record<string, unknown>[];
  afterRows: Record<string, unknown>[];
  changedColumns: string[];
  violations: PreviewViolation[];
  assertions: AssertionPreviewStatus[];
  warnings: string[];
}

// --- Dry-Run Shard Plan ---

export type ShardMode = 'COMPONENT' | 'FACT_RANGE' | 'ROOT_RANGE';
export type ShardPhase = 'ALL' | 'REPLICATED' | 'SHARDED';

export interface PlanShardsRequest {
  mode?: ShardMode;
  shardCount?: number;
  rootTable?: string | null;
  phase?: ShardPhase;
  referenceDate?: string | null;
  draftConfig?: ProjectConfig | null;
}

export interface ShardAllocation {
  shardIndex: number;
  tableCount: number;
  estimatedRows: number;
  weightPct: number;
  assignedTables: string[];
}

export interface ShardPlanResponse {
  mode: ShardMode | string;
  shardCount: number;
  phase: ShardPhase | string;
  rootTable?: string | null;
  totalEstimatedRows: number;
  skewRatio: number;
  shards: ShardAllocation[];
  helmValuesYaml: string;
  warnings: string[];
}

export interface ParquetColumnSchema {
  name: string;
  type: string;
  nullable: boolean;
}

export interface ParquetPreviewResponse {
  runId: string;
  file: string;
  totalRows: number;
  rowGroupCount: number;
  codec: string;
  schema: ParquetColumnSchema[];
  rows: Record<string, unknown>[];
}

// --- SQL View-Driven Data Synthesis & Live View Introspection ---

export type ViewPredicateStatus = 'ENFORCED' | 'APPROXIMATED' | 'UNSUPPORTED_MANUAL';

export type ViewApplyMode = 'MERGE_PROJECT_RULES' | 'SAVE_SCENARIO';

export type ViewJoinKind = 'INNER' | 'LEFT' | 'RIGHT' | 'FULL' | 'CROSS' | 'ANTI_LEFT' | string;

export interface ViewJoinEdge {
  leftTable: string | null;
  leftColumn: string | null;
  rightTable: string | null;
  rightColumn: string | null;
  kind: ViewJoinKind;
  rawCondition: string;
}

export interface ViewProjection {
  outputAlias: string;
  sourceTable: string | null;
  sourceColumn: string | null;
  rawExpression: string;
}

export interface ViewPredicate {
  rawSql: string;
  targetTable: string | null;
  targetColumn: string | null;
  operator: string;
  literalValues: string[];
  rhsTable: string | null;
  rhsColumn: string | null;
  status: ViewPredicateStatus;
  compiledRuleSummary: string;
}

export interface ViewAnalyzeRequest {
  viewSql: string;
  draftConfig?: ProjectConfig | null;
  applyMode?: ViewApplyMode;
  scenarioName?: string | null;
  scenarioCount?: number | null;
  previewRows?: number | null;
  seed?: number | null;
}

export interface ViewAnalyzeResponse {
  viewName: string;
  applyMode: ViewApplyMode;
  baseTables: string[];
  requiredParentTables: string[];
  unmappedTables: string[];
  joins: ViewJoinEdge[];
  projections: ViewProjection[];
  predicates: ViewPredicate[];
  groupByColumns: string[];
  warnings: string[];
  validationIssues: string[];
  appliedRuleSummaries: string[];
  compiledConfig: ProjectConfig;
  previewColumns: string[];
  previewViewRows: Record<string, unknown>[];
  matchedRows: number;
  evaluatedRows: number;
  previewBaseTableRows: Record<string, Record<string, unknown>[]>;
}

export interface LiveViewsIntrospectRequest {
  jdbcUrl: string;
  username?: string | null;
  password?: string | null;
  passwordRef?: string | null;
  schemaFilter?: string | null;
  dialect?: DialectType | string | null;
}

export interface LiveViewInfo {
  schema: string | null;
  name: string;
  qualifiedName: string;
  definitionSql: string | null;
}

export interface LiveViewsIntrospectResponse {
  views: LiveViewInfo[];
  warnings: string[];
}

// --- Target Schema DDL Provisioning ---

export type ProvisionMode = 'CREATE_MISSING' | 'CLEAN_RECREATE';

export type TableProvisionStatus = 'MISSING' | 'EXISTS_COMPATIBLE' | 'EXISTS_WITH_DRIFT' | 'WILL_RECREATE';

export interface TargetSchemaPlanRequest {
  jdbcUrl: string;
  username?: string | null;
  password?: string | null;
  passwordRef?: string | null;
  dialect?: DialectType | string | null;
  dataSourceId?: string | null;
  subsetTables?: string[] | null;
  includeChildTables?: boolean | null;
  mode?: ProvisionMode;
  deferForeignKeys?: boolean | null;
  includeCheckConstraints?: boolean | null;
  allowProtectedHost?: boolean | null;
}

export interface TargetSchemaApplyRequest extends TargetSchemaPlanRequest {
  confirmDestructiveRecreate?: boolean | null;
  confirmTargetToken?: string | null;
  applyForeignKeysNow?: boolean | null;
}

export interface TableProvisionPlan {
  table: string;
  status: TableProvisionStatus;
  warnings: string[];
  ddlStatements: string[];
}

export interface ProvisionPlan {
  dialect: DialectType | string;
  mode: ProvisionMode;
  destructive: boolean;
  deferForeignKeys: boolean;
  targetDatabaseToken: string;
  tables: TableProvisionPlan[];
  dropStatements: string[];
  schemaStatements: string[];
  createTableStatements: string[];
  foreignKeyStatements: string[];
  warnings: string[];
}

export interface ProvisionResult {
  dialect: DialectType | string;
  mode: ProvisionMode;
  schemasCreated: number;
  tablesDropped: number;
  tablesCreated: number;
  foreignKeysAdded: number;
  tablesSkippedExisting: number;
  executedStatements: string[];
  warnings: string[];
  durationMs: number;
}

// --- NL-to-YAML Rule Compiler ---

export interface CompileRuleRequest {
  prompt: string;
  tableHint?: string | null;
  draftConfig?: ProjectConfig | null;
}

export interface CompileRuleResponse {
  matched: boolean;
  summary: string;
  ruleKind: string;
  targetTable?: string | null;
  targetColumns: string[];
  candidateConfig: ProjectConfig;
  candidateYaml: string;
  patchYaml: string;
  issues: ValidationIssue[];
  confidence: number;
  warnings: string[];
}
