import { useEffect, useMemo, useRef, useState } from 'react';
import { Badge, Button, Card, Group, Stack, Stepper, Table, Text, ThemeIcon, Title } from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { Lock, RotateCcw, Save, ShieldAlert } from 'lucide-react';
import { api } from '../api';
import { useRunStream } from '../hooks/useRunStream';
import {
  formatTableId,
  resolveProjectScope,
  type CopyMaskDryRunPreview,
  type DataSourceConfig,
  type ExportFormat,
  type FpeColumnConfig,
  type MaskingConfig,
  type MaskStrategy,
  type ProjectConfig,
  type RunStatusResponse,
  type TableDef,
} from '../types';
import {
  buildCopyMaskCliSnippet,
  isFpeStrategy,
  loadSessionCreds,
  saveSessionCreds,
  type SessionCreds,
} from './copyMask/copyMaskConstants';
import { CopyMaskStep1Connections } from './copyMask/CopyMaskStep1Connections';
import { CopyMaskStep2PiiPolicy } from './copyMask/CopyMaskStep2PiiPolicy';
import { CopyMaskStep3DryRun } from './copyMask/CopyMaskStep3DryRun';
import { CopyMaskStep4Execution } from './copyMask/CopyMaskStep4Execution';

interface CopyMaskViewProps {
  workspace: string;
  dataSources: DataSourceConfig[];
  tables: TableDef[];
  config: ProjectConfig;
  savedMaskingTables?: Record<string, Record<string, MaskStrategy>>;
  isDirty: boolean;
  canEditPolicy?: boolean;
  canRun?: boolean;
  onConfigChange: (updated: ProjectConfig) => void;
  onSaveConfig: (updated: ProjectConfig) => Promise<void>;
  onRevertConfig: () => void;
  onRunCreated?: () => void;
}

