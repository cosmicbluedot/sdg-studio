import { useEffect, useMemo, useRef, useState } from 'react';
import {
  Alert,
  Badge,
  Button,
  Card,
  Checkbox,
  Chip,
  Code,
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
} from '@mantine/core';
import { notifications } from '@mantine/notifications';
import {
  Check,
  CheckCircle2,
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
import {
  formatBytes,
  formatDialectLabel,
  formatDurationSeconds,
  formatTableId,
  resolveProjectScope,
  type CopyMaskResponse,
  type DataSourceConfig,
  type DetectedPiiColumn,
  type ExportFormat,
  type GraphPreviewResponse,
  type JdbcTargetSpec,
  type MaskStrategy,
  type RunStatusResponse,
  type TableDef,
} from '../types';
import { dataSourceColor } from './DataSourcesView';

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
  JSON: 'cyan',
  NDJSON: 'cyan',
  PARQUET: 'grape',
  REPORT: 'orange',
  OTHER: 'gray',
};

const MASK_STRATEGY_OPTIONS: { value: MaskStrategy; label: string }[] = [
  { value: 'FIRST_NAME', label: 'First Name' },
  { value: 'LAST_NAME', label: 'Last Name' },
  { value: 'FULL_NAME', label: 'Full Name' },
  { value: 'EMAIL', label: 'Email Address' },
  { value: 'PHONE', label: 'Phone Number' },
  { value: 'SSN', label: 'Test SSN (900-xx-xxxx)' },
  { value: 'ADDRESS', label: 'Street Address' },
  { value: 'CITY', label: 'City' },
  { value: 'ZIP', label: 'ZIP / Postal Code' },
  { value: 'COMPANY', label: 'Company Name' },
  { value: 'ACCOUNT_CODE', label: 'Account / Member Code' },
  { value: 'CREDIT_CARD', label: 'Luhn Test Card' },
  { value: 'HASH_PRESERVE_FORMAT', label: 'Format-Preserving Hash' },
  { value: 'TEXT_REDACT', label: 'Redact Text' },
];

interface RunPanelProps {
  workspace: string;
  defaultSeed: number;
  dataSources: DataSourceConfig[];
  tables: TableDef[];
  projectTables?: string[];
  onRunCountChange?: (count: number) => void;
  onOpenCopyMask?: () => void;
}

function sessionKey(workspace: string): string {
  return `sdg.jdbcTargets.${workspace}`;
}

function buildInitialTargets(workspace: string, dataSources: DataSourceConfig[]): Record<string, JdbcTargetSpec> {
  let saved: Record<string, JdbcTargetSpec> = {};
  try {
    const raw = window.sessionStorage.getItem(sessionKey(workspace));
    if (raw) saved = JSON.parse(raw) as Record<string, JdbcTargetSpec>;
  } catch {
    // ignore storage errors
  }

  const result: Record<string, JdbcTargetSpec> = {};
  const list =
    dataSources.length > 0
      ? dataSources
      : [{ id: 'default', name: 'Default Database', dialect: 'GENERIC' as const, ddlFiles: [] }];

  for (const ds of list) {
    const prev = saved[ds.id];
    const url = prev?.jdbcUrl || ds.jdbcUrl || '';
    const isLocalDemo = url.includes('sdg-postgres') || url.includes('sdg-mysql');
    result[ds.id] = {
      jdbcUrl: url,
      username: prev?.username ?? (isLocalDemo ? 'sdg' : ''),
      password: prev?.password ?? (isLocalDemo ? 'sdg_dev_password' : ''),
      loadMode: prev?.loadMode ?? 'APPEND',
      allowProdOverride: prev?.allowProdOverride ?? false,
    };
  }
  return result;
}

