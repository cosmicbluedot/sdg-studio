import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  ActionIcon,
  Alert,
  Badge,
  Button,
  Drawer,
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
import {
  AlertTriangle,
  Clock,
  Dices,
  Eye,
  GitBranch,
  LayoutList,
  PanelBottom,
  PanelRight,
  RefreshCw,
  ShieldCheck,
} from 'lucide-react';
import { api } from '../../api';
import type { LivePreviewResult, ProjectConfig, TablePreviewData } from '../../types';
import { withStableKeys } from '../../utils/listKeys';
import { nextRandomSeed } from '../../utils/previewTableHelpers';
import { PreviewDataTable } from './PreviewDataTable';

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
  onClose,
}: LivePreviewDrawerProps) {
  const hasRunSlice = (launchContext?.subsetTables?.length ?? 0) > 0;
  const [dock, setDock] = useState<'bottom' | 'right'>('bottom');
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
  }, [workspace]);

  useEffect(() => {
    if (!opened) return;
    const sliceActive = (launchContext?.subsetTables?.length ?? 0) > 0;
    setScopeMode(sliceActive ? 'slice' : focusTable ? 'focus' : 'all');
    if (launchContext?.layout) {
      handleLayoutChange(launchContext.layout);
    }
    if (launchContext?.seed != null) {
      setSeed(launchContext.seed);
    }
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
      } catch (e) {
        if ((e as Error)?.name !== 'AbortError') {
          setError(e instanceof Error ? e.message : String(e));
        }
      } finally {
        if (abortRef.current === ctrl) {
          setLoading(false);
        }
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

  const currentTable = orderedTabTables.find((t) => t.table === activeTable) ?? orderedTabTables[0] ?? null;

  return (
    <Drawer
      opened={opened}
      onClose={onClose}
      position={dock}
      size={dock === 'bottom' ? '60%' : 'min(820px, 94vw)'}
      padding="md"
      closeButtonProps={{ 'aria-label': 'Close Live Data Preview' }}
      title={
        <Group gap="xs" wrap="wrap">
          <Eye size={16} color="var(--mantine-color-indigo-6)" aria-hidden="true" />
          <Text fw={700} size="sm">
            Live Data Preview
          </Text>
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
        </Group>
      }
    >
      <Stack gap="sm">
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
            <Tooltip label={dock === 'bottom' ? 'Dock drawer to right side' : 'Dock drawer to bottom'}>
              <ActionIcon
                size="sm"
                variant="default"
                aria-label={dock === 'bottom' ? 'Dock drawer to right' : 'Dock drawer to bottom'}
                onClick={() => setDock((d) => (d === 'bottom' ? 'right' : 'bottom'))}
              >
                {dock === 'bottom' ? (
                  <PanelRight size={14} aria-hidden="true" />
                ) : (
                  <PanelBottom size={14} aria-hidden="true" />
                )}
              </ActionIcon>
            </Tooltip>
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
            <Group gap="xs" wrap="wrap">
              <Badge
                size="xs"
                color={result.totalInvariantViolations === 0 ? 'teal' : 'red'}
                variant="light"
                leftSection={<ShieldCheck size={11} aria-hidden="true" />}
              >
                {result.totalInvariantsChecked} invariant{result.totalInvariantsChecked === 1 ? '' : 's'} ·{' '}
                {result.totalInvariantViolations} violation{result.totalInvariantViolations === 1 ? '' : 's'}
              </Badge>
              {layout === 'flow' && topologicalTables.length > 1 && (
                <Badge size="xs" color="gray" variant="light">
                  Topological Parent → Child insert order ({topologicalTables.length} tables)
                </Badge>
              )}
              {result.assertions.map((a) => (
                <Tooltip key={`${a.table ?? ''}.${a.name}`} label={a.detail || a.name} multiline maw={260}>
                  <Badge size="xs" color={a.passed ? 'teal' : 'red'} variant="outline">
                    {a.passed ? '✓' : '✗'} {a.name}
                  </Badge>
                </Tooltip>
              ))}
            </Group>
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
            <ScrollArea.Autosize mah={dock === 'bottom' ? '40vh' : '72vh'} offsetScrollbars>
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
                <Tabs.List style={{ flexWrap: 'nowrap', overflowX: 'auto' }}>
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
                        emptyMessage={`No rows generated for ${t.table} (mode: ${t.mode}).`}
                        maxHeight={dock === 'bottom' ? '34vh' : '64vh'}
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
    </Drawer>
  );
}
