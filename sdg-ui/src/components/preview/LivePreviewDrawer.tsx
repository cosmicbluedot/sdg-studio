import {
  ActionIcon,
  Alert,
  Badge,
  Button,
  Group,
  Loader,
  NumberInput,
  Paper,
  ScrollArea,
  SegmentedControl,
  Stack,
  Switch,
  Tabs,
  Text,
  Tooltip,
} from '@mantine/core';
import { AlertTriangle, Clock, Dices, Eye, GitBranch, LayoutList, RefreshCw } from 'lucide-react';
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { api } from '../../api';
import type { LivePreviewResult, PreviewViolation, ProjectConfig, TablePreviewData } from '../../types';
import { withStableKeys } from '../../utils/listKeys';
import { nextRandomSeed } from '../../utils/previewTableHelpers';
import { StudioDrawer } from '../ui';
import { PreviewDataTable } from './PreviewDataTable';
import { PreviewViolationBar } from './PreviewViolationBar';

export interface LivePreviewLaunchContext {
  subsetTables?: string[];
  includeChildTables?: boolean;
  seed?: number;
  layout?: 'tabs' | 'flow';
  scopeLabel?: string;
}

export interface LivePreviewDrawerProps {
  opened: boolean;
  workspace: string;
  config: ProjectConfig | null;
  isConfigDirty: boolean;
  focusTable: string | null;
  launchContext?: LivePreviewLaunchContext | null;
  layout?: 'tabs' | 'flow';
  onLayoutChange?: (layout: 'tabs' | 'flow') => void;
  onJumpToRule?: (violation: PreviewViolation) => void;
  onClose: () => void;
}

function normalizeTableMatch(candidate: string, focus: string): boolean {
  const a = candidate.trim().toLowerCase();
  const b = focus.trim().toLowerCase();
  if (a === b) return true;
  const tailA = a.split('::').pop() ?? a;
  const tailB = b.split('::').pop() ?? b;
  return tailA === tailB || tailA.split('.').pop() === tailB.split('.').pop();
}

