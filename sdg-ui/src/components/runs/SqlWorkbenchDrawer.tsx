import {
  Alert,
  Badge,
  Button,
  Group,
  NumberInput,
  Paper,
  Select,
  SimpleGrid,
  Stack,
  Text,
  TextInput,
} from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { AlertTriangle, CheckCircle2, Play, ShieldCheck, Terminal } from 'lucide-react';
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { formatTableId, type ProjectConfig, type RunStatusResponse, type TableDef } from '../../types';
import type { PagedQueryResult } from '../../wasm/duckdbWorkerClient';
import { PreviewDataTable } from '../preview/PreviewDataTable';
import { StudioDrawer } from '../ui';
import { SqlCodeEditor } from './SqlCodeEditor';
import {
  applyPromotedGateToConfig,
  assignArtifactViewNames,
  buildArtifactDownloadUrl,
  buildRegisterViewSql,
  deriveViewName,
  escapeSqlIdent,
  type PromotedGateSpec,
  validateSqlForRemoteSize,
} from './sqlWorkbenchHelpers';

export interface SqlWorkbenchDrawerProps {
  opened: boolean;
  run: RunStatusResponse | null;
  initialFilePath: string | null;
  tables: TableDef[];
  draftConfig?: ProjectConfig | null;
  onUpdateDraftConfig?: (nextConfig: ProjectConfig) => void;
  canEdit?: boolean;
  onClose: () => void;
}

