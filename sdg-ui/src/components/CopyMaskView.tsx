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
  Stepper,
  Switch,
  Table,
  Text,
  TextInput,
  ThemeIcon,
  Title,
} from '@mantine/core';
import { notifications } from '@mantine/notifications';
import {
  AlertTriangle,
  ArrowRight,
  Check,
  CheckCircle2,
  Copy,
  Database,
  Download,
  Eye,
  FileArchive,
  Lock,
  Play,
  PlugZap,
  RotateCcw,
  Save,
  Search,
  ShieldAlert,
  ShieldCheck,
  Sparkles,
  Table2,
  XCircle,
} from 'lucide-react';
import { api } from '../api';
import {
  formatDialectLabel,
  formatDurationBoth,
  formatTableId,
  resolveProjectScope,
  type CopyMaskDryRunPreview,
  type DataSourceConfig,
  type ExportFormat,
  type FkHandlingMode,
  type MaskingConfig,
  type MaskStrategy,
  type ProjectConfig,
  type RunStatusResponse,
  type TableDef,
} from '../types';

const FORMAT_OPTIONS: { value: ExportFormat; label: string }[] = [
  { value: 'JDBC', label: 'Direct Target DB (JDBC)' },
  { value: 'SQL', label: 'SQL Script' },
  { value: 'CSV', label: 'CSV' },
  { value: 'JSON', label: 'JSON' },
  { value: 'NDJSON', label: 'NDJSON' },
  { value: 'PARQUET', label: 'Parquet' },
];

const MASK_STRATEGIES: { group: string; items: { value: MaskStrategy; label: string }[] }[] = [
  {
    group: 'Identity & Contact',
    items: [
      { value: 'FIRST_NAME', label: 'First Name' },
      { value: 'LAST_NAME', label: 'Last Name' },
      { value: 'FULL_NAME', label: 'Full Name' },
      { value: 'EMAIL', label: 'Email (@example.test)' },
      { value: 'EMAIL_PRESERVE_DOMAIN', label: 'Email (Preserve Domain)' },
      { value: 'PHONE', label: 'Phone Number' },
      { value: 'SSN', label: 'Test SSN (9xx-xx-xxxx)' },
    ],
  },
  {
    group: 'Location & Org',
    items: [
      { value: 'ADDRESS', label: 'Street Address' },
      { value: 'CITY', label: 'City' },
      { value: 'ZIP', label: 'ZIP / Postal Code' },
      { value: 'COMPANY', label: 'Company Name' },
    ],
  },
  {
    group: 'Financial & Codes',
    items: [
      { value: 'CREDIT_CARD', label: 'Luhn Test Card' },
      { value: 'ACCOUNT_CODE', label: 'Account / Member Code' },
      { value: 'HASH_PRESERVE_FORMAT', label: 'Format-Preserving HMAC' },
    ],
  },
  {
    group: 'Dates & Numbers',
    items: [
      { value: 'DATE_SHIFT', label: 'Date Shift (±30 days)' },
      { value: 'NUMERIC_NOISE', label: 'Numeric Noise (±15%)' },
    ],
  },
  {
    group: 'Redaction',
    items: [
      { value: 'TEXT_REDACT', label: 'Redact Free Text' },
      { value: 'CONSTANT', label: 'Fixed Constant (REDACTED)' },
      { value: 'NULLIFY', label: 'Set to NULL' },
    ],
  },
];

function guessDefaultMaskStrategy(col: { name: string; logicalType: string }): MaskStrategy {
  const norm = col.name.replace(/_/g, '').toLowerCase();
  if (col.logicalType === 'DATE' || col.logicalType === 'TIMESTAMP') return 'DATE_SHIFT';
  if (
    col.logicalType === 'DECIMAL' ||
    col.logicalType === 'INTEGER' ||
    col.logicalType === 'BIGINT' ||
    col.logicalType === 'DOUBLE'
  ) {
    return 'NUMERIC_NOISE';
  }
  if (norm === 'firstname' || norm === 'fname' || norm === 'givenname') return 'FIRST_NAME';
  if (norm === 'lastname' || norm === 'lname' || norm === 'surname') return 'LAST_NAME';
  if (norm === 'fullname' || norm.includes('customername') || norm.includes('contactname')) return 'FULL_NAME';
  if (norm.includes('email')) return 'EMAIL';
  if (norm.includes('phone') || norm.includes('mobile')) return 'PHONE';
  if (norm.includes('ssn') || norm.includes('taxid')) return 'SSN';
  if (norm.includes('street') || norm.includes('address')) return 'ADDRESS';
  if (norm === 'city' || norm === 'cityname') return 'CITY';
  if (norm === 'zip' || norm === 'zipcode' || norm === 'postalcode') return 'ZIP';
  if (norm.includes('company') || norm.includes('vendor')) return 'COMPANY';
  if (norm.includes('cardnum') || norm.includes('creditcard')) return 'CREDIT_CARD';
  if (norm === 'bio' || norm === 'notes' || norm.includes('comment')) return 'TEXT_REDACT';
  return 'HASH_PRESERVE_FORMAT';
}

interface CopyMaskViewProps {
  workspace: string;
  dataSources: DataSourceConfig[];
  tables: TableDef[];
  config: ProjectConfig;
  isDirty: boolean;
  onConfigChange: (updated: ProjectConfig) => void;
  onSaveConfig: (updated: ProjectConfig) => Promise<void>;
  onRevertConfig: () => void;
  onRunCreated?: () => void;
}

interface SessionCreds {
  sourceDsId: string;
  sourceUrl: string;
  sourceUser: string;
  sourcePass: string;
  targetUrl: string;
  targetUser: string;
  targetPass: string;
  targetLoadMode: 'APPEND' | 'CLEAN_AND_LOAD';
}

function credStorageKey(workspace: string): string {
  return `sdg.copyMaskCreds.${workspace}`;
}

function loadSessionCreds(workspace: string, dataSources: DataSourceConfig[]): SessionCreds {
  const firstDs = dataSources[0];
  try {
    const raw = window.sessionStorage.getItem(credStorageKey(workspace));
    if (raw) return JSON.parse(raw) as SessionCreds;
  } catch {
    // ignore storage errors
  }
  return {
    sourceDsId: firstDs?.id ?? 'default',
    sourceUrl: firstDs?.jdbcUrl ?? '',
    sourceUser: '',
    sourcePass: '',
    targetUrl: '',
    targetUser: '',
    targetPass: '',
    targetLoadMode: 'APPEND',
  };
}

