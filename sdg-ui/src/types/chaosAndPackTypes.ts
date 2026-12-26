import type { ProjectConfig } from './rulesTypes';
import type { ValidationIssue } from './schemaTypes';

export type HolidayPreset = 'NONE' | 'NYSE' | 'TARGET2' | 'US_FEDERAL' | 'UK_BANK';

export interface HolidayCalendarConfig {
  presets?: HolidayPreset[];
  customDates?: string[];
  excludeDates?: string[];
}

export type ChaosMode =
  | 'NULL_NON_NULLABLE'
  | 'NUMERIC_OUTLIER'
  | 'STRING_TRUNCATE_OVERFLOW'
  | 'BAD_DATE_FORMAT'
  | 'DUPLICATE_ROW'
  | 'FK_ORPHAN';

export interface ChaosConfig {
  enabled?: boolean;
  rate?: number;
  modes?: ChaosMode[];
  targetTables?: string[];
  allowConstraintViolations?: boolean;
  maxInjections?: number | null;
  seed?: number | null;
}

export interface ChaosInjectionRecord {
  table: string;
  rowIndex: number;
  column: string;
  mode: string;
  originalValue?: string | null;
  injectedValue: string;
}

export interface ChaosManifest {
  enabled: boolean;
  configuredRate: number;
  totalRowsObserved: number;
  totalInjections: number;
  countsByMode: Record<string, number>;
  countsByTable: Record<string, number>;
  injections: ChaosInjectionRecord[];
}

export interface DomainPackSummary {
  id: string;
  slug: string;
  name: string;
  domain: string;
  description: string;
  highlights: string[];
  tables: string[];
  holidayPresets: string[];
  ruleCount: number;
}

export interface PackCatalogResponse {
  packs: DomainPackSummary[];
}

export interface ApplyPackRequest {
  packId: string;
  overwriteExisting?: boolean;
  save?: boolean;
  expectedVersion?: number | null;
  draftConfig?: ProjectConfig;
}

export interface ApplyPackResponse {
  packId: string;
  packName: string;
  tablesUpdated: number;
  rulesAdded: number;
  rulesOverwritten: number;
  appliedSummaries: string[];
  saved: boolean;
  version?: number | null;
  config: ProjectConfig;
  issues: ValidationIssue[];
}
