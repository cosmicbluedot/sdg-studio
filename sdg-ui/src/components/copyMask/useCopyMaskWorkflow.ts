import { notifications } from '@mantine/notifications';
import { useEffect, useMemo, useRef, useState } from 'react';
import { api } from '../../api';
import { useRunStream } from '../../hooks/useRunStream';
import {
  type CopyMaskDryRunPreview,
  type CopyMaskResumeFields,
  type DataSourceConfig,
  type ExportFormat,
  type FpeColumnConfig,
  formatTableId,
  type MaskingConfig,
  type MaskStrategy,
  type ProjectConfig,
  type RunStatusResponse,
  resolveProjectScope,
  type TableDef,
} from '../../types';
import type { AutoMaskFindingTarget } from './CopyMaskPiiMatrix';
import { buildCopyMaskCliSnippet, loadSessionCreds, type SessionCreds, saveSessionCreds } from './copyMaskConstants';
import { DEFAULT_COPY_MASK_RESUME_OPTIONS } from './copyMaskPayloadHelper';
import {
  buildAutoMaskPatch,
  buildClearTableMasksPatch,
  buildColumnFpePatch,
  buildColumnMaskPatch,
  buildDefaultMaskingConfig,
  buildDryRunPreviewRequest,
  buildRollbackRequest,
  buildStartMigrationRequest,
  countScopedPiiColumns,
  type FetchedArtifactPreview,
  fetchRunArtifactPreview,
  filterScopedPiiTables,
  formatMigrationTerminalNotice,
  mergeDetectedPiiMasks,
  resolveMigrationScope,
  validateMigrationLaunch,
} from './copyMaskPolicyBuilders';
import { useCopyMaskPolicyReport } from './useCopyMaskPolicyReport';

export type CopyMaskTab = 'scope' | 'policy';

export interface UseCopyMaskWorkflowParams {
  workspace: string;
  dataSources: DataSourceConfig[];
  tables: TableDef[];
  config: ProjectConfig;
  initialTab?: CopyMaskTab;
  canRun?: boolean;
  onConfigChange: (updated: ProjectConfig) => void;
  onSaveConfig: (updated: ProjectConfig) => Promise<void>;
  onRunCreated?: () => void;
}