export function CopyMaskView({
  workspace,
  dataSources,
  tables,
  config,
  savedMaskingTables = {},
  isDirty,
  canEditPolicy = true,
  canRun = true,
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
  const [bulkLoadMode, setBulkLoadMode] = useState<'AUTO' | 'NATIVE_ONLY' | 'JDBC_BATCH'>('AUTO');
  const [allowLocalInfile, setAllowLocalInfile] = useState(false);
  const [generateBulkScripts, setGenerateBulkScripts] = useState(false);

  const [testingSource, setTestingSource] = useState(false);
  const [testingTarget, setTestingTarget] = useState(false);
  const [sourceTestMsg, setSourceTestMsg] = useState<{ ok: boolean; msg: string } | null>(null);
  const [targetTestMsg, setTargetTestMsg] = useState<{ ok: boolean; msg: string } | null>(null);

  const [piiTableSearch, setPiiTableSearch] = useState('');
  const [piiTableFilter, setPiiTableFilter] = useState<'selected' | 'all' | 'pii'>('selected');
  const [activePiiTable, setActivePiiTable] = useState<string | null>(null);
  const [scanningPii, setScanningPii] = useState(false);
  const [saving, setSaving] = useState(false);

  const [previewLoading, setPreviewLoading] = useState(false);
  const [previewData, setPreviewData] = useState<CopyMaskDryRunPreview | null>(null);

  const [launching, setLaunching] = useState(false);
  const [activeRun, setActiveRun] = useState<RunStatusResponse | null>(null);
  const [rollingBack, setRollingBack] = useState(false);
  const [inspectArtifact, setInspectArtifact] = useState<{ path: string; content: string; truncated: boolean } | null>(
    null
  );
  const [inspectLoading, setInspectLoading] = useState<string | null>(null);

  const { subscribe } = useRunStream(workspace);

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

  const hasCustomIncludedTables = (config.masking?.includedTables?.length ?? 0) > 0;
  useEffect(() => {
    if (!workspace) return;
    if (hasCustomIncludedTables) setTableScopeChoice('custom');
    else setTableScopeChoice(projectScope.hasScope ? 'project' : 'all');
  }, [workspace, projectScope.hasScope, hasCustomIncludedTables]);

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

  const effectiveSourcesRef = useRef(effectiveSources);
  effectiveSourcesRef.current = effectiveSources;

  useEffect(() => {
    setCreds(loadSessionCreds(workspace, effectiveSourcesRef.current));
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
      if (piiTableFilter === 'selected' && !migrationScopeResolved.ids.has(fq)) return false;
      if (piiTableFilter === 'pii') return Object.keys(masking.tables?.[fq] ?? {}).length > 0;
      return true;
    });
  }, [scopedTablesForSource, piiTableSearch, piiTableFilter, masking.tables, migrationScopeResolved]);

  useEffect(() => {
    if (filteredPiiTables.length > 0) {
      const stillVisible = activePiiTable && filteredPiiTables.some((t) => formatTableId(t.id) === activePiiTable);
      if (!stillVisible) setActivePiiTable(formatTableId(filteredPiiTables[0].id));
    } else if (scopedTablesForSource.length === 0) {
      setActivePiiTable(null);
    }
  }, [filteredPiiTables, scopedTablesForSource.length, activePiiTable]);

  const selectedTableDef = useMemo(
    () => scopedTablesForSource.find((t) => formatTableId(t.id) === activePiiTable) ?? null,
    [scopedTablesForSource, activePiiTable]
  );

  function invalidateTransientRunState() {
    setPreviewData(null);
    if (activeRun?.status === 'COMPLETED' || activeRun?.status === 'FAILED') {
      setActiveRun(null);
    }
  }

  function updateCreds(patch: Partial<SessionCreds>) {
    invalidateTransientRunState();
    setCreds((prev) => {
      const next = { ...prev, ...patch };
      saveSessionCreds(workspace, next);
      return next;
    });
  }

  function updateMasking(patch: Partial<MaskingConfig>) {
    invalidateTransientRunState();
    onConfigChange({
      ...config,
      masking: { ...masking, ...patch },
    });
  }

  function setColumnMask(tableFq: string, colName: string, strategy: MaskStrategy | null) {
    const curTables = { ...(masking.tables ?? {}) };
    const curCols = { ...(curTables[tableFq] ?? {}) };
    if (strategy === null) delete curCols[colName];
    else curCols[colName] = strategy;
    if (Object.keys(curCols).length === 0) delete curTables[tableFq];
    else curTables[tableFq] = curCols;

    let nextFpe = masking.fpeOptions;
    if (!isFpeStrategy(strategy) && nextFpe?.[tableFq]?.[colName]) {
      const clonedFpe = { ...nextFpe };
      const cols = { ...clonedFpe[tableFq] };
      delete cols[colName];
      if (Object.keys(cols).length === 0) delete clonedFpe[tableFq];
      else clonedFpe[tableFq] = cols;
      nextFpe = clonedFpe;
    }
    updateMasking({ tables: curTables, fpeOptions: nextFpe });
  }

  function setColumnFpe(tableFq: string, colName: string, cfg: FpeColumnConfig | null) {
    const cur = { ...(masking.fpeOptions ?? {}) };
    const cols = { ...(cur[tableFq] ?? {}) };
    if (cfg === null) delete cols[colName];
    else cols[colName] = cfg;
    if (Object.keys(cols).length === 0) delete cur[tableFq];
    else cur[tableFq] = cols;
    updateMasking({ fpeOptions: cur });
  }

  function clearTableMasks(tableFq: string) {
    const next = { ...(masking.tables ?? {}) };
    delete next[tableFq];
    const nextFpe = { ...(masking.fpeOptions ?? {}) };
    delete nextFpe[tableFq];
    updateMasking({ tables: next, fpeOptions: nextFpe });
  }

  async function handleInspectRunFile(runId: string, relPath: string) {
    setInspectLoading(relPath);
    try {
      const res = await fetch(`/api/v1/runs/${encodeURIComponent(runId)}/files/${relPath}`);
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
      const msg = res.connected ? `Connected: ${res.productName} ${res.productVersion}` : (res.error ?? 'Failed');
      if (which === 'source') setSourceTestMsg({ ok: res.connected, msg });
      else setTargetTestMsg({ ok: res.connected, msg });
      notifications.show({
        title: res.connected ? `${which === 'source' ? 'Source' : 'Target'} Connected` : 'Connection Failed',
        message: msg,
        color: res.connected ? 'teal' : 'red',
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
      notifications.show({
        title: 'Source JDBC URL required',
        message: 'Configure Source DB in Step 1 first.',
        color: 'orange',
      });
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
        subset: masking.subset ?? undefined,
        fpeOptions: masking.fpeOptions,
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
      notifications.show({
        title: 'Source JDBC URL required',
        message: 'Enter a Source JDBC URL in Step 1.',
        color: 'orange',
      });
      return;
    }
    if (formats.length === 0) {
      notifications.show({
        title: 'Select Output Format',
        message: 'Pick at least one output format.',
        color: 'orange',
      });
      return;
    }
    if (formats.includes('JDBC') && !creds.targetUrl.trim()) {
      notifications.show({
        title: 'Target JDBC URL required',
        message: 'Enter a Target Dev/QA JDBC URL in Step 1.',
        color: 'orange',
      });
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
        subset: masking.subset ?? undefined,
        fpeOptions: masking.fpeOptions,
        bulkLoadMode: formats.includes('JDBC') ? bulkLoadMode : undefined,
        allowLocalInfile: formats.includes('JDBC') ? allowLocalInfile : undefined,
        generateBulkScripts: formats.includes('CSV') && generateBulkScripts ? true : undefined,
      });
      setActiveRun(started);
      onRunCreated?.();

      subscribe(started.runId, {
        onUpdate: (update) => setActiveRun(update),
        onTerminal: (update) => {
          onRunCreated?.();
          if (update.status === 'COMPLETED' || update.status === 'FAILED') {
            notifications.show({
              title: update.status === 'COMPLETED' ? 'Migration Complete' : 'Migration Failed',
              message:
                update.status === 'COMPLETED'
                  ? `Copied ${(update.copyMaskAudit?.totalRowsCopied ?? update.rowsEmitted).toLocaleString()} rows & masked ${(update.copyMaskAudit?.totalValuesMasked ?? 0).toLocaleString()} PII values.`
                  : (update.error ?? 'Unknown error'),
              color: update.status === 'COMPLETED' ? 'teal' : 'red',
            });
          }
        },
      });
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
      onRunCreated?.();
    } catch (e) {
      notifications.show({ title: 'Rollback Failed', message: String(e), color: 'red' });
    } finally {
      setRollingBack(false);
    }
  }

  const cliSnippet = buildCopyMaskCliSnippet({
    workspace,
    multiDataSource: dataSources.length > 1,
    creds,
    formats,
    effectiveIncludedTables,
    masking,
    config,
  });

  return (
    <Stack gap="md">
      <Card withBorder shadow="xs" padding="md">
        <Group justify="space-between" align="flex-start" wrap="nowrap" gap="md">
          <div style={{ flex: 1, minWidth: 0 }}>
            <Group gap="xs" wrap="wrap">
              <ThemeIcon size="md" variant="light" color="indigo">
                <ShieldAlert size={16} />
              </ThemeIcon>
              <Title order={4}>Copy &amp; Mask Migration — {workspace}</Title>
              <Badge size="xs" color="teal" variant="light" leftSection={<Lock size={10} />}>
                HMAC-SHA256 &amp; FPE · Read-Only Source · Zero Saved Passwords
              </Badge>
              {isDirty && (
                <Badge size="xs" color="orange" variant="light">
                  Unsaved policy
                </Badge>
              )}
            </Group>
            <Text size="xs" c="dimmed" mt={4}>
              Copy live data from a Source database to a Target Dev/QA database (or SQL/CSV/Parquet) while
              deterministically masking PII columns — with FK-coherent subsetting or target FK suspension.
            </Text>
          </div>
          {canEditPolicy && (
            <Group gap="xs" wrap="nowrap" style={{ flexShrink: 0 }}>
              <Button
                size="xs"
                variant="default"
                leftSection={<RotateCcw size={13} />}
                disabled={!isDirty}
                onClick={onRevertConfig}
              >
                Revert
              </Button>
              <Button
                size="xs"
                color="indigo"
                leftSection={<Save size={13} />}
                disabled={!isDirty}
                loading={saving}
                onClick={handleSavePolicy}
              >
                Save Policy
              </Button>
            </Group>
          )}
        </Group>
      </Card>

      {!canRun ? (
        <Card withBorder shadow="xs" padding="md">
          <Stack gap="sm">
            <Group justify="space-between" wrap="wrap">
              <div>
                <Text size="sm" fw={700}>
                  Saved PII Masking Policy (Read-Only)
                </Text>
                <Text size="xs" c="dimmed">
                  Executing Copy &amp; Mask migrations requires RUNNER access; editing PII policies requires EDITOR or
                  PROJECT_ADMIN.
                </Text>
              </div>
              <Group gap="xs">
                <Badge size="xs" variant="light" color="indigo">
                  FK Mode: {masking.fkMode ?? 'FK_COHERENT'}
                </Badge>
                <Badge size="xs" variant="light" color="teal">
                  {totalConfiguredPiiCols} Masked Column{totalConfiguredPiiCols === 1 ? '' : 's'}
                </Badge>
              </Group>
            </Group>
            {totalConfiguredPiiCols === 0 ? (
              <Text size="xs" c="dimmed" fs="italic" py="sm">
                No PII masking columns are configured for {workspace} yet.
              </Text>
            ) : (
              <Table fz="xs" withTableBorder striped>
                <Table.Thead>
                  <Table.Tr>
                    <Table.Th>Table</Table.Th>
                    <Table.Th>Column</Table.Th>
                    <Table.Th>Masking Strategy</Table.Th>
                  </Table.Tr>
                </Table.Thead>
                <Table.Tbody>
                  {Object.entries(masking.tables ?? {}).flatMap(([tbl, cols]) =>
                    Object.entries(cols ?? {}).map(([col, strat]) => (
                      <Table.Tr key={`${tbl}.${col}`}>
                        <Table.Td ff="monospace">{tbl}</Table.Td>
                        <Table.Td ff="monospace" fw={600}>
                          {col}
                        </Table.Td>
                        <Table.Td>
                          <Badge size="xs" color="teal" variant="light">
                            {strat}
                          </Badge>
                        </Table.Td>
                      </Table.Tr>
                    ))
                  )}
                </Table.Tbody>
              </Table>
            )}
          </Stack>
        </Card>
      ) : (
        <Card withBorder shadow="xs" padding="md">
          <Stepper
            active={step === 3 && activeRun?.status === 'COMPLETED' ? 4 : step}
            onStepClick={setStep}
            size="sm"
            color="indigo"
            mb="lg"
          >
            <Stepper.Step
              label="1. Connections & Scope"
              description={
                masking.subset?.enabled && masking.subset.anchorTable
                  ? `Subset: ${masking.subset.anchorTable}`
                  : 'Source → Target & FK mode'
              }
            />
            <Stepper.Step
              label="2. Per-Table PII Policy"
              description={`${totalConfiguredPiiCols} column${totalConfiguredPiiCols === 1 ? '' : 's'} masked`}
            />
            <Stepper.Step label="3. Dry-Run Preview" description="Zero-PII leak & pre-flight" />
            <Stepper.Step label="4. Run & Audit" description="Live stream & rollback" />
          </Stepper>

          {step === 0 && (
            <CopyMaskStep1Connections
              workspace={workspace}
              effectiveSources={effectiveSources}
              scopedTablesForSource={scopedTablesForSource}
              config={config}
              masking={masking}
              creds={creds}
              formats={formats}
              maskSecret={maskSecret}
              allowProdOverride={allowProdOverride}
              allowSameDatabase={allowSameDatabase}
              bulkLoadMode={bulkLoadMode}
              allowLocalInfile={allowLocalInfile}
              generateBulkScripts={generateBulkScripts}
              testingSource={testingSource}
              testingTarget={testingTarget}
              sourceTestMsg={sourceTestMsg}
              targetTestMsg={targetTestMsg}
              projectScope={projectScope}
              tableScopeChoice={tableScopeChoice}
              effectiveIncludedTables={effectiveIncludedTables}
              unlimitedRows={unlimitedRows}
              onUpdateCreds={updateCreds}
              onUpdateMasking={updateMasking}
              onFormatsChange={setFormats}
              onMaskSecretChange={setMaskSecret}
              onAllowProdOverrideChange={setAllowProdOverride}
              onAllowSameDatabaseChange={setAllowSameDatabase}
              onBulkLoadModeChange={setBulkLoadMode}
              onAllowLocalInfileChange={setAllowLocalInfile}
              onGenerateBulkScriptsChange={setGenerateBulkScripts}
              onTableScopeChoiceChange={setTableScopeChoice}
              onTestConnection={handleTestConnection}
              onNext={() => setStep(1)}
            />
          )}

          {step === 1 && (
            <CopyMaskStep2PiiPolicy
              workspace={workspace}
              seed={masking.seed ?? config.seed}
              maskSecret={maskSecret}
              scopedTablesForSource={scopedTablesForSource}
              filteredPiiTables={filteredPiiTables}
              selectedTableDef={selectedTableDef}
              activePiiTable={activePiiTable}
              masking={masking}
              piiTableSearch={piiTableSearch}
              piiTableFilter={piiTableFilter}
              scanningPii={scanningPii}
              canEditPolicy={canEditPolicy}
              savedMaskingTables={savedMaskingTables}
              migrationScopeResolved={migrationScopeResolved}
              onSearchChange={setPiiTableSearch}
              onFilterChange={setPiiTableFilter}
              onSelectTable={setActivePiiTable}
              onSetColumnMask={setColumnMask}
              onSetColumnFpe={setColumnFpe}
              onClearTableMasks={clearTableMasks}
              onAutoDetectPii={handleAutoDetectPii}
              onBack={() => setStep(0)}
              onNext={() => setStep(2)}
            />
          )}

          {step === 2 && (
            <CopyMaskStep3DryRun
              sourceUrl={creds.sourceUrl}
              previewLoading={previewLoading}
              previewData={previewData}
              onRunPreview={handleDryRunPreview}
              onBack={() => setStep(1)}
              onNext={() => setStep(3)}
            />
          )}

          {step === 3 && (
            <CopyMaskStep4Execution
              sourceUrl={creds.sourceUrl}
              targetUrl={creds.targetUrl}
              needsTargetJdbc={formats.includes('JDBC')}
              maskedColumnCount={totalConfiguredPiiCols}
              dryRunVerified={previewData ? previewData.zeroPiiLeakVerified : null}
              launching={launching}
              rollingBack={rollingBack}
              canRun={canRun}
              activeRun={activeRun}
              cliSnippet={cliSnippet}
              inspectArtifact={inspectArtifact}
              inspectLoading={inspectLoading}
              onJumpToStep={setStep}
              onStartMigration={handleStartMigration}
              onResetRun={() => setActiveRun(null)}
              onRollback={handleRollbackMigration}
              onInspectFile={handleInspectRunFile}
              onCloseInspect={() => setInspectArtifact(null)}
              onBack={() => setStep(2)}
            />
          )}
        </Card>
      )}
    </Stack>
  );
}
