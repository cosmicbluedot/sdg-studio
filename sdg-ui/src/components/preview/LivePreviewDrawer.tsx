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
  SegmentedControl,
  Stack,
  Switch,
  Tabs,
  Text,
  Tooltip,
} from '@mantine/core';
import { AlertTriangle, Clock, Dices, Eye, PanelBottom, PanelRight, RefreshCw, ShieldCheck } from 'lucide-react';
import { api } from '../../api';
import type { LivePreviewResult, ProjectConfig, TablePreviewData } from '../../types';
import { withStableKeys } from '../../utils/listKeys';
import { nextRandomSeed } from '../../utils/previewTableHelpers';
import { PreviewDataTable } from './PreviewDataTable';

export interface LivePreviewDrawerProps {
  opened: boolean;
  workspace: string;
  config: ProjectConfig | null;
  isConfigDirty: boolean;
  focusTable: string | null;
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
  onClose,
}: LivePreviewDrawerProps) {
  const [dock, setDock] = useState<'bottom' | 'right'>('bottom');
  const [seed, setSeed] = useState<number>(() => config?.seed ?? 42);
  const [rows, setRows] = useState<string>('25');
  const [scopeMode, setScopeMode] = useState<'focus' | 'all'>(() => (focusTable ? 'focus' : 'all'));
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
    setScopeMode(focusTable ? 'focus' : 'all');
  }, [focusTable]);

  const runPreview = useCallback(
    async (overrideSeed?: number) => {
      if (!workspace) return;
      abortRef.current?.abort();
      const ctrl = new AbortController();
      abortRef.current = ctrl;
      setLoading(true);
      setError(null);
      try {
        const effectiveFocus = focusTable && scopeMode === 'focus' ? focusTable : null;
        const res = await api.livePreview(
          workspace,
          {
            draftConfig: configRef.current,
            focusTable: effectiveFocus,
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
    [workspace, focusTable, scopeMode, seed, rows]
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

  const orderedTables = useMemo<TablePreviewData[]>(() => {
    const list = result?.tables ?? [];
    if (!focusTable) return list;
    const pinned: TablePreviewData[] = [];
    const rest: TablePreviewData[] = [];
    for (const tbl of list) {
      if (normalizeTableMatch(tbl.table, focusTable)) pinned.push(tbl);
      else rest.push(tbl);
    }
    return [...pinned, ...rest];
  }, [result, focusTable]);

  useEffect(() => {
    if (orderedTables.length === 0) {
      setActiveTable(null);
      return;
    }
    setActiveTable((prev) => (prev && orderedTables.some((t) => t.table === prev) ? prev : orderedTables[0].table));
  }, [orderedTables]);

  const currentTable = orderedTables.find((t) => t.table === activeTable) ?? orderedTables[0] ?? null;

  return (
    <Drawer
      opened={opened}
      onClose={onClose}
      position={dock}
      size={dock === 'bottom' ? '56%' : 'min(780px, 94vw)'}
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

            {focusTable && (
              <SegmentedControl
                size="xs"
                aria-label="Preview table scope"
                value={scopeMode}
                onChange={(v) => setScopeMode(v as 'focus' | 'all')}
                data={[
                  { value: 'focus', label: 'Focused Table (+ FK Parents)' },
                  { value: 'all', label: 'All Project Tables' },
                ]}
              />
            )}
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
        ) : orderedTables.length > 0 && currentTable ? (
          <Stack gap="xs">
            <Tabs value={currentTable.table} onChange={setActiveTable}>
              <Tabs.List>
                {orderedTables.map((t) => (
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
              {orderedTables.map((t) => (
                <Tabs.Panel key={t.table} value={t.table} pt="xs">
                  {t.table === currentTable.table && (
                    <PreviewDataTable
                      ariaLabel={`Live preview rows for ${t.table}`}
                      columns={t.columns}
                      rows={t.rows}
                      highlights={t.columnHighlights}
                      emptyMessage={`No rows generated for ${t.table} (mode: ${t.mode}).`}
                      maxHeight={dock === 'bottom' ? '30vh' : '60vh'}
                      showCopyActions
                    />
                  )}
                </Tabs.Panel>
              ))}
            </Tabs>
          </Stack>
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
