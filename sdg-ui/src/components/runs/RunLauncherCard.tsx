import {
  Alert,
  Badge,
  Box,
  Button,
  Card,
  Checkbox,
  Chip,
  Group,
  MultiSelect,
  NumberInput,
  Paper,
  SegmentedControl,
  Select,
  SimpleGrid,
  Stack,
  Switch,
  Text,
  Tooltip,
  UnstyledButton,
} from '@mantine/core';
import { ChevronDown, ChevronUp, Play, SlidersHorizontal, Users } from 'lucide-react';
import { lazy, Suspense, useMemo, useState } from 'react';
import type { ParquetCompressionCodec } from '../../api/runsApi';
import {
  type DataSourceConfig,
  type ExportFormat,
  formatTableId,
  type JdbcTargetSpec,
  type ResolvedProjectScope,
  type TableDef,
  type ValidationIssue,
  type ValidationQuickFix,
} from '../../types';
import { dataSourceColor } from '../DataSourcesView';
import { RuleExamplePopover } from '../RuleExamplePopover';
import { ProjectPageTitle } from '../ui/ProjectNamePill';
import { ValidationIssuesBanner } from '../ValidationIssuesBanner';
import { JdbcTargetCard } from './JdbcTargetCard';
import { isSecretReference } from './runTargetStorage';

const TargetSchemaProvisionModal = lazy(() =>
  import('../modals/TargetSchemaProvisionModal').then((m) => ({ default: m.TargetSchemaProvisionModal }))
);

const FORMAT_OPTIONS: { value: ExportFormat; label: string }[] = [
  { value: 'SQL', label: 'SQL Script' },
  { value: 'CSV', label: 'CSV' },
  { value: 'JSON', label: 'JSON' },
  { value: 'NDJSON', label: 'NDJSON' },
  { value: 'PARQUET', label: 'Parquet' },
  { value: 'JDBC', label: 'Direct DB (JDBC)' },
];

export interface RunExecutionOptions {
  workers: number;
  parquetCompression: ParquetCompressionCodec;
  parquetLogicalTypes: boolean;
  noManifest: boolean;
}

export const DEFAULT_RUN_EXECUTION_OPTIONS: RunExecutionOptions = {
  workers: 0,
  parquetCompression: 'UNCOMPRESSED',
  parquetLogicalTypes: false,
  noManifest: false,
};

const WORKER_OPTIONS = [
  { value: '0', label: 'Auto (0)' },
  { value: '1', label: '1 (Single-threaded)' },
  { value: '2', label: '2' },
  { value: '4', label: '4' },
  { value: '8', label: '8' },
];
const PARQUET_COMPRESSION_OPTIONS: ParquetCompressionCodec[] = ['UNCOMPRESSED', 'SNAPPY', 'GZIP', 'ZSTD'];
const EMPTY_JDBC_TARGET: JdbcTargetSpec = {
  jdbcUrl: '',
  username: '',
  password: '',
  loadMode: 'APPEND',
  allowProdOverride: false,
  provisionMissingTables: false,
};

