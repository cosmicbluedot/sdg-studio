import { useEffect, useMemo, useState } from 'react';
import {
  Alert,
  Badge,
  Button,
  Card,
  Checkbox,
  Chip,
  Code,
  Collapse,
  CopyButton,
  Divider,
  Grid,
  Group,
  Loader,
  Modal,
  MultiSelect,
  NumberInput,
  Paper,
  PasswordInput,
  Progress,
  ScrollArea,
  SegmentedControl,
  Select,
  SimpleGrid,
  Stack,
  Switch,
  Table,
  Tabs,
  Text,
  TextInput,
  ThemeIcon,
  Title,
  Tooltip,
} from '@mantine/core';
import { notifications } from '@mantine/notifications';
import {
  Check,
  CheckCircle2,
  ChevronDown,
  ChevronRight,
  Clock,
  Copy,
  Database,
  Download,
  Eye,
  FileArchive,
  FileSpreadsheet,
  Gauge,
  GitBranch,
  Layers,
  Play,
  PlugZap,
  RefreshCw,
  RotateCcw,
  ShieldAlert,
  ShieldCheck,
  Users,
  XCircle,
} from 'lucide-react';
import { api } from '../api';
import { useRunStream } from '../hooks/useRunStream';
import {
  formatBytes,
  formatDialectLabel,
  formatDurationSeconds,
  formatRunTitle,
  formatTableId,
  isCopyMaskRun,
  resolveProjectScope,
  type BulkLoadMode,
  type DataSourceConfig,
  type ExportFormat,
  type GraphPreviewResponse,
  type JdbcTargetSpec,
  type RunStatusResponse,
  type TableDef,
  type ValidationIssue,
  type ValidationQuickFix,
} from '../types';
import { BulkLoadReportCard } from './BulkLoadReportCard';
import { dataSourceColor } from './DataSourcesView';
import { RuleExamplePopover } from './RuleExamplePopover';
import { ValidationIssuesBanner } from './ValidationIssuesBanner';

const FORMAT_OPTIONS: { value: ExportFormat; label: string }[] = [
  { value: 'SQL', label: 'SQL Script' },
  { value: 'CSV', label: 'CSV' },
  { value: 'JSON', label: 'JSON' },
  { value: 'NDJSON', label: 'NDJSON' },
  { value: 'PARQUET', label: 'Parquet' },
  { value: 'JDBC', label: 'Direct DB (JDBC)' },
];

const CATEGORY_ORDER: Record<string, number> = {
  SQL: 0,
  CSV: 1,
  JSON: 2,
  NDJSON: 3,
  PARQUET: 4,
  REPORT: 5,
  OTHER: 6,
};

const CATEGORY_COLORS: Record<string, string> = {
  SQL: 'indigo',
  CSV: 'teal',
  JSON: 'gray',
  NDJSON: 'gray',
  PARQUET: 'gray',
  BULK_SCRIPT: 'gray',
  REPORT: 'orange',
  OTHER: 'gray',
};

interface RunPanelProps {
  workspace: string;
  defaultSeed: number;
  dataSources: DataSourceConfig[];
  tables: TableDef[];
  projectTables?: string[];
  canRun?: boolean;
  canEdit?: boolean;
  hasUnsavedChanges?: boolean;
  onSaveDraft?: () => Promise<void>;
  validationIssues?: ValidationIssue[];
  onApplyFix?: (fix: ValidationQuickFix) => Promise<void>;
  onRunCountChange?: (count: number) => void;
}

import {
  loadInitialRunTargets as buildInitialTargets,
  persistRunTargetsWithoutPasswords as persistTargetsWithoutPasswords,
} from './runs/runTargetStorage';

