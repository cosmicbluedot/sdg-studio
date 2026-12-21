import type { PrivacySettings, ProfileApplyOptions } from '../../../types';

export const DEFAULT_PRIVACY: PrivacySettings = {
  differentialPrivacyEnabled: true,
  epsilon: 2.0,
  kAnonymityThreshold: 5,
  maxEnumCardinality: 25,
  maxSampleRowsPerTable: 5000,
  suppressPiiHistograms: true,
  seed: 42,
};

export const DEFAULT_OPTIONS: ProfileApplyOptions = {
  applyCurves: true,
  applyCategories: true,
  applyNullRates: true,
  applySeasonality: true,
  applyCorrelations: true,
  applyNullGroups: true,
  applyCardinalities: true,
  applyCategoricalDeps: true,
  applyTimeSeries: true,
  applyAutoPii: true,
  applyMaskingPolicy: false,
  overwriteExisting: false,
};

export function splitCsvList(raw: string): string[] | undefined {
  const items = raw
    .split(',')
    .map((s) => s.trim())
    .filter(Boolean);
  return items.length > 0 ? items : undefined;
}

export function buildProfilerCliSnippet(workspace: string, privacy: PrivacySettings): string {
  const eps = privacy.differentialPrivacyEnabled ? (privacy.epsilon ?? 2.0) : 2.0;
  return `java -jar sdg-cli.jar profile \\\n  --jdbc-url "jdbc:postgresql://prod-replica:5432/app" \\\n  --user readonly_user --password "$DB_PASS" \\\n  --schema public --epsilon ${eps} \\\n  --k-anonymity ${privacy.kAnonymityThreshold} --max-rows ${privacy.maxSampleRowsPerTable} \\\n  --out-profile ${workspace}-profile.json`;
}