export interface RunLauncherCardProps {
  workspace: string;
  tables: TableDef[];
  projectScope: ResolvedProjectScope;
  canRun: boolean;
  canEdit: boolean;
  hasBlockingErrors: boolean;
  hasUnsavedChanges: boolean;
  onSaveDraft?: () => Promise<void>;
  validationIssues: ValidationIssue[];
  onApplyFix?: (fix: ValidationQuickFix) => Promise<void>;
  formats: ExportFormat[];
  onFormatsChange: (formats: ExportFormat[]) => void;
  generateBulkScripts: boolean;
  onGenerateBulkScriptsChange: (checked: boolean) => void;
  seedOverride: number | undefined;
  onSeedOverrideChange: (seed: number | undefined) => void;
  scopeMode: 'project' | 'all' | 'subset';
  onScopeModeChange: (mode: 'project' | 'all' | 'subset') => void;
  subsetTables: string[];
  onSubsetTablesChange: (tables: string[]) => void;
  includeChildTables: boolean;
  onIncludeChildTablesChange: (checked: boolean) => void;
  executionOptions?: RunExecutionOptions;
  onExecutionOptionsChange?: (patch: Partial<RunExecutionOptions>) => void;
  effectiveSources: DataSourceConfig[];
  targets: Record<string, JdbcTargetSpec>;
  onUpdateTarget: (dsId: string, patch: Partial<JdbcTargetSpec>) => void;
  onApplyFirstCredentialsToAll: () => void;
  testResults: Record<string, { ok: boolean; msg: string }>;
  testingDs: string | null;
  onTestTarget: (ds: DataSourceConfig) => void;
  launching: boolean;
  onStartRun: () => void;
}