export function RunPanel({ workspace, defaultSeed, dataSources, tables, projectTables, onRunCountChange, onOpenCopyMask }: RunPanelProps) {
  const projectScope = useMemo(() => resolveProjectScope(tables, projectTables), [tables, projectTables]);
  const [formats, setFormats] = useState<ExportFormat[]>(['SQL']);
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
  const [launching, setLaunching] = useState(false);
  const [rollingBack, setRollingBack] = useState(false);
  const activeEsRef = useRef<EventSource | null>(null);

  useEffect(() => {
    return () => {
      activeEsRef.current?.close();
      activeEsRef.current = null;
    };
  }, [workspace]);

  // In-browser artifact file preview modal
  const [previewFile, setPreviewFile] = useState<{ path: string; content: string; truncated: boolean } | null>(null);
  const [previewLoadingPath, setPreviewLoadingPath] = useState<string | null>(null);

  // Connected Multi-Table Graph Preview modal
  const [graphPreviewOpen, setGraphPreviewOpen] = useState(false);
  const [graphPreviewRows, setGraphPreviewRows] = useState<number>(4);
  const [graphPreviewLoading, setGraphPreviewLoading] = useState(false);
  const [graphPreviewData, setGraphPreviewData] = useState<GraphPreviewResponse | null>(null);

  // Copy & Mask (PII Anonymization) modal
  const [copyMaskOpen, setCopyMaskOpen] = useState(false);
  const [copyMaskLoadingPii, setCopyMaskLoadingPii] = useState(false);
  const [copyMaskRunning, setCopyMaskRunning] = useState(false);
  const [copyMaskResult, setCopyMaskResult] = useState<CopyMaskResponse | null>(null);
  const [copyMaskDsId, setCopyMaskDsId] = useState<string>(dataSources[0]?.id ?? 'default');
  const [copyMaskSourceUrl, setCopyMaskSourceUrl] = useState('');
  const [copyMaskSourceUser, setCopyMaskSourceUser] = useState('');
  const [copyMaskSourcePass, setCopyMaskSourcePass] = useState('');
  const [copyMaskFormats, setCopyMaskFormats] = useState<ExportFormat[]>(['SQL', 'CSV']);
  const [copyMaskTargetUrl, setCopyMaskTargetUrl] = useState('');
  const [copyMaskTargetUser, setCopyMaskTargetUser] = useState('');
  const [copyMaskTargetPass, setCopyMaskTargetPass] = useState('');
  const [copyMaskTargetMode, setCopyMaskTargetMode] = useState<'APPEND' | 'CLEAN_AND_LOAD'>('APPEND');
  const [copyMaskMaxRows, setCopyMaskMaxRows] = useState<number>(1000);
  const [copyMaskSeed, setCopyMaskSeed] = useState<number>(defaultSeed);
  const [piiRows, setPiiRows] = useState<(DetectedPiiColumn & { enabled: boolean })[]>([]);
  const [addPiiTable, setAddPiiTable] = useState<string | null>(null);
  const [addPiiCol, setAddPiiCol] = useState<string | null>(null);
  const [addPiiStrategy, setAddPiiStrategy] = useState<MaskStrategy>('HASH_PRESERVE_FORMAT');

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

  async function handleOpenCopyMask() {
    setCopyMaskOpen(true);
    setCopyMaskResult(null);
    const firstDs = effectiveSources[0];
    if (firstDs) {
      setCopyMaskDsId(firstDs.id);
      const spec = targets[firstDs.id];
      setCopyMaskSourceUrl(spec?.jdbcUrl || firstDs.jdbcUrl || '');
      setCopyMaskSourceUser(spec?.username || '');
      setCopyMaskSourcePass(spec?.password || '');
    }
    setCopyMaskSeed(seedOverride ?? defaultSeed);
    setCopyMaskLoadingPii(true);
    try {
      const detected = await api.detectPii(workspace);
      setPiiRows(detected.map((d) => ({ ...d, enabled: true })));
    } catch (e) {
      notifications.show({ title: 'PII scan failed', message: String(e), color: 'red' });
    } finally {
      setCopyMaskLoadingPii(false);
    }
  }

  function handleCopyMaskDsChange(dsId: string | null) {
    if (!dsId) return;
    setCopyMaskDsId(dsId);
    const ds = effectiveSources.find((d) => d.id === dsId);
    const spec = targets[dsId];
    setCopyMaskSourceUrl(spec?.jdbcUrl || ds?.jdbcUrl || '');
    setCopyMaskSourceUser(spec?.username || '');
    setCopyMaskSourcePass(spec?.password || '');
  }

  function handleAddCustomPiiColumn() {
    if (!addPiiTable || !addPiiCol) return;
    setPiiRows((prev) => {
      const exists = prev.some((r) => r.table === addPiiTable && r.column === addPiiCol);
      if (exists) {
        return prev.map((r) =>
          r.table === addPiiTable && r.column === addPiiCol ? { ...r, enabled: true, strategy: addPiiStrategy } : r
        );
      }
      return [...prev, { table: addPiiTable, column: addPiiCol, strategy: addPiiStrategy, enabled: true }];
    });
    setAddPiiCol(null);
  }

  async function handleRunCopyMask() {
    if (!copyMaskSourceUrl.trim()) {
      notifications.show({ title: 'Missing Source JDBC URL', message: 'Enter a source database JDBC URL.', color: 'orange' });
      return;
    }
    if (copyMaskFormats.length === 0) {
      notifications.show({ title: 'Select format', message: 'Pick at least one output format.', color: 'orange' });
      return;
    }
    const masksByTable: Record<string, Record<string, MaskStrategy>> = {};
    for (const r of piiRows) {
      if (!r.enabled) continue;
      masksByTable[r.table] = masksByTable[r.table] ?? {};
      masksByTable[r.table][r.column] = r.strategy;
    }
    const dsObj = effectiveSources.find((d) => d.id === copyMaskDsId);
    setCopyMaskRunning(true);
    try {
      const res = await api.runCopyAndMask(workspace, {
        sourceDataSourceId: dataSources.length > 1 ? copyMaskDsId : undefined,
        sourceJdbcUrl: copyMaskSourceUrl.trim(),
        sourceUsername: copyMaskSourceUser,
        sourcePassword: copyMaskSourcePass,
        sourceDialect: dsObj?.dialect,
        targetJdbcUrl: copyMaskFormats.includes('JDBC') ? copyMaskTargetUrl.trim() : undefined,
        targetUsername: copyMaskFormats.includes('JDBC') ? copyMaskTargetUser : undefined,
        targetPassword: copyMaskFormats.includes('JDBC') ? copyMaskTargetPass : undefined,
        targetLoadMode: copyMaskTargetMode,
        formats: copyMaskFormats,
        seed: copyMaskSeed,
        maxRowsPerTable: copyMaskMaxRows,
        masksByTable,
      });
      setCopyMaskResult(res);
      notifications.show({
        title: 'Copy & Mask Complete',
        message: `Copied ${res.totalRowsCopied.toLocaleString()} rows & masked ${res.totalValuesMasked.toLocaleString()} PII values.`,
        color: 'teal',
      });
      const refreshed = await api.listWorkspaceRuns(workspace);
      setRuns(refreshed);
      onRunCountChange?.(refreshed.length);
      setSelectedRunId(res.runId);
    } catch (e) {
      notifications.show({ title: 'Copy & Mask failed', message: String(e), color: 'red' });
    } finally {
      setCopyMaskRunning(false);
    }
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
      try {
        window.sessionStorage.setItem(sessionKey(workspace), JSON.stringify(next));
      } catch {
        // ignore
      }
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
      try {
        window.sessionStorage.setItem(sessionKey(workspace), JSON.stringify(next));
      } catch {
        // ignore
      }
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
        color: res.connected ? 'green' : 'red',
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

      activeEsRef.current?.close();
      const es = new EventSource(`/api/runs/${encodeURIComponent(created.runId)}/events`);
      activeEsRef.current = es;
      es.addEventListener('status', (ev) => {
        try {
          const update = JSON.parse((ev as MessageEvent).data) as RunStatusResponse;
          setRuns((prev) => prev.map((r) => (r.runId === update.runId ? update : r)));
          if (update.status === 'COMPLETED' || update.status === 'FAILED') {
            es.close();
            if (activeEsRef.current === es) activeEsRef.current = null;
            notifications.show({
              title: update.status === 'COMPLETED' ? 'Generation Complete' : 'Generation Failed',
              message:
                update.status === 'COMPLETED'
                  ? `${(update.qualityReport?.totalRowsGenerated ?? update.rowsEmitted).toLocaleString()} rows generated for ${workspace}`
                  : update.error ?? 'Unknown error',
              color: update.status === 'COMPLETED' ? 'green' : 'red',
            });
          }
        } catch {
          // ignore malformed SSE chunk
        }
      });
      es.onerror = () => {
        es.close();
        if (activeEsRef.current === es) activeEsRef.current = null;
      };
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
          <Group justify="space-between" wrap="wrap">
            <div>
              <Title order={4}>Generate Data for {workspace}</Title>
              <Text size="xs" c="dimmed">
                Choose output formats and optionally scope this run to a subset of tables + their FK dependencies.
              </Text>
            </div>
            <Group gap="sm" align="flex-end">
              <NumberInput
                size="xs"
                label="Deterministic Seed"
                w={140}
                value={seedOverride}
                onChange={(v) => setSeedOverride(typeof v === 'number' ? v : undefined)}
              />
              <Button
                size="sm"
                variant="light"
                color="violet"
                leftSection={<GitBranch size={15} />}
                onClick={handleOpenGraphPreview}
              >
                Preview Graph
              </Button>
              <Button
                size="sm"
                variant="light"
                color="teal"
                leftSection={<ShieldAlert size={15} />}
                onClick={onOpenCopyMask ?? handleOpenCopyMask}
              >
                Copy &amp; Mask (PII)
              </Button>
              <Button size="sm" leftSection={<Play size={15} />} loading={launching} onClick={handleStartRun}>
                Run Generator
              </Button>
            </Group>
          </Group>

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
                      <Badge size="xs" color="grape" variant="light">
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
                            label="Password"
                            autoComplete="new-password"
                            value={spec.password}
                            onChange={(e) => updateTarget(ds.id, { password: e.currentTarget.value })}
                          />
                        </Group>

                        <Select
                          size="xs"
                          label="Write Mode"
                          data={[
                            { value: 'APPEND', label: 'Append safely (keep existing rows)' },
                            { value: 'CLEAN_AND_LOAD', label: 'Clean & reload (delete target tables first)' },
                          ]}
                          value={spec.loadMode}
                          onChange={(v) =>
                            updateTarget(ds.id, { loadMode: (v as 'APPEND' | 'CLEAN_AND_LOAD') ?? 'APPEND' })
                          }
                        />

                        <Checkbox
                          size="xs"
                          label="Allow protected production host patterns"
                          checked={Boolean(spec.allowProdOverride)}
                          onChange={(e) => updateTarget(ds.id, { allowProdOverride: e.currentTarget.checked })}
                        />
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
                    {runs.map((run) => {
                      const active = selectedRun?.runId === run.runId;
                      return (
                        <Paper
                          key={run.runId}
                          withBorder
                          p="sm"
                          radius="md"
                          onClick={() => setSelectedRunId(run.runId)}
                          style={{
                            cursor: 'pointer',
                            borderColor: active ? 'var(--mantine-color-indigo-5)' : undefined,
                            background: active ? 'var(--mantine-color-indigo-light)' : undefined,
                          }}
                        >
                          <Group justify="space-between" mb={4}>
                            {renderStatusBadge(run.status)}
                            <Text size="xs" c="dimmed">
                              {new Date(run.startedAt).toLocaleTimeString()}
                            </Text>
                          </Group>
                          <Group justify="space-between" mt={4}>
                            <Group gap={4}>
                              {run.formats.map((f) => (
                                <Badge key={f} size="xs" variant="default">
                                  {f}
                                </Badge>
                              ))}
                            </Group>
                            <Text size="xs" fw={600}>
                              {(run.qualityReport?.totalRowsGenerated ?? run.rowsEmitted).toLocaleString()} rows
                            </Text>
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
                <Group justify="space-between" wrap="wrap">
                  <div>
                    <Group gap="xs">
                      <Title order={5} ff="monospace">
                        {selectedRun.runId}
                      </Title>
                      {renderStatusBadge(selectedRun.status)}
                    </Group>
                    <Text size="xs" c="dimmed">
                      Started {new Date(selectedRun.startedAt).toLocaleString()}
                      {selectedRun.status === 'RUNNING' && selectedRun.currentTable
                        ? ` · Generating ${selectedRun.currentTable}...`
                        : ''}
                    </Text>
                  </div>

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

                {selectedRun.status === 'RUNNING' && (
                  <Stack gap={4}>
                    <Group justify="space-between">
                      <Text size="xs" fw={600} c="indigo">
                        {selectedRun.currentTable ? `Generating ${selectedRun.currentTable}...` : 'Generating dataset...'}
                      </Text>
                      <Text size="xs" c="dimmed">
                        {selectedRun.rowsEmitted.toLocaleString()} rows emitted
                      </Text>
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
                              <ThemeIcon size="sm" variant="light" color="blue">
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
                              <ThemeIcon size="sm" variant="light" color="violet">
                                <Gauge size={13} />
                              </ThemeIcon>
                              <Text size="xs" c="dimmed">
                                Throughput
                              </Text>
                            </Group>
                            <Text fw={700} size="lg">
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
                            <Text fw={700} size="lg" c="indigo">
                              {Math.round(selectedRun.copyMaskAudit.rowsPerSecond ?? 0).toLocaleString()} rows/s
                            </Text>
                            <Text size="xs" c="dimmed">
                              {selectedRun.copyMaskAudit.parallelismUsed ?? 1}x workers · {selectedRun.copyMaskAudit.fkMode}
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
            <ThemeIcon size="sm" variant="light" color="violet">
              <GitBranch size={14} />
            </ThemeIcon>
            <Text fw={700} size="sm">
              Connected Multi-Table Preview — {workspace}
            </Text>
            <Badge size="xs" color="violet" variant="light">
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
              <Loader size="sm" color="violet" />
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

      {/* Copy & Mask (PII Anonymization) Modal */}
      <Modal
        opened={copyMaskOpen}
        onClose={() => setCopyMaskOpen(false)}
        size="xl"
        title={
          <Group gap="xs">
            <ThemeIcon size="sm" variant="light" color="teal">
              <ShieldAlert size={14} />
            </ThemeIcon>
            <Text fw={700} size="sm">
              Copy &amp; Mask (PII Anonymizer) — {workspace}
            </Text>
          </Group>
        }
      >
        <Stack gap="md">
          <Alert color="teal" variant="light" py={8}>
            <Text size="xs">
              Streams real rows from a source database, replaces PII columns deterministically (the same email/SSN/name masks identically across every table so joins remain valid), and exports anonymized SQL/CSV/JSON/Parquet or loads directly into a Dev/QA database.
            </Text>
          </Alert>

          <Paper withBorder p="sm" radius="md">
            <Stack gap="xs">
              <Text size="xs" fw={700} tt="uppercase" c="dimmed">
                1. Source Database (Read-Only)
              </Text>
              {effectiveSources.length > 1 && (
                <Select
                  size="xs"
                  label="Source Data Source"
                  data={effectiveSources.map((ds) => ({
                    value: ds.id,
                    label: `${ds.name} (${formatDialectLabel(ds.dialect)})`,
                  }))}
                  value={copyMaskDsId}
                  onChange={handleCopyMaskDsChange}
                />
              )}
              <TextInput
                size="xs"
                label="Source JDBC URL"
                placeholder="jdbc:postgresql://host:5432/source_db"
                value={copyMaskSourceUrl}
                onChange={(e) => setCopyMaskSourceUrl(e.currentTarget.value)}
              />
              <Group grow>
                <TextInput
                  size="xs"
                  label="Username"
                  value={copyMaskSourceUser}
                  onChange={(e) => setCopyMaskSourceUser(e.currentTarget.value)}
                />
                <PasswordInput
                  size="xs"
                  label="Password"
                  value={copyMaskSourcePass}
                  onChange={(e) => setCopyMaskSourcePass(e.currentTarget.value)}
                />
              </Group>
              <Group grow>
                <NumberInput
                  size="xs"
                  label="Max Rows per Table"
                  min={1}
                  max={500000}
                  value={copyMaskMaxRows}
                  onChange={(v) => setCopyMaskMaxRows(typeof v === 'number' ? v : 1000)}
                />
                <NumberInput
                  size="xs"
                  label="Deterministic Mask Seed"
                  value={copyMaskSeed}
                  onChange={(v) => setCopyMaskSeed(typeof v === 'number' ? v : defaultSeed)}
                />
              </Group>
            </Stack>
          </Paper>

          <Paper withBorder p="sm" radius="md">
            <Stack gap="xs">
              <Group justify="space-between">
                <Text size="xs" fw={700} tt="uppercase" c="dimmed">
                  2. PII Columns to Mask ({piiRows.filter((r) => r.enabled).length} selected)
                </Text>
                {copyMaskLoadingPii && <Loader size="xs" />}
              </Group>

              {piiRows.length === 0 ? (
                <Text size="xs" c="dimmed">
                  No PII column names auto-detected. You can add any column manually below.
                </Text>
              ) : (
                <ScrollArea.Autosize mah={210}>
                  <Table striped withTableBorder fz="xs">
                    <Table.Thead>
                      <Table.Tr>
                        <Table.Th w={36}>Mask</Table.Th>
                        <Table.Th>Table</Table.Th>
                        <Table.Th>Column</Table.Th>
                        <Table.Th w={220}>Strategy</Table.Th>
                      </Table.Tr>
                    </Table.Thead>
                    <Table.Tbody>
                      {piiRows.map((row, idx) => (
                        <Table.Tr key={`${row.table}.${row.column}`}>
                          <Table.Td>
                            <Checkbox
                              size="xs"
                              checked={row.enabled}
                              onChange={(e) => {
                                const checked = e.currentTarget.checked;
                                setPiiRows((prev) => prev.map((r, i) => (i === idx ? { ...r, enabled: checked } : r)));
                              }}
                            />
                          </Table.Td>
                          <Table.Td ff="monospace">{row.table}</Table.Td>
                          <Table.Td ff="monospace" fw={600}>
                            {row.column}
                          </Table.Td>
                          <Table.Td>
                            <Select
                              size="xs"
                              data={MASK_STRATEGY_OPTIONS}
                              value={row.strategy}
                              onChange={(v) => {
                                if (!v) return;
                                setPiiRows((prev) =>
                                  prev.map((r, i) => (i === idx ? { ...r, strategy: v as MaskStrategy } : r))
                                );
                              }}
                            />
                          </Table.Td>
                        </Table.Tr>
                      ))}
                    </Table.Tbody>
                  </Table>
                </ScrollArea.Autosize>
              )}

              <Group gap="xs" align="flex-end" wrap="wrap">
                <Select
                  size="xs"
                  label="Add Column — Table"
                  placeholder="Pick table"
                  searchable
                  style={{ flex: 1, minWidth: 160 }}
                  data={tables.map((t) => formatTableId(t.id))}
                  value={addPiiTable}
                  onChange={(v) => {
                    setAddPiiTable(v);
                    setAddPiiCol(null);
                  }}
                />
                <Select
                  size="xs"
                  label="Column"
                  placeholder="Pick column"
                  searchable
                  style={{ flex: 1, minWidth: 130 }}
                  data={
                    (tables.find((t) => formatTableId(t.id) === addPiiTable)?.columns ?? []).map((c) => c.name)
                  }
                  value={addPiiCol}
                  onChange={setAddPiiCol}
                />
                <Select
                  size="xs"
                  label="Strategy"
                  style={{ width: 185 }}
                  data={MASK_STRATEGY_OPTIONS}
                  value={addPiiStrategy}
                  onChange={(v) => setAddPiiStrategy((v as MaskStrategy) ?? 'HASH_PRESERVE_FORMAT')}
                />
                <Button size="xs" variant="light" disabled={!addPiiTable || !addPiiCol} onClick={handleAddCustomPiiColumn}>
                  Add
                </Button>
              </Group>
            </Stack>
          </Paper>

          <Paper withBorder p="sm" radius="md">
            <Stack gap="xs">
              <Text size="xs" fw={700} tt="uppercase" c="dimmed">
                3. Anonymized Output
              </Text>
              <Chip.Group multiple value={copyMaskFormats} onChange={(v) => setCopyMaskFormats(v as ExportFormat[])}>
                <Group gap="xs">
                  {FORMAT_OPTIONS.map((opt) => (
                    <Chip key={opt.value} value={opt.value} variant="light" size="xs">
                      {opt.label}
                    </Chip>
                  ))}
                </Group>
              </Chip.Group>

              {copyMaskFormats.includes('JDBC') && (
                <Stack gap="xs" mt="xs">
                  <TextInput
                    size="xs"
                    label="Target Dev/QA JDBC URL"
                    placeholder="jdbc:postgresql://dev-host:5432/target_db"
                    value={copyMaskTargetUrl}
                    onChange={(e) => setCopyMaskTargetUrl(e.currentTarget.value)}
                  />
                  <Group grow>
                    <TextInput
                      size="xs"
                      label="Target Username"
                      value={copyMaskTargetUser}
                      onChange={(e) => setCopyMaskTargetUser(e.currentTarget.value)}
                    />
                    <PasswordInput
                      size="xs"
                      label="Target Password"
                      value={copyMaskTargetPass}
                      onChange={(e) => setCopyMaskTargetPass(e.currentTarget.value)}
                    />
                  </Group>
                  <Select
                    size="xs"
                    label="Target Write Mode"
                    data={[
                      { value: 'APPEND', label: 'Append safely' },
                      { value: 'CLEAN_AND_LOAD', label: 'Clean & reload target tables' },
                    ]}
                    value={copyMaskTargetMode}
                    onChange={(v) => setCopyMaskTargetMode((v as 'APPEND' | 'CLEAN_AND_LOAD') ?? 'APPEND')}
                  />
                </Stack>
              )}
            </Stack>
          </Paper>

          {copyMaskResult && (
            <Alert color="teal" title={`Anonymized Run Ready (${copyMaskResult.runId})`}>
              <Text size="xs">
                Copied <b>{copyMaskResult.totalRowsCopied.toLocaleString()}</b> rows across{' '}
                <b>{Object.keys(copyMaskResult.rowsByTable).length}</b> tables and masked{' '}
                <b>{copyMaskResult.totalValuesMasked.toLocaleString()}</b> PII values. Close this modal to inspect or download the anonymized artifacts in the Runs tab.
              </Text>
            </Alert>
          )}

          <Group justify="flex-end">
            <Button variant="default" size="xs" onClick={() => setCopyMaskOpen(false)}>
              Close
            </Button>
            <Button
              color="teal"
              size="xs"
              leftSection={<ShieldAlert size={14} />}
              loading={copyMaskRunning}
              onClick={handleRunCopyMask}
            >
              Run Copy &amp; Mask
            </Button>
          </Group>
        </Stack>
      </Modal>
    </Stack>
  );
}