export function useCopyMaskWorkflow({
  workspace,
  dataSources,
  tables,
  config,
  initialTab = 'scope',
  canRun = true,
  onConfigChange,
  onSaveConfig,
  onRunCreated,
}: UseCopyMaskWorkflowParams) {
  const effectiveSources: DataSourceConfig[] =
    dataSources.length > 0
      ? dataSources
      : [{ id: 'default', name: 'Primary Database', dialect: config.dialect, ddlFiles: [] }];

  const [activeTab, setActiveTab] = useState<CopyMaskTab>(initialTab);
  const [dryRunOpen, setDryRunOpen] = useState(false);
  const [creds, setCreds] = useState<SessionCreds>(() => loadSessionCreds(workspace, effectiveSources));
  const [formats, setFormats] = useState<ExportFormat[]>(['JDBC', 'SQL']);
  const [pluginFormats, setPluginFormats] = useState<string[]>([]);
  const [maskSecret, setMaskSecret] = useState('');
  const [allowProdOverride, setAllowProdOverride] = useState(false);
  const [allowSameDatabase, setAllowSameDatabase] = useState(false);
  const [bulkLoadMode, setBulkLoadMode] = useState<'AUTO' | 'NATIVE_ONLY' | 'JDBC_BATCH'>('AUTO');
  const [allowLocalInfile, setAllowLocalInfile] = useState(false);
  const [generateBulkScripts, setGenerateBulkScripts] = useState(false);
  const [resumeOptions, setResumeOptions] = useState<CopyMaskResumeFields>(DEFAULT_COPY_MASK_RESUME_OPTIONS);

  const [testingSource, setTestingSource] = useState(false);
  const [testingTarget, setTestingTarget] = useState(false);
  const [sourceTestMsg, setSourceTestMsg] = useState<{ ok: boolean; msg: string } | null>(null);
  const [targetTestMsg, setTargetTestMsg] = useState<{ ok: boolean; msg: string } | null>(null);

  const [piiTableSearch, setPiiTableSearch] = useState('');
  const [piiTableFilter, setPiiTableFilter] = useState<'selected' | 'all' | 'pii' | 'blockers'>('selected');
  const [activePiiTable, setActivePiiTable] = useState<string | null>(null);
  const [scanningPii, setScanningPii] = useState(false);
  const [saving, setSaving] = useState(false);

  const [previewLoading, setPreviewLoading] = useState(false);
  const [previewData, setPreviewData] = useState<CopyMaskDryRunPreview | null>(null);
  const [provisionOpen, setProvisionOpen] = useState(false);

  const [launching, setLaunching] = useState(false);
  const [activeRun, setActiveRun] = useState<RunStatusResponse | null>(null);
  const [rollingBack, setRollingBack] = useState(false);
  const [inspectArtifact, setInspectArtifact] = useState<FetchedArtifactPreview | null>(null);
  const [inspectLoading, setInspectLoading] = useState<string | null>(null);

  const { subscribe } = useRunStream(workspace);

  const masking: MaskingConfig = config.masking ?? buildDefaultMaskingConfig(config.chunkCommitSize);
  const maskingExemptions = (masking as MaskingConfig & { exemptions?: Record<string, Record<string, string>> })
    .exemptions;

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
    setActiveTab(initialTab);
    setDryRunOpen(false);
    setResumeOptions(DEFAULT_COPY_MASK_RESUME_OPTIONS);
  }, [workspace, initialTab]);

  const scopedTablesForSource = useMemo(() => {
    if (dataSources.length <= 1) return tables;
    return tables.filter((t) => !t.id.dataSource || t.id.dataSource === creds.sourceDsId);
  }, [tables, dataSources.length, creds.sourceDsId]);

  const migrationScopeResolved = useMemo(
    () => resolveMigrationScope(scopedTablesForSource, effectiveIncludedTables, masking.fkMode),
    [scopedTablesForSource, effectiveIncludedTables, masking.fkMode]
  );

  const totalConfiguredPiiCols = useMemo(
    () => countScopedPiiColumns(masking.tables, migrationScopeResolved),
    [masking.tables, migrationScopeResolved]
  );

  const { policyReport, policyReportLoading } = useCopyMaskPolicyReport({
    workspace,
    enabled: canRun,
    includedTables: effectiveIncludedTables,
    masksByTable: masking.tables,
    exemptions: maskingExemptions,
  });

  const blockerTableKeys = useMemo(() => {
    const set = new Set<string>();
    for (const f of policyReport?.findings ?? []) {
      if (f.status === 'UNMASKED_BLOCKER' || f.fkCoherenceDrift) {
        set.add(f.table.toUpperCase());
      }
    }
    return set;
  }, [policyReport]);

  const filteredPiiTables = useMemo(
    () =>
      filterScopedPiiTables(
        scopedTablesForSource,
        piiTableSearch,
        piiTableFilter,
        masking.tables,
        migrationScopeResolved,
        blockerTableKeys
      ),
    [scopedTablesForSource, piiTableSearch, piiTableFilter, masking.tables, migrationScopeResolved, blockerTableKeys]
  );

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

  function selectPiiTableFromMatrix(tableFq: string) {
    if (piiTableSearch.trim() && !tableFq.toLowerCase().includes(piiTableSearch.trim().toLowerCase())) {
      setPiiTableSearch('');
    }
    if (piiTableFilter === 'pii' && Object.keys(masking.tables?.[tableFq] ?? {}).length === 0) {
      setPiiTableFilter(migrationScopeResolved.ids.has(tableFq) ? 'selected' : 'all');
    } else if (piiTableFilter === 'blockers' && !blockerTableKeys.has(tableFq.toUpperCase())) {
      setPiiTableFilter(migrationScopeResolved.ids.has(tableFq) ? 'selected' : 'all');
    } else if (piiTableFilter === 'selected' && !migrationScopeResolved.ids.has(tableFq)) {
      setPiiTableFilter('all');
    }
    setActivePiiTable(tableFq);
  }

  function handleAutoMaskUnmasked(targets: AutoMaskFindingTarget[]) {
    if (targets.length === 0) return;
    const { tables: nextTables, addedCount } = buildAutoMaskPatch(masking.tables, targets);
    if (addedCount === 0) return;
    updateMasking({ tables: nextTables });
    notifications.show({
      title: 'Unmasked PII Columns Masked',
      message: `Applied detected masking strategies to ${addedCount} unmasked PII column${addedCount === 1 ? '' : 's'}. Review and click Save Policy.`,
      color: 'teal',
    });
  }

  function invalidateTransientRunState() {
    setPreviewData(null);
    if (activeRun?.status === 'COMPLETED' || activeRun?.status === 'FAILED' || activeRun?.status === 'CANCELLED') {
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
    updateMasking(buildColumnMaskPatch(masking, tableFq, colName, strategy));
  }

  function setColumnFpe(tableFq: string, colName: string, cfg: FpeColumnConfig | null) {
    updateMasking(buildColumnFpePatch(masking, tableFq, colName, cfg));
  }

  function clearTableMasks(tableFq: string) {
    updateMasking(buildClearTableMasksPatch(masking, tableFq));
  }

  async function handleInspectRunFile(runId: string, relPath: string) {
    setInspectLoading(relPath);
    try {
      setInspectArtifact(await fetchRunArtifactPreview(runId, relPath));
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
      const {
        tables: nextTables,
        scopedCount,
        addedCount,
      } = mergeDetectedPiiMasks(masking.tables, detected, migrationScopeResolved);
      updateMasking({ tables: nextTables });
      notifications.show({
        title: 'PII Auto-Scan Complete',
        message: `Detected ${scopedCount} PII column(s) in scope (${addedCount} newly added). Review and click Save Policy.`,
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
      const payload = buildDryRunPreviewRequest({
        effectiveSources,
        multiDataSource: dataSources.length > 1,
        creds,
        formats,
        masking,
        config,
        maskSecret,
        effectiveIncludedTables,
      });
      const res = await api.previewCopyAndMask(workspace, payload);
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
    const validationErr = validateMigrationLaunch(creds, formats, policyReport, pluginFormats);
    if (validationErr) {
      notifications.show({ ...validationErr, color: 'orange' });
      return;
    }
    setLaunching(true);
    try {
      const payload = buildStartMigrationRequest({
        effectiveSources,
        multiDataSource: dataSources.length > 1,
        creds,
        formats,
        pluginFormats,
        masking,
        config,
        maskSecret,
        effectiveIncludedTables,
        allowProdOverride,
        allowSameDatabase,
        bulkLoadMode,
        allowLocalInfile,
        generateBulkScripts,
        resumeOptions,
      });
      const started = await api.startCopyAndMask(workspace, payload);
      setActiveRun(started);
      onRunCreated?.();

      subscribe(started.runId, {
        onUpdate: (update) => setActiveRun(update),
        onTerminal: (update) => {
          onRunCreated?.();
          const notice = formatMigrationTerminalNotice(update);
          if (notice) notifications.show(notice);
        },
      });
    } catch (e) {
      notifications.show({ title: 'Migration Launch Failed', message: String(e), color: 'red' });
    } finally {
      setLaunching(false);
    }
  }

  async function handleCancelMigration() {
    if (!activeRun) return;
    try {
      setActiveRun(await api.cancelRun(activeRun.runId));
      notifications.show({ title: 'Cancellation requested', message: `Stopping ${activeRun.runId}.`, color: 'orange' });
    } catch (e) {
      notifications.show({ title: 'Cancel failed', message: String(e), color: 'red' });
    }
  }

  async function handleRollbackMigration() {
    if (!activeRun) return;
    setRollingBack(true);
    try {
      const res = await api.rollbackRun(activeRun.runId, buildRollbackRequest(creds, dataSources.length > 1));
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
    sourceDialect: effectiveSources.find((d) => d.id === creds.sourceDsId)?.dialect ?? config.dialect,
  });

  return {
    effectiveSources,
    activeTab,
    setActiveTab,
    dryRunOpen,
    setDryRunOpen,
    blockerTableKeys,
    creds,
    formats,
    setFormats,
    pluginFormats,
    setPluginFormats,
    maskSecret,
    setMaskSecret,
    allowProdOverride,
    setAllowProdOverride,
    allowSameDatabase,
    setAllowSameDatabase,
    bulkLoadMode,
    setBulkLoadMode,
    allowLocalInfile,
    setAllowLocalInfile,
    generateBulkScripts,
    setGenerateBulkScripts,
    resumeOptions,
    setResumeOptions,
    testingSource,
    testingTarget,
    sourceTestMsg,
    targetTestMsg,
    piiTableSearch,
    setPiiTableSearch,
    piiTableFilter,
    setPiiTableFilter,
    activePiiTable,
    setActivePiiTable,
    scanningPii,
    saving,
    previewLoading,
    previewData,
    provisionOpen,
    setProvisionOpen,
    launching,
    activeRun,
    setActiveRun,
    rollingBack,
    inspectArtifact,
    setInspectArtifact,
    inspectLoading,
    masking,
    projectScope,
    tableScopeChoice,
    setTableScopeChoice,
    effectiveIncludedTables,
    unlimitedRows,
    scopedTablesForSource,
    migrationScopeResolved,
    totalConfiguredPiiCols,
    filteredPiiTables,
    selectedTableDef,
    policyReport,
    policyReportLoading,
    cliSnippet,
    updateCreds,
    updateMasking,
    setColumnMask,
    setColumnFpe,
    clearTableMasks,
    selectPiiTableFromMatrix,
    handleAutoMaskUnmasked,
    handleInspectRunFile,
    handleAutoDetectPii,
    handleTestConnection,
    handleSavePolicy,
    handleDryRunPreview,
    handleStartMigration,
    handleCancelMigration,
    handleRollbackMigration,
  };
}
