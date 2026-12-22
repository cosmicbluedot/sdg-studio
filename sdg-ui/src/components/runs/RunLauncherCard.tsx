import { Suspense, lazy, useMemo, useState } from 'react';
import {
  Alert,
  Badge,
  Button,
  Card,
  Checkbox,
  Chip,
  Group,
  MultiSelect,
  NumberInput,
  Paper,
  SegmentedControl,
  SimpleGrid,
  Stack,
  Switch,
  Text,
  Title,
  Tooltip,
} from '@mantine/core';
import { GitBranch, Play, Users } from 'lucide-react';
import {
  formatTableId,
  type DataSourceConfig,
  type ExportFormat,
  type JdbcTargetSpec,
  type ResolvedProjectScope,
  type TableDef,
  type ValidationIssue,
  type ValidationQuickFix,
} from '../../types';
import { dataSourceColor } from '../DataSourcesView';
import { RuleExamplePopover } from '../RuleExamplePopover';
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
  effectiveSources: DataSourceConfig[];
  targets: Record<string, JdbcTargetSpec>;
  onUpdateTarget: (dsId: string, patch: Partial<JdbcTargetSpec>) => void;
  onApplyFirstCredentialsToAll: () => void;
  testResults: Record<string, { ok: boolean; msg: string }>;
  testingDs: string | null;
  onTestTarget: (ds: DataSourceConfig) => void;
  launching: boolean;
  onOpenGraphPreview: () => void;
  onStartRun: () => void;
}

