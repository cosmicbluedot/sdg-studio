import type { BusinessInvariantType } from '../types';

export type RuleGuideId =
  | 'cardinality'
  | 'lifecycle'
  | 'state-machine'
  | 'splits'
  | 'scoped-fk'
  | 'intervals'
  | 'xor'
  | 'unique'
  | 'row-rules'
  | 'linked-columns'
  | 'null-groups'
  | 'time-series'
  | 'cat-deps'
  | 'hierarchy'
  | 'state-accumulators'
  | 'dag-edges'
  | 'polymorphic-fk'
  | 'distribution-shapes'
  | 'fit-samples'
  | 'what-if'
  | 'count-curve'
  | 'student-t-tails'
  | 'zero-pii-profiler'
  | 'differential-privacy'
  | 'auto-pii'
  | 'schema-drift'
  | 'smart-subset'
  | 'fpe-masking'
  | 'date-lag-curve'
  | 'date-seasonality'
  | 'parent-skew'
  | 'statistical-fidelity'
  | 'bulk-loader'
  | 'data-vending'
  | 'vending-pools';

export interface RuleScenarioTable {
  name: string;
  cols: string;
  role: string;
}

export interface RuleFieldGuide {
  label: string;
  sample: string;
  why: string;
}

export interface BusinessRuleGuide {
  id: RuleGuideId;
  title: string;
  shortBadge: string;
  color: string;
  summary: string;
  exampleTitle: string;
  scenario: string;
  tables: RuleScenarioTable[];
  problem: string;
  problemLabel?: string;
  tablesLabel?: string;
  fields: RuleFieldGuide[];
  result: string;
  resultLabel?: string;
}

export interface RuleGuideMeta {
  title: string;
  shortBadge: string;
}

export const RULE_GUIDE_META: Record<RuleGuideId, RuleGuideMeta> = {
  cardinality: { title: 'Child Row Count (By Parent)', shortBadge: 'Child Count' },
  lifecycle: { title: 'Step-by-Step History', shortBadge: 'Step History' },
  'state-machine': { title: 'Workflow with Branches & Loops', shortBadge: 'Branching Flow' },
  splits: { title: 'Add Up to an Exact Total', shortBadge: 'Exact Total' },
  'scoped-fk': { title: 'Keep Within Same Owner / Tenant', shortBadge: 'Same Owner' },
  intervals: { title: 'No Double-Booking (Date Ranges)', shortBadge: 'No Overlap' },
  xor: { title: 'Fill Only One Column (Either / Or)', shortBadge: 'Either / Or' },
  unique: { title: 'No Duplicate Values', shortBadge: 'No Duplicates' },
  'row-rules': { title: 'Row Must Pass a Check', shortBadge: 'Row Check' },
  'linked-columns': { title: 'Linked Columns (Move Together)', shortBadge: 'Linked Stats' },
  hierarchy: { title: 'Org Chart / Tree Depth Limit', shortBadge: 'Tree Depth' },
  'null-groups': { title: 'Blank Together (Null Groups)', shortBadge: 'Blank Together' },
  'time-series': { title: 'Time-Series Drift (AR(1))', shortBadge: 'Time Drift' },
  'cat-deps': { title: 'Conditional Categories (CPT)', shortBadge: 'Category Rules' },
  'state-accumulators': { title: 'Running Balance (State Accumulator)', shortBadge: 'Running Balance' },
  'dag-edges': { title: 'Acyclic DAG Edges', shortBadge: 'DAG Edges' },
  'polymorphic-fk': { title: 'Polymorphic Foreign Keys', shortBadge: 'Polymorphic FK' },
  'distribution-shapes': { title: 'Value Shape (Statistical Curve)', shortBadge: 'Curve Shape' },
  'fit-samples': { title: 'Fit Curve from Pasted Numbers', shortBadge: 'Auto-Fit' },
  'what-if': { title: 'What-If / Stress Test Overlay', shortBadge: 'What-If' },
  'count-curve': { title: 'Child Row Count Curve', shortBadge: 'Count Curve' },
  'student-t-tails': { title: 'Extreme Tail Behavior (Student-t)', shortBadge: 'Crash Tails' },
  'zero-pii-profiler': { title: 'Zero-PII Statistical Profiler', shortBadge: 'Zero-PII' },
  'differential-privacy': { title: 'Differential Privacy (ε) & k-Anonymity', shortBadge: 'Privacy' },
  'auto-pii': { title: 'Auto-PII Classification & Rule Binding', shortBadge: 'Auto-PII' },
  'schema-drift': { title: 'Schema Drift & Auto-Heal Draft', shortBadge: 'Schema Drift' },
  'smart-subset': { title: 'Smart Relational Subsetting (Anchor Slice)', shortBadge: 'Smart Subset' },
  'fpe-masking': { title: 'Format-Preserving Encryption (FPE)', shortBadge: 'FPE · Bijective' },
  'date-lag-curve': { title: 'Date Gap Curve (Lag Shape)', shortBadge: 'Gap Curve' },
  'date-seasonality': { title: 'Date Distribution & Seasonality', shortBadge: 'Seasonality' },
  'parent-skew': { title: 'Parent Distribution (80/20 Zipf Skew)', shortBadge: '80/20 Skew' },
  'statistical-fidelity': { title: 'Reading Statistical Fidelity & Metrics', shortBadge: 'Fidelity' },
  'bulk-loader': { title: 'Native Bulk Loaders & Offline Scripts', shortBadge: 'Bulk Load' },
  'data-vending': { title: 'Test Data Vending API (Stateless)', shortBadge: 'Vending API' },
  'vending-pools': { title: 'Saved Scenarios & TTL-Leased Pools', shortBadge: 'Lease Pool' },
};

export const INVARIANT_TYPE_LABELS: Record<BusinessInvariantType, { label: string; color: string }> = {
  PARENT_CHILD_CARDINALITY: { label: 'Child Row Count', color: 'gray' },
  LIFECYCLE_ORDER: { label: 'Step-by-Step History', color: 'gray' },
  STATE_MACHINE: { label: 'Workflow Branches', color: 'gray' },
  SIBLING_SUM: { label: 'Exact Total', color: 'gray' },
  SCOPED_FK: { label: 'Same Owner / Tenant', color: 'gray' },
  NON_OVERLAPPING_RANGE: { label: 'No Double-Booking', color: 'gray' },
  EXCLUSIVE_GROUP: { label: 'Either / Or', color: 'gray' },
  LOGICAL_UNIQUE: { label: 'No Duplicates', color: 'gray' },
  ROW_PREDICATE: { label: 'Row Check', color: 'gray' },
};