export function SqlWorkbenchDrawer({
  opened,
  run,
  initialFilePath,
  tables,
  draftConfig,
  onUpdateDraftConfig,
  canEdit = false,
  onClose,
}: SqlWorkbenchDrawerProps) {
  const [sqlText, setSqlText] = useState('');
  const [busy, setBusy] = useState(false);
  const [loadingMore, setLoadingMore] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [columns, setColumns] = useState<string[]>([]);
  const [rows, setRows] = useState<Record<string, unknown>[]>([]);
  const [hasMore, setHasMore] = useState(false);
  const [telemetry, setTelemetry] = useState<string>('Ready — artifacts register via range cache on query.');
  const [registeredViews, setRegisteredViews] = useState<Record<string, string[]>>({});
  const [maxRemoteBytes, setMaxRemoteBytes] = useState(0);

  // Promote Metric to Quality Gate form
  const [promoteOpen, setPromoteOpen] = useState(false);
  const [gateKind, setGateKind] = useState<PromotedGateSpec['kind']>('ASSERTION_ROW_RANGE');
  const [gateTable, setGateTable] = useState<string>('');
  const [gateColumn, setGateColumn] = useState<string>('');
  const [gateName, setGateName] = useState<string>('');
  const [minRows, setMinRows] = useState<number>(1);
  const [maxNullRate, setMaxNullRate] = useState<number>(0.05);
  const [minDistinct, setMinDistinct] = useState<number>(1);
  const [rowExpression, setRowExpression] = useState<string>('');

  const cursorRef = useRef<PagedQueryResult | null>(null);
  const resultsRef = useRef<HTMLDivElement | null>(null);
  const errorRef = useRef<HTMLDivElement | null>(null);
  const registeredViewsRef = useRef<Record<string, string[]>>({});
  const workerEpochRef = useRef<number>(-1);

  const queryableArtifacts = useMemo(() => {
    if (!run) return [];
    const details = run.fileDetails ?? run.exportedFiles.map((p) => ({ path: p, category: 'OTHER', sizeBytes: 0 }));
    return details.filter(
      (f) => f.category === 'PARQUET' || f.category === 'CSV' || /\.(parquet|pq|csv)$/i.test(f.path)
    );
  }, [run]);

  const artifactViewNames = useMemo(
    () => assignArtifactViewNames(queryableArtifacts.map((f) => f.path)),
    [queryableArtifacts]
  );

  const tableOptions = useMemo(
    () =>
      tables.map((t) => {
        const fq = formatTableId(t.id);
        return { value: fq, label: fq };
      }),
    [tables]
  );

  // Reset editor and terminate worker when drawer closes
  useEffect(() => {
    if (!opened) {
      void cursorRef.current?.close().catch(() => {});
      cursorRef.current = null;
      registeredViewsRef.current = {};
      workerEpochRef.current = -1;
      setError(null);
      setPromoteOpen(false);
      void import('../../wasm/duckdbWorkerClient').then((m) => m.terminateDuckDbWorker()).catch(() => {});
      return;
    }

    if (initialFilePath) {
      const viewName = artifactViewNames.get(initialFilePath) ?? deriveViewName(initialFilePath);
      const baseName = deriveViewName(initialFilePath);
      setSqlText(`SELECT *\nFROM ${escapeSqlIdent(viewName)}\nLIMIT 200;`);
      const matchedTable = tables.find(
        (t) =>
          t.id.name.toLowerCase() === baseName.toLowerCase() ||
          formatTableId(t.id).toLowerCase() === baseName.toLowerCase()
      );
      setGateTable(matchedTable ? formatTableId(matchedTable.id) : (tableOptions[0]?.value ?? baseName));
    }
    setColumns([]);
    setRows([]);
    setHasMore(false);
    registeredViewsRef.current = {};
    setRegisteredViews({});
  }, [opened, initialFilePath, tables, tableOptions, artifactViewNames]);

  const ensureViewsRegistered = useCallback(async (): Promise<{
    runner: Awaited<ReturnType<typeof import('../../wasm/duckdbWorkerClient')['getDuckDbWorkerClient']>>;
    maxBytes: number;
  }> => {
    if (!run) throw new Error('No run selected.');
    const { getDuckDbWorkerClient } = await import('../../wasm/duckdbWorkerClient');
    const runner = getDuckDbWorkerClient();

    const currentEpoch = runner.getEpoch?.() ?? workerEpochRef.current;
    const epochChanged = currentEpoch !== workerEpochRef.current;
    if (epochChanged) {
      registeredViewsRef.current = {};
      workerEpochRef.current = currentEpoch;
    }

    let maxBytes = maxRemoteBytes;
    const nextSchemas: Record<string, string[]> = { ...registeredViewsRef.current };
    for (const file of queryableArtifacts) {
      const viewName = artifactViewNames.get(file.path) ?? deriveViewName(file.path);
      if (nextSchemas[viewName]) continue;
      const virtualName = `run_${run.runId.replace(/[^A-Za-z0-9_-]/g, '_')}_${viewName}${/\.csv$/i.test(file.path) ? '.csv' : '.parquet'}`;
      const url = buildArtifactDownloadUrl(run.runId, file.path);
      const reg = await runner.registerRemoteArtifact(virtualName, url);
      maxBytes = Math.max(maxBytes, file.sizeBytes || 0, reg.sizeBytes || 0);
      await runner.exec(buildRegisterViewSql(viewName, virtualName, file.path));
      const desc = await runner.queryRows(`DESCRIBE SELECT * FROM ${escapeSqlIdent(viewName)}`, 500);
      nextSchemas[viewName] = desc.rows.map((r) => String(r.column_name ?? '')).filter(Boolean);
    }
    const latestEpoch = runner.getEpoch?.() ?? workerEpochRef.current;
    workerEpochRef.current = latestEpoch;
    registeredViewsRef.current = nextSchemas;
    setMaxRemoteBytes(maxBytes);
    setRegisteredViews(nextSchemas);
    return { runner, maxBytes };
  }, [run, queryableArtifacts, artifactViewNames, maxRemoteBytes]);

  const executeQuery = useCallback(
    async (queryToRun: string) => {
      if (!run) return;
      setBusy(true);
      setError(null);
      const started = performance.now();
      try {
        await cursorRef.current?.close().catch(() => {});
        cursorRef.current = null;

        const { runner, maxBytes } = await ensureViewsRegistered();
        const check = validateSqlForRemoteSize(queryToRun, maxBytes);
        if (!check.allowed) {
          throw new Error(check.reason ?? 'Query blocked by remote artifact safety guard.');
        }

        const page = await runner.queryPaged(queryToRun, 200);
        cursorRef.current = page;
        setColumns(page.columns);
        setRows(page.rows);
        setHasMore(page.hasMore);
        if (!gateColumn && page.columns.length > 0) {
          setGateColumn(page.columns[0]);
        }
        const elapsed = Math.round(performance.now() - started);
        setTelemetry(
          `Returned ${page.rows.length.toLocaleString()} row(s) in ${elapsed} ms${page.hasMore ? ' (paged cursor: 200/page)' : ''}.`
        );
      } catch (e) {
        const msg = e instanceof Error ? e.message : String(e);
        if (/timed out|terminated|respawn|worker/i.test(msg)) {
          // Force full view re-registration on the respawned DuckDB worker on the next run
          registeredViewsRef.current = {};
          workerEpochRef.current = -1;
          setRegisteredViews({});
        }
        setError(msg);
        setTelemetry(`Query error: ${msg}`);
      } finally {
        setBusy(false);
      }
    },
    [run, ensureViewsRegistered, gateColumn]
  );

  async function handleLoadNextPage() {
    const cursor = cursorRef.current;
    if (!cursor || !hasMore) return;
    setLoadingMore(true);
    try {
      const next = await cursor.nextPage();
      setRows((prev) => [...prev, ...next.rows]);
      setHasMore(next.hasMore);
      setTelemetry(
        `Loaded ${next.totalFetched.toLocaleString()} total row(s)${next.hasMore ? ' (more available)' : ' (end of result)'}.`
      );
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    } finally {
      setLoadingMore(false);
    }
  }

  function handleDrawerKeyDown(e: React.KeyboardEvent<HTMLDivElement>) {
    if (e.altKey && e.key.toLowerCase() === 'r') {
      e.preventDefault();
      resultsRef.current?.focus();
    } else if (e.altKey && e.key.toLowerCase() === 'e') {
      e.preventDefault();
      errorRef.current?.focus();
    }
  }

  function handlePromoteGate() {
    if (!draftConfig || !onUpdateDraftConfig) return;
    let spec: PromotedGateSpec;
    if (gateKind === 'ROW_PREDICATE') {
      if (!rowExpression.trim()) {
        setError('Enter a row predicate expression (e.g. amount >= 0) before promoting.');
        return;
      }
      spec = {
        kind: 'ROW_PREDICATE',
        name: gateName || `${gateTable}_row_predicate`,
        table: gateTable,
        expression: rowExpression,
      };
    } else if (gateKind === 'ASSERTION_ROW_RANGE') {
      spec = {
        kind: 'ASSERTION_ROW_RANGE',
        name: gateName || `${gateTable}_min_rows`,
        table: gateTable,
        minRows,
      };
    } else if (gateKind === 'ASSERTION_MAX_NULL_RATE') {
      spec = {
        kind: 'ASSERTION_MAX_NULL_RATE',
        name: gateName || `${gateTable}_${gateColumn}_null_rate`,
        table: gateTable,
        column: gateColumn,
        maxNullRate,
      };
    } else {
      spec = {
        kind: 'ASSERTION_MIN_DISTINCT',
        name: gateName || `${gateTable}_${gateColumn}_min_distinct`,
        table: gateTable,
        column: gateColumn,
        minDistinct,
      };
    }

    const updated = applyPromotedGateToConfig(draftConfig, spec);
    onUpdateDraftConfig(updated);
    setPromoteOpen(false);
    notifications.show({
      title: 'Promoted Metric to Quality Gate',
      message: `Added ${spec.kind === 'ROW_PREDICATE' ? 'ROW_PREDICATE invariant' : 'AssertionConfig'} on ${gateTable} to draft — click Save to persist.`,
      color: 'teal',
    });
  }

  const canPromote = Boolean(canEdit && draftConfig && onUpdateDraftConfig);
  const columnOptions = useMemo(() => {
    const matchedTbl = tables.find((t) => formatTableId(t.id) === gateTable);
    const colsFromSchema = matchedTbl?.columns.map((c) => c.name) ?? [];
    const merged = Array.from(new Set([...columns, ...colsFromSchema]));
    return merged.map((c) => ({ value: c, label: c }));
  }, [tables, gateTable, columns]);

  return (
    <StudioDrawer
      opened={opened}
      onClose={onClose}
      tier="wide"
      fillHeight
      title={
        <Group gap="xs" wrap="nowrap">
          <Text fw={700} size="sm">
            SQL Workbench
          </Text>
          {initialFilePath && (
            <Text size="xs" ff="monospace" c="dimmed" truncate>
              {initialFilePath}
            </Text>
          )}
        </Group>
      }
      icon={<Terminal size={16} color="var(--mantine-color-indigo-6)" aria-hidden="true" />}
      badge={
        <Badge size="xs" variant="light" color="teal">
          DuckDB-WASM · Range LRU
        </Badge>
      }
      footer={
        <Group justify="space-between" w="100%" wrap="wrap" gap="xs">
          <Text size="11px" c="dimmed">
            Shortcuts: Cmd/Ctrl+Enter Run · Shift+Cmd/Ctrl+Enter Selection · Esc then Tab Exit editor · Alt+R Results ·
            Alt+E Errors
          </Text>
          <Group gap="xs">
            <Button size="xs" variant="default" onClick={onClose}>
              Close
            </Button>
            {canPromote && (
              <Button
                size="xs"
                variant="light"
                color="teal"
                leftSection={<ShieldCheck size={13} aria-hidden="true" />}
                onClick={() => setPromoteOpen((p) => !p)}
              >
                Promote Metric to Quality Gate
              </Button>
            )}
            <Button
              size="xs"
              color="indigo"
              loading={busy}
              leftSection={<Play size={13} aria-hidden="true" />}
              onClick={() => void executeQuery(sqlText)}
            >
              Run Query
            </Button>
          </Group>
        </Group>
      }
    >
      <Stack gap="sm" style={{ flex: 1, minHeight: 0 }} onKeyDown={handleDrawerKeyDown}>
        {queryableArtifacts.length > 0 && (
          <Group gap={6} wrap="wrap">
            <Text size="11px" fw={600} c="dimmed">
              Views:
            </Text>
            {queryableArtifacts.map((f) => {
              const vName = artifactViewNames.get(f.path) ?? deriveViewName(f.path);
              return (
                <Button
                  key={f.path}
                  size="compact-xs"
                  variant={registeredViews[vName] ? 'light' : 'default'}
                  color="indigo"
                  ff="monospace"
                  onClick={() => setSqlText(`SELECT *\nFROM ${escapeSqlIdent(vName)}\nLIMIT 200;`)}
                >
                  {vName}
                </Button>
              );
            })}
          </Group>
        )}

        <SqlCodeEditor
          value={sqlText}
          schema={registeredViews}
          onChange={setSqlText}
          onRunQuery={(q) => void executeQuery(q)}
        />

        <Text size="11px" c="dimmed" aria-live="polite" role="status">
          {telemetry}
        </Text>

        {error && (
          <Alert
            ref={errorRef}
            tabIndex={-1}
            color="red"
            icon={<AlertTriangle size={15} />}
            role="alert"
            title="SQL Workbench Error"
          >
            {error}
          </Alert>
        )}

        {promoteOpen && canPromote && (
          <Paper withBorder p="sm" radius="md" style={{ background: 'var(--sdg-surface-subtle)' }}>
            <Stack gap="xs">
              <Group justify="space-between">
                <Text size="xs" fw={700}>
                  Promote Metric to Quality Gate (1:1 Draft Rule)
                </Text>
                <Badge size="xs" variant="light" color="indigo">
                  {gateKind === 'ROW_PREDICATE' ? 'BusinessInvariantConfig' : 'AssertionConfig'}
                </Badge>
              </Group>
              <SimpleGrid cols={{ base: 1, sm: 3 }} spacing="xs">
                <Select
                  size="xs"
                  label="Gate Type"
                  data={[
                    { value: 'ASSERTION_ROW_RANGE', label: 'Row Count Minimum (Assertion)' },
                    { value: 'ASSERTION_MAX_NULL_RATE', label: 'Max Null Rate (Assertion)' },
                    { value: 'ASSERTION_MIN_DISTINCT', label: 'Min Distinct Values (Assertion)' },
                    { value: 'ROW_PREDICATE', label: 'Row Predicate (Invariant)' },
                  ]}
                  value={gateKind}
                  onChange={(v) => setGateKind((v as PromotedGateSpec['kind']) ?? 'ASSERTION_ROW_RANGE')}
                />
                <Select
                  size="xs"
                  label="Target Table"
                  data={
                    tableOptions.length > 0
                      ? tableOptions
                      : [{ value: gateTable || 'artifact', label: gateTable || 'artifact' }]
                  }
                  value={gateTable}
                  searchable
                  onChange={(v) => setGateTable(v ?? '')}
                />
                <TextInput
                  size="xs"
                  label="Gate Name"
                  placeholder="orders_quality_gate"
                  value={gateName}
                  onChange={(e) => setGateName(e.currentTarget.value)}
                />
              </SimpleGrid>

              <SimpleGrid cols={{ base: 1, sm: 2 }} spacing="xs">
                {(gateKind === 'ASSERTION_MAX_NULL_RATE' || gateKind === 'ASSERTION_MIN_DISTINCT') && (
                  <Select
                    size="xs"
                    label="Target Column"
                    data={columnOptions}
                    value={gateColumn}
                    searchable
                    onChange={(v) => setGateColumn(v ?? '')}
                  />
                )}
                {gateKind === 'ASSERTION_ROW_RANGE' && (
                  <NumberInput
                    size="xs"
                    label="Min Rows"
                    min={0}
                    value={minRows}
                    onChange={(v) => setMinRows(Math.max(0, Number(v) || 0))}
                  />
                )}
                {gateKind === 'ASSERTION_MAX_NULL_RATE' && (
                  <NumberInput
                    size="xs"
                    label="Max Null Rate (0..1)"
                    min={0}
                    max={1}
                    step={0.01}
                    decimalScale={3}
                    value={maxNullRate}
                    onChange={(v) => setMaxNullRate(Math.min(1, Math.max(0, Number(v) || 0)))}
                  />
                )}
                {gateKind === 'ASSERTION_MIN_DISTINCT' && (
                  <NumberInput
                    size="xs"
                    label="Min Distinct"
                    min={1}
                    value={minDistinct}
                    onChange={(v) => setMinDistinct(Math.max(1, Number(v) || 1))}
                  />
                )}
                {gateKind === 'ROW_PREDICATE' && (
                  <TextInput
                    size="xs"
                    label="Row Predicate Expression"
                    placeholder="amount >= 0"
                    value={rowExpression}
                    onChange={(e) => setRowExpression(e.currentTarget.value)}
                  />
                )}
              </SimpleGrid>
              <Group justify="flex-end" gap="xs">
                <Button size="compact-xs" variant="default" onClick={() => setPromoteOpen(false)}>
                  Cancel
                </Button>
                <Button
                  size="compact-xs"
                  color="teal"
                  leftSection={<CheckCircle2 size={12} aria-hidden="true" />}
                  onClick={handlePromoteGate}
                >
                  Add Gate to Project Draft
                </Button>
              </Group>
            </Stack>
          </Paper>
        )}

        <section ref={resultsRef} tabIndex={-1} aria-label="SQL query results region" style={{ flex: 1, minHeight: 0 }}>
          <PreviewDataTable
            ariaLabel="SQL Workbench query results"
            columns={columns}
            rows={rows}
            maxHeight={340}
            showCopyActions
            emptyMessage="Run a SQL query above to inspect rows in DuckDB-WASM."
          />
          {hasMore && (
            <Group justify="flex-end" mt="xs">
              <Button size="xs" variant="light" loading={loadingMore} onClick={() => void handleLoadNextPage()}>
                Load next 200 rows
              </Button>
            </Group>
          )}
        </section>
      </Stack>
    </StudioDrawer>
  );
}
