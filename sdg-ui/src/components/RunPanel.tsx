import { Grid, Stack } from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { useQueryClient } from '@tanstack/react-query';
import { Play } from 'lucide-react';
import { lazy, Suspense, useEffect, useMemo, useRef, useState } from 'react';
import { api } from '../api';
import { useProjectRunsQuery } from '../hooks/useProjectQueries';
import { useRunStream } from '../hooks/useRunStream';
import { queryKeys } from '../queryClient';
import {
  type ChaosConfig,
  type DataSourceConfig,
  type ExportFormat,
  type JdbcTargetSpec,
  type ProjectConfig,
  type RunStatusResponse,
  resolveProjectScope,
  type TableDef,
  type ValidationIssue,
  type ValidationQuickFix,
} from '../types';
import { fetchRunArtifactPreview } from './copyMask/copyMaskPolicyBuilders';
import type { LivePreviewLaunchContext } from './preview/LivePreviewDrawer';
import { DEFAULT_CHAOS_CONFIG } from './runs/ChaosControlsBand';
import { type ArtifactPreviewFile, ArtifactPreviewModal } from './runs/RunArtifactsAndModals';
import { RunDetailInspectorCard } from './runs/RunDetailInspectorCard';
import { RunHistoryList } from './runs/RunHistoryList';
import { DEFAULT_RUN_EXECUTION_OPTIONS, type RunExecutionOptions, RunLauncherCard } from './runs/RunLauncherCard';
import { RunPanelConfirmModals } from './runs/RunPanelConfirmModals';
import {
  applyCredentialsAcrossTargets,
  loadInitialRunTargets as buildInitialTargets,
  persistRunTargetsWithoutPasswords as persistTargetsWithoutPasswords,
} from './runs/runTargetStorage';
import { StudioPageHeader } from './ui';

const SqlWorkbenchDrawer = lazy(() =>
  import('./runs/SqlWorkbenchDrawer').then((m) => ({ default: m.SqlWorkbenchDrawer }))
);

interface RunPanelProps {
  workspace: string;
  defaultSeed: number;
  dataSources: DataSourceConfig[];
  tables: TableDef[];
  projectTables?: string[];
  draftConfig?: ProjectConfig | null;
  onUpdateDraftConfig?: (next: ProjectConfig) => void;
  canRun?: boolean;
  canEdit?: boolean;
  currentUserId?: string | null;
  currentUserEmail?: string | null;
  hasUnsavedChanges?: boolean;
  onSaveDraft?: () => Promise<void>;
  validationIssues?: ValidationIssue[];
  onApplyFix?: (fix: ValidationQuickFix) => Promise<void>;
  onRunCountChange?: (count: number) => void;
  onPreviewContextChange?: (ctx: LivePreviewLaunchContext | null) => void;
  onOpenColumnInspector?: (table: string, column: string) => void;
}