export function LivePreviewDrawer({
  opened,
  workspace,
  config,
  isConfigDirty,
  focusTable,
  launchContext = null,
  layout: controlledLayout,
  onLayoutChange,
  onJumpToRule,
  onClose,
}: LivePreviewDrawerProps) {
  const hasRunSlice = (launchContext?.subsetTables?.length ?? 0) > 0;
  const [internalLayout, setInternalLayout] = useState<'tabs' | 'flow'>(() => launchContext?.layout ?? 'tabs');
  const layout = controlledLayout ?? internalLayout;
  const handleLayoutChange = useCallback(
    (next: 'tabs' | 'flow') => {
      setInternalLayout(next);
      onLayoutChange?.(next);
    },
    [onLayoutChange]
  );
  const [seed, setSeed] = useState<number>(() => launchContext?.seed ?? config?.seed ?? 42);
  const [rows, setRows] = useState<string>('25');
  const [scopeMode, setScopeMode] = useState<'focus' | 'slice' | 'all'>(() =>
    hasRunSlice ? 'slice' : focusTable ? 'focus' : 'all'
  );
  const [autoRefresh, setAutoRefresh] = useState(true);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [result, setResult] = useState<LivePreviewResult | null>(null);
  const [activeTable, setActiveTable] = useState<string | null>(null);
  const [selectedViolation, setSelectedViolation] = useState<PreviewViolation | null>(null);

  const abortRef = useRef<AbortController | null>(null);
  const configRef = useRef(config);
  configRef.current = config;
  const openedRef = useRef(false);
  const lastConfigSigRef = useRef<string>('');

  const configSignature = useMemo(() => JSON.stringify(config ?? null), [config]);
  const configSigRef = useRef(configSignature);
  configSigRef.current = configSignature;

  useEffect(() => {
    if (!workspace) return;
    setSeed(configRef.current?.seed ?? 42);
    setResult(null);
    setError(null);
    setActiveTable(null);
    setSelectedViolation(null);
  }, [workspace]);

  useEffect(() => {
    if (!opened) return;
    const sliceActive = (launchContext?.subsetTables?.length ?? 0) > 0;
    setScopeMode(sliceActive ? 'slice' : focusTable ? 'focus' : 'all');
    if (launchContext?.layout) handleLayoutChange(launchContext.layout);
    if (launchContext?.seed != null) setSeed(launchContext.seed);
  }, [opened, focusTable, launchContext, handleLayoutChange]);

  const runPreview = useCallback(
    async (overrideSeed?: number) => {
      if (!workspace) return;
      abortRef.current?.abort();
      const ctrl = new AbortController();
      abortRef.current = ctrl;
      setLoading(true);
      setError(null);
      try {
        const useSlice = scopeMode === 'slice' && (launchContext?.subsetTables?.length ?? 0) > 0;
        const effectiveFocus = !useSlice && focusTable && scopeMode === 'focus' ? focusTable : null;
        const res = await api.livePreview(
          workspace,
          {
            draftConfig: configRef.current,
            focusTable: effectiveFocus,
            subsetTables: useSlice ? launchContext?.subsetTables : undefined,
            includeChildTables: useSlice ? Boolean(launchContext?.includeChildTables) : undefined,
            seed: overrideSeed ?? seed,
            rows: Number(rows) || 25,
          },
          ctrl.signal
        );
        setResult(res);
        setSelectedViolation(null);
      } catch (e) {
        if ((e as Error)?.name !== 'AbortError') {
          setError(e instanceof Error ? e.message : String(e));
        }
      } finally {
        if (abortRef.current === ctrl) setLoading(false);
      }
    },
    [workspace, focusTable, launchContext, scopeMode, seed, rows]
  );

  useEffect(() => {
    if (!opened) {
      openedRef.current = false;
      abortRef.current?.abort();
      return;
    }
    openedRef.current = true;
    lastConfigSigRef.current = configSigRef.current;
    void runPreview();
    return () => {
      abortRef.current?.abort();
    };
  }, [opened, runPreview]);

  useEffect(() => {
    if (!opened || !autoRefresh || !openedRef.current) return;
    if (configSignature === lastConfigSigRef.current) return;
    const timer = window.setTimeout(() => {
      lastConfigSigRef.current = configSignature;
      void runPreview();
    }, 550);
    return () => window.clearTimeout(timer);
  }, [opened, autoRefresh, configSignature, runPreview]);

  const topologicalTables = useMemo<TablePreviewData[]>(() => result?.tables ?? [], [result]);

  const orderedTabTables = useMemo<TablePreviewData[]>(() => {
    if (!focusTable || scopeMode !== 'focus') return topologicalTables;
    const pinned: TablePreviewData[] = [];
    const rest: TablePreviewData[] = [];
    for (const tbl of topologicalTables) {
      if (normalizeTableMatch(tbl.table, focusTable)) pinned.push(tbl);
      else rest.push(tbl);
    }
    return [...pinned, ...rest];
  }, [topologicalTables, focusTable, scopeMode]);

  useEffect(() => {
    if (orderedTabTables.length === 0) {
      setActiveTable(null);
      return;
    }
    setActiveTable((prev) =>
      prev && orderedTabTables.some((t) => t.table === prev) ? prev : orderedTabTables[0].table
    );
  }, [orderedTabTables]);

  const focusPreviewTable = useCallback(
    (tableName: string) => {
      const match = orderedTabTables.find((t) => normalizeTableMatch(t.table, tableName));
      if (match) setActiveTable(match.table);
    },
    [orderedTabTables]
  );

  const handleSelectViolation = useCallback(
    (v: PreviewViolation | null) => {
      setSelectedViolation(v);
      if (v) focusPreviewTable(v.table);
    },
    [focusPreviewTable]
  );

  const violationsByTable = useMemo(() => {
    const map = new Map<string, PreviewViolation[]>();
    for (const t of topologicalTables) {
      const list = (result?.violations ?? []).filter((v) => normalizeTableMatch(v.table, t.table));
      if (list.length > 0) map.set(t.table, list);
    }
    return map;
  }, [topologicalTables, result?.violations]);

  const highlightedRowsForTable = useCallback(
    (tableName: string): Set<number> | undefined => {
      if (!selectedViolation) return undefined;
      const set = new Set<number>();
      if (normalizeTableMatch(selectedViolation.table, tableName)) {
        set.add(selectedViolation.rowIndex);
      }
      if (
        selectedViolation.fkParentTable &&
        selectedViolation.fkParentRowIndex != null &&
        normalizeTableMatch(selectedViolation.fkParentTable, tableName)
      ) {
        set.add(selectedViolation.fkParentRowIndex);
      }
      return set.size > 0 ? set : undefined;
    },
    [selectedViolation]
  );

  const currentTable = orderedTabTables.find((t) => t.table === activeTable) ?? orderedTabTables[0] ?? null;

  return (
    <StudioDrawer
      opened={opened}
      onClose={onClose}
      tier="wide"
      fillHeight
      icon={<Eye size={16} color="var(--mantine-color-indigo-6)" aria-hidden="true" />}
      title="Live Data Preview"
      badge={
        <Group gap="xs" wrap="wrap">
          {isConfigDirty && (
            <Badge size="xs" color="orange" variant="light">
              Unsaved draft
            </Badge>
          )}
          {scopeMode === 'slice' && launchContext?.scopeLabel && (
            <Badge size="xs" color="indigo" variant="light">
              {launchContext.scopeLabel}
            </Badge>
          )}
          {result && (
            <Badge size="xs" color="gray" variant="light" leftSection={<Clock size={10} aria-hidden="true" />}>
              {result.durationMs} ms
            </Badge>
          )}
          {(config?.targetProjections?.length ?? 0) > 0 && (
            <Badge size="xs" color="teal" variant="light">
              {config!.targetProjections!.length} projection{config!.targetProjections!.length === 1 ? '' : 's'}
            </Badge>
          )}
        </Group>
      }
    >
      <Stack gap="sm" style={{ flex: 1, minHeight: 0 }}>
        <Group justify="space-between" wrap="wrap" gap="xs">
          <Group gap="xs" wrap="wrap">
            <Group gap={4} wrap="nowrap">
              <NumberInput
                size="xs"
                w={122}
                aria-label="Preview seed"
                leftSection={
                  <Text size="10px" c="dimmed" fw={600}>
                    Seed
                  </Text>
                }
                leftSectionWidth={36}
                value={seed}
                onChange={(v) => {
                  if (typeof v === 'number' && Number.isFinite(v)) setSeed(v);
                }}
              />
              <Tooltip label="Shuffle deterministic seed">
                <ActionIcon
                  size="sm"
                  variant="default"
                  aria-label="Shuffle seed"
                  onClick={() => setSeed((s) => nextRandomSeed(s))}
                >
                  <Dices size={14} aria-hidden="true" />
                </ActionIcon>
              </Tooltip>
            </Group>

            <SegmentedControl
              size="xs"
              aria-label="Rows per table"
              value={rows}
              onChange={setRows}
              data={[
                { value: '10', label: '10 rows' },
                { value: '25', label: '25 rows' },
                { value: '50', label: '50 rows' },
              ]}
            />

            <SegmentedControl
              size="xs"
              aria-label="Preview layout mode"
              value={layout}
              onChange={(v) => handleLayoutChange(v as 'tabs' | 'flow')}
              data={[
                {
                  value: 'tabs',
                  label: (
                    <Group gap={4} wrap="nowrap">
                      <LayoutList size={12} aria-hidden="true" />
                      <span>Tabs</span>
                    </Group>
                  ),
                },
                {
                  value: 'flow',
                  label: (
                    <Group gap={4} wrap="nowrap">
                      <GitBranch size={12} aria-hidden="true" />
                      <span>Parent → Child Flow</span>
                    </Group>
                  ),
                },
              ]}
            />

            {hasRunSlice ? (
              <SegmentedControl
                size="xs"
                aria-label="Preview table scope"
                value={scopeMode === 'slice' ? 'slice' : 'all'}
                onChange={(v) => setScopeMode(v as 'slice' | 'all')}
                data={[
                  { value: 'slice', label: launchContext?.scopeLabel || 'Run Slice' },
                  { value: 'all', label: 'All Project Tables' },
                ]}
              />
            ) : focusTable ? (
              <SegmentedControl
                size="xs"
                aria-label="Preview table scope"
                value={scopeMode === 'focus' ? 'focus' : 'all'}
                onChange={(v) => setScopeMode(v as 'focus' | 'all')}
                data={[
                  { value: 'focus', label: 'Focused Table (+ FK Parents)' },
                  { value: 'all', label: 'All Project Tables' },
                ]}
              />
            ) : null}
          </Group>

          <Group gap="xs" wrap="nowrap">
            <Switch
              size="xs"
              label="Auto-refresh"
              checked={autoRefresh}
              onChange={(e) => setAutoRefresh(e.currentTarget.checked)}
            />
            <Button
              size="xs"
              variant="light"
              color="indigo"
              loading={loading}
              leftSection={<RefreshCw size={13} aria-hidden="true" />}
              onClick={() => void runPreview()}
            >
              Refresh
            </Button>
          </Group>
        </Group>

        <div aria-live="polite" aria-atomic="false">
          {error && (
            <Alert
              color="red"
              variant="light"
              py={6}
              mb="xs"
              role="alert"
              icon={<AlertTriangle size={15} aria-hidden="true" />}
            >
              <Text size="xs">{error}</Text>
            </Alert>
          )}
          {result?.timedOut && (
            <Alert color="orange" variant="light" py={6} mb="xs" icon={<Clock size={15} aria-hidden="true" />}>
              <Text size="xs">Preview hit the bounded in-memory timeout and returned partial rows cleanly.</Text>
            </Alert>
          )}
          {result && result.warnings.length > 0 && (
            <Alert color="yellow" variant="light" py={6} mb="xs" icon={<AlertTriangle size={15} aria-hidden="true" />}>
              <Stack gap={2}>
                {withStableKeys(result.warnings, (w) => w).map(({ item: warn, key }) => (
                  <Text key={key} size="xs">
                    • {warn}
                  </Text>
                ))}
              </Stack>
            </Alert>
          )}
          {result && !error && (
            <PreviewViolationBar
              workspace={workspace}
              seed={result.seed}
              rowsPerTable={Number(rows) || 25}
              layout={layout}
              tableNames={topologicalTables.map((t) => t.table)}
              totalInvariantsChecked={result.totalInvariantsChecked}
              totalInvariantViolations={result.totalInvariantViolations}
              assertions={result.assertions}
              violations={result.violations ?? []}
              selectedViolation={selectedViolation}
              onSelectViolation={handleSelectViolation}
              onFocusTable={focusPreviewTable}
              onJumpToRule={onJumpToRule}
            />
          )}
        </div>

        {loading && !result ? (
          <Group justify="center" py="xl">
            <Loader size="sm" color="indigo" />
            <Text size="xs" c="dimmed">
              Synthesizing bounded in-memory preview rows...
            </Text>
          </Group>
        ) : topologicalTables.length > 0 ? (
          layout === 'flow' ? (
            <ScrollArea.Autosize mah="72vh" offsetScrollbars style={{ flex: 1, minHeight: 0 }}>
              <Stack gap="sm">
                {topologicalTables.map((t, idx) => (
                  <Paper key={t.table} withBorder p="xs" radius="md">
                    <Group justify="space-between" align="center" wrap="wrap" gap="xs" mb="xs">
                      <Group gap="xs" wrap="nowrap">
                        <Badge size="xs" color="indigo" variant="filled">
                          #{idx + 1}
                        </Badge>
                        <Text size="xs" fw={700} ff="monospace">
                          {t.table}
                        </Text>
                        <Badge size="xs" color="gray" variant="light">
                          {t.mode}
                        </Badge>
                      </Group>
                      <Badge size="xs" variant="light" color="teal">
                        {t.rows.length} row{t.rows.length === 1 ? '' : 's'}
                        {t.truncated ? ` of ${t.totalGenerated}` : ''}
                      </Badge>
                    </Group>
                    <PreviewDataTable
                      ariaLabel={`Parent-to-child preview rows for ${t.table}`}
                      columns={t.columns}
                      rows={t.rows}
                      highlights={t.columnHighlights}
                      violations={violationsByTable.get(t.table)}
                      highlightedRows={highlightedRowsForTable(t.table)}
                      onViolationClick={handleSelectViolation}
                      emptyMessage={`No rows generated for ${t.table} (mode: ${t.mode}).`}
                      maxHeight={200}
                      showCopyActions
                    />
                  </Paper>
                ))}
              </Stack>
            </ScrollArea.Autosize>
          ) : currentTable ? (
            <Stack gap="xs">
              <Tabs value={currentTable.table} onChange={setActiveTable}>
                <Tabs.List className="sdg-tabs-strip">
                  {orderedTabTables.map((t) => (
                    <Tabs.Tab key={t.table} value={t.table} fz="xs">
                      <Group gap={6} wrap="nowrap">
                        <Text span ff="monospace" fz="xs" fw={600}>
                          {t.table}
                        </Text>
                        <Badge size="xs" variant="light" color="indigo">
                          {t.rows.length}
                        </Badge>
                      </Group>
                    </Tabs.Tab>
                  ))}
                </Tabs.List>
                {orderedTabTables.map((t) => (
                  <Tabs.Panel key={t.table} value={t.table} pt="xs">
                    {t.table === currentTable.table && (
                      <PreviewDataTable
                        ariaLabel={`Live preview rows for ${t.table}`}
                        columns={t.columns}
                        rows={t.rows}
                        highlights={t.columnHighlights}
                        violations={violationsByTable.get(t.table)}
                        highlightedRows={highlightedRowsForTable(t.table)}
                        onViolationClick={handleSelectViolation}
                        emptyMessage={`No rows generated for ${t.table} (mode: ${t.mode}).`}
                        maxHeight="64vh"
                        showCopyActions
                      />
                    )}
                  </Tabs.Panel>
                ))}
              </Tabs>
            </Stack>
          ) : null
        ) : (
          !loading && (
            <Text size="xs" c="dimmed" ta="center" py="lg">
              No preview tables returned yet. Click Refresh to synthesize sample rows.
            </Text>
          )
        )}
      </Stack>
    </StudioDrawer>
  );
}