export function RunLauncherCard({
  workspace,
  tables,
  projectScope,
  canRun,
  canEdit,
  hasBlockingErrors,
  hasUnsavedChanges,
  onSaveDraft,
  validationIssues,
  onApplyFix,
  formats,
  onFormatsChange,
  generateBulkScripts,
  onGenerateBulkScriptsChange,
  seedOverride,
  onSeedOverrideChange,
  scopeMode,
  onScopeModeChange,
  subsetTables,
  onSubsetTablesChange,
  includeChildTables,
  onIncludeChildTablesChange,
  effectiveSources,
  targets,
  onUpdateTarget,
  onApplyFirstCredentialsToAll,
  testResults,
  testingDs,
  onTestTarget,
  launching,
  onOpenGraphPreview,
  onStartRun,
}: RunLauncherCardProps) {
  const [savingDraft, setSavingDraft] = useState(false);
  const [provisionDs, setProvisionDs] = useState<DataSourceConfig | null>(null);
  const needsJdbc = formats.includes('JDBC');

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
        if (pid !== id) {
          const list = childrenByParent.get(pid) ?? [];
          list.push(id);
          childrenByParent.set(pid, list);
        }
      }
    }
    const result = new Set<string>(subsetTables);
    const parentAdded = new Set<string>();
    const childAdded = new Set<string>();
    if (includeChildTables) {
      const q = [...subsetTables];
      while (q.length > 0) {
        const cur = q.shift()!;
        for (const ch of childrenByParent.get(cur) ?? []) {
          if (!result.has(ch)) {
            result.add(ch);
            childAdded.add(ch);
            q.push(ch);
          }
        }
      }
    }
    const pq = [...result];
    while (pq.length > 0) {
      const cur = pq.shift()!;
      const def = byId.get(cur);
      if (!def) continue;
      for (const fk of def.foreignKeys) {
        const pid = formatTableId(fk.targetTable);
        if (byId.has(pid) && !result.has(pid)) {
          result.add(pid);
          parentAdded.add(pid);
          pq.push(pid);
        }
      }
    }
    return { total: result.size, parents: parentAdded.size, children: childAdded.size };
  }, [scopeMode, subsetTables, includeChildTables, tables]);

  return (
    <Card withBorder shadow="xs" padding="md">
      <Stack gap="md">
        <Group justify="space-between" align="center" wrap="wrap" gap="md">
          <div style={{ flex: '1 1 280px', minWidth: 240 }}>
            <Title order={4}>Generate Data for {workspace}</Title>
            <Text size="xs" c="dimmed">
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
              value={seedOverride}
              onChange={(v) => onSeedOverrideChange(typeof v === 'number' ? v : undefined)}
            />
            <Button
              size="sm"
              variant="light"
              color="gray"
              leftSection={<GitBranch size={15} />}
              onClick={onOpenGraphPreview}
            >
              Preview Graph
            </Button>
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
                loading={launching}
                disabled={!canRun || hasBlockingErrors}
                onClick={onStartRun}
              >
                Run Generator
              </Button>
            </Tooltip>
          </Group>
        </Group>

        {hasUnsavedChanges && (
          <Alert color="orange" variant="light" py={8}>
            <Group justify="space-between" align="center" gap="xs" wrap="wrap">
              <Text size="xs">
                You have unsaved rule changes. Save them before running so your latest curves and rules are included.
              </Text>
              {canEdit && onSaveDraft && (
                <Button
                  size="compact-xs"
                  variant="light"
                  color="orange"
                  loading={savingDraft}
                  onClick={async () => {
                    setSavingDraft(true);
                    try {
                      await onSaveDraft();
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

        {validationIssues.length > 0 && (
          <ValidationIssuesBanner compact canEdit={canEdit} issues={validationIssues} onApplyFix={onApplyFix} />
        )}

        <Group justify="space-between" wrap="wrap" gap="sm">
          <Chip.Group multiple value={formats} onChange={(v) => onFormatsChange(v as ExportFormat[])}>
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
                checked={generateBulkScripts}
                onChange={(e) => onGenerateBulkScriptsChange(e.currentTarget.checked)}
              />
              <RuleExamplePopover ruleId="bulk-loader" />
            </Group>
          )}

          {tables.length > 1 && (
            <SegmentedControl
              size="xs"
              value={scopeMode}
              onChange={(v) => onScopeModeChange(v as 'project' | 'all' | 'subset')}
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
                  onChange={(e) => onIncludeChildTablesChange(e.currentTarget.checked)}
                />
              </Group>
              <MultiSelect
                size="xs"
                searchable
                clearable
                placeholder="Pick target tables for this run..."
                data={tables.map((t) => formatTableId(t.id))}
                value={subsetTables}
                onChange={onSubsetTablesChange}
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
                  onClick={onApplyFirstCredentialsToAll}
                >
                  Copy credentials from {effectiveSources[0].name} to all
                </Button>
              )}
            </Group>
            <SimpleGrid cols={{ base: 1, md: effectiveSources.length > 1 ? 2 : 1 }} spacing="sm">
              {effectiveSources.map((ds, idx) => {
                const spec = targets[ds.id] ?? {
                  jdbcUrl: '',
                  username: '',
                  password: '',
                  loadMode: 'APPEND' as const,
                  allowProdOverride: false,
                  provisionMissingTables: false,
                };
                return (
                  <JdbcTargetCard
                    key={ds.id}
                    ds={ds}
                    color={dataSourceColor(idx)}
                    spec={spec}
                    testResult={testResults[ds.id]}
                    testing={testingDs === ds.id}
                    onUpdate={(patch) => onUpdateTarget(ds.id, patch)}
                    onTest={() => onTestTarget(ds)}
                    onProvision={() => setProvisionDs(ds)}
                  />
                );
              })}
            </SimpleGrid>
          </Stack>
        )}

        {provisionDs && (
          <Suspense fallback={null}>
            {(() => {
              const spec = targets[provisionDs.id];
              const rawPass = spec?.password ?? '';
              const isRef = isSecretReference(rawPass);
              return (
                <TargetSchemaProvisionModal
                  opened
                  onClose={() => setProvisionDs(null)}
                  workspace={workspace}
                  jdbcUrl={spec?.jdbcUrl ?? ''}
                  username={spec?.username ?? ''}
                  password={isRef ? undefined : rawPass}
                  passwordRef={isRef ? rawPass.trim() : undefined}
                  dialect={provisionDs.dialect}
                  dataSourceId={effectiveSources.length > 1 ? provisionDs.id : undefined}
                  subsetTables={effectiveSubsetTables}
                  includeChildTables={
                    scopeMode === 'subset' && subsetTables.length > 0 ? includeChildTables : undefined
                  }
                  allowProtectedHost={Boolean(spec?.allowProdOverride)}
                  canEdit={canEdit}
                />
              );
            })()}
          </Suspense>
        )}
      </Stack>
    </Card>
  );
}