export function RunLauncherCard(props: RunLauncherCardProps) {
  const {
    workspace,
    tables,
    projectScope,
    canRun,
    canEdit,
    hasBlockingErrors,
    formats,
    scopeMode,
    subsetTables,
    includeChildTables,
    executionOptions = DEFAULT_RUN_EXECUTION_OPTIONS,
    onExecutionOptionsChange,
    effectiveSources,
    targets,
  } = props;
  const [savingDraft, setSavingDraft] = useState(false);
  const [provisionDs, setProvisionDs] = useState<DataSourceConfig | null>(null);
  const [showEngineOptions, setShowEngineOptions] = useState(false);
  const needsJdbc = formats.includes('JDBC');
  const hasParquet = formats.includes('PARQUET');
  const activeEngineSummary = [
    executionOptions.workers > 0 &&
      `${executionOptions.workers} ${executionOptions.workers === 1 ? 'worker' : 'workers'}`,
    executionOptions.parquetCompression !== 'UNCOMPRESSED' && executionOptions.parquetCompression,
    executionOptions.parquetLogicalTypes && 'Logical Types',
    executionOptions.noManifest && 'No Manifest',
  ].filter(Boolean);
  const EngineToggleIcon = showEngineOptions ? ChevronUp : ChevronDown;
  const provisionSpec = provisionDs ? targets[provisionDs.id] : undefined;
  const provisionRawPass = provisionSpec?.password ?? '';
  const provisionPassIsRef = isSecretReference(provisionRawPass);
  const effectiveSubsetTables =
    scopeMode === 'project' && projectScope.hasScope
      ? Array.from(projectScope.coreIds)
      : scopeMode === 'subset' && subsetTables.length > 0
        ? subsetTables
        : undefined;

  // Preview how many tables a subset slice will pull in (selected + required parents + optional children)
  const resolvedSubsetPreview = useMemo(() => {
    if (scopeMode !== 'subset' || subsetTables.length === 0) return null;
    const byId = new Map<string, TableDef>();
    const childrenByParent = new Map<string, string[]>();
    for (const t of tables) {
      const id = formatTableId(t.id);
      byId.set(id, t);
      for (const fk of t.foreignKeys) {
        const pid = formatTableId(fk.targetTable);
        if (pid !== id) childrenByParent.set(pid, [...(childrenByParent.get(pid) ?? []), id]);
      }
    }
    const result = new Set<string>(subsetTables);
    let parents = 0;
    let children = 0;
    if (includeChildTables) {
      for (const q = [...subsetTables]; q.length > 0; ) {
        for (const ch of childrenByParent.get(q.shift()!) ?? []) {
          if (!result.has(ch)) {
            result.add(ch);
            children++;
            q.push(ch);
          }
        }
      }
    }
    for (const pq = [...result]; pq.length > 0; ) {
      for (const fk of byId.get(pq.shift()!)?.foreignKeys ?? []) {
        const pid = formatTableId(fk.targetTable);
        if (byId.has(pid) && !result.has(pid)) {
          result.add(pid);
          parents++;
          pq.push(pid);
        }
      }
    }
    return { total: result.size, parents, children };
  }, [scopeMode, subsetTables, includeChildTables, tables]);

  return (
    <Card withBorder shadow="xs" padding="md">
      <Stack gap="md">
        <Group justify="space-between" align="center" wrap="wrap" gap="md">
          <div style={{ flex: '1 1 280px', minWidth: 240 }}>
            <ProjectPageTitle title="Generate Data" workspace={workspace} />
            <Text size="xs" c="dimmed" mt={2}>
              Choose output formats and optionally scope this run to a subset of tables + their FK dependencies.
            </Text>
          </div>
          <Group gap="xs" align="center" wrap="wrap" style={{ flexShrink: 0 }}>
            <NumberInput
              size="sm"
              aria-label="Deterministic Seed"
              leftSection={
                <Text size="xs" c="dimmed" fw={600}>
                  Seed
                </Text>
              }
              leftSectionWidth={44}
              w={165}
              className="sdg-num"
              value={props.seedOverride}
              onChange={(v) => props.onSeedOverrideChange(typeof v === 'number' ? v : undefined)}
            />
            <Tooltip
              label={
                !canRun
                  ? 'Read-only access (VIEWER) — requires RUNNER role or higher'
                  : hasBlockingErrors
                    ? 'Resolve blocking configuration conflicts below before running'
                    : 'Launch synthetic data generation'
              }
              disabled={canRun && !hasBlockingErrors}
            >
              <Button
                size="sm"
                leftSection={<Play size={15} />}
                loading={props.launching}
                disabled={!canRun || hasBlockingErrors}
                onClick={props.onStartRun}
              >
                Run Generator
              </Button>
            </Tooltip>
          </Group>
        </Group>

        {props.hasUnsavedChanges && (
          <Alert color="orange" variant="light" py={8}>
            <Group justify="space-between" align="center" gap="xs" wrap="wrap">
              <Text size="xs">
                You have unsaved rule changes. Save them before running so your latest curves and rules are included.
              </Text>
              {canEdit && props.onSaveDraft && (
                <Button
                  size="compact-xs"
                  variant="light"
                  color="orange"
                  loading={savingDraft}
                  onClick={async () => {
                    setSavingDraft(true);
                    try {
                      await props.onSaveDraft?.();
                    } finally {
                      setSavingDraft(false);
                    }
                  }}
                >
                  Save Changes
                </Button>
              )}
            </Group>
          </Alert>
        )}

        {props.validationIssues.length > 0 && (
          <ValidationIssuesBanner
            compact
            canEdit={canEdit}
            issues={props.validationIssues}
            onApplyFix={props.onApplyFix}
          />
        )}

        <Group justify="space-between" wrap="wrap" gap="sm">
          <Chip.Group multiple value={formats} onChange={(v) => props.onFormatsChange(v as ExportFormat[])}>
            <Group gap="xs">
              {FORMAT_OPTIONS.map((opt) => (
                <Chip key={opt.value} value={opt.value} variant="light" size="sm">
                  {opt.label}
                </Chip>
              ))}
            </Group>
          </Chip.Group>

          {formats.includes('CSV') && (
            <Group gap={6}>
              <Checkbox
                size="xs"
                label="Include offline native bulk loader scripts"
                checked={props.generateBulkScripts}
                onChange={(e) => props.onGenerateBulkScriptsChange(e.currentTarget.checked)}
              />
              <RuleExamplePopover ruleId="bulk-loader" />
            </Group>
          )}

          {tables.length > 1 && (
            <SegmentedControl
              size="xs"
              value={scopeMode}
              onChange={(v) => props.onScopeModeChange(v as 'project' | 'all' | 'subset')}
              data={[
                ...(projectScope.hasScope
                  ? [{ label: `Project Scope (${projectScope.corePlusFkIds.size})`, value: 'project' }]
                  : []),
                { label: `All Tables (${tables.length})`, value: 'all' },
                {
                  label:
                    scopeMode === 'subset' && resolvedSubsetPreview
                      ? `Custom Slice (${resolvedSubsetPreview.total}/${tables.length})`
                      : 'Custom Slice',
                  value: 'subset',
                },
              ]}
            />
          )}
        </Group>

        {scopeMode === 'subset' && tables.length > 1 && (
          <Paper withBorder p="sm" radius="md" style={{ background: 'var(--sdg-surface-subtle)' }}>
            <Stack gap="xs">
              <Group justify="space-between" wrap="wrap" gap="xs">
                <Text size="xs" fw={600}>
                  Run Subset Scope (required FK parents are always included automatically)
                </Text>
                <Switch
                  size="xs"
                  label="Also include dependent child tables"
                  checked={includeChildTables}
                  onChange={(e) => props.onIncludeChildTablesChange(e.currentTarget.checked)}
                />
              </Group>
              <MultiSelect
                size="xs"
                searchable
                clearable
                placeholder="Pick target tables for this run..."
                data={tables.map((t) => formatTableId(t.id))}
                value={subsetTables}
                onChange={props.onSubsetTablesChange}
              />
              {resolvedSubsetPreview && (
                <Group gap={6}>
                  <Badge size="xs" color="indigo" variant="filled">
                    {resolvedSubsetPreview.total} total table{resolvedSubsetPreview.total === 1 ? '' : 's'} will run
                  </Badge>
                  {resolvedSubsetPreview.parents > 0 && (
                    <Badge size="xs" color="teal" variant="light">
                      +{resolvedSubsetPreview.parents} auto-included parent
                      {resolvedSubsetPreview.parents === 1 ? '' : 's'}
                    </Badge>
                  )}
                  {resolvedSubsetPreview.children > 0 && (
                    <Badge size="xs" color="gray" variant="light">
                      +{resolvedSubsetPreview.children} auto-included child
                      {resolvedSubsetPreview.children === 1 ? '' : 'ren'}
                    </Badge>
                  )}
                </Group>
              )}
            </Stack>
          </Paper>
        )}

        {/* Calm collapsible Engine & Parquet execution options inset band */}
        <Box
          px="sm"
          py={8}
          style={{ background: 'var(--sdg-surface-subtle)', borderRadius: 'var(--mantine-radius-md)' }}
        >
          <UnstyledButton
            type="button"
            w="100%"
            aria-expanded={showEngineOptions}
            onClick={() => setShowEngineOptions((open) => !open)}
          >
            <Group justify="space-between" align="center" gap="xs" wrap="wrap">
              <Group gap="xs" align="center" wrap="wrap">
                <SlidersHorizontal size={14} aria-hidden="true" style={{ color: 'var(--mantine-color-dimmed)' }} />
                <Text size="xs" fw={600}>
                  Engine &amp; Parquet Options
                </Text>
                {activeEngineSummary.length > 0 && (
                  <Badge size="xs" variant="light" color="indigo" style={{ textTransform: 'none' }}>
                    {activeEngineSummary.join(' · ')}
                  </Badge>
                )}
              </Group>
              <EngineToggleIcon size={14} aria-hidden="true" style={{ color: 'var(--mantine-color-dimmed)' }} />
            </Group>
          </UnstyledButton>

          {showEngineOptions && (
            <Stack gap="sm" mt="sm">
              <SimpleGrid cols={{ base: 1, sm: 2 }} spacing="sm">
                <Select
                  size="xs"
                  label="Parallel Workers"
                  description="Worker threads used during table generation"
                  data={WORKER_OPTIONS}
                  value={String(executionOptions.workers)}
                  allowDeselect={false}
                  onChange={(v) => onExecutionOptionsChange?.({ workers: Number(v ?? '0') })}
                />
                <Select
                  size="xs"
                  label="Parquet Compression"
                  description={
                    hasParquet ? 'Codec applied to Parquet output' : 'Applies when Parquet format is selected'
                  }
                  data={PARQUET_COMPRESSION_OPTIONS}
                  value={executionOptions.parquetCompression}
                  allowDeselect={false}
                  onChange={(v) =>
                    onExecutionOptionsChange?.({
                      parquetCompression: (v as ParquetCompressionCodec) ?? 'UNCOMPRESSED',
                    })
                  }
                />
              </SimpleGrid>
              <SimpleGrid cols={{ base: 1, sm: 2 }} spacing="sm">
                <Switch
                  size="xs"
                  label="Parquet Native Logical Types"
                  description="Emit native DECIMAL / DATE / TIMESTAMP for Snowflake, BigQuery, DuckDB, Spark"
                  checked={executionOptions.parquetLogicalTypes}
                  onChange={(e) => onExecutionOptionsChange?.({ parquetLogicalTypes: e.currentTarget.checked })}
                />
                <Switch
                  size="xs"
                  label="Skip Rollback Manifest"
                  description={`Disable per-row JDBC rollback manifest for high-volume bulk loads${needsJdbc ? '' : ' (JDBC)'}`}
                  checked={executionOptions.noManifest}
                  onChange={(e) => onExecutionOptionsChange?.({ noManifest: e.currentTarget.checked })}
                />
              </SimpleGrid>
            </Stack>
          )}
        </Box>

        {/* Per-DataSource Direct DB (JDBC) Connection Cards with Test Connection */}
        {needsJdbc && (
          <Stack gap="sm">
            <Group justify="space-between" align="center">
              <Text size="xs" fw={700} c="dimmed" tt="uppercase">
                Direct Database Targets ({effectiveSources.length}) · Credentials kept in browser session only
              </Text>
              {effectiveSources.length > 1 && (
                <Button
                  size="compact-xs"
                  variant="subtle"
                  leftSection={<Users size={12} />}
                  onClick={props.onApplyFirstCredentialsToAll}
                >
                  Copy credentials from {effectiveSources[0].name} to all
                </Button>
              )}
            </Group>
            <SimpleGrid cols={{ base: 1, md: effectiveSources.length > 1 ? 2 : 1 }} spacing="sm">
              {effectiveSources.map((ds, idx) => (
                <JdbcTargetCard
                  key={ds.id}
                  ds={ds}
                  color={dataSourceColor(idx)}
                  spec={targets[ds.id] ?? EMPTY_JDBC_TARGET}
                  testResult={props.testResults[ds.id]}
                  testing={props.testingDs === ds.id}
                  onUpdate={(patch) => props.onUpdateTarget(ds.id, patch)}
                  onTest={() => props.onTestTarget(ds)}
                  onProvision={() => setProvisionDs(ds)}
                />
              ))}
            </SimpleGrid>
          </Stack>
        )}

        {provisionDs && (
          <Suspense fallback={null}>
            <TargetSchemaProvisionModal
              opened
              onClose={() => setProvisionDs(null)}
              workspace={workspace}
              jdbcUrl={provisionSpec?.jdbcUrl ?? ''}
              username={provisionSpec?.username ?? ''}
              password={provisionPassIsRef ? undefined : provisionRawPass}
              passwordRef={provisionPassIsRef ? provisionRawPass.trim() : undefined}
              dialect={provisionDs.dialect}
              dataSourceId={effectiveSources.length > 1 ? provisionDs.id : undefined}
              subsetTables={effectiveSubsetTables}
              includeChildTables={scopeMode === 'subset' && subsetTables.length > 0 ? includeChildTables : undefined}
              allowProtectedHost={Boolean(provisionSpec?.allowProdOverride)}
              canEdit={canEdit}
            />
          </Suspense>
        )}
      </Stack>
    </Card>
  );
}