export function RunPanel({
  workspace,
  defaultSeed,
  dataSources,
  tables,
  projectTables,
  canRun = true,
  canEdit = false,
  hasUnsavedChanges = false,
  onSaveDraft,
  validationIssues = [],
  onApplyFix,
  onRunCountChange,
}: RunPanelProps) {
  const hasBlockingErrors = validationIssues.some((i) => i.severity === 'ERROR');
  const [savingDraft, setSavingDraft] = useState(false);
  const projectScope = useMemo(() => resolveProjectScope(tables, projectTables), [tables, projectTables]);
  const [formats, setFormats] = useState<ExportFormat[]>(['SQL']);
  const [generateBulkScripts, setGenerateBulkScripts] = useState(false);
  const [seedOverride, setSeedOverride] = useState<number | undefined>(defaultSeed);
  const [scopeMode, setScopeMode] = useState<'project' | 'all' | 'subset'>(() =>
    (projectTables?.length ?? 0) > 0 ? 'project' : 'all'
  );
  const [subsetTables, setSubsetTables] = useState<string[]>([]);
  const [includeChildTables, setIncludeChildTables] = useState(false);

  useEffect(() => {
    setScopeMode(projectScope.hasScope ? 'project' : 'all');
  }, [workspace, projectScope.hasScope]);

  const effectiveSubsetTables =
    scopeMode === 'project' && projectScope.hasScope
      ? Array.from(projectScope.coreIds)
      : scopeMode === 'subset' && subsetTables.length > 0
        ? subsetTables
        : undefined;
  const [targets, setTargets] = useState<Record<string, JdbcTargetSpec>>(() => buildInitialTargets(workspace, dataSources));
  const [testResults, setTestResults] = useState<Record<string, { ok: boolean; msg: string }>>({});
  const [testingDs, setTestingDs] = useState<string | null>(null);

  const [runs, setRuns] = useState<RunStatusResponse[]>([]);
  const [selectedRunId, setSelectedRunId] = useState<string | null>(null);
  const [showDiagnostics, setShowDiagnostics] = useState(false);
  const [launching, setLaunching] = useState(false);

  useEffect(() => {
    setShowDiagnostics(false);
  }, [selectedRunId]);
  const [rollingBack, setRollingBack] = useState(false);
  const { subscribe } = useRunStream(workspace);

  // In-browser artifact file preview modal
  const [previewFile, setPreviewFile] = useState<{ path: string; content: string; truncated: boolean } | null>(null);
  const [previewLoadingPath, setPreviewLoadingPath] = useState<string | null>(null);

  // Connected Multi-Table Graph Preview modal
  const [graphPreviewOpen, setGraphPreviewOpen] = useState(false);
  const [graphPreviewRows, setGraphPreviewRows] = useState<number>(4);
  const [graphPreviewLoading, setGraphPreviewLoading] = useState(false);
  const [graphPreviewData, setGraphPreviewData] = useState<GraphPreviewResponse | null>(null);

  const effectiveSources: DataSourceConfig[] =
    dataSources.length > 0
      ? dataSources
      : [{ id: 'default', name: 'Target Database', dialect: 'GENERIC', ddlFiles: [] }];

  // Strictly reload & reset whenever active project changes (keeping sessionStorage credentials!)
  useEffect(() => {
    setSeedOverride(defaultSeed);
    setTargets(buildInitialTargets(workspace, dataSources));
    setTestResults({});
    setRuns([]);
    setSelectedRunId(null);
    let cancelled = false;
    api
      .listWorkspaceRuns(workspace)
      .then((list) => {
        if (cancelled) return;
        setRuns(list);
        onRunCountChange?.(list.length);
        if (list.length > 0) setSelectedRunId(list[0].runId);
      })
      .catch(() => {});
    return () => {
      cancelled = true;
    };
  }, [workspace, defaultSeed, dataSources.map((d) => `${d.id}:${d.jdbcUrl ?? ''}`).join('|')]);

  async function loadGraphPreview(rowsPerTable = graphPreviewRows) {
    setGraphPreviewLoading(true);
    try {
      const res = await api.previewConnectedGraph(workspace, {
        rowsPerTable,
        subsetTables: effectiveSubsetTables,
        includeChildTables: scopeMode === 'subset' && subsetTables.length > 0 ? includeChildTables : undefined,
      });
      setGraphPreviewData(res);
    } catch (e) {
      notifications.show({ title: 'Connected Preview failed', message: String(e), color: 'red' });
    } finally {
      setGraphPreviewLoading(false);
    }
  }

  function handleOpenGraphPreview() {
    setGraphPreviewOpen(true);
    void loadGraphPreview(graphPreviewRows);
  }

  function updateTarget(dsId: string, patch: Partial<JdbcTargetSpec>) {
    setTargets((prev) => {
      const next = {
        ...prev,
        [dsId]: {
          ...(prev[dsId] ?? { jdbcUrl: '', username: '', password: '', loadMode: 'APPEND' as const, allowProdOverride: false }),
          ...patch,
        },
      };
      persistTargetsWithoutPasswords(workspace, next);
      return next;
    });
  }

  function applyFirstCredentialsToAll() {
    if (effectiveSources.length < 2) return;
    const first = targets[effectiveSources[0].id];
    if (!first) return;
    setTargets((prev) => {
      const next: Record<string, JdbcTargetSpec> = {};
      for (const ds of effectiveSources) {
        const cur = prev[ds.id] ?? { jdbcUrl: ds.jdbcUrl ?? '', username: '', password: '', loadMode: 'APPEND' as const, allowProdOverride: false };
        next[ds.id] = { ...cur, username: first.username, password: first.password };
      }
      persistTargetsWithoutPasswords(workspace, next);
      return next;
    });
    notifications.show({ title: 'Credentials applied', message: `Copied credentials from ${effectiveSources[0].name} to all databases.`, color: 'indigo' });
  }

  async function handleInspectArtifact(runId: string, path: string) {
    setPreviewLoadingPath(path);
    try {
      const res = await fetch(`/api/runs/${encodeURIComponent(runId)}/files/${path}`);
      if (!res.ok) throw new Error(`${res.status} ${res.statusText}`);
      const fullText = await res.text();
      const lines = fullText.split('\n');
      const truncated = lines.length > 250;
      setPreviewFile({
        path,
        content: truncated ? lines.slice(0, 250).join('\n') : fullText,
        truncated,
      });
    } catch (e) {
      notifications.show({ title: 'Preview failed', message: String(e), color: 'red' });
    } finally {
      setPreviewLoadingPath(null);
    }
  }

  async function handleTestTarget(ds: DataSourceConfig) {
    const spec = targets[ds.id];
    if (!spec?.jdbcUrl?.trim()) {
      notifications.show({ title: 'Missing JDBC URL', message: `Enter a JDBC URL for ${ds.name}.`, color: 'orange' });
      return;
    }
    setTestingDs(ds.id);
    try {
      const res = await api.testDb({
        jdbcUrl: spec.jdbcUrl,
        username: spec.username,
        password: spec.password,
        dialect: ds.dialect,
      });
      const msg = res.connected
        ? `Connected: ${res.productName} ${res.productVersion}`
        : res.error ?? 'Connection failed';
      setTestResults((prev) => ({ ...prev, [ds.id]: { ok: res.connected, msg } }));
      notifications.show({
        title: res.connected ? `${ds.name} — Connected` : `${ds.name} — Connection Failed`,
        message: msg,
        color: res.connected ? 'teal' : 'red',
      });
    } catch (e) {
      const msg = String(e);
      setTestResults((prev) => ({ ...prev, [ds.id]: { ok: false, msg } }));
      notifications.show({ title: `${ds.name} — Error`, message: msg, color: 'red' });
    } finally {
      setTestingDs(null);
    }
  }

  async function handleStartRun() {
    if (formats.length === 0) {
      notifications.show({ title: 'Select a format', message: 'Choose at least one output format.', color: 'orange' });
      return;
    }
    const needsJdbc = formats.includes('JDBC');
    if (needsJdbc) {
      const missing = effectiveSources.filter((ds) => !targets[ds.id]?.jdbcUrl?.trim());
      if (missing.length > 0) {
        notifications.show({
          title: 'Missing JDBC URL',
          message: `Enter a JDBC URL for: ${missing.map((m) => m.name).join(', ')}`,
          color: 'orange',
        });
        return;
      }
    }

    setLaunching(true);
    try {
      const singleTarget = effectiveSources.length === 1 ? targets[effectiveSources[0].id] : undefined;
      const created = await api.startGeneration(workspace, {
        formats,
        seedOverride,
        jdbcUrl: needsJdbc && singleTarget ? singleTarget.jdbcUrl : undefined,
        username: needsJdbc && singleTarget ? singleTarget.username : undefined,
        password: needsJdbc && singleTarget ? singleTarget.password : undefined,
        loadMode: needsJdbc && singleTarget ? singleTarget.loadMode : undefined,
        allowProdOverride: needsJdbc && singleTarget ? singleTarget.allowProdOverride : undefined,
        bulkLoadMode: needsJdbc && singleTarget ? (singleTarget.bulkLoadMode ?? 'AUTO') : undefined,
        allowLocalInfile: needsJdbc && singleTarget ? Boolean(singleTarget.allowLocalInfile) : undefined,
        generateBulkScripts: formats.includes('CSV') && generateBulkScripts ? true : undefined,
        jdbcTargets: needsJdbc ? targets : undefined,
        subsetTables: effectiveSubsetTables,
        includeChildTables: scopeMode === 'subset' && subsetTables.length > 0 ? includeChildTables : undefined,
      });

      setRuns((prev) => {
        const next = [created, ...prev];
        onRunCountChange?.(next.length);
        return next;
      });
      setSelectedRunId(created.runId);

      subscribe(created.runId, {
        onUpdate: (update) => {
          setRuns((prev) => prev.map((r) => (r.runId === update.runId ? update : r)));
        },
        onTerminal: (update) => {
          if (update.status === 'COMPLETED' || update.status === 'FAILED') {
            notifications.show({
              title: update.status === 'COMPLETED' ? 'Generation Complete' : 'Generation Failed',
              message:
                update.status === 'COMPLETED'
                  ? `${(update.qualityReport?.totalRowsGenerated ?? update.rowsEmitted).toLocaleString()} rows generated for ${workspace}`
                  : update.error ?? 'Unknown error',
              color: update.status === 'COMPLETED' ? 'teal' : 'red',
            });
          }
        },
      });
    } catch (e) {
      notifications.show({ title: 'Launch failed', message: String(e), color: 'red' });
    } finally {
      setLaunching(false);
    }
  }

  async function handleRollback(run: RunStatusResponse) {
    setRollingBack(true);
    try {
      const singleTarget = effectiveSources.length === 1 ? targets[effectiveSources[0].id] : undefined;
      const res = await api.rollbackRun(run.runId, {
        jdbcUrl: singleTarget?.jdbcUrl,
        username: singleTarget?.username,
        password: singleTarget?.password,
        jdbcTargets: targets,
      });
      notifications.show({
        title: 'Rollback Complete',
        message: `Surgically deleted ${res.totalDeleted} synthetic rows across target database(s)`,
        color: 'teal',
      });
      const refreshed = await api.listWorkspaceRuns(workspace);
      setRuns(refreshed);
    } catch (e) {
      notifications.show({ title: 'Rollback failed', message: String(e), color: 'red' });
    } finally {
      setRollingBack(false);
    }
  }

  const selectedRun = runs.find((r) => r.runId === selectedRunId) ?? runs[0] ?? null;
  const needsJdbc = formats.includes('JDBC');

  function renderStatusBadge(status: string) {
    switch (status) {
      case 'COMPLETED':
        return (
          <Badge color="teal" variant="light" leftSection={<CheckCircle2 size={12} />}>
            Completed
          </Badge>
        );
      case 'FAILED':
        return (
          <Badge color="red" variant="light" leftSection={<XCircle size={12} />}>
            Failed
          </Badge>
        );
      case 'ROLLED_BACK':
        return (
          <Badge color="orange" variant="light" leftSection={<RotateCcw size={12} />}>
            Rolled Back
          </Badge>
        );
      default:
        return (
          <Badge color="indigo" variant="light" leftSection={<Loader size={10} />}>
            Running
          </Badge>
        );
    }
  }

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
    <Stack gap="lg">
      {/* Compact Run Launcher */}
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
                onChange={(v) => setSeedOverride(typeof v === 'number' ? v : undefined)}
              />
              <Button
                size="sm"
                variant="light"
                color="gray"
                leftSection={<GitBranch size={15} />}
                onClick={handleOpenGraphPreview}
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
                  onClick={handleStartRun}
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
            <ValidationIssuesBanner
              compact
              canEdit={canEdit}
              issues={validationIssues}
              onApplyFix={onApplyFix}
            />
          )}

          <Group justify="space-between" wrap="wrap" gap="sm">
            <Chip.Group multiple value={formats} onChange={(v) => setFormats(v as ExportFormat[])}>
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
                  onChange={(e) => setGenerateBulkScripts(e.currentTarget.checked)}
                />
                <RuleExamplePopover ruleId="bulk-loader" />
              </Group>
            )}

            {tables.length > 1 && (
              <SegmentedControl
                size="xs"
                value={scopeMode}
                onChange={(v) => setScopeMode(v as 'project' | 'all' | 'subset')}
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
                    onChange={(e) => setIncludeChildTables(e.currentTarget.checked)}
                  />
                </Group>
                <MultiSelect
                  size="xs"
                  searchable
                  clearable
                  placeholder="Pick target tables for this run..."
                  data={tables.map((t) => formatTableId(t.id))}
                  value={subsetTables}
                  onChange={setSubsetTables}
                />
                {resolvedSubsetPreview && (
                  <Group gap={6}>
                    <Badge size="xs" color="indigo" variant="filled">
                      {resolvedSubsetPreview.total} total table{resolvedSubsetPreview.total === 1 ? '' : 's'} will run
                    </Badge>
                    {resolvedSubsetPreview.parents > 0 && (
                      <Badge size="xs" color="teal" variant="light">
                        +{resolvedSubsetPreview.parents} auto-included parent{resolvedSubsetPreview.parents === 1 ? '' : 's'}
                      </Badge>
                    )}
                    {resolvedSubsetPreview.children > 0 && (
                      <Badge size="xs" color="gray" variant="light">
                        +{resolvedSubsetPreview.children} auto-included child{resolvedSubsetPreview.children === 1 ? '' : 'ren'}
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
                    onClick={applyFirstCredentialsToAll}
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
                  };
                  const color = dataSourceColor(idx);
                  const testResult = testResults[ds.id];

                  return (
                    <Paper key={ds.id} withBorder p="sm" radius="md">
                      <Stack gap="xs">
                        <Group justify="space-between" wrap="nowrap">
                          <Group gap="xs">
                            <ThemeIcon size="sm" variant="light" color={color}>
                              <Database size={13} />
                            </ThemeIcon>
                            <Text size="sm" fw={600}>
                              {ds.name}
                            </Text>
                            <Badge size="xs" color={color} variant="light">
                              {formatDialectLabel(ds.dialect)}
                            </Badge>
                          </Group>
                          <Button
                            size="compact-xs"
                            variant="default"
                            leftSection={<PlugZap size={12} />}
                            loading={testingDs === ds.id}
                            onClick={() => handleTestTarget(ds)}
                          >
                            Test Connection
                          </Button>
                        </Group>

                        {testResult && (
                          <Text size="xs" c={testResult.ok ? 'teal' : 'red'}>
                            {testResult.msg}
                          </Text>
                        )}

                        <TextInput
                          size="xs"
                          label="JDBC URL"
                          placeholder={
                            ds.dialect === 'MYSQL'
                              ? 'jdbc:mysql://sdg-mysql:3306/sdg_analytics?allowPublicKeyRetrieval=true&useSSL=false'
                              : 'jdbc:postgresql://sdg-postgres:5432/sdg_core'
                          }
                          value={spec.jdbcUrl}
                          onChange={(e) => updateTarget(ds.id, { jdbcUrl: e.currentTarget.value })}
                        />

                        <Group grow>
                          <TextInput
                            size="xs"
                            label="Username"
                            autoComplete="off"
                            value={spec.username}
                            onChange={(e) => updateTarget(ds.id, { username: e.currentTarget.value })}
                          />
                          <PasswordInput
                            size="xs"
                            label="Password (memory only)"
                            placeholder="Never stored on disk"
                            autoComplete="new-password"
                            value={spec.password}
                            onChange={(e) => updateTarget(ds.id, { password: e.currentTarget.value })}
                          />
                        </Group>

                        <SimpleGrid cols={2} spacing="xs">
                          <Select
                            size="xs"
                            label="Write Mode"
                            data={[
                              { value: 'APPEND', label: 'Append safely (keep existing)' },
                              { value: 'CLEAN_AND_LOAD', label: 'Clean & reload (delete first)' },
                            ]}
                            value={spec.loadMode}
                            onChange={(v) =>
                              updateTarget(ds.id, { loadMode: (v as 'APPEND' | 'CLEAN_AND_LOAD') ?? 'APPEND' })
                            }
                          />
                          <Select
                            size="xs"
                            label={
                              <Group gap={4} display="inline-flex" wrap="nowrap">
                                <span>Load Engine</span>
                                <RuleExamplePopover ruleId="bulk-loader" />
                              </Group>
                            }
                            data={[
                              { value: 'AUTO', label: 'Auto (native if eligible)' },
                              { value: 'NATIVE_ONLY', label: 'Native Bulk Only (strict)' },
                              { value: 'JDBC_BATCH', label: 'JDBC Batch (standard)' },
                            ]}
                            value={spec.bulkLoadMode ?? 'AUTO'}
                            onChange={(v) =>
                              updateTarget(ds.id, { bulkLoadMode: (v as BulkLoadMode) ?? 'AUTO' })
                            }
                          />
                        </SimpleGrid>

                        <Group gap="md" wrap="wrap">
                          <Checkbox
                            size="xs"
                            label="Allow protected production host patterns"
                            checked={Boolean(spec.allowProdOverride)}
                            onChange={(e) => updateTarget(ds.id, { allowProdOverride: e.currentTarget.checked })}
                          />
                          {(ds.dialect === 'MYSQL' || spec.jdbcUrl.toLowerCase().startsWith('jdbc:mysql:')) &&
                            (spec.bulkLoadMode ?? 'AUTO') !== 'JDBC_BATCH' && (
                              <Checkbox
                                size="xs"
                                label="Allow MySQL LOCAL INFILE (in-memory)"
                                checked={Boolean(spec.allowLocalInfile)}
                                onChange={(e) => updateTarget(ds.id, { allowLocalInfile: e.currentTarget.checked })}
                              />
                            )}
                        </Group>
                      </Stack>
                    </Paper>
                  );
                })}
              </SimpleGrid>
            </Stack>
          )}
        </Stack>
      </Card>

      {/* Master-Detail Run History & Inspector */}
      <Grid gutter="md">
        <Grid.Col span={{ base: 12, lg: 5 }}>
          <Card withBorder shadow="xs" padding="md" h="100%">
            <Stack gap="sm">
              <Group justify="space-between">
                <Title order={5}>Project Runs ({runs.length})</Title>
                <Badge variant="outline" size="sm">
                  {workspace}
                </Badge>
              </Group>

              {runs.length === 0 ? (
                <Paper p="xl" radius="md" bg="var(--mantine-color-default-hover)" ta="center">
                  <Text size="sm" fw={500}>
                    No runs for {workspace} yet
                  </Text>
                  <Text size="xs" c="dimmed" mt={4}>
                    Pick output formats above and click Run Generator to create your first dataset.
                  </Text>
                </Paper>
              ) : (
                <ScrollArea mah={460}>
                  <Stack gap="xs">
                    {runs.map((run, idx) => {
                      const active = selectedRun?.runId === run.runId;
                      const isMask = isCopyMaskRun(run);
                      const seqNum = runs.length - idx;
                      const rowCount =
                        run.copyMaskAudit?.totalRowsCopied ??
                        run.qualityReport?.totalRowsGenerated ??
                        run.rowsEmitted;
                      return (
                        <Paper
                          key={run.runId}
                          withBorder
                          p="sm"
                          radius="md"
                          onClick={() => setSelectedRunId(run.runId)}
                          style={{
                            cursor: 'pointer',
                            borderColor: active
                              ? isMask
                                ? 'var(--mantine-color-teal-5)'
                                : 'var(--mantine-color-indigo-5)'
                              : undefined,
                            background: active
                              ? isMask
                                ? 'var(--mantine-color-teal-light)'
                                : 'var(--mantine-color-indigo-light)'
                              : undefined,
                          }}
                        >
                          <Group justify="space-between" wrap="nowrap" gap="xs" mb={4}>
                            <Group gap={6} wrap="nowrap" style={{ minWidth: 0 }}>
                              <ThemeIcon size="xs" radius="sm" variant="light" color={isMask ? 'teal' : 'indigo'}>
                                {isMask ? <ShieldAlert size={11} /> : <Play size={11} />}
                              </ThemeIcon>
                              <Text size="xs" fw={700} truncate>
                                {formatRunTitle(run, seqNum)}
                              </Text>
                            </Group>
                            {renderStatusBadge(run.status)}
                          </Group>
                          <Group justify="space-between" mt={4} wrap="nowrap" gap="xs">
                            <Group gap={4} wrap="wrap">
                              {run.formats.map((f) => (
                                <Badge key={f} size="xs" variant="default">
                                  {f}
                                </Badge>
                              ))}
                              {isMask && (run.copyMaskAudit?.totalValuesMasked ?? 0) > 0 && (
                                <Badge size="xs" variant="light" color="teal">
                                  {run.copyMaskAudit!.totalValuesMasked.toLocaleString()} masked
                                </Badge>
                              )}
                            </Group>
                            <Group gap={6} wrap="nowrap" style={{ flexShrink: 0 }}>
                              <Text size="xs" fw={600}>
                                {rowCount.toLocaleString()} rows
                              </Text>
                              <Text size="xs" c="dimmed">
                                · {new Date(run.startedAt).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })}
                              </Text>
                            </Group>
                          </Group>
                        </Paper>
                      );
                    })}
                  </Stack>
                </ScrollArea>
              )}
            </Stack>
          </Card>
        </Grid.Col>

        <Grid.Col span={{ base: 12, lg: 7 }}>
          <Card withBorder shadow="xs" padding="md" h="100%">
            {!selectedRun ? (
              <Stack align="center" justify="center" mih={320} gap="xs">
                <FileSpreadsheet size={34} opacity={0.35} />
                <Text size="sm" c="dimmed">
                  Select a run on the left to inspect its Quality Report, download files, or rollback.
                </Text>
              </Stack>
            ) : (
              <Stack gap="md">
                <Group justify="space-between" align="flex-start" wrap="nowrap" gap="sm">
                  <div style={{ flex: 1, minWidth: 0 }}>
                    <Group gap="xs" wrap="nowrap">
                      <ThemeIcon size="sm" radius="sm" variant="light" color={isCopyMaskRun(selectedRun) ? 'teal' : 'indigo'}>
                        {isCopyMaskRun(selectedRun) ? <ShieldAlert size={13} /> : <Play size={13} />}
                      </ThemeIcon>
                      <Title order={5}>
                        {formatRunTitle(
                          selectedRun,
                          runs.length - Math.max(0, runs.findIndex((r) => r.runId === selectedRun.runId))
                        )}
                      </Title>
                      {renderStatusBadge(selectedRun.status)}
                    </Group>
                    <Group gap={6} mt={2} wrap="wrap">
                      <Text size="xs" c="dimmed">
                        Started {new Date(selectedRun.startedAt).toLocaleString()}
                        {selectedRun.status === 'RUNNING' && selectedRun.currentTable
                          ? ` · Running ${selectedRun.currentTable}...`
                          : ''}
                      </Text>
                      <Text size="xs" c="dimmed">·</Text>
                      <CopyButton value={selectedRun.runId}>
                        {({ copied, copy }) => (
                          <Badge
                            size="xs"
                            variant="outline"
                            color={copied ? 'teal' : 'gray'}
                            style={{ cursor: 'pointer', textTransform: 'none', fontFamily: 'var(--mantine-font-family-monospace)' }}
                            rightSection={copied ? <Check size={10} /> : <Copy size={10} />}
                            onClick={copy}
                          >
                            {copied ? 'Copied ID' : selectedRun.runId}
                          </Badge>
                        )}
                      </CopyButton>
                    </Group>
                  </div>

                  <Group gap="xs" wrap="nowrap" style={{ flexShrink: 0 }}>
                    {(selectedRun.status === 'COMPLETED' || selectedRun.copyMaskAudit) && (
                      <Tooltip label="Open integrity-hashed PII compliance attestation (print to PDF)" withArrow>
                        <Button
                          component="a"
                          href={`/api/v1/runs/${encodeURIComponent(selectedRun.runId)}/attestation?format=html`}
                          target="_blank"
                          rel="noopener noreferrer"
                          size="xs"
                          variant="default"
                          leftSection={<ShieldCheck size={14} />}
                        >
                          Attestation
                        </Button>
                      </Tooltip>
                    )}
                    {selectedRun.exportedFiles.length > 0 && (
                      <Button
                        component="a"
                        href={`/api/runs/${encodeURIComponent(selectedRun.runId)}/download-zip`}
                        size="xs"
                        leftSection={<FileArchive size={14} />}
                      >
                        Download All (.zip)
                      </Button>
                    )}
                  </Group>
                </Group>

                {(selectedRun.status === 'RUNNING' || selectedRun.status === 'PENDING' || selectedRun.status === 'CANCELLING') && (
                  <Stack gap={4}>
                    <Group justify="space-between" gap="xs">
                      <Text size="xs" fw={600} c="indigo">
                        {selectedRun.status === 'CANCELLING'
                          ? 'Cancelling run...'
                          : selectedRun.currentTable
                            ? `Generating ${selectedRun.currentTable}...`
                            : 'Generating dataset...'}
                      </Text>
                      <Group gap="xs">
                        <Text size="xs" c="dimmed" className="sdg-num">
                          {selectedRun.rowsEmitted.toLocaleString()} rows emitted
                        </Text>
                        {canRun && selectedRun.status !== 'CANCELLING' && (
                          <Button
                            size="compact-xs"
                            variant="default"
                            color="red"
                            onClick={async () => {
                              try {
                                const updated = await api.cancelRun(selectedRun.runId);
                                setRuns((prev) => prev.map((r) => (r.runId === updated.runId ? updated : r)));
                                notifications.show({ title: 'Cancellation requested', message: `Stopping ${selectedRun.runId}.`, color: 'orange' });
                              } catch (e) {
                                notifications.show({ title: 'Cancel failed', message: String(e), color: 'red' });
                              }
                            }}
                          >
                            Cancel
                          </Button>
                        )}
                      </Group>
                    </Group>
                    <Progress value={100} animated striped size="sm" color="indigo" />
                  </Stack>
                )}

                {selectedRun.error && (
                  <Alert color="red" title="Run Failed">
                    {selectedRun.error}
                  </Alert>
                )}

                <Tabs defaultValue="quality">
                  <Tabs.List mb="md">
                    <Tabs.Tab value="quality">Quality Report</Tabs.Tab>
                    <Tabs.Tab value="downloads">
                      Downloads ({selectedRun.fileDetails?.length ?? selectedRun.exportedFiles.length})
                    </Tabs.Tab>
                    {selectedRun.hasManifest && <Tabs.Tab value="rollback">Rollback</Tabs.Tab>}
                  </Tabs.List>

                  {/* Tab 1: Quality Report */}
                  <Tabs.Panel value="quality">
                    {selectedRun.qualityReport ? (
                      <Stack gap="md">
                        <SimpleGrid cols={{ base: 2, sm: 4 }} spacing="sm">
                          <Paper withBorder p="sm" radius="md">
                            <Group gap="xs" mb={4}>
                              <ThemeIcon size="sm" variant="light" color="indigo">
                                <Layers size={13} />
                              </ThemeIcon>
                              <Text size="xs" c="dimmed">
                                Total Rows
                              </Text>
                            </Group>
                            <Text fw={700} size="lg">
                              {selectedRun.qualityReport.totalRowsGenerated.toLocaleString()}
                            </Text>
                          </Paper>

                          <Paper withBorder p="sm" radius="md">
                            <Group gap="xs" mb={4}>
                              <ThemeIcon size="sm" variant="light" color="indigo">
                                <Clock size={13} />
                              </ThemeIcon>
                              <Text size="xs" c="dimmed">
                                Duration
                              </Text>
                            </Group>
                            <Text fw={700} size="lg">
                              {formatDurationSeconds(selectedRun.qualityReport.durationMs)}
                            </Text>
                            <Text size="xs" c="dimmed">
                              {selectedRun.qualityReport.durationMs.toLocaleString()} ms
                            </Text>
                          </Paper>

                          <Paper withBorder p="sm" radius="md">
                            <Group gap="xs" mb={4}>
                              <ThemeIcon size="sm" variant="light" color="gray">
                                <Gauge size={13} />
                              </ThemeIcon>
                              <Text size="xs" c="dimmed">
                                Throughput
                              </Text>
                            </Group>
                            <Text fw={700} size="md" style={{ whiteSpace: 'nowrap' }}>
                              {Math.round(selectedRun.qualityReport.rowsPerSecond).toLocaleString()} rows/s
                            </Text>
                            <Text size="xs" c="dimmed">
                              rows generated / sec
                            </Text>
                          </Paper>

                          <Paper withBorder p="sm" radius="md">
                            <Group gap="xs" mb={4}>
                              <ThemeIcon size="sm" variant="light" color="teal">
                                <ShieldCheck size={13} />
                              </ThemeIcon>
                              <Text size="xs" c="dimmed">
                                FK Integrity
                              </Text>
                            </Group>
                            <Text fw={700} size="lg" c="teal">
                              {selectedRun.qualityReport.allForeignKeysVerified ? '100% Pass' : 'Failed'}
                            </Text>
                          </Paper>
                        </SimpleGrid>

                        {(selectedRun.qualityReport.assertions?.length ?? 0) > 0 && (
                          <Stack gap={6}>
                            <Group justify="space-between">
                              <Text size="xs" fw={700} tt="uppercase" c="dimmed">
                                Quality-Gate Assertions
                              </Text>
                              <Badge
                                size="xs"
                                color={selectedRun.qualityReport.allAssertionsPassed ? 'teal' : 'red'}
                                variant="filled"
                              >
                                {selectedRun.qualityReport.allAssertionsPassed ? 'ALL PASS' : 'FAILED'}
                              </Badge>
                            </Group>
                            {selectedRun.qualityReport.assertions!.map((ar, idx) => (
                              <Group
                                key={idx}
                                justify="space-between"
                                px="xs"
                                py={5}
                                style={{
                                  border: `1px solid var(--mantine-color-${ar.passed ? 'teal' : 'red'}-3)`,
                                  borderRadius: 6,
                                }}
                              >
                                <Group gap="xs">
                                  <Badge size="xs" color={ar.passed ? 'teal' : 'red'} variant="light">
                                    {ar.passed ? 'PASS' : 'FAIL'}
                                  </Badge>
                                  <Text size="xs" fw={600}>
                                    {ar.name}
                                  </Text>
                                  <Text size="xs" ff="monospace" c="dimmed">
                                    ({ar.table})
                                  </Text>
                                </Group>
                                <Text size="xs" c={ar.passed ? 'dimmed' : 'red'}>
                                  {ar.details}
                                </Text>
                              </Group>
                            ))}
                          </Stack>
                        )}

                        {(() => {
                          const sf = selectedRun.qualityReport.statisticalFidelity;
                          if (!sf) return null;
                          const cats = sf.categoricals ?? [];
                          const seas = sf.seasonals ?? [];
                          const rules = sf.rules ?? [];
                          const hasLowSample =
                            sf.columnCurves.some((c) => c.status === 'LOW_SAMPLE') ||
                            sf.correlations.some((c) => c.status === 'LOW_SAMPLE') ||
                            cats.some((c) => c.status === 'LOW_SAMPLE') ||
                            seas.some((c) => c.status === 'LOW_SAMPLE') ||
                            rules.some((r) => r.status === 'LOW_SAMPLE');
                          const totalMetrics =
                            sf.columnCurves.length + sf.correlations.length + cats.length + seas.length + rules.length;
                          if (totalMetrics === 0 && sf.diagnostics.length === 0) return null;
                          const RULE_TYPE_META: Record<string, { label: string; color: string }> = {
                            NULL_GROUP: { label: 'Blank Together', color: 'gray' },
                            TIME_SERIES: { label: 'Time Drift', color: 'gray' },
                            CAT_DEP: { label: 'Category CPT', color: 'gray' },
                            CARDINALITY: { label: 'Count Curve', color: 'indigo' },
                            DAY_LAG: { label: 'Date Lag', color: 'teal' },
                            XOR_SPLIT: { label: 'Either / Or', color: 'orange' },
                            COND_CARDINALITY: { label: 'Child Count', color: 'indigo' },
                            LIFECYCLE: { label: 'Step History', color: 'teal' },
                            STATE_MACHINE: { label: 'Branching Flow', color: 'gray' },
                            SIBLING_SPLIT: { label: 'Exact Total', color: 'gray' },
                          };
                          return (
                            <Stack gap={6}>
                              <Group justify="space-between" align="center">
                                <Group gap={6}>
                                  <Text size="xs" fw={700} tt="uppercase" c="dimmed">
                                    Statistical Fidelity
                                  </Text>
                                  <RuleExamplePopover ruleId="statistical-fidelity" />
                                </Group>
                                <Badge
                                  size="xs"
                                  variant="filled"
                                  color={
                                    sf.overallScorePct == null
                                      ? hasLowSample
                                        ? 'gray'
                                        : rules.length > 0
                                          ? 'indigo'
                                          : 'orange'
                                      : sf.overallScorePct >= 90
                                        ? 'teal'
                                        : sf.overallScorePct >= 75
                                          ? 'orange'
                                          : 'orange'
                                  }
                                >
                                  {sf.overallScorePct != null
                                    ? `${sf.overallScorePct.toFixed(1)}% Match`
                                    : hasLowSample
                                      ? 'Low Sample'
                                      : rules.length > 0
                                        ? 'Rule Summary'
                                        : 'Diagnostics'}
                                </Badge>
                              </Group>
                              <Text size="11px" c="dimmed">
                                Measures how closely generated rows match curves, linked correlations, and business rules.
                                Strict 0-violation invariant checks appear under Quality-Gate Assertions above.
                              </Text>

                              {rules.length > 0 && (
                                <Table striped withTableBorder fz="xs">
                                  <Table.Thead>
                                    <Table.Tr>
                                      <Table.Th>Business Rule</Table.Th>
                                      <Table.Th miw={104} style={{ whiteSpace: 'nowrap' }}>Type</Table.Th>
                                      <Table.Th>Target</Table.Th>
                                      <Table.Th>Actual</Table.Th>
                                      <Table.Th miw={74} style={{ whiteSpace: 'nowrap' }}>Match</Table.Th>
                                    </Table.Tr>
                                  </Table.Thead>
                                  <Table.Tbody>
                                    {rules.map((rf, i) => {
                                      const meta = RULE_TYPE_META[rf.ruleType] ?? { label: rf.ruleType, color: 'gray' };
                                      return (
                                        <Table.Tr key={i}>
                                          <Table.Td>
                                            <Text size="xs" fw={600}>{rf.ruleName}</Text>
                                            <Text size="10px" ff="monospace" c="dimmed">{rf.table}</Text>
                                          </Table.Td>
                                          <Table.Td style={{ whiteSpace: 'nowrap' }}>
                                            <Badge size="xs" variant="light" color={meta.color} styles={{ label: { overflow: 'visible' } }}>
                                              {meta.label}
                                            </Badge>
                                          </Table.Td>
                                          <Table.Td>{rf.targetSummary}</Table.Td>
                                          <Table.Td fw={500}>{rf.observedSummary}</Table.Td>
                                          <Table.Td style={{ whiteSpace: 'nowrap' }}>
                                            <Badge
                                              size="xs"
                                              variant="light"
                                              styles={{ label: { overflow: 'visible' } }}
                                              color={
                                                rf.status === 'PASS'
                                                  ? 'teal'
                                                  : rf.status === 'DRIFT'
                                                    ? 'orange'
                                                    : rf.status === 'INFO'
                                                      ? 'indigo'
                                                      : 'gray'
                                              }
                                            >
                                              {rf.status === 'INFO'
                                                ? 'Info'
                                                : rf.status === 'LOW_SAMPLE'
                                                  ? `n=${rf.sampleCount}`
                                                  : `${(rf.fidelityScorePct ?? 0).toFixed(1)}%`}
                                            </Badge>
                                          </Table.Td>
                                        </Table.Tr>
                                      );
                                    })}
                                  </Table.Tbody>
                                </Table>
                              )}

                              {sf.columnCurves.length > 0 && (
                                <Table striped withTableBorder fz="xs">
                                  <Table.Thead>
                                    <Table.Tr>
                                      <Table.Th>Column</Table.Th>
                                      <Table.Th>Curve</Table.Th>
                                      <Table.Th>Median (Target / Actual)</Table.Th>
                                      <Table.Th>P10–P90 (Actual)</Table.Th>
                                      <Table.Th miw={74} style={{ whiteSpace: 'nowrap' }}>Match</Table.Th>
                                    </Table.Tr>
                                  </Table.Thead>
                                  <Table.Tbody>
                                    {sf.columnCurves.map((cf, i) => (
                                      <Table.Tr key={i}>
                                        <Table.Td ff="monospace">
                                          {cf.table}.{cf.column}
                                        </Table.Td>
                                        <Table.Td>{cf.distribution}</Table.Td>
                                        <Table.Td>
                                          {cf.targetMedian} / <Text span fw={600}>{cf.observedMedian}</Text>
                                        </Table.Td>
                                        <Table.Td>
                                          {cf.observedP10} – {cf.observedP90}
                                        </Table.Td>
                                        <Table.Td style={{ whiteSpace: 'nowrap' }}>
                                          <Badge
                                            size="xs"
                                            variant="light"
                                            styles={{ label: { overflow: 'visible' } }}
                                            color={cf.status === 'PASS' ? 'teal' : cf.status === 'LOW_SAMPLE' ? 'gray' : 'orange'}
                                          >
                                            {cf.status === 'LOW_SAMPLE' ? `n=${cf.sampleCount}` : `${cf.fidelityScorePct.toFixed(1)}%`}
                                          </Badge>
                                        </Table.Td>
                                      </Table.Tr>
                                    ))}
                                  </Table.Tbody>
                                </Table>
                              )}

                              {sf.correlations.length > 0 && (
                                <Table striped withTableBorder fz="xs">
                                  <Table.Thead>
                                    <Table.Tr>
                                      <Table.Th>Linked Pair</Table.Th>
                                      <Table.Th>Target r</Table.Th>
                                      <Table.Th>Actual r</Table.Th>
                                      <Table.Th miw={74} style={{ whiteSpace: 'nowrap' }}>Match</Table.Th>
                                    </Table.Tr>
                                  </Table.Thead>
                                  <Table.Tbody>
                                    {sf.correlations.map((cr, i) => (
                                      <Table.Tr key={i}>
                                        <Table.Td>
                                          <Text size="xs" ff="monospace">
                                            {cr.table}: {cr.columnA} ↔ {cr.columnB}
                                          </Text>
                                          {cr.tailDegreesOfFreedom != null && (
                                            <Group gap={4} mt={2}>
                                              <Badge size="xs" variant="light" color="gray">
                                                Student-t df={cr.tailDegreesOfFreedom}
                                              </Badge>
                                              {cr.observedJointTailPct != null && (
                                                <Text size="10px" c="dimmed">
                                                  top-10% joint: {cr.observedJointTailPct.toFixed(1)}%
                                                </Text>
                                              )}
                                            </Group>
                                          )}
                                        </Table.Td>
                                        <Table.Td>{cr.targetR.toFixed(2)}</Table.Td>
                                        <Table.Td fw={600}>{cr.observedR.toFixed(2)}</Table.Td>
                                        <Table.Td style={{ whiteSpace: 'nowrap' }}>
                                          <Badge
                                            size="xs"
                                            variant="light"
                                            styles={{ label: { overflow: 'visible' } }}
                                            color={cr.status === 'PASS' ? 'teal' : cr.status === 'LOW_SAMPLE' ? 'gray' : 'orange'}
                                          >
                                            {cr.status === 'LOW_SAMPLE' ? `n=${cr.pairCount}` : `${cr.fidelityScorePct.toFixed(1)}%`}
                                          </Badge>
                                        </Table.Td>
                                      </Table.Tr>
                                    ))}
                                  </Table.Tbody>
                                </Table>
                              )}

                              {cats.length > 0 && (
                                <Table striped withTableBorder fz="xs">
                                  <Table.Thead>
                                    <Table.Tr>
                                      <Table.Th>Categorical Column</Table.Th>
                                      <Table.Th>Top Expected</Table.Th>
                                      <Table.Th>Top Actual</Table.Th>
                                      <Table.Th style={{ whiteSpace: 'nowrap' }}>TVD</Table.Th>
                                      <Table.Th miw={74} style={{ whiteSpace: 'nowrap' }}>Match</Table.Th>
                                    </Table.Tr>
                                  </Table.Thead>
                                  <Table.Tbody>
                                    {cats.map((ct, i) => (
                                      <Table.Tr key={i}>
                                        <Table.Td ff="monospace">
                                          {ct.table}.{ct.column}
                                        </Table.Td>
                                        <Table.Td>{ct.topExpected}</Table.Td>
                                        <Table.Td fw={600}>{ct.topObserved}</Table.Td>
                                        <Table.Td>{ct.totalVariationDistance.toFixed(3)}</Table.Td>
                                        <Table.Td style={{ whiteSpace: 'nowrap' }}>
                                          <Badge
                                            size="xs"
                                            variant="light"
                                            styles={{ label: { overflow: 'visible' } }}
                                            color={ct.status === 'PASS' ? 'teal' : ct.status === 'LOW_SAMPLE' ? 'gray' : 'orange'}
                                          >
                                            {ct.status === 'LOW_SAMPLE' ? `n=${ct.sampleCount}` : `${ct.fidelityScorePct.toFixed(1)}%`}
                                          </Badge>
                                        </Table.Td>
                                      </Table.Tr>
                                    ))}
                                  </Table.Tbody>
                                </Table>
                              )}

                              {seas.length > 0 && (
                                <Table striped withTableBorder fz="xs">
                                  <Table.Thead>
                                    <Table.Tr>
                                      <Table.Th>Seasonal Date Column</Table.Th>
                                      <Table.Th>Pattern</Table.Th>
                                      <Table.Th style={{ whiteSpace: 'nowrap' }}>TVD</Table.Th>
                                      <Table.Th miw={74} style={{ whiteSpace: 'nowrap' }}>Match</Table.Th>
                                    </Table.Tr>
                                  </Table.Thead>
                                  <Table.Tbody>
                                    {seas.map((sc, i) => (
                                      <Table.Tr key={i}>
                                        <Table.Td ff="monospace">
                                          {sc.table}.{sc.column}
                                        </Table.Td>
                                        <Table.Td>{sc.distribution}</Table.Td>
                                        <Table.Td>{sc.totalVariationDistance.toFixed(3)}</Table.Td>
                                        <Table.Td style={{ whiteSpace: 'nowrap' }}>
                                          <Badge
                                            size="xs"
                                            variant="light"
                                            styles={{ label: { overflow: 'visible' } }}
                                            color={sc.status === 'PASS' ? 'teal' : sc.status === 'LOW_SAMPLE' ? 'gray' : 'orange'}
                                          >
                                            {sc.status === 'LOW_SAMPLE' ? `n=${sc.sampleCount}` : `${sc.fidelityScorePct.toFixed(1)}%`}
                                          </Badge>
                                        </Table.Td>
                                      </Table.Tr>
                                    ))}
                                  </Table.Tbody>
                                </Table>
                              )}

                              {sf.diagnostics.length > 0 && (
                                <Stack gap={4}>
                                  <Group justify="flex-start">
                                    <Button
                                      size="compact-xs"
                                      variant="subtle"
                                      color="orange"
                                      leftSection={showDiagnostics ? <ChevronDown size={12} /> : <ChevronRight size={12} />}
                                      onClick={() => setShowDiagnostics((prev) => !prev)}
                                    >
                                      Statistical Diagnostics ({sf.diagnostics.length})
                                    </Button>
                                  </Group>
                                  <Collapse in={showDiagnostics}>
                                    <Paper withBorder p="xs" radius="sm" style={{ background: 'var(--sdg-surface-subtle)' }}>
                                      <Stack gap={4}>
                                        {sf.diagnostics.map((d, i) => (
                                          <Text key={i} size="xs" c="orange">
                                            • {d}
                                          </Text>
                                        ))}
                                      </Stack>
                                    </Paper>
                                  </Collapse>
                                </Stack>
                              )}
                            </Stack>
                          );
                        })()}

                        <BulkLoadReportCard report={selectedRun.bulkLoadReport} />

                        {selectedRun.postLoadCounts && Object.keys(selectedRun.postLoadCounts).length > 0 && (
                          <Alert color="teal" variant="light" py={8} icon={<CheckCircle2 size={16} />}>
                            <Text size="xs" fw={600}>
                              Post-Load DB Verification passed — queried live{' '}
                              <Code>SELECT COUNT(*)</Code> across {Object.keys(selectedRun.postLoadCounts).length} target table
                              {Object.keys(selectedRun.postLoadCounts).length === 1 ? '' : 's'}.
                            </Text>
                          </Alert>
                        )}

                        <Table striped withTableBorder fz="xs">
                          <Table.Thead>
                            <Table.Tr>
                              <Table.Th>Table</Table.Th>
                              <Table.Th>Status</Table.Th>
                              <Table.Th ta="right">Generated</Table.Th>
                              {selectedRun.postLoadCounts && Object.keys(selectedRun.postLoadCounts).length > 0 && (
                                <Table.Th ta="right">Live DB Count</Table.Th>
                              )}
                              <Table.Th w={140}>Volume Share</Table.Th>
                              <Table.Th>Scenarios</Table.Th>
                            </Table.Tr>
                          </Table.Thead>
                          <Table.Tbody>
                            {selectedRun.qualityReport.tables.map((t) => {
                              const total = Math.max(1, selectedRun.qualityReport!.totalRowsGenerated);
                              const pct = Math.round((t.rowsGenerated / total) * 100);
                              const liveCount = selectedRun.postLoadCounts?.[t.table];
                              const hasLiveCounts = Boolean(
                                selectedRun.postLoadCounts && Object.keys(selectedRun.postLoadCounts).length > 0
                              );
                              return (
                                <Table.Tr key={t.table}>
                                  <Table.Td ff="monospace" fw={500}>
                                    {t.table}
                                  </Table.Td>
                                  <Table.Td>
                                    <Badge size="xs" variant="light" color={t.mode === 'SKIP' ? 'gray' : 'indigo'}>
                                      {t.mode === 'GENERATE'
                                        ? 'Generated'
                                        : t.mode === 'SKIP'
                                          ? 'Skipped'
                                          : t.mode === 'SEED_FILE'
                                            ? 'CSV Seed'
                                            : 'Live DB'}
                                    </Badge>
                                  </Table.Td>
                                  <Table.Td ta="right" fw={600}>
                                    {t.rowsGenerated.toLocaleString()}
                                  </Table.Td>
                                  {hasLiveCounts && (
                                    <Table.Td ta="right">
                                      {liveCount !== undefined ? (
                                        <Badge size="xs" color="teal" variant="light">
                                          {liveCount.toLocaleString()}
                                        </Badge>
                                      ) : (
                                        <Text size="xs" c="dimmed">
                                          —
                                        </Text>
                                      )}
                                    </Table.Td>
                                  )}
                                  <Table.Td>
                                    <Group gap={6} wrap="nowrap">
                                      <Progress value={pct} size="sm" color="indigo" style={{ flex: 1 }} />
                                      <Text size="xs" c="dimmed" w={32} ta="right">
                                        {pct}%
                                      </Text>
                                    </Group>
                                  </Table.Td>
                                  <Table.Td>
                                    {Object.keys(t.scenarioCounts ?? {}).length === 0
                                      ? '—'
                                      : Object.entries(t.scenarioCounts).map(([k, v]) => (
                                          <Badge key={k} size="xs" variant="outline" mr={4}>
                                            {k}: {v}
                                          </Badge>
                                        ))}
                                  </Table.Td>
                                </Table.Tr>
                              );
                            })}
                          </Table.Tbody>
                        </Table>
                      </Stack>
                    ) : selectedRun.copyMaskAudit ? (
                      <Stack gap="md">
                        <SimpleGrid cols={{ base: 2, sm: 4 }} spacing="sm">
                          <Paper withBorder p="sm" radius="md">
                            <Text size="xs" c="dimmed">
                              Rows Copied
                            </Text>
                            <Text fw={700} size="lg">
                              {selectedRun.copyMaskAudit.totalRowsCopied.toLocaleString()}
                            </Text>
                          </Paper>
                          <Paper withBorder p="sm" radius="md">
                            <Text size="xs" c="dimmed">
                              PII Masked
                            </Text>
                            <Text fw={700} size="lg" c="teal">
                              {selectedRun.copyMaskAudit.totalValuesMasked.toLocaleString()}
                            </Text>
                          </Paper>
                          <Paper withBorder p="sm" radius="md">
                            <Text size="xs" c="dimmed">
                              Duration
                            </Text>
                            <Text fw={700} size="lg">
                              {formatDurationSeconds(selectedRun.copyMaskAudit.durationMs ?? 0)}
                            </Text>
                            <Text size="xs" c="dimmed">
                              {(selectedRun.copyMaskAudit.durationMs ?? 0).toLocaleString()} ms
                            </Text>
                          </Paper>
                          <Paper withBorder p="sm" radius="md">
                            <Text size="xs" c="dimmed">
                              Throughput
                            </Text>
                            <Text fw={700} size="md" c="indigo" style={{ whiteSpace: 'nowrap' }}>
                              {Math.round(selectedRun.copyMaskAudit.rowsPerSecond ?? 0).toLocaleString()} rows/s
                            </Text>
                            <Text size="xs" c="dimmed" truncate>
                              {selectedRun.copyMaskAudit.parallelismUsed ?? 1}x · {selectedRun.copyMaskAudit.fkMode}
                            </Text>
                          </Paper>
                        </SimpleGrid>

                        <Table striped withTableBorder fz="xs">
                          <Table.Thead>
                            <Table.Tr>
                              <Table.Th>Table</Table.Th>
                              <Table.Th ta="right">Rows Copied</Table.Th>
                              {selectedRun.postLoadCounts && Object.keys(selectedRun.postLoadCounts).length > 0 && (
                                <Table.Th ta="right">Live DB Count</Table.Th>
                              )}
                            </Table.Tr>
                          </Table.Thead>
                          <Table.Tbody>
                            {Object.entries(selectedRun.copyMaskAudit.rowsByTable ?? {}).map(([tbl, cnt]) => (
                              <Table.Tr key={tbl}>
                                <Table.Td ff="monospace" fw={500}>
                                  {tbl}
                                </Table.Td>
                                <Table.Td ta="right" fw={600}>
                                  {cnt.toLocaleString()}
                                </Table.Td>
                                {selectedRun.postLoadCounts && Object.keys(selectedRun.postLoadCounts).length > 0 && (
                                  <Table.Td ta="right">
                                    <Badge size="xs" color="teal" variant="light">
                                      {(selectedRun.postLoadCounts[tbl] ?? 0).toLocaleString()}
                                    </Badge>
                                  </Table.Td>
                                )}
                              </Table.Tr>
                            ))}
                          </Table.Tbody>
                        </Table>

                        <BulkLoadReportCard report={selectedRun.copyMaskAudit.bulkLoadReport ?? selectedRun.bulkLoadReport} />

                        {(selectedRun.copyMaskAudit.maskedColumns?.length ?? 0) > 0 && (
                          <Group gap={6}>
                            {selectedRun.copyMaskAudit.maskedColumns.map((mc) => (
                              <Badge key={mc} size="xs" color="teal" variant="outline">
                                {mc}
                              </Badge>
                            ))}
                          </Group>
                        )}
                      </Stack>
                    ) : (
                      <Text size="sm" c="dimmed">
                        Quality report will appear once generation completes.
                      </Text>
                    )}
                  </Tabs.Panel>

                  {/* Tab 2: Downloads */}
                  <Tabs.Panel value="downloads">
                    {(selectedRun.fileDetails ?? []).length === 0 && selectedRun.exportedFiles.length === 0 ? (
                      <Text size="sm" c="dimmed">
                        No downloadable files for this run.
                      </Text>
                    ) : (
                      <ScrollArea mah={320}>
                        <Table striped highlightOnHover withTableBorder fz="xs">
                          <Table.Thead>
                            <Table.Tr>
                              <Table.Th>Type</Table.Th>
                              <Table.Th>File</Table.Th>
                              <Table.Th ta="right">Size</Table.Th>
                              <Table.Th w={175} />
                            </Table.Tr>
                          </Table.Thead>
                          <Table.Tbody>
                            {[...(
                              selectedRun.fileDetails ??
                              selectedRun.exportedFiles.map((p) => ({ path: p, category: 'OTHER', sizeBytes: 0 }))
                            )]
                              .sort((a, b) => {
                                const orderDiff = (CATEGORY_ORDER[a.category] ?? 9) - (CATEGORY_ORDER[b.category] ?? 9);
                                return orderDiff !== 0 ? orderDiff : a.path.localeCompare(b.path);
                              })
                              .map((file) => {
                                const canInspect = file.category !== 'PARQUET';
                                return (
                                  <Table.Tr key={file.path}>
                                    <Table.Td>
                                      <Badge size="xs" color={CATEGORY_COLORS[file.category] ?? 'gray'} variant="light">
                                        {file.category}
                                      </Badge>
                                    </Table.Td>
                                    <Table.Td ff="monospace">{file.path}</Table.Td>
                                    <Table.Td ta="right" c="dimmed">
                                      {file.sizeBytes > 0 ? formatBytes(file.sizeBytes) : '—'}
                                    </Table.Td>
                                    <Table.Td>
                                      <Group gap={4} justify="flex-end" wrap="nowrap">
                                        {canInspect && (
                                          <Button
                                            size="compact-xs"
                                            variant="subtle"
                                            leftSection={<Eye size={12} />}
                                            loading={previewLoadingPath === file.path}
                                            onClick={() => handleInspectArtifact(selectedRun.runId, file.path)}
                                          >
                                            Inspect
                                          </Button>
                                        )}
                                        <Button
                                          component="a"
                                          href={`/api/runs/${encodeURIComponent(selectedRun.runId)}/files/${file.path}`}
                                          size="compact-xs"
                                          variant="light"
                                          leftSection={<Download size={12} />}
                                        >
                                          Download
                                        </Button>
                                      </Group>
                                    </Table.Td>
                                  </Table.Tr>
                                );
                              })}
                          </Table.Tbody>
                        </Table>
                      </ScrollArea>
                    )}
                  </Tabs.Panel>

                  {/* Tab 3: Multi-DB Rollback */}
                  {selectedRun.hasManifest && (
                    <Tabs.Panel value="rollback">
                      <Stack gap="sm">
                        <Alert color="orange" title="Surgical Run Rollback">
                          Deletes ONLY the primary keys recorded by <b>{selectedRun.runId}</b> in reverse foreign-key order across{' '}
                          <b>{(selectedRun.manifestDataSources ?? ['default']).join(', ')}</b>. Teammates&apos; existing rows remain untouched.
                        </Alert>
                        <Text size="xs" c="dimmed">
                          Uses the Direct DB target credentials configured above (select Direct DB above if you need to adjust URLs/passwords).
                        </Text>
                        <Divider />
                        <Group justify="flex-end">
                          <Button
                            color="orange"
                            leftSection={<RotateCcw size={14} />}
                            loading={rollingBack}
                            disabled={selectedRun.status === 'ROLLED_BACK'}
                            onClick={() => handleRollback(selectedRun)}
                          >
                            {selectedRun.status === 'ROLLED_BACK'
                              ? 'Already Rolled Back'
                              : `Rollback ${(selectedRun.manifestDataSources?.length ?? 1) > 1 ? 'All Databases' : 'This Run'}`}
                          </Button>
                        </Group>
                      </Stack>
                    </Tabs.Panel>
                  )}
                </Tabs>
              </Stack>
            )}
          </Card>
        </Grid.Col>
      </Grid>

      {/* In-Browser SQL/CSV/JSON Artifact Preview Modal */}
      <Modal
        opened={previewFile != null}
        onClose={() => setPreviewFile(null)}
        size="xl"
        title={
          previewFile ? (
            <Group gap="xs">
              <Text fw={700} ff="monospace" size="sm">
                {previewFile.path}
              </Text>
              {previewFile.truncated && (
                <Badge size="xs" color="gray" variant="light">
                  First 250 lines
                </Badge>
              )}
            </Group>
          ) : null
        }
      >
        {previewFile && (
          <Stack gap="sm">
            <Group justify="flex-end">
              <CopyButton value={previewFile.content}>
                {({ copied, copy }) => (
                  <Button
                    size="xs"
                    variant="light"
                    color={copied ? 'teal' : 'indigo'}
                    leftSection={copied ? <Check size={13} /> : <Copy size={13} />}
                    onClick={copy}
                  >
                    {copied ? 'Copied' : 'Copy Preview'}
                  </Button>
                )}
              </CopyButton>
            </Group>
            <ScrollArea.Autosize mah={520}>
              <Code block className="sdg-code-editor">
                {previewFile.content}
              </Code>
            </ScrollArea.Autosize>
          </Stack>
        )}
      </Modal>

      {/* Multi-Table Connected Graph Preview Modal */}
      <Modal
        opened={graphPreviewOpen}
        onClose={() => setGraphPreviewOpen(false)}
        size="90%"
        title={
          <Group gap="xs">
            <ThemeIcon size="sm" variant="light" color="gray">
              <GitBranch size={14} />
            </ThemeIcon>
            <Text fw={700} size="sm">
              Connected Multi-Table Preview — {workspace}
            </Text>
            <Badge size="xs" color="gray" variant="light">
              Parent → Child FK Consistent
            </Badge>
          </Group>
        }
      >
        <Stack gap="md">
          <Group justify="space-between" wrap="wrap">
            <Text size="xs" c="dimmed">
              Generates a lightweight FK-consistent sample slice across all tables (or your active subset) in topological order so you can verify parent PKs match child FKs before running a full load.
            </Text>
            <Group gap="xs">
              <SegmentedControl
                size="xs"
                value={String(graphPreviewRows)}
                onChange={(v) => {
                  const n = Number(v);
                  setGraphPreviewRows(n);
                  void loadGraphPreview(n);
                }}
                data={[
                  { label: '3 rows/table', value: '3' },
                  { label: '4 rows/table', value: '4' },
                  { label: '8 rows/table', value: '8' },
                ]}
              />
              <Button
                size="xs"
                variant="light"
                leftSection={<RefreshCw size={13} />}
                loading={graphPreviewLoading}
                onClick={() => void loadGraphPreview(graphPreviewRows)}
              >
                Regenerate
              </Button>
            </Group>
          </Group>

          {graphPreviewLoading ? (
            <Stack align="center" justify="center" py="xl" gap="xs">
              <Loader size="sm" color="gray" />
              <Text size="xs" c="dimmed">
                Generating connected parent + child preview slice...
              </Text>
            </Stack>
          ) : graphPreviewData && graphPreviewData.tables.length > 0 ? (
            <ScrollArea.Autosize mah={580}>
              <Stack gap="md">
                {graphPreviewData.tables.map((tbl, idx) => (
                  <Paper key={tbl.table} withBorder p="sm" radius="md">
                    <Group justify="space-between" mb="xs">
                      <Group gap="xs">
                        <Badge size="xs" color="indigo" variant="filled">
                          #{idx + 1}
                        </Badge>
                        <Text size="sm" fw={700} ff="monospace">
                          {tbl.table}
                        </Text>
                      </Group>
                      <Badge size="xs" variant="light" color="teal">
                        {tbl.rows.length} sample row{tbl.rows.length === 1 ? '' : 's'}
                      </Badge>
                    </Group>
                    <ScrollArea type="auto">
                      <Table striped withTableBorder fz="xs" style={{ whiteSpace: 'nowrap' }}>
                        <Table.Thead>
                          <Table.Tr>
                            {tbl.columns.map((c) => (
                              <Table.Th key={c} ff="monospace">
                                {c}
                              </Table.Th>
                            ))}
                          </Table.Tr>
                        </Table.Thead>
                        <Table.Tbody>
                          {tbl.rows.map((row, rIdx) => (
                            <Table.Tr key={rIdx}>
                              {tbl.columns.map((c) => {
                                const val = row[c];
                                return (
                                  <Table.Td key={c} ff="monospace">
                                    {val === null || val === undefined ? (
                                      <Text span c="dimmed" fs="italic" fz="xs">
                                        NULL
                                      </Text>
                                    ) : (
                                      String(val)
                                    )}
                                  </Table.Td>
                                );
                              })}
                            </Table.Tr>
                          ))}
                        </Table.Tbody>
                      </Table>
                    </ScrollArea>
                  </Paper>
                ))}
              </Stack>
            </ScrollArea.Autosize>
          ) : (
            <Text size="sm" c="dimmed" ta="center" py="lg">
              No preview rows generated.
            </Text>
          )}
        </Stack>
      </Modal>
    </Stack>
  );
}
