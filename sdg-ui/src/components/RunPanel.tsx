import { useEffect, useMemo, useRef, useState } from 'react';
import {
  Alert,
  Badge,
  Button,
  Card,
  CopyButton,
  Grid,
  Group,
  Progress,
  Stack,
  Tabs,
  Text,
  ThemeIcon,
  Title,
} from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { useQueryClient } from '@tanstack/react-query';
import { Check, Copy, FileSpreadsheet, Play, ShieldAlert } from 'lucide-react';
import { api } from '../api';
import { useProjectRunsQuery } from '../hooks/useProjectQueries';
import { useRunStream } from '../hooks/useRunStream';
import { queryKeys } from '../queryClient';
import {
  formatRunTitle,
  isCopyMaskRun,
  resolveProjectScope,
  type DataSourceConfig,
  type ExportFormat,
  type GraphPreviewResponse,
  type JdbcTargetSpec,
  type RunStatusResponse,
  type TableDef,
  type ValidationIssue,
  type ValidationQuickFix,
} from '../types';
import {
  ArtifactPreviewModal,
  ConnectedGraphPreviewModal,
  RunDownloadsPanel,
  RunHeaderActionButtons,
  RunRollbackPanel,
  type ArtifactPreviewFile,
} from './runs/RunArtifactsAndModals';
import { RunHistoryList, RunStatusBadge } from './runs/RunHistoryList';
import { RunLauncherCard } from './runs/RunLauncherCard';
import { RunQualityReport } from './runs/RunQualityReport';
import {
  loadInitialRunTargets as buildInitialTargets,
  persistRunTargetsWithoutPasswords as persistTargetsWithoutPasswords,
} from './runs/runTargetStorage';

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
  const queryClient = useQueryClient();
  const runsQuery = useProjectRunsQuery(workspace);
  const runs = useMemo(() => runsQuery.data ?? [], [runsQuery.data]);

  const hasBlockingErrors = validationIssues.some((i) => i.severity === 'ERROR');
  const projectScope = useMemo(() => resolveProjectScope(tables, projectTables), [tables, projectTables]);
  const [formats, setFormats] = useState<ExportFormat[]>(['SQL']);
  const [generateBulkScripts, setGenerateBulkScripts] = useState(false);
  const [seedOverride, setSeedOverride] = useState<number | undefined>(defaultSeed);
  const [scopeMode, setScopeMode] = useState<'project' | 'all' | 'subset'>(() =>
    (projectTables?.length ?? 0) > 0 ? 'project' : 'all'
  );
  const [subsetTables, setSubsetTables] = useState<string[]>([]);
  const [includeChildTables, setIncludeChildTables] = useState(false);

  const prevWorkspaceRef = useRef(workspace);
  useEffect(() => {
    prevWorkspaceRef.current = workspace;
    setScopeMode(projectScope.hasScope ? 'project' : 'all');
  }, [workspace, projectScope.hasScope]);

  const effectiveSubsetTables =
    scopeMode === 'project' && projectScope.hasScope
      ? Array.from(projectScope.coreIds)
      : scopeMode === 'subset' && subsetTables.length > 0
        ? subsetTables
        : undefined;
  const [targets, setTargets] = useState<Record<string, JdbcTargetSpec>>(() =>
    buildInitialTargets(workspace, dataSources)
  );
  const [testResults, setTestResults] = useState<Record<string, { ok: boolean; msg: string }>>({});
  const [testingDs, setTestingDs] = useState<string | null>(null);

  const [selectedRunId, setSelectedRunId] = useState<string | null>(null);
  const [launching, setLaunching] = useState(false);
  const [rollingBack, setRollingBack] = useState(false);
  const { subscribe } = useRunStream(workspace);

  // In-browser artifact file preview modal
  const [previewFile, setPreviewFile] = useState<ArtifactPreviewFile | null>(null);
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
    const first = targets[effectiveSources[0].id];
    if (!first) return;
    setTargets((prev) => {
      const next: Record<string, JdbcTargetSpec> = {};
      for (const ds of effectiveSources) {
        const cur = prev[ds.id] ?? {
          jdbcUrl: ds.jdbcUrl ?? '',
          username: '',
          password: '',
          loadMode: 'APPEND' as const,
          allowProdOverride: false,
        };
        next[ds.id] = { ...cur, username: first.username, password: first.password };
      }
      persistTargetsWithoutPasswords(workspace, next);
      return next;
    });
    notifications.show({
      title: 'Credentials applied',
      message: `Copied credentials from ${effectiveSources[0].name} to all databases.`,
      color: 'indigo',
    });
  }

  async function handleInspectArtifact(runId: string, path: string) {
    setPreviewLoadingPath(path);
    try {
      const res = await fetch(`/api/v1/runs/${encodeURIComponent(runId)}/files/${path}`);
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
        provisionMissingTables: needsJdbc && singleTarget ? Boolean(singleTarget.provisionMissingTables) : undefined,
        generateBulkScripts: formats.includes('CSV') && generateBulkScripts ? true : undefined,
        jdbcTargets: needsJdbc ? targets : undefined,
        subsetTables: effectiveSubsetTables,
        includeChildTables: scopeMode === 'subset' && subsetTables.length > 0 ? includeChildTables : undefined,
      });

      queryClient.setQueryData<RunStatusResponse[]>(queryKeys.projectRuns(workspace), (prev = []) => [
        created,
        ...prev.filter((r) => r.runId !== created.runId),
      ]);
      setSelectedRunId(created.runId);

      subscribe(created.runId, {
        onUpdate: (update) => {
          queryClient.setQueryData<RunStatusResponse[]>(queryKeys.projectRuns(workspace), (prev = []) =>
            prev.map((r) => (r.runId === update.runId ? update : r))
          );
        },
        onTerminal: (update) => {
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

  const selectedRun = runs.find((r) => r.runId === selectedRunId) ?? runs[0] ?? null;

  return (
    <Stack gap="lg">
      {/* Compact Run Launcher */}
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
        effectiveSources={effectiveSources}
        targets={targets}
        onUpdateTarget={updateTarget}
        onApplyFirstCredentialsToAll={applyFirstCredentialsToAll}
        testResults={testResults}
        testingDs={testingDs}
        onTestTarget={(ds) => void handleTestTarget(ds)}
        launching={launching}
        onOpenGraphPreview={handleOpenGraphPreview}
        onStartRun={() => void handleStartRun()}
      />

      {/* Master-Detail Run History & Inspector */}
      <Grid gutter="md">
        <Grid.Col span={{ base: 12, lg: 5 }}>
          <RunHistoryList
            workspace={workspace}
            runs={runs}
            selectedRunId={selectedRun?.runId ?? null}
            onSelectRun={setSelectedRunId}
          />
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
                      <ThemeIcon
                        size="sm"
                        radius="sm"
                        variant="light"
                        color={isCopyMaskRun(selectedRun) ? 'teal' : 'indigo'}
                      >
                        {isCopyMaskRun(selectedRun) ? <ShieldAlert size={13} /> : <Play size={13} />}
                      </ThemeIcon>
                      <Title order={5}>
                        {formatRunTitle(
                          selectedRun,
                          runs.length -
                            Math.max(
                              0,
                              runs.findIndex((r) => r.runId === selectedRun.runId)
                            )
                        )}
                      </Title>
                      <RunStatusBadge status={selectedRun.status} />
                    </Group>
                    <Group gap={6} mt={2} wrap="wrap">
                      <Text size="xs" c="dimmed">
                        Started {new Date(selectedRun.startedAt).toLocaleString()}
                        {selectedRun.status === 'RUNNING' && selectedRun.currentTable
                          ? ` · Running ${selectedRun.currentTable}...`
                          : ''}
                      </Text>
                      <Text size="xs" c="dimmed">
                        ·
                      </Text>
                      <CopyButton value={selectedRun.runId}>
                        {({ copied, copy }) => (
                          <Badge
                            size="xs"
                            variant="outline"
                            color={copied ? 'teal' : 'gray'}
                            style={{
                              cursor: 'pointer',
                              textTransform: 'none',
                              fontFamily: 'var(--mantine-font-family-monospace)',
                            }}
                            rightSection={copied ? <Check size={10} /> : <Copy size={10} />}
                            onClick={copy}
                          >
                            {copied ? 'Copied ID' : selectedRun.runId}
                          </Badge>
                        )}
                      </CopyButton>
                    </Group>
                  </div>

                  <RunHeaderActionButtons run={selectedRun} />
                </Group>

                {(selectedRun.status === 'RUNNING' ||
                  selectedRun.status === 'PENDING' ||
                  selectedRun.status === 'CANCELLING') && (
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
                                queryClient.setQueryData<RunStatusResponse[]>(
                                  queryKeys.projectRuns(workspace),
                                  (prev = []) => prev.map((r) => (r.runId === updated.runId ? updated : r))
                                );
                                void queryClient.invalidateQueries({ queryKey: queryKeys.projectRuns(workspace) });
                                notifications.show({
                                  title: 'Cancellation requested',
                                  message: `Stopping ${selectedRun.runId}.`,
                                  color: 'orange',
                                });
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
                    <Progress
                      value={100}
                      animated
                      striped
                      size="sm"
                      color="indigo"
                      aria-label="Generation run in progress"
                    />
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
                    <RunQualityReport run={selectedRun} />
                  </Tabs.Panel>

                  {/* Tab 2: Downloads */}
                  <Tabs.Panel value="downloads">
                    <RunDownloadsPanel
                      run={selectedRun}
                      previewLoadingPath={previewLoadingPath}
                      onInspectArtifact={(runId, path) => void handleInspectArtifact(runId, path)}
                    />
                  </Tabs.Panel>

                  {/* Tab 3: Multi-DB Rollback */}
                  {selectedRun.hasManifest && (
                    <Tabs.Panel value="rollback">
                      <RunRollbackPanel
                        run={selectedRun}
                        rollingBack={rollingBack}
                        onRollback={(r) => void handleRollback(r)}
                      />
                    </Tabs.Panel>
                  )}
                </Tabs>
              </Stack>
            )}
          </Card>
        </Grid.Col>
      </Grid>

      {/* In-Browser SQL/CSV/JSON Artifact Preview Modal */}
      <ArtifactPreviewModal previewFile={previewFile} onClose={() => setPreviewFile(null)} />

      {/* Multi-Table Connected Graph Preview Modal */}
      <ConnectedGraphPreviewModal
        workspace={workspace}
        opened={graphPreviewOpen}
        onClose={() => setGraphPreviewOpen(false)}
        rowsPerTable={graphPreviewRows}
        onRowsPerTableChange={setGraphPreviewRows}
        loading={graphPreviewLoading}
        data={graphPreviewData}
        onReload={(n) => void loadGraphPreview(n)}
      />
    </Stack>
  );
}