export function RunPanel({
  workspace,
  defaultSeed,
  dataSources,
  tables,
  projectTables,
  draftConfig = null,
  onUpdateDraftConfig,
  canRun = true,
  canEdit = false,
  currentUserId = null,
  currentUserEmail = null,
  hasUnsavedChanges = false,
  onSaveDraft,
  validationIssues = [],
  onApplyFix,
  onRunCountChange,
  onPreviewContextChange,
  onOpenColumnInspector,
}: RunPanelProps) {
  const queryClient = useQueryClient();
  const runsQuery = useProjectRunsQuery(workspace);
  const runs = useMemo(() => runsQuery.data ?? [], [runsQuery.data]);

  const hasBlockingErrors = validationIssues.some((i) => i.severity === 'ERROR');
  const projectScope = useMemo(() => resolveProjectScope(tables, projectTables), [tables, projectTables]);
  const [formats, setFormats] = useState<ExportFormat[]>(['SQL']);
  const [pluginFormats, setPluginFormats] = useState<string[]>([]);
  const [generateBulkScripts, setGenerateBulkScripts] = useState(false);
  const [seedOverride, setSeedOverride] = useState<number | undefined>(defaultSeed);
  const [scopeMode, setScopeMode] = useState<'project' | 'all' | 'subset'>(() =>
    (projectTables?.length ?? 0) > 0 ? 'project' : 'all'
  );
  const [subsetTables, setSubsetTables] = useState<string[]>([]);
  const [includeChildTables, setIncludeChildTables] = useState(false);
  const [executionOptions, setExecutionOptions] = useState<RunExecutionOptions>(DEFAULT_RUN_EXECUTION_OPTIONS);
  const [chaosConfig, setChaosConfig] = useState<ChaosConfig>(DEFAULT_CHAOS_CONFIG);

  const prevWorkspaceRef = useRef(workspace);
  useEffect(() => {
    prevWorkspaceRef.current = workspace;
    setScopeMode(projectScope.hasScope ? 'project' : 'all');
  }, [workspace, projectScope.hasScope]);

  const effectiveSubsetTables = useMemo(
    () =>
      scopeMode === 'project' && projectScope.hasScope
        ? Array.from(projectScope.coreIds)
        : scopeMode === 'subset' && subsetTables.length > 0
          ? subsetTables
          : undefined,
    [scopeMode, projectScope.hasScope, projectScope.coreIds, subsetTables]
  );
  const [targets, setTargets] = useState<Record<string, JdbcTargetSpec>>(() =>
    buildInitialTargets(workspace, dataSources)
  );
  const [testResults, setTestResults] = useState<Record<string, { ok: boolean; msg: string }>>({});
  const [testingDs, setTestingDs] = useState<string | null>(null);

  const [selectedRunId, setSelectedRunId] = useState<string | null>(null);
  const [streamingRunId, setStreamingRunId] = useState<string | null>(null);
  const [launching, setLaunching] = useState(false);
  const [rollingBack, setRollingBack] = useState(false);
  const [confirmCleanOpen, setConfirmCleanOpen] = useState(false);
  const [pendingRollbackRun, setPendingRollbackRun] = useState<RunStatusResponse | null>(null);
  const { subscribe, throughputHistoryRef, getThroughputSamples } = useRunStream(workspace);

  // In-browser artifact preview modal & SQL Workbench
  const [previewFile, setPreviewFile] = useState<ArtifactPreviewFile | null>(null);
  const [previewLoadingPath, setPreviewLoadingPath] = useState<string | null>(null);
  const [workbenchTarget, setWorkbenchTarget] = useState<{ runId: string; filePath: string } | null>(null);
  const effectiveSources: DataSourceConfig[] =
    dataSources.length > 0
      ? dataSources
      : [{ id: 'default', name: 'Target Database', dialect: 'GENERIC', ddlFiles: [] }];

  const dataSourcesKey = dataSources.map((d) => `${d.id}:${d.jdbcUrl ?? ''}`).join('|');
  const dataSourcesRef = useRef(dataSources);
  dataSourcesRef.current = dataSources;

  // Strictly reset per-project launch settings whenever active project or data sources change
  useEffect(() => {
    if (dataSourcesKey.length >= 0) {
      setSeedOverride(defaultSeed);
      setTargets(buildInitialTargets(workspace, dataSourcesRef.current));
      setTestResults({});
      setSelectedRunId(null);
      setStreamingRunId(null);
    }
  }, [workspace, defaultSeed, dataSourcesKey]);

  // Keep selectedRunId and optional external run-count callback in sync with React Query cache
  useEffect(() => {
    onRunCountChange?.(runs.length);
    if (runs.length > 0) {
      setSelectedRunId((prev) => (prev && runs.some((r) => r.runId === prev) ? prev : runs[0].runId));
    } else {
      setSelectedRunId(null);
    }
  }, [runs, onRunCountChange]);

  // Sync the Runs card's active seed & table slice to the single top-bar Live Preview button
  const onPreviewContextChangeRef = useRef(onPreviewContextChange);
  onPreviewContextChangeRef.current = onPreviewContextChange;
  const lastPreviewSigRef = useRef<string | null>(null);

  useEffect(() => {
    const cb = onPreviewContextChangeRef.current;
    if (!cb) return;
    const isCustomSlice = scopeMode === 'subset' && subsetTables.length > 0;
    const scopeLabel = isCustomSlice
      ? `Custom Slice (${subsetTables.length} table${subsetTables.length === 1 ? '' : 's'})`
      : scopeMode === 'project' && projectScope.hasScope
        ? `Project Scope (${projectScope.corePlusFkIds.size} tables)`
        : undefined;
    const nextCtx: LivePreviewLaunchContext = {
      subsetTables: effectiveSubsetTables,
      includeChildTables: isCustomSlice ? includeChildTables : false,
      seed: seedOverride,
      scopeLabel,
    };
    const sig = JSON.stringify(nextCtx);
    if (lastPreviewSigRef.current === sig) return;
    lastPreviewSigRef.current = sig;
    cb(nextCtx);
  }, [
    scopeMode,
    subsetTables,
    includeChildTables,
    seedOverride,
    effectiveSubsetTables,
    projectScope.hasScope,
    projectScope.corePlusFkIds.size,
  ]);

  useEffect(() => {
    return () => {
      lastPreviewSigRef.current = null;
      onPreviewContextChangeRef.current?.(null);
    };
  }, []);

  function updateTarget(dsId: string, patch: Partial<JdbcTargetSpec>) {
    setTargets((prev) => {
      const next = {
        ...prev,
        [dsId]: {
          ...(prev[dsId] ?? {
            jdbcUrl: '',
            username: '',
            password: '',
            loadMode: 'APPEND' as const,
            allowProdOverride: false,
          }),
          ...patch,
        },
      };
      persistTargetsWithoutPasswords(workspace, next);
      return next;
    });
  }

  function applyFirstCredentialsToAll() {
    if (effectiveSources.length < 2) return;
    setTargets((prev) => {
      const next = applyCredentialsAcrossTargets(prev, effectiveSources);
      persistTargetsWithoutPasswords(workspace, next);
      return next;
    });
    notifications.show({
      title: 'Credentials applied',
      message: `Copied credentials from ${effectiveSources[0].name} to all databases.`,
      color: 'indigo',
    });
  }

  function applyRunUpdate(updated: RunStatusResponse, invalidate = false) {
    queryClient.setQueryData<RunStatusResponse[]>(queryKeys.projectRuns(workspace), (prev = []) =>
      prev.map((r) => (r.runId === updated.runId ? updated : r))
    );
    if (invalidate) void queryClient.invalidateQueries({ queryKey: queryKeys.projectRuns(workspace) });
  }

  async function handleInspectArtifact(runId: string, path: string) {
    setPreviewLoadingPath(path);
    try {
      if (path.toLowerCase().endsWith('.parquet')) {
        const parquetPreview = await api.previewParquetArtifact(runId, path, 100);
        setPreviewFile({
          path,
          content: '',
          truncated: parquetPreview.totalRows > parquetPreview.rows.length,
          parquetPreview,
        });
      } else {
        setPreviewFile(await fetchRunArtifactPreview(runId, path));
      }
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
        : (res.error ?? 'Connection failed');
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

  function handleRequestStartRun() {
    const cleanTargets = formats.includes('JDBC')
      ? effectiveSources.filter((ds) => targets[ds.id]?.loadMode === 'CLEAN_AND_LOAD')
      : [];
    if (cleanTargets.length > 0) {
      setConfirmCleanOpen(true);
      return;
    }
    void handleStartRun();
  }

  async function handleStartRun() {
    if (formats.length === 0 && pluginFormats.length === 0) {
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
        pluginFormats: pluginFormats.length > 0 ? pluginFormats : undefined,
        seedOverride,
        jdbcUrl: needsJdbc && singleTarget ? singleTarget.jdbcUrl : undefined,
        username: needsJdbc && singleTarget ? singleTarget.username : undefined,
        password: needsJdbc && singleTarget ? singleTarget.password : undefined,
        loadMode: needsJdbc && singleTarget ? singleTarget.loadMode : undefined,
        allowProdOverride: needsJdbc && singleTarget ? singleTarget.allowProdOverride : undefined,
        bulkLoadMode: needsJdbc && singleTarget ? (singleTarget.bulkLoadMode ?? 'AUTO') : undefined,
        allowLocalInfile: needsJdbc && singleTarget ? Boolean(singleTarget.allowLocalInfile) : undefined,
        provisionMissingTables: needsJdbc && singleTarget ? Boolean(singleTarget.provisionMissingTables) : undefined,
        generateBulkScripts: formats.includes('CSV') && generateBulkScripts ? true : undefined,
        jdbcTargets: needsJdbc ? targets : undefined,
        subsetTables: effectiveSubsetTables,
        includeChildTables: scopeMode === 'subset' && subsetTables.length > 0 ? includeChildTables : undefined,
        workers: executionOptions.workers > 0 ? executionOptions.workers : undefined,
        parquetCompression:
          executionOptions.parquetCompression !== 'UNCOMPRESSED' ? executionOptions.parquetCompression : undefined,
        parquetLogicalTypes: executionOptions.parquetLogicalTypes ? true : undefined,
        noManifest: executionOptions.noManifest ? true : undefined,
        chaosConfig: chaosConfig.enabled ? chaosConfig : undefined,
      });

      queryClient.setQueryData<RunStatusResponse[]>(queryKeys.projectRuns(workspace), (prev = []) => [
        created,
        ...prev.filter((r) => r.runId !== created.runId),
      ]);
      setSelectedRunId(created.runId);
      setStreamingRunId(created.runId);

      subscribe(created.runId, {
        onUpdate: (update) => applyRunUpdate(update),
        onTerminal: (update) => {
          setStreamingRunId((prev) => (prev === update.runId ? null : prev));
          void queryClient.invalidateQueries({ queryKey: queryKeys.projectRuns(workspace) });
          if (update.status === 'COMPLETED' || update.status === 'FAILED') {
            notifications.show({
              title: update.status === 'COMPLETED' ? 'Generation Complete' : 'Generation Failed',
              message:
                update.status === 'COMPLETED'
                  ? `${(update.qualityReport?.totalRowsGenerated ?? update.rowsEmitted).toLocaleString()} rows generated for ${workspace}`
                  : (update.error ?? 'Unknown error'),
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
      await queryClient.invalidateQueries({ queryKey: queryKeys.projectRuns(workspace) });
    } catch (e) {
      notifications.show({ title: 'Rollback failed', message: String(e), color: 'red' });
    } finally {
      setRollingBack(false);
    }
  }

  async function handleCancelRun(runId: string) {
    try {
      const updated = await api.cancelRun(runId);
      applyRunUpdate(updated, true);
      notifications.show({
        title: 'Cancellation requested',
        message: `Stopping ${runId}.`,
        color: 'orange',
      });
    } catch (e) {
      notifications.show({ title: 'Cancel failed', message: String(e), color: 'red' });
    }
  }

  const selectedRun = runs.find((r) => r.runId === selectedRunId) ?? runs[0] ?? null;
  const selectedRunNumber = selectedRun
    ? runs.length -
      Math.max(
        0,
        runs.findIndex((r) => r.runId === selectedRun.runId)
      )
    : 0;

  const cleanLoadTargetNames = formats.includes('JDBC')
    ? effectiveSources.filter((ds) => targets[ds.id]?.loadMode === 'CLEAN_AND_LOAD').map((ds) => ds.name)
    : [];

  return (
    <Stack gap="md">
      <StudioPageHeader
        title="Generate Data"
        subtitle="Synthesize referentially intact datasets to SQL, CSV, JSON, Parquet, Delta, CDC, or direct JDBC targets."
        workspace={workspace}
        icon={<Play size={16} color="var(--mantine-color-indigo-6)" aria-hidden="true" />}
      />
      <RunLauncherCard
        workspace={workspace}
        tables={tables}
        projectScope={projectScope}
        canRun={canRun}
        canEdit={canEdit}
        hasBlockingErrors={hasBlockingErrors}
        hasUnsavedChanges={hasUnsavedChanges}
        onSaveDraft={onSaveDraft}
        validationIssues={validationIssues}
        onApplyFix={onApplyFix}
        formats={formats}
        onFormatsChange={setFormats}
        pluginFormats={pluginFormats}
        onPluginFormatsChange={setPluginFormats}
        generateBulkScripts={generateBulkScripts}
        onGenerateBulkScriptsChange={setGenerateBulkScripts}
        seedOverride={seedOverride}
        onSeedOverrideChange={setSeedOverride}
        scopeMode={scopeMode}
        onScopeModeChange={setScopeMode}
        subsetTables={subsetTables}
        onSubsetTablesChange={setSubsetTables}
        includeChildTables={includeChildTables}
        onIncludeChildTablesChange={setIncludeChildTables}
        executionOptions={executionOptions}
        onExecutionOptionsChange={(patch) => setExecutionOptions((prev) => ({ ...prev, ...patch }))}
        chaosConfig={chaosConfig}
        onChaosConfigChange={setChaosConfig}
        effectiveSources={effectiveSources}
        targets={targets}
        onUpdateTarget={updateTarget}
        onApplyFirstCredentialsToAll={applyFirstCredentialsToAll}
        testResults={testResults}
        testingDs={testingDs}
        onTestTarget={(ds) => void handleTestTarget(ds)}
        launching={launching}
        onStartRun={handleRequestStartRun}
      />

      {/* Master-Detail Run History & Inspector */}
      <Grid gutter="md" align="flex-start">
        <Grid.Col span={{ base: 12, lg: 5 }}>
          <RunHistoryList
            workspace={workspace}
            runs={runs}
            selectedRunId={selectedRun?.runId ?? null}
            onSelectRun={setSelectedRunId}
          />
        </Grid.Col>
        <Grid.Col span={{ base: 12, lg: 7 }}>
          <RunDetailInspectorCard
            selectedRun={selectedRun}
            runNumber={selectedRunNumber}
            canRun={canRun}
            currentUserId={currentUserId}
            currentUserEmail={currentUserEmail}
            previewLoadingPath={previewLoadingPath}
            rollingBack={rollingBack}
            throughputHistoryRef={selectedRun?.runId === streamingRunId ? throughputHistoryRef : undefined}
            getThroughputSamples={selectedRun?.runId === streamingRunId ? getThroughputSamples : undefined}
            onCancelRun={(runId) => void handleCancelRun(runId)}
            onRunUpdated={(updated) => applyRunUpdate(updated, true)}
            onInspectArtifact={(runId, path) => void handleInspectArtifact(runId, path)}
            onOpenSqlWorkbench={(runId, filePath) => setWorkbenchTarget({ runId, filePath })}
            onRollback={(r) => setPendingRollbackRun(r)}
            onOpenColumnInspector={onOpenColumnInspector}
          />
        </Grid.Col>
      </Grid>
      <ArtifactPreviewModal previewFile={previewFile} onClose={() => setPreviewFile(null)} />

      {workbenchTarget && (
        <Suspense fallback={null}>
          <SqlWorkbenchDrawer
            opened={workbenchTarget != null}
            run={runs.find((r) => r.runId === workbenchTarget.runId) ?? selectedRun}
            initialFilePath={workbenchTarget.filePath}
            tables={tables}
            draftConfig={draftConfig}
            onUpdateDraftConfig={onUpdateDraftConfig}
            canEdit={canEdit}
            onClose={() => setWorkbenchTarget(null)}
          />
        </Suspense>
      )}

      <RunPanelConfirmModals
        confirmCleanOpen={confirmCleanOpen}
        cleanLoadTargetNames={cleanLoadTargetNames}
        launching={launching}
        onCloseClean={() => setConfirmCleanOpen(false)}
        onConfirmClean={async () => {
          setConfirmCleanOpen(false);
          await handleStartRun();
        }}
        pendingRollbackRun={pendingRollbackRun}
        rollingBack={rollingBack}
        onCloseRollback={() => setPendingRollbackRun(null)}
        onConfirmRollback={handleRollback}
      />
    </Stack>
  );
}