export function CopyMaskView({
  workspace,
  dataSources,
  tables,
  config,
  isDirty,
  onConfigChange,
  onSaveConfig,
  onRevertConfig,
  onRunCreated,
}: CopyMaskViewProps) {
  const effectiveSources: DataSourceConfig[] =
    dataSources.length > 0
      ? dataSources
      : [{ id: 'default', name: 'Primary Database', dialect: config.dialect, ddlFiles: [] }];

  const [step, setStep] = useState(0);
  const [creds, setCreds] = useState<SessionCreds>(() => loadSessionCreds(workspace, effectiveSources));
  const [formats, setFormats] = useState<ExportFormat[]>(['JDBC', 'SQL']);
  const [maskSecret, setMaskSecret] = useState('');
  const [allowProdOverride, setAllowProdOverride] = useState(false);
  const [allowSameDatabase, setAllowSameDatabase] = useState(false);

  const [testingSource, setTestingSource] = useState(false);
  const [testingTarget, setTestingTarget] = useState(false);
  const [sourceTestMsg, setSourceTestMsg] = useState<{ ok: boolean; msg: string } | null>(null);
  const [targetTestMsg, setTargetTestMsg] = useState<{ ok: boolean; msg: string } | null>(null);

  // Step 2 per-table PII policy editor state
  const [piiTableSearch, setPiiTableSearch] = useState('');
  const [piiTableFilter, setPiiTableFilter] = useState<'selected' | 'all' | 'pii'>('selected');
  const [activePiiTable, setActivePiiTable] = useState<string | null>(null);
  const [scanningPii, setScanningPii] = useState(false);
  const [saving, setSaving] = useState(false);

  // Step 3 Dry-Run Preview state
  const [previewLoading, setPreviewLoading] = useState(false);
  const [previewData, setPreviewData] = useState<CopyMaskDryRunPreview | null>(null);

  // Step 4 Live SSE Migration state
  const [launching, setLaunching] = useState(false);
  const [activeRun, setActiveRun] = useState<RunStatusResponse | null>(null);
  const [rollingBack, setRollingBack] = useState(false);
  const [inspectArtifact, setInspectArtifact] = useState<{ path: string; content: string; truncated: boolean } | null>(null);
  const [inspectLoading, setInspectLoading] = useState<string | null>(null);
  const activeEsRef = useRef<EventSource | null>(null);

  useEffect(() => {
    return () => {
      activeEsRef.current?.close();
      activeEsRef.current = null;
    };
  }, [workspace]);

  const masking: MaskingConfig = config.masking ?? {
    fkMode: 'FK_COHERENT',
    revalidateConstraints: false,
    preserveSourceIds: true,
    defaultMaxRowsPerTable: 5000,
    batchCommitSize: config.chunkCommitSize ?? 2000,
    parallelism: 4,
    includedTables: [],
    tableWhereClauses: {},
    tableRowLimits: {},
    tables: {},
  };

  const projectScope = useMemo(() => resolveProjectScope(tables, config.projectTables), [tables, config.projectTables]);
  const [tableScopeChoice, setTableScopeChoice] = useState<'project' | 'all' | 'custom'>(() => {
    if ((config.masking?.includedTables?.length ?? 0) > 0) return 'custom';
    return (config.projectTables?.length ?? 0) > 0 ? 'project' : 'all';
  });

  useEffect(() => {
    if ((config.masking?.includedTables?.length ?? 0) > 0) setTableScopeChoice('custom');
    else setTableScopeChoice(projectScope.hasScope ? 'project' : 'all');
  }, [workspace, projectScope.hasScope]);

  const effectiveIncludedTables = useMemo(() => {
    if (tableScopeChoice === 'project' && projectScope.hasScope) {
      return Array.from(projectScope.coreIds);
    }
    if (tableScopeChoice === 'custom') {
      return masking.includedTables ?? [];
    }
    return [];
  }, [tableScopeChoice, projectScope, masking.includedTables]);

  const unlimitedRows = (masking.defaultMaxRowsPerTable ?? 5000) === 0;

  // Reset session creds & preview when switching projects
  useEffect(() => {
    setCreds(loadSessionCreds(workspace, effectiveSources));
    setSourceTestMsg(null);
    setTargetTestMsg(null);
    setPreviewData(null);
    setActiveRun(null);
    setStep(0);
  }, [workspace]);

  const scopedTablesForSource = useMemo(() => {
    if (dataSources.length <= 1) return tables;
    return tables.filter((t) => !t.id.dataSource || t.id.dataSource === creds.sourceDsId);
  }, [tables, dataSources.length, creds.sourceDsId]);

  useEffect(() => {
    if (scopedTablesForSource.length > 0) {
      const stillValid = activePiiTable && scopedTablesForSource.some((t) => formatTableId(t.id) === activePiiTable);
      if (!stillValid) setActivePiiTable(formatTableId(scopedTablesForSource[0].id));
    } else {
      setActivePiiTable(null);
    }
  }, [scopedTablesForSource, activePiiTable]);

  function updateCreds(patch: Partial<SessionCreds>) {
    setPreviewData(null);
    if (activeRun?.status === 'COMPLETED' || activeRun?.status === 'FAILED') {
      setActiveRun(null);
    }
    setCreds((prev) => {
      const next = { ...prev, ...patch };
      try {
        window.sessionStorage.setItem(credStorageKey(workspace), JSON.stringify(next));
      } catch {
        // ignore
      }
      return next;
    });
  }

  function updateMasking(patch: Partial<MaskingConfig>) {
    setPreviewData(null);
    if (activeRun?.status === 'COMPLETED' || activeRun?.status === 'FAILED') {
      setActiveRun(null);
    }
    onConfigChange({
      ...config,
      masking: {
        ...masking,
        ...patch,
      },
    });
  }

  async function handleInspectRunFile(runId: string, relPath: string) {
    setInspectLoading(relPath);
    try {
      const res = await fetch(`/api/runs/${encodeURIComponent(runId)}/files/${relPath}`);
      if (!res.ok) throw new Error(`${res.status} ${res.statusText}`);
      const full = await res.text();
      const lines = full.split('\n');
      const truncated = lines.length > 250;
      setInspectArtifact({
        path: relPath,
        content: truncated ? lines.slice(0, 250).join('\n') : full,
        truncated,
      });
    } catch (e) {
      notifications.show({ title: 'Inspect failed', message: String(e), color: 'red' });
    } finally {
      setInspectLoading(null);
    }
  }

  function setColumnMask(tableFq: string, colName: string, strategy: MaskStrategy | null) {
    const curTables = { ...(masking.tables ?? {}) };
    const curCols = { ...(curTables[tableFq] ?? {}) };
    if (strategy === null) {
      delete curCols[colName];
    } else {
      curCols[colName] = strategy;
    }
    if (Object.keys(curCols).length === 0) {
      delete curTables[tableFq];
    } else {
      curTables[tableFq] = curCols;
    }
    updateMasking({ tables: curTables });
  }

  async function handleAutoDetectPii() {
    setScanningPii(true);
    try {
      const detected = await api.detectPii(workspace);
      const scopedDetected = migrationScopeResolved.isSubset
        ? detected.filter((d) => migrationScopeResolved.ids.has(d.table))
        : detected;
      const nextTables: Record<string, Record<string, MaskStrategy>> = { ...(masking.tables ?? {}) };
      let added = 0;
      for (const d of scopedDetected) {
        nextTables[d.table] = { ...(nextTables[d.table] ?? {}) };
        if (!nextTables[d.table][d.column]) {
          nextTables[d.table][d.column] = d.strategy;
          added++;
        }
      }
      updateMasking({ tables: nextTables });
      notifications.show({
        title: 'PII Auto-Scan Complete',
        message: `Detected ${scopedDetected.length} PII column(s) in scope (${added} newly added). Review and click Save Policy.`,
        color: 'teal',
      });
    } catch (e) {
      notifications.show({ title: 'PII Scan Failed', message: String(e), color: 'red' });
    } finally {
      setScanningPii(false);
    }
  }

  async function handleTestConnection(which: 'source' | 'target') {
    const url = which === 'source' ? creds.sourceUrl : creds.targetUrl;
    const username = which === 'source' ? creds.sourceUser : creds.targetUser;
    const password = which === 'source' ? creds.sourcePass : creds.targetPass;
    if (!url.trim()) {
      notifications.show({ title: 'Missing JDBC URL', message: `Enter a ${which} JDBC URL first.`, color: 'orange' });
      return;
    }
    if (which === 'source') setTestingSource(true);
    else setTestingTarget(true);
    try {
      const res = await api.testDb({ jdbcUrl: url.trim(), username, password });
      const msg = res.connected ? `Connected: ${res.productName} ${res.productVersion}` : res.error ?? 'Failed';
      if (which === 'source') setSourceTestMsg({ ok: res.connected, msg });
      else setTargetTestMsg({ ok: res.connected, msg });
      notifications.show({
        title: res.connected ? `${which === 'source' ? 'Source' : 'Target'} Connected` : 'Connection Failed',
        message: msg,
        color: res.connected ? 'green' : 'red',
      });
    } catch (e) {
      const msg = String(e);
      if (which === 'source') setSourceTestMsg({ ok: false, msg });
      else setTargetTestMsg({ ok: false, msg });
      notifications.show({ title: 'Connection Error', message: msg, color: 'red' });
    } finally {
      if (which === 'source') setTestingSource(false);
      else setTestingTarget(false);
    }
  }

  async function handleSavePolicy() {
    setSaving(true);
    try {
      await onSaveConfig(config);
      notifications.show({
        title: 'Migration Policy Saved',
        message: 'Saved masking policy, FK mode, and table filters to sdg-project.yaml (zero credentials stored).',
        color: 'teal',
      });
    } finally {
      setSaving(false);
    }
  }

  async function handleDryRunPreview() {
    if (!creds.sourceUrl.trim()) {
      notifications.show({ title: 'Source JDBC URL required', message: 'Configure Source DB in Step 1 first.', color: 'orange' });
      return;
    }
    setPreviewLoading(true);
    try {
      const dsObj = effectiveSources.find((d) => d.id === creds.sourceDsId);
      const res = await api.previewCopyAndMask(workspace, {
        sourceDataSourceId: dataSources.length > 1 ? creds.sourceDsId : undefined,
        sourceJdbcUrl: creds.sourceUrl.trim(),
        sourceUsername: creds.sourceUser,
        sourcePassword: creds.sourcePass,
        sourceDialect: dsObj?.dialect,
        targetJdbcUrl: formats.includes('JDBC') && creds.targetUrl.trim() ? creds.targetUrl.trim() : undefined,
        targetUsername: creds.targetUser,
        targetPassword: creds.targetPass,
        fkMode: masking.fkMode ?? 'FK_COHERENT',
        seed: masking.seed ?? config.seed,
        maskSecret: maskSecret || undefined,
        sampleRows: 5,
        includedTables: effectiveIncludedTables,
        tableWhereClauses: masking.tableWhereClauses,
        masksByTable: masking.tables,
      });
      setPreviewData(res);
      notifications.show({
        title: res.zeroPiiLeakVerified ? 'Dry-Run Verified (0 PII Leaks)' : 'Dry-Run Complete (Check Warnings)',
        message: `Previewed ${res.tables.length} table(s) in read-only mode without writing to Target.`,
        color: res.zeroPiiLeakVerified ? 'teal' : 'orange',
      });
    } catch (e) {
      notifications.show({ title: 'Dry-Run Preview Failed', message: String(e), color: 'red' });
    } finally {
      setPreviewLoading(false);
    }
  }

  async function handleStartMigration() {
    if (!creds.sourceUrl.trim()) {
      notifications.show({ title: 'Source JDBC URL required', message: 'Enter a Source JDBC URL in Step 1.', color: 'orange' });
      return;
    }
    if (formats.length === 0) {
      notifications.show({ title: 'Select Output Format', message: 'Pick at least one output format.', color: 'orange' });
      return;
    }
    if (formats.includes('JDBC') && !creds.targetUrl.trim()) {
      notifications.show({ title: 'Target JDBC URL required', message: 'Enter a Target Dev/QA JDBC URL in Step 1.', color: 'orange' });
      return;
    }
    setLaunching(true);
    try {
      const dsObj = effectiveSources.find((d) => d.id === creds.sourceDsId);
      const started = await api.startCopyAndMask(workspace, {
        sourceDataSourceId: dataSources.length > 1 ? creds.sourceDsId : undefined,
        sourceJdbcUrl: creds.sourceUrl.trim(),
        sourceUsername: creds.sourceUser,
        sourcePassword: creds.sourcePass,
        sourceDialect: dsObj?.dialect,
        targetJdbcUrl: formats.includes('JDBC') ? creds.targetUrl.trim() : undefined,
        targetUsername: creds.targetUser,
        targetPassword: creds.targetPass,
        targetLoadMode: creds.targetLoadMode,
        allowProdOverride,
        allowSameDatabase,
        fkMode: masking.fkMode ?? 'FK_COHERENT',
        revalidateConstraints: Boolean(masking.revalidateConstraints),
        preserveSourceIds: masking.preserveSourceIds ?? true,
        formats,
        seed: masking.seed ?? config.seed,
        maskSecret: maskSecret || undefined,
        maxRowsPerTable: masking.defaultMaxRowsPerTable ?? 5000,
        batchCommitSize: masking.batchCommitSize ?? config.chunkCommitSize ?? 2000,
        parallelism: masking.parallelism ?? 4,
        includedTables: effectiveIncludedTables,
        tableWhereClauses: masking.tableWhereClauses,
        tableRowLimits: masking.tableRowLimits,
        masksByTable: masking.tables,
      });
      setActiveRun(started);
      onRunCreated?.();

      activeEsRef.current?.close();
      const es = new EventSource(`/api/runs/${encodeURIComponent(started.runId)}/events`);
      activeEsRef.current = es;
      es.addEventListener('status', (ev) => {
        try {
          const update = JSON.parse((ev as MessageEvent).data) as RunStatusResponse;
          setActiveRun(update);
          if (update.status === 'COMPLETED' || update.status === 'FAILED') {
            es.close();
            if (activeEsRef.current === es) activeEsRef.current = null;
            onRunCreated?.();
            notifications.show({
              title: update.status === 'COMPLETED' ? 'Migration Complete' : 'Migration Failed',
              message:
                update.status === 'COMPLETED'
                  ? `Copied ${(update.copyMaskAudit?.totalRowsCopied ?? update.rowsEmitted).toLocaleString()} rows & masked ${(update.copyMaskAudit?.totalValuesMasked ?? 0).toLocaleString()} PII values.`
                  : update.error ?? 'Unknown error',
              color: update.status === 'COMPLETED' ? 'teal' : 'red',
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
      notifications.show({ title: 'Migration Launch Failed', message: String(e), color: 'red' });
    } finally {
      setLaunching(false);
    }
  }

  async function handleRollbackMigration() {
    if (!activeRun) return;
    setRollingBack(true);
    try {
      const dsKey = dataSources.length > 1 ? creds.sourceDsId : 'default';
      const res = await api.rollbackRun(activeRun.runId, {
        jdbcUrl: creds.targetUrl.trim(),
        username: creds.targetUser,
        password: creds.targetPass,
        jdbcTargets: {
          [dsKey]: {
            jdbcUrl: creds.targetUrl.trim(),
            username: creds.targetUser,
            password: creds.targetPass,
            loadMode: creds.targetLoadMode,
          },
        },
      });
      notifications.show({
        title: 'Migration Rolled Back',
        message: `Surgically deleted ${res.totalDeleted.toLocaleString()} migrated rows from Target DB.`,
        color: 'teal',
      });
      setActiveRun((prev) => (prev ? { ...prev, status: 'ROLLED_BACK' } : prev));
    } catch (e) {
      notifications.show({ title: 'Rollback Failed', message: String(e), color: 'red' });
    } finally {
      setRollingBack(false);
    }
  }

  // Exact set of tables that will actually be migrated based on Step 1 selection + FK mode
  const migrationScopeResolved = useMemo(() => {
    if (effectiveIncludedTables.length === 0) {
      const allIds = new Set(scopedTablesForSource.map((t) => formatTableId(t.id)));
      return { ids: allIds, fkParentIds: new Set<string>(), isSubset: false };
    }
    const resolved = resolveProjectScope(scopedTablesForSource, effectiveIncludedTables);
    if ((masking.fkMode ?? 'FK_COHERENT') === 'FK_COHERENT') {
      return { ids: resolved.corePlusFkIds, fkParentIds: resolved.fkDepIds, isSubset: true };
    }
    return { ids: resolved.coreIds, fkParentIds: new Set<string>(), isSubset: true };
  }, [scopedTablesForSource, effectiveIncludedTables, masking.fkMode]);

  const totalConfiguredPiiCols = useMemo(() => {
    return Object.entries(masking.tables ?? {})
      .filter(([tbl]) => !migrationScopeResolved.isSubset || migrationScopeResolved.ids.has(tbl))
      .reduce((sum, [, cols]) => sum + Object.keys(cols ?? {}).length, 0);
  }, [masking.tables, migrationScopeResolved]);

  const filteredPiiTables = useMemo(() => {
    const q = piiTableSearch.trim().toLowerCase();
    return scopedTablesForSource.filter((t) => {
      const fq = formatTableId(t.id);
      if (q && !fq.toLowerCase().includes(q)) return false;
      if (piiTableFilter === 'selected' && !migrationScopeResolved.ids.has(fq)) {
        return false;
      }
      if (piiTableFilter === 'pii') {
        return Object.keys(masking.tables?.[fq] ?? {}).length > 0;
      }
      return true;
    });
  }, [scopedTablesForSource, piiTableSearch, piiTableFilter, masking.tables, migrationScopeResolved]);

  // Keep activePiiTable synced to the currently visible Step 2 list so selecting 1 table in Step 1 auto-focuses it in Step 2
  useEffect(() => {
    if (filteredPiiTables.length > 0) {
      const stillVisible = activePiiTable && filteredPiiTables.some((t) => formatTableId(t.id) === activePiiTable);
      if (!stillVisible) setActivePiiTable(formatTableId(filteredPiiTables[0].id));
    }
  }, [filteredPiiTables, activePiiTable]);

  const selectedTableDef = useMemo(
    () => scopedTablesForSource.find((t) => formatTableId(t.id) === activePiiTable) ?? null,
    [scopedTablesForSource, activePiiTable]
  );

  const cliSnippet = [
    'java -jar sdg-cli.jar copy-mask \\',
    `  -p workspaces/${workspace}/sdg-project.yaml \\`,
    ...(dataSources.length > 1 ? [`  --source-ds "${creds.sourceDsId}" \\`] : []),
    `  --source-url "${creds.sourceUrl || 'jdbc:postgresql://staging-host:5432/appdb'}" \\`,
    '  --source-user "$SDG_SRC_USER" --source-password "$SDG_SRC_PASS" \\',
    ...(formats.includes('JDBC')
      ? [
          `  --target-url "${creds.targetUrl || 'jdbc:postgresql://qa-host:5432/appdb'}" \\`,
          '  --target-user "$SDG_TGT_USER" --target-password "$SDG_TGT_PASS" \\',
          `  --load-mode ${creds.targetLoadMode} \\`,
        ]
      : []),
    ...(effectiveIncludedTables.length > 0 ? [`  --tables "${effectiveIncludedTables.join(',')}" \\`] : []),
    `  --fk-mode ${masking.fkMode ?? 'FK_COHERENT'} \\`,
    `  --max-rows ${masking.defaultMaxRowsPerTable ?? 5000} \\`,
    `  --batch-size ${masking.batchCommitSize ?? config.chunkCommitSize ?? 2000} \\`,
    `  --parallelism ${masking.parallelism ?? 4} \\`,
    `  -f ${formats.join(',') || 'SQL'}`,
  ].join('\n');

  return (
    <Stack gap="md">
      {/* Top Banner */}
      <Card withBorder shadow="xs" padding="md">
        <Group justify="space-between" wrap="wrap" gap="sm">
          <div>
            <Group gap="xs">
              <ThemeIcon size="md" variant="light" color="teal">
                <ShieldAlert size={16} />
              </ThemeIcon>
              <Title order={4}>Copy &amp; Mask Migration — {workspace}</Title>
              <Badge size="xs" color="teal" variant="light" leftSection={<Lock size={10} />}>
                HMAC-SHA256 · Read-Only Source · Zero Saved Passwords
              </Badge>
              {isDirty && (
                <Badge size="xs" color="orange" variant="light">
                  Unsaved policy
                </Badge>
              )}
            </Group>
            <Text size="xs" c="dimmed" mt={4}>
              Copy live data from a Source database to a Target Dev/QA database (or SQL/CSV/Parquet) while deterministically masking PII columns — with FK-coherent subsetting or target FK suspension.
            </Text>
          </div>
          <Group gap="xs">
            <Button size="xs" variant="default" leftSection={<RotateCcw size={13} />} disabled={!isDirty} onClick={onRevertConfig}>
              Revert
            </Button>
            <Button
              size="xs"
              color="teal"
              leftSection={<Save size={13} />}
              disabled={!isDirty}
              loading={saving}
              onClick={handleSavePolicy}
            >
              Save Policy to YAML
            </Button>
          </Group>
        </Group>
      </Card>

      {/* 4-Step Workflow */}
      <Card withBorder shadow="xs" padding="md">
        <Stepper
          active={step === 3 && activeRun?.status === 'COMPLETED' ? 4 : step}
          onStepClick={setStep}
          size="sm"
          color="teal"
          mb="lg"
        >
          <Stepper.Step label="1. Connections & Scope" description="Source → Target & FK mode" />
          <Stepper.Step
            label="2. Per-Table PII Policy"
            description={`${totalConfiguredPiiCols} column${totalConfiguredPiiCols === 1 ? '' : 's'} masked`}
          />
          <Stepper.Step label="3. Dry-Run Preview" description="Zero-PII leak & pre-flight" />
          <Stepper.Step label="4. Run & Audit" description="Live stream & rollback" />
        </Stepper>

        {/* STEP 1: CONNECTIONS, FK MODE & TABLE SCOPE */}
        {step === 0 && (
          <Stack gap="md">
            <SimpleGrid cols={{ base: 1, lg: 2 }} spacing="md">
              {/* Source Card */}
              <Paper withBorder p="md" radius="md">
                <Stack gap="xs">
                  <Group justify="space-between">
                    <Group gap="xs">
                      <ThemeIcon size="sm" color="indigo" variant="light">
                        <Database size={14} />
                      </ThemeIcon>
                      <Text size="sm" fw={700}>
                        Source Database (Read-Only)
                      </Text>
                    </Group>
                    <Button
                      size="compact-xs"
                      variant="default"
                      leftSection={<PlugZap size={12} />}
                      loading={testingSource}
                      onClick={() => handleTestConnection('source')}
                    >
                      Test Source
                    </Button>
                  </Group>

                  {sourceTestMsg && (
                    <Text size="xs" c={sourceTestMsg.ok ? 'teal' : 'red'}>
                      {sourceTestMsg.msg}
                    </Text>
                  )}

                  {effectiveSources.length > 1 && (
                    <Select
                      size="xs"
                      label="Project Data Source"
                      data={effectiveSources.map((ds) => ({
                        value: ds.id,
                        label: `${ds.name} (${formatDialectLabel(ds.dialect)})`,
                      }))}
                      value={creds.sourceDsId}
                      onChange={(v) => {
                        if (!v) return;
                        const found = effectiveSources.find((d) => d.id === v);
                        updateCreds({ sourceDsId: v, sourceUrl: found?.jdbcUrl ?? '' });
                      }}
                    />
                  )}

                  <TextInput
                    size="xs"
                    label="Source JDBC URL"
                    placeholder="jdbc:sqlserver://sdg-mssql:1433;databaseName=SdgEnterprise;encrypt=true;trustServerCertificate=true"
                    value={creds.sourceUrl}
                    onChange={(e) => updateCreds({ sourceUrl: e.currentTarget.value })}
                  />

                  <Group grow>
                    <TextInput
                      size="xs"
                      label="Read-Only Username"
                      autoComplete="off"
                      value={creds.sourceUser}
                      onChange={(e) => updateCreds({ sourceUser: e.currentTarget.value })}
                    />
                    <PasswordInput
                      size="xs"
                      label="Password (session only)"
                      autoComplete="new-password"
                      value={creds.sourcePass}
                      onChange={(e) => updateCreds({ sourcePass: e.currentTarget.value })}
                    />
                  </Group>
                </Stack>
              </Paper>

              {/* Target Card */}
              <Paper withBorder p="md" radius="md">
                <Stack gap="xs">
                  <Group justify="space-between">
                    <Group gap="xs">
                      <ThemeIcon size="sm" color="teal" variant="light">
                        <Database size={14} />
                      </ThemeIcon>
                      <Text size="sm" fw={700}>
                        Target Destination &amp; Outputs
                      </Text>
                    </Group>
                    {formats.includes('JDBC') && (
                      <Button
                        size="compact-xs"
                        variant="default"
                        leftSection={<PlugZap size={12} />}
                        loading={testingTarget}
                        onClick={() => handleTestConnection('target')}
                      >
                        Test Target
                      </Button>
                    )}
                  </Group>

                  {targetTestMsg && (
                    <Text size="xs" c={targetTestMsg.ok ? 'teal' : 'red'}>
                      {targetTestMsg.msg}
                    </Text>
                  )}

                  <Chip.Group multiple value={formats} onChange={(v) => setFormats(v as ExportFormat[])}>
                    <Group gap={6}>
                      {FORMAT_OPTIONS.map((opt) => (
                        <Chip key={opt.value} value={opt.value} size="xs" variant="light">
                          {opt.label}
                        </Chip>
                      ))}
                    </Group>
                  </Chip.Group>

                  {formats.includes('JDBC') && (
                    <>
                      <TextInput
                        size="xs"
                        label="Target Dev/QA JDBC URL"
                        placeholder="jdbc:sqlserver://qa-mssql:1433;databaseName=SdgQa;encrypt=true;trustServerCertificate=true"
                        value={creds.targetUrl}
                        onChange={(e) => updateCreds({ targetUrl: e.currentTarget.value })}
                      />
                      <Group grow>
                        <TextInput
                          size="xs"
                          label="Target Username"
                          autoComplete="off"
                          value={creds.targetUser}
                          onChange={(e) => updateCreds({ targetUser: e.currentTarget.value })}
                        />
                        <PasswordInput
                          size="xs"
                          label="Target Password"
                          autoComplete="new-password"
                          value={creds.targetPass}
                          onChange={(e) => updateCreds({ targetPass: e.currentTarget.value })}
                        />
                      </Group>
                      <Select
                        size="xs"
                        label="Target Write Mode"
                        data={[
                          { value: 'APPEND', label: 'Append safely (keep existing target rows)' },
                          { value: 'CLEAN_AND_LOAD', label: 'Clean & reload ONLY scoped target tables' },
                        ]}
                        value={creds.targetLoadMode}
                        onChange={(v) => updateCreds({ targetLoadMode: (v as 'APPEND' | 'CLEAN_AND_LOAD') ?? 'APPEND' })}
                      />
                      <Group gap="md">
                        <Checkbox
                          size="xs"
                          label="Allow protected prod host"
                          checked={allowProdOverride}
                          onChange={(e) => setAllowProdOverride(e.currentTarget.checked)}
                        />
                        <Checkbox
                          size="xs"
                          label="Allow same Source & Target DB"
                          checked={allowSameDatabase}
                          onChange={(e) => setAllowSameDatabase(e.currentTarget.checked)}
                        />
                      </Group>
                    </>
                  )}
                </Stack>
              </Paper>
            </SimpleGrid>

            {/* Foreign Key Handling Strategy */}
            <Paper withBorder p="md" radius="md">
              <Stack gap="sm">
                <Group justify="space-between" wrap="wrap">
                  <div>
                    <Text size="sm" fw={700}>
                      Foreign Key Handling Strategy
                    </Text>
                    <Text size="xs" c="dimmed">
                      Choose whether to maintain full relational parent→child consistency or migrate selected tables without worrying about foreign keys.
                    </Text>
                  </div>
                  <SegmentedControl
                    size="xs"
                    color="teal"
                    value={masking.fkMode ?? 'FK_COHERENT'}
                    onChange={(v) => updateMasking({ fkMode: v as FkHandlingMode })}
                    data={[
                      { value: 'FK_COHERENT', label: 'FK-Coherent Subset' },
                      { value: 'DISABLE_TARGET_FKS', label: 'Suspend Target FKs' },
                      { value: 'IGNORE_FKS', label: 'Ignore FKs (Selected Only)' },
                    ]}
                  />
                </Group>

                {masking.fkMode === 'DISABLE_TARGET_FKS' ? (
                  <Alert color="orange" variant="light" py={8}>
                    <Text size="xs">
                      <b>Suspend Target FKs:</b> Copies <b>only</b> the exact tables you select (no forced parent pull-in). Temporarily disables Target DB FK constraints before loading (MySQL <Code>FOREIGN_KEY_CHECKS=0</Code>, SQL Server <Code>NOCHECK CONSTRAINT ALL</Code>, DB2 <Code>NOT ENFORCED</Code>, Postgres <Code>session_replication_role=&apos;replica&apos;</Code>, Oracle <Code>DISABLE CONSTRAINT</Code>) and restores them automatically in a <Code>finally</Code> block.
                    </Text>
                  </Alert>
                ) : masking.fkMode === 'IGNORE_FKS' ? (
                  <Alert color="blue" variant="light" py={8}>
                    <Text size="xs">
                      <b>Ignore FKs:</b> Copies <b>only</b> the exact tables you select without pulling parent tables and without altering target constraints. Best for tables without enforced FKs or standalone SQL/CSV/Parquet dumps.
                    </Text>
                  </Alert>
                ) : (
                  <Alert color="teal" variant="light" py={8}>
                    <Text size="xs">
                      <b>FK-Coherent Subset (Recommended):</b> Orders tables parent → child, automatically includes required parent tables, and filters child rows so 100% of copied FKs match copied parent primary keys.
                    </Text>
                  </Alert>
                )}

                <Group gap="xl" wrap="wrap">
                  <Switch
                    size="xs"
                    label="Preserve original source PK / Identity IDs (IDENTITY_INSERT / OVERRIDING SYSTEM VALUE)"
                    checked={masking.preserveSourceIds ?? true}
                    onChange={(e) => updateMasking({ preserveSourceIds: e.currentTarget.checked })}
                  />
                  {masking.fkMode === 'DISABLE_TARGET_FKS' && (
                    <Switch
                      size="xs"
                      label="Re-validate constraints on restore (unchecked = WITH NOCHECK / NOVALIDATE for partial subsets)"
                      checked={Boolean(masking.revalidateConstraints)}
                      onChange={(e) => updateMasking({ revalidateConstraints: e.currentTarget.checked })}
                    />
                  )}
                </Group>
              </Stack>
            </Paper>

            {/* Table Scope, Row Limits, Batch Size & Parallel Workers */}
            <Paper withBorder p="md" radius="md">
              <Stack gap="sm">
                <Group justify="space-between" wrap="wrap">
                  <div>
                    <Text size="sm" fw={700}>
                      Table Scope, Row Limits &amp; High-Speed Parallel Engine
                    </Text>
                    <Text size="xs" c="dimmed">
                      Choose which tables to migrate, whether to copy all rows or cap per table, JDBC commit batch size, and concurrent table workers.
                    </Text>
                  </div>
                  <SegmentedControl
                    size="xs"
                    color="teal"
                    value={tableScopeChoice}
                    onChange={(v) => {
                      const next = v as 'project' | 'all' | 'custom';
                      setTableScopeChoice(next);
                      if (next !== 'custom' && (masking.includedTables?.length ?? 0) > 0) {
                        updateMasking({ includedTables: [] });
                      }
                    }}
                    data={[
                      ...(projectScope.hasScope
                        ? [{ value: 'project', label: `Project Tables (${projectScope.coreIds.size})` }]
                        : []),
                      { value: 'all', label: `All Tables (${scopedTablesForSource.length})` },
                      { value: 'custom', label: 'Custom Selection' },
                    ]}
                  />
                </Group>

                {tableScopeChoice === 'project' && projectScope.hasScope && (
                  <Alert color="teal" variant="light" py={6}>
                    <Text size="xs">
                      Migrating your <b>{projectScope.coreIds.size} project table(s)</b>
                      {masking.fkMode === 'FK_COHERENT' && projectScope.fkDepIds.size > 0
                        ? ` (+ ${projectScope.fkDepIds.size} required FK parent lookup table(s) automatically in FK-Coherent mode)`
                        : ' only (excluding unrelated tables from the schema)'}
                      .
                    </Text>
                  </Alert>
                )}

                {tableScopeChoice === 'custom' && (
                  <MultiSelect
                    size="xs"
                    label="Select Specific Tables to Migrate"
                    placeholder="Pick tables..."
                    searchable
                    clearable
                    data={scopedTablesForSource.map((t) => formatTableId(t.id))}
                    value={masking.includedTables ?? []}
                    onChange={(v) => updateMasking({ includedTables: v })}
                  />
                )}

                <SimpleGrid cols={{ base: 1, sm: 2, lg: 4 }} spacing="sm">
                  <Stack gap={4}>
                    <Group justify="space-between">
                      <Text size="xs" fw={500}>
                        Max Rows to Migrate / Table
                      </Text>
                      <Switch
                        size="xs"
                        color="teal"
                        label="All rows"
                        checked={unlimitedRows}
                        onChange={(e) =>
                          updateMasking({ defaultMaxRowsPerTable: e.currentTarget.checked ? 0 : 5000 })
                        }
                      />
                    </Group>
                    <NumberInput
                      size="xs"
                      disabled={unlimitedRows}
                      placeholder={unlimitedRows ? 'Unlimited (streaming all rows)' : '5000'}
                      min={1}
                      max={10000000}
                      value={unlimitedRows ? '' : (masking.defaultMaxRowsPerTable ?? 5000)}
                      onChange={(v) => updateMasking({ defaultMaxRowsPerTable: typeof v === 'number' ? v : 5000 })}
                    />
                  </Stack>

                  <NumberInput
                    size="xs"
                    label="Batch Commit Size (rows/commit)"
                    description="Chunked JDBC batch commit interval"
                    min={100}
                    max={50000}
                    step={500}
                    value={masking.batchCommitSize ?? config.chunkCommitSize ?? 2000}
                    onChange={(v) => updateMasking({ batchCommitSize: typeof v === 'number' ? v : 2000 })}
                  />

                  <Stack gap={4}>
                    <Text size="xs" fw={500}>
                      Parallel Table Workers
                    </Text>
                    <Text size="xs" c="dimmed" mt={-4}>
                      Concurrent Virtual Threads / wave
                    </Text>
                    <SegmentedControl
                      size="xs"
                      color="teal"
                      value={String(masking.parallelism ?? 4)}
                      onChange={(v) => updateMasking({ parallelism: Number(v) })}
                      data={[
                        { value: '1', label: '1x' },
                        { value: '2', label: '2x' },
                        { value: '4', label: '4x' },
                        { value: '8', label: '8x' },
                      ]}
                    />
                  </Stack>

                  <Stack gap={4}>
                    <NumberInput
                      size="xs"
                      label="Deterministic Mask Seed"
                      value={masking.seed ?? config.seed}
                      onChange={(v) => updateMasking({ seed: typeof v === 'number' ? v : config.seed })}
                    />
                    <PasswordInput
                      size="xs"
                      placeholder="Optional HMAC Secret Salt (session only)"
                      value={maskSecret}
                      onChange={(e) => setMaskSecret(e.currentTarget.value)}
                    />
                  </Stack>
                </SimpleGrid>

                {/* Optional Per-Table WHERE Filter */}
                {effectiveIncludedTables.length > 0 && effectiveIncludedTables.length <= 25 && (
                  <Stack gap={6} mt="xs">
                    <Text size="xs" fw={600} c="dimmed">
                      Optional Read-Only SQL WHERE Filter &amp; Row Limit per Table (sanitized against SQL injection)
                    </Text>
                    {effectiveIncludedTables.map((tbl) => (
                      <Group key={tbl} gap="xs" wrap="nowrap">
                        <Text size="xs" ff="monospace" w={240} truncate>
                          {tbl}
                        </Text>
                        <TextInput
                          size="xs"
                          style={{ flex: 1 }}
                          placeholder="e.g. STATUS = 'ACTIVE' AND CREATED_AT >= '2026-01-01'"
                          value={masking.tableWhereClauses?.[tbl] ?? ''}
                          onChange={(e) => {
                            const val = e.currentTarget.value;
                            const next = { ...(masking.tableWhereClauses ?? {}) };
                            if (val.trim()) next[tbl] = val;
                            else delete next[tbl];
                            updateMasking({ tableWhereClauses: next });
                          }}
                        />
                        <NumberInput
                          size="xs"
                          w={120}
                          placeholder="Row limit"
                          min={0}
                          value={masking.tableRowLimits?.[tbl] ?? ''}
                          onChange={(v) => {
                            const next = { ...(masking.tableRowLimits ?? {}) };
                            if (typeof v === 'number' && v >= 0) next[tbl] = v;
                            else delete next[tbl];
                            updateMasking({ tableRowLimits: next });
                          }}
                        />
                      </Group>
                    ))}
                  </Stack>
                )}
              </Stack>
            </Paper>

            <Group justify="flex-end">
              <Button rightSection={<ArrowRight size={14} />} color="teal" onClick={() => setStep(1)}>
                Next: Configure PII Policy
              </Button>
            </Group>
          </Stack>
        )}

        {/* STEP 2: PER-TABLE PII POLICY */}
        {step === 1 && (
          <Stack gap="md">
            <Group justify="space-between" wrap="wrap">
              <div>
                <Text size="sm" fw={700}>
                  Per-Table PII Masking Policy
                </Text>
                <Text size="xs" c="dimmed">
                  Toggle masking per column and pick a strategy. Identical original values mask identically across every table via keyed HMAC-SHA256.
                </Text>
              </div>
              <Button
                size="xs"
                variant="light"
                color="teal"
                leftSection={<Sparkles size={13} />}
                loading={scanningPii}
                onClick={handleAutoDetectPii}
              >
                Auto-Detect PII Columns
              </Button>
            </Group>

            <Grid gutter="md">
              <Grid.Col span={{ base: 12, md: 4 }}>
                <Paper withBorder p="sm" radius="md" h="100%">
                  <Stack gap="xs">
                    <TextInput
                      size="xs"
                      placeholder="Filter tables..."
                      leftSection={<Search size={12} />}
                      value={piiTableSearch}
                      onChange={(e) => setPiiTableSearch(e.currentTarget.value)}
                    />
                    <SegmentedControl
                      size="xs"
                      value={piiTableFilter}
                      onChange={(v) => setPiiTableFilter(v as 'selected' | 'all' | 'pii')}
                      data={[
                        { value: 'selected', label: `In Scope (${migrationScopeResolved.ids.size})` },
                        ...(migrationScopeResolved.isSubset
                          ? [{ value: 'all', label: `All (${scopedTablesForSource.length})` }]
                          : []),
                        { value: 'pii', label: 'Has PII' },
                      ]}
                    />
                    <ScrollArea mah={420}>
                      <Stack gap={4}>
                        {filteredPiiTables.map((t) => {
                          const fq = formatTableId(t.id);
                          const piiCount = Object.keys(masking.tables?.[fq] ?? {}).length;
                          const isSelected = activePiiTable === fq;
                          const isAutoFkParent = migrationScopeResolved.fkParentIds.has(fq);
                          return (
                            <Paper
                              key={fq}
                              withBorder
                              p="xs"
                              radius="sm"
                              onClick={() => setActivePiiTable(fq)}
                              style={{
                                cursor: 'pointer',
                                borderColor: isSelected ? 'var(--mantine-color-teal-5)' : undefined,
                                background: isSelected ? 'var(--mantine-color-teal-light)' : undefined,
                              }}
                            >
                              <Group justify="space-between" wrap="nowrap" gap={6}>
                                <Group gap={6} wrap="nowrap" style={{ minWidth: 0 }}>
                                  <Table2 size={13} />
                                  <Text size="xs" fw={600} ff="monospace" truncate>
                                    {t.id.schema ? `${t.id.schema}.${t.id.name}` : t.id.name}
                                  </Text>
                                  {isAutoFkParent && (
                                    <Badge size="xs" color="indigo" variant="light">
                                      FK Parent
                                    </Badge>
                                  )}
                                </Group>
                                <Badge size="xs" color={piiCount > 0 ? 'teal' : 'gray'} variant={piiCount > 0 ? 'filled' : 'light'}>
                                  {piiCount} PII
                                </Badge>
                              </Group>
                            </Paper>
                          );
                        })}
                      </Stack>
                    </ScrollArea>
                  </Stack>
                </Paper>
              </Grid.Col>

              <Grid.Col span={{ base: 12, md: 8 }}>
                <Paper withBorder p="sm" radius="md" h="100%">
                  {!selectedTableDef ? (
                    <Text size="xs" c="dimmed" ta="center" py="xl">
                      Select a table on the left to configure its PII columns.
                    </Text>
                  ) : (
                    <Stack gap="sm">
                      <Group justify="space-between" wrap="wrap">
                        <Group gap="xs">
                          <Text size="sm" fw={700} ff="monospace">
                            {formatTableId(selectedTableDef.id)}
                          </Text>
                          <Badge size="xs" variant="light">
                            {selectedTableDef.columns.length} columns
                          </Badge>
                        </Group>
                        <Group gap="xs">
                          {Object.keys(masking.tables?.[formatTableId(selectedTableDef.id)] ?? {}).length > 0 && (
                            <Button
                              size="compact-xs"
                              variant="subtle"
                              color="gray"
                              onClick={() => {
                                const fq = formatTableId(selectedTableDef.id);
                                const next = { ...(masking.tables ?? {}) };
                                delete next[fq];
                                updateMasking({ tables: next });
                              }}
                            >
                              Clear Table Masks
                            </Button>
                          )}
                          <Text size="xs" c="dimmed">
                            PKs &amp; FKs stay unmasked by default
                          </Text>
                        </Group>
                      </Group>

                      <ScrollArea mah={420}>
                        <Table striped withTableBorder fz="xs">
                          <Table.Thead>
                            <Table.Tr>
                              <Table.Th w={52}>Mask</Table.Th>
                              <Table.Th>Column</Table.Th>
                              <Table.Th>SQL Type</Table.Th>
                              <Table.Th w={230}>Masking Strategy</Table.Th>
                            </Table.Tr>
                          </Table.Thead>
                          <Table.Tbody>
                            {selectedTableDef.columns.map((col) => {
                              const fq = formatTableId(selectedTableDef.id);
                              const activeStrategy = masking.tables?.[fq]?.[col.name] ?? null;
                              const isPk = selectedTableDef.primaryKeyColumns.some(
                                (p) => p.toUpperCase() === col.name.toUpperCase()
                              );
                              const isFk = selectedTableDef.foreignKeys.some((fk) =>
                                fk.sourceColumns.some((sc) => sc.toUpperCase() === col.name.toUpperCase())
                              );
                              const isSystem = col.computed || col.temporal;

                              return (
                                <Table.Tr key={col.name}>
                                  <Table.Td>
                                    <Switch
                                      size="xs"
                                      color="teal"
                                      disabled={isSystem}
                                      checked={activeStrategy !== null}
                                      onChange={(e) => {
                                        if (e.currentTarget.checked) {
                                          setColumnMask(fq, col.name, guessDefaultMaskStrategy(col));
                                        } else {
                                          setColumnMask(fq, col.name, null);
                                        }
                                      }}
                                    />
                                  </Table.Td>
                                  <Table.Td>
                                    <Group gap={6} wrap="nowrap">
                                      <Text size="xs" ff="monospace" fw={activeStrategy ? 700 : 500}>
                                        {col.name}
                                      </Text>
                                      {isPk && (
                                        <Badge size="xs" color="yellow" variant="light">
                                          PK
                                        </Badge>
                                      )}
                                      {isFk && (
                                        <Badge size="xs" color="indigo" variant="light">
                                          FK
                                        </Badge>
                                      )}
                                      {isSystem && (
                                        <Badge size="xs" color="gray" variant="light">
                                          DB Managed
                                        </Badge>
                                      )}
                                    </Group>
                                  </Table.Td>
                                  <Table.Td ff="monospace" c="dimmed">
                                    {col.rawSqlType}
                                  </Table.Td>
                                  <Table.Td>
                                    {activeStrategy ? (
                                      <Select
                                        size="xs"
                                        data={MASK_STRATEGIES}
                                        value={activeStrategy}
                                        onChange={(v) => {
                                          if (v) setColumnMask(fq, col.name, v as MaskStrategy);
                                        }}
                                      />
                                    ) : (
                                      <Text size="xs" c="dimmed">
                                        Keep original
                                      </Text>
                                    )}
                                  </Table.Td>
                                </Table.Tr>
                              );
                            })}
                          </Table.Tbody>
                        </Table>
                      </ScrollArea>
                    </Stack>
                  )}
                </Paper>
              </Grid.Col>
            </Grid>

            <Group justify="space-between">
              <Button variant="default" size="xs" onClick={() => setStep(0)}>
                Back
              </Button>
              <Button rightSection={<ArrowRight size={14} />} color="teal" onClick={() => setStep(2)}>
                Next: Dry-Run Preview
              </Button>
            </Group>
          </Stack>
        )}

        {/* STEP 3: DRY-RUN PREVIEW & TARGET PRE-FLIGHT */}
        {step === 2 && (
          <Stack gap="md">
            <Group justify="space-between" wrap="wrap">
              <div>
                <Text size="sm" fw={700}>
                  Dry-Run Masked Preview &amp; Target Pre-Flight Check
                </Text>
                <Text size="xs" c="dimmed">
                  Reads up to 5 real rows per table in read-only mode, applies your HMAC-SHA256 policy in memory, verifies zero PII leaks, and inspects Target table compatibility without writing a single row.
                </Text>
              </div>
              <Button
                color="teal"
                size="sm"
                leftSection={<Eye size={15} />}
                loading={previewLoading}
                disabled={!creds.sourceUrl.trim()}
                onClick={handleDryRunPreview}
              >
                Run Dry-Run Preview
              </Button>
            </Group>

            {!creds.sourceUrl.trim() && (
              <Alert color="orange" variant="light" py={8}>
                <Text size="xs">
                  Enter a <b>Source JDBC URL</b> in <b>Step 1</b> before running a Dry-Run Preview.
                </Text>
              </Alert>
            )}

            {previewData ? (
              <Stack gap="md">
                {previewData.tables.every((t) => t.sourcePreviewed === 0) && (
                  <Alert color="yellow" variant="light" icon={<AlertTriangle size={16} />} title="0 rows found in Source database">
                    <Text size="xs">
                      None of the scoped source table(s) currently have rows matching your filter. Load rows into the source DB first (e.g., via <b>Direct DB (JDBC)</b> in <b>Generate &amp; Runs</b>) or clear your <code>WHERE</code> clause.
                    </Text>
                  </Alert>
                )}
                <Group gap="xs" wrap="wrap">
                  <Badge
                    color={previewData.zeroPiiLeakVerified ? 'teal' : 'orange'}
                    variant="filled"
                    leftSection={previewData.zeroPiiLeakVerified ? <ShieldCheck size={12} /> : <AlertTriangle size={12} />}
                  >
                    {previewData.zeroPiiLeakVerified ? 'Zero PII Leak Verified' : 'Review Possible PII Echo'}
                  </Badge>
                  <Badge color="indigo" variant="light">
                    FK Mode: {previewData.fkMode}
                  </Badge>
                  <Badge color="gray" variant="light">
                    {previewData.tables.length} Table{previewData.tables.length === 1 ? '' : 's'} Scoped
                  </Badge>
                  {previewData.targetChecked && (
                    <Badge color="cyan" variant="light">
                      Target Metadata Checked
                    </Badge>
                  )}
                </Group>

                {previewData.plannedFkStatements.length > 0 && (
                  <Alert color="orange" variant="light" title="Planned Target FK Suspend Statements">
                    <Code block>{previewData.plannedFkStatements.join(';\n')};</Code>
                  </Alert>
                )}

                <ScrollArea.Autosize mah={460}>
                  <Stack gap="md">
                    {previewData.tables.map((tbl) => {
                      const maskedSet = new Set(tbl.maskedColumns.map((c) => c.toUpperCase()));
                      return (
                        <Paper key={tbl.table} withBorder p="sm" radius="md">
                          <Group justify="space-between" mb="xs">
                            <Group gap="xs">
                              <Text size="sm" fw={700} ff="monospace">
                                {tbl.table}
                              </Text>
                              <Badge size="xs" color="teal" variant="light">
                                {tbl.maskedColumns.length} masked col{tbl.maskedColumns.length === 1 ? '' : 's'}
                              </Badge>
                              {!tbl.targetTableExists && (
                                <Badge size="xs" color="red" variant="filled">
                                  Missing on Target DB
                                </Badge>
                              )}
                            </Group>
                            <Text size="xs" c="dimmed">
                              {tbl.sourcePreviewed} sample row{tbl.sourcePreviewed === 1 ? '' : 's'}
                            </Text>
                          </Group>

                          {tbl.targetWarnings.length > 0 && (
                            <Alert color="orange" variant="light" py={6} mb="xs">
                              {tbl.targetWarnings.map((w, i) => (
                                <Text key={i} size="xs">
                                  • {w}
                                </Text>
                              ))}
                            </Alert>
                          )}

                          <ScrollArea type="auto">
                            <Table striped withTableBorder fz="xs" style={{ whiteSpace: 'nowrap' }}>
                              <Table.Thead>
                                <Table.Tr>
                                  {tbl.columns.map((c) => {
                                    const isMasked = maskedSet.has(c.toUpperCase());
                                    return (
                                      <Table.Th key={c} ff="monospace">
                                        <Group gap={4} wrap="nowrap">
                                          <span>{c}</span>
                                          {isMasked && (
                                            <Badge size="xs" color="teal" variant="filled">
                                              MASKED
                                            </Badge>
                                          )}
                                        </Group>
                                      </Table.Th>
                                    );
                                  })}
                                </Table.Tr>
                              </Table.Thead>
                              <Table.Tbody>
                                {tbl.maskedRows.map((row, rIdx) => (
                                  <Table.Tr key={rIdx}>
                                    {tbl.columns.map((c) => {
                                      const isMasked = maskedSet.has(c.toUpperCase());
                                      const val = row[c];
                                      return (
                                        <Table.Td
                                          key={c}
                                          ff="monospace"
                                          style={
                                            isMasked
                                              ? { background: 'var(--mantine-color-teal-light)', fontWeight: 600 }
                                              : undefined
                                          }
                                        >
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
                      );
                    })}
                  </Stack>
                </ScrollArea.Autosize>
              </Stack>
            ) : (
              <Paper withBorder p="xl" radius="md" ta="center">
                <Text size="sm" c="dimmed">
                  Click <b>Run Dry-Run Preview</b> above to inspect masked output and verify Target compatibility before migrating.
                </Text>
              </Paper>
            )}

            <Group justify="space-between">
              <Button variant="default" size="xs" onClick={() => setStep(1)}>
                Back
              </Button>
              <Button rightSection={<ArrowRight size={14} />} color="teal" onClick={() => setStep(3)}>
                Next: Execute &amp; Audit
              </Button>
            </Group>
          </Stack>
        )}

        {/* STEP 4: EXECUTE MIGRATION, LIVE SSE PROGRESS & COMPLIANCE AUDIT */}
        {step === 3 && (
          <Stack gap="md">
            <Group justify="space-between" wrap="wrap">
              <div>
                <Text size="sm" fw={700}>
                  Execute Copy &amp; Mask Migration
                </Text>
                <Text size="xs" c="dimmed">
                  Streams masked rows asynchronously on a Virtual Thread with live progress, post-load <Code>SELECT COUNT(*)</Code> verification, and surgical Rollback.
                </Text>
              </div>
              <Group gap="xs">
                {activeRun?.status === 'COMPLETED' && (
                  <Button
                    variant="default"
                    size="sm"
                    leftSection={<RotateCcw size={14} />}
                    onClick={() => setActiveRun(null)}
                  >
                    New Run
                  </Button>
                )}
                <Button
                  color="teal"
                  size="sm"
                  leftSection={activeRun?.status === 'COMPLETED' ? <CheckCircle2 size={15} /> : <Play size={15} />}
                  loading={launching || activeRun?.status === 'RUNNING'}
                  disabled={activeRun?.status === 'COMPLETED' || !creds.sourceUrl.trim()}
                  onClick={handleStartMigration}
                >
                  {activeRun?.status === 'COMPLETED' ? 'Migration Completed' : 'Start Migration'}
                </Button>
              </Group>
            </Group>

            {!creds.sourceUrl.trim() && (
              <Alert color="orange" variant="light" py={8}>
                <Text size="xs">
                  Enter a <b>Source JDBC URL</b> in <b>Step 1</b> before starting a migration.
                </Text>
              </Alert>
            )}

            {activeRun && (
              <Paper withBorder p="md" radius="md">
                <Stack gap="md">
                  <Group justify="space-between" wrap="wrap">
                    <Group gap="xs">
                      <Text size="sm" fw={700} ff="monospace">
                        {activeRun.runId}
                      </Text>
                      {activeRun.status === 'COMPLETED' ? (
                        <Badge color="teal" variant="light" leftSection={<CheckCircle2 size={12} />}>
                          Completed
                        </Badge>
                      ) : activeRun.status === 'FAILED' ? (
                        <Badge color="red" variant="light" leftSection={<XCircle size={12} />}>
                          Failed
                        </Badge>
                      ) : activeRun.status === 'ROLLED_BACK' ? (
                        <Badge color="orange" variant="light" leftSection={<RotateCcw size={12} />}>
                          Rolled Back
                        </Badge>
                      ) : (
                        <Badge color="indigo" variant="light" leftSection={<Loader size={10} />}>
                          Migrating...
                        </Badge>
                      )}
                    </Group>

                    <Group gap="xs">
                      {activeRun.exportedFiles.length > 0 && (
                        <Button
                          component="a"
                          href={`/api/runs/${encodeURIComponent(activeRun.runId)}/download-zip`}
                          size="xs"
                          variant="light"
                          leftSection={<FileArchive size={13} />}
                        >
                          Download Artifacts (.zip)
                        </Button>
                      )}
                      {activeRun.hasManifest && (
                        <Button
                          size="xs"
                          color="orange"
                          variant="light"
                          leftSection={<RotateCcw size={13} />}
                          loading={rollingBack}
                          disabled={activeRun.status === 'ROLLED_BACK'}
                          onClick={handleRollbackMigration}
                        >
                          {activeRun.status === 'ROLLED_BACK' ? 'Rolled Back' : 'Rollback Target DB'}
                        </Button>
                      )}
                    </Group>
                  </Group>

                  {activeRun.status === 'RUNNING' && (
                    <Stack gap={4}>
                      <Group justify="space-between">
                        <Text size="xs" fw={600} c="teal">
                          {activeRun.currentTable ? `Copying & masking ${activeRun.currentTable}...` : 'Initializing migration...'}
                        </Text>
                        <Text size="xs" c="dimmed">
                          {activeRun.rowsEmitted.toLocaleString()} rows copied
                        </Text>
                      </Group>
                      <Progress value={100} animated striped size="sm" color="teal" />
                    </Stack>
                  )}

                  {activeRun.error && (
                    <Alert color="red" title="Migration Failed">
                      {activeRun.error}
                    </Alert>
                  )}

                  {activeRun.copyMaskAudit && (
                    <Stack gap="md">
                      {activeRun.copyMaskAudit.totalRowsCopied === 0 && (
                        <Alert color="yellow" variant="light" icon={<AlertTriangle size={16} />} title="0 rows found in Source database">
                          <Text size="xs">
                            Copy &amp; Mask reads live rows directly from the Source database. The selected source table(s) currently have 0 matching rows — if you generated data in <b>Generate &amp; Runs</b> with <b>SQL Script</b> only, also select <b>Direct DB (JDBC)</b> to load rows into the database first (or review your <code>WHERE</code> filter).
                          </Text>
                        </Alert>
                      )}
                      <SimpleGrid cols={{ base: 2, sm: 5 }} spacing="sm">
                        <Paper withBorder p="sm" radius="md">
                          <Text size="xs" c="dimmed">
                            Rows Copied
                          </Text>
                          <Text fw={700} size="lg">
                            {activeRun.copyMaskAudit.totalRowsCopied.toLocaleString()}
                          </Text>
                        </Paper>
                        <Paper withBorder p="sm" radius="md">
                          <Text size="xs" c="dimmed">
                            PII Values Masked
                          </Text>
                          <Text fw={700} size="lg" c="teal">
                            {activeRun.copyMaskAudit.totalValuesMasked.toLocaleString()}
                          </Text>
                        </Paper>
                        <Paper withBorder p="sm" radius="md">
                          <Text size="xs" c="dimmed">
                            Throughput
                          </Text>
                          <Text fw={700} size="lg" c="indigo">
                            {Math.round(activeRun.copyMaskAudit.rowsPerSecond ?? 0).toLocaleString()} rows/s
                          </Text>
                          <Text size="xs" c="dimmed">
                            {activeRun.copyMaskAudit.parallelismUsed ?? 1}x workers ·{' '}
                            {formatDurationBoth(activeRun.copyMaskAudit.durationMs ?? 0)}
                          </Text>
                        </Paper>
                        <Paper withBorder p="sm" radius="md">
                          <Text size="xs" c="dimmed">
                            PII Leak Audit
                          </Text>
                          <Text
                            fw={700}
                            size="lg"
                            c={activeRun.copyMaskAudit.piiLeakChecksFailed === 0 ? 'teal' : 'orange'}
                          >
                            {activeRun.copyMaskAudit.piiLeakChecksFailed === 0
                              ? '0 Leaks ✓'
                              : `${activeRun.copyMaskAudit.piiLeakChecksFailed} Warning`}
                          </Text>
                        </Paper>
                        <Paper withBorder p="sm" radius="md">
                          <Text size="xs" c="dimmed">
                            FK Mode
                          </Text>
                          <Text fw={700} size="sm" mt={4}>
                            {activeRun.copyMaskAudit.fkMode}
                          </Text>
                        </Paper>
                      </SimpleGrid>

                      <Table striped withTableBorder fz="xs">
                        <Table.Thead>
                          <Table.Tr>
                            <Table.Th>Table</Table.Th>
                            <Table.Th ta="right">Rows Copied</Table.Th>
                            {activeRun.postLoadCounts && Object.keys(activeRun.postLoadCounts).length > 0 && (
                              <Table.Th ta="right">Target Live DB Count</Table.Th>
                            )}
                          </Table.Tr>
                        </Table.Thead>
                        <Table.Tbody>
                          {Object.entries(activeRun.copyMaskAudit.rowsByTable).map(([tbl, cnt]) => (
                            <Table.Tr key={tbl}>
                              <Table.Td ff="monospace" fw={500}>
                                {tbl}
                              </Table.Td>
                              <Table.Td ta="right" fw={600}>
                                {cnt.toLocaleString()}
                              </Table.Td>
                              {activeRun.postLoadCounts && Object.keys(activeRun.postLoadCounts).length > 0 && (
                                <Table.Td ta="right">
                                  <Badge size="xs" color="teal" variant="light">
                                    {(activeRun.postLoadCounts[tbl] ?? 0).toLocaleString()}
                                  </Badge>
                                </Table.Td>
                              )}
                            </Table.Tr>
                          ))}
                        </Table.Tbody>
                      </Table>

                      {activeRun.copyMaskAudit.maskedColumns.length > 0 && (
                        <div>
                          <Text size="xs" fw={700} tt="uppercase" c="dimmed" mb={6}>
                            Compliance Audit — Masked Columns ({activeRun.copyMaskAudit.maskedColumns.length})
                          </Text>
                          <Group gap={6}>
                            {activeRun.copyMaskAudit.maskedColumns.map((mc) => (
                              <Badge key={mc} size="xs" color="teal" variant="outline">
                                {mc}
                              </Badge>
                            ))}
                          </Group>
                        </div>
                      )}

                      {activeRun.exportedFiles.length > 0 && (
                        <div>
                          <Text size="xs" fw={700} tt="uppercase" c="dimmed" mb={6}>
                            Exported Masked Artifacts ({activeRun.exportedFiles.length})
                          </Text>
                          <Group gap="xs" wrap="wrap">
                            {activeRun.exportedFiles.map((path) => {
                              const canInspect = !path.toLowerCase().endsWith('.parquet');
                              return (
                                <Paper key={path} withBorder px="xs" py={4} radius="sm">
                                  <Group gap={6} wrap="nowrap">
                                    <Text size="xs" ff="monospace">
                                      {path}
                                    </Text>
                                    {canInspect && (
                                      <Button
                                        size="compact-xs"
                                        variant="subtle"
                                        leftSection={<Eye size={11} />}
                                        loading={inspectLoading === path}
                                        onClick={() => handleInspectRunFile(activeRun.runId, path)}
                                      >
                                        Inspect
                                      </Button>
                                    )}
                                    <Button
                                      component="a"
                                      href={`/api/runs/${encodeURIComponent(activeRun.runId)}/files/${path}`}
                                      size="compact-xs"
                                      variant="light"
                                      leftSection={<Download size={11} />}
                                    >
                                      Download
                                    </Button>
                                  </Group>
                                </Paper>
                              );
                            })}
                          </Group>
                        </div>
                      )}
                    </Stack>
                  )}
                </Stack>
              </Paper>
            )}

            <Divider />

            {/* Ready-to-Copy CLI Command for Nightly CI/CD Refresh */}
            <Paper withBorder p="sm" radius="md">
              <Group justify="space-between" mb={6}>
                <Text size="xs" fw={700} tt="uppercase" c="dimmed">
                  CI/CD &amp; Scheduled Refresh CLI Command
                </Text>
                <CopyButton value={cliSnippet}>
                  {({ copied, copy }) => (
                    <Button
                      size="compact-xs"
                      variant="subtle"
                      color={copied ? 'teal' : 'gray'}
                      leftSection={copied ? <Check size={12} /> : <Copy size={12} />}
                      onClick={copy}
                    >
                      {copied ? 'Copied' : 'Copy Command'}
                    </Button>
                  )}
                </CopyButton>
              </Group>
              <Code block>{cliSnippet}</Code>
            </Paper>

            <Group justify="flex-start">
              <Button variant="default" size="xs" onClick={() => setStep(2)}>
                Back to Preview
              </Button>
            </Group>
          </Stack>
        )}
      </Card>

      {/* Inline Artifact Inspect Modal */}
      <Modal
        opened={inspectArtifact != null}
        onClose={() => setInspectArtifact(null)}
        size="xl"
        title={
          inspectArtifact ? (
            <Group gap="xs">
              <Text fw={700} ff="monospace" size="sm">
                {inspectArtifact.path}
              </Text>
              {inspectArtifact.truncated && (
                <Badge size="xs" color="gray" variant="light">
                  First 250 lines
                </Badge>
              )}
            </Group>
          ) : null
        }
      >
        {inspectArtifact && (
          <Stack gap="sm">
            <Group justify="flex-end">
              <CopyButton value={inspectArtifact.content}>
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
              <Code block>{inspectArtifact.content}</Code>
            </ScrollArea.Autosize>
          </Stack>
        )}
      </Modal>
    </Stack>
  );
}
