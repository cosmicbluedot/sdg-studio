import {
  Alert,
  Badge,
  Button,
  Code,
  Group,
  NumberInput,
  Paper,
  SegmentedControl,
  Stack,
  Text,
  Textarea,
  TextInput,
  Tooltip,
} from '@mantine/core';
import { AlertTriangle, CheckCircle2, Code2, Database, Pencil, Play, Sparkles, Wand2 } from 'lucide-react';
import { useEffect, useRef, useState } from 'react';
import { api } from '../../api';
import type { DataSourceConfig, ProjectConfig, TableDef, ViewAnalyzeResponse, ViewApplyMode } from '../../types';
import { withStableKeys } from '../../utils/listKeys';
import { StudioDrawer } from '../ui';
import { LiveViewImportPanel } from './LiveViewImportPanel';
import { ViewSynthesisResultsPanel } from './ViewSynthesisResultsPanel';
import { buildSampleViewSql } from './viewSynthesisHelpers';

type ViewInputMode = 'paste' | 'live';

export interface ViewSynthesisModalProps {
  opened: boolean;
  workspace: string;
  tables: TableDef[];
  dataSources: DataSourceConfig[];
  config: ProjectConfig;
  canEdit: boolean;
  onApplyDraft: (nextConfig: ProjectConfig, summary: string) => void;
  onClose: () => void;
}

export function ViewSynthesisModal({
  opened,
  workspace,
  tables,
  dataSources,
  config,
  canEdit,
  onApplyDraft,
  onClose,
}: ViewSynthesisModalProps) {
  const [inputMode, setInputMode] = useState<ViewInputMode>('paste');
  const [viewSql, setViewSql] = useState('');
  const [loadedLiveViewName, setLoadedLiveViewName] = useState<string | null>(null);
  const [applyMode, setApplyMode] = useState<ViewApplyMode>('MERGE_PROJECT_RULES');
  const [scenarioName, setScenarioName] = useState('');
  const [scenarioCount, setScenarioCount] = useState<number>(20);
  const [analyzing, setAnalyzing] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [result, setResult] = useState<ViewAnalyzeResponse | null>(null);

  const abortRef = useRef<AbortController | null>(null);

  useEffect(() => {
    if (!opened) {
      abortRef.current?.abort();
      setError(null);
      setInputMode('paste');
    }
  }, [opened]);

  useEffect(() => {
    if (!workspace) return;
    setResult(null);
    setError(null);
    setLoadedLiveViewName(null);
  }, [workspace]);

  function handleViewSqlChange(nextSql: string) {
    setViewSql(nextSql);
    setResult(null);
  }

  function handleLoadSample() {
    setInputMode('paste');
    setLoadedLiveViewName(null);
    setViewSql(buildSampleViewSql(tables));
    setResult(null);
    setError(null);
  }

  async function handleAnalyze() {
    if (!viewSql.trim()) {
      setError(
        inputMode === 'live'
          ? 'Fetch views from your database and click "Use View" before analyzing.'
          : 'Paste a CREATE VIEW or SELECT statement, or click Load Sample View.'
      );
      return;
    }
    abortRef.current?.abort();
    const ctrl = new AbortController();
    abortRef.current = ctrl;
    setAnalyzing(true);
    setError(null);
    try {
      const res = await api.analyzeSqlView(
        workspace,
        {
          viewSql: viewSql.trim(),
          draftConfig: config,
          applyMode,
          scenarioName: applyMode === 'SAVE_SCENARIO' ? scenarioName.trim() || undefined : undefined,
          scenarioCount: applyMode === 'SAVE_SCENARIO' ? scenarioCount : undefined,
          previewRows: 25,
          seed: config.seed,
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
        setAnalyzing(false);
      }
    }
  }

  function handleApply() {
    if (!result || !canEdit) return;
    const modeNote =
      result.applyMode === 'SAVE_SCENARIO'
        ? `Saved scenario for view ${result.viewName}`
        : `Merged ${result.appliedRuleSummaries.length} rule(s) for view ${result.viewName}`;
    onApplyDraft(
      result.compiledConfig,
      `${modeNote} (${result.baseTables.length} base table(s)) — click Save to persist.`
    );
    onClose();
  }

  return (
    <StudioDrawer
      opened={opened}
      onClose={onClose}
      tier="wide"
      title="Populate Tables from SQL View"
      icon={<Wand2 size={17} color="var(--mantine-color-indigo-6)" aria-hidden="true" />}
      badge={
        <Badge size="xs" variant="light" color="indigo">
          View-Driven Synthesis
        </Badge>
      }
      footer={
        <>
          <Button size="xs" variant="default" onClick={onClose}>
            Close
          </Button>
          <Tooltip label="Requires EDITOR or PROJECT_ADMIN role to modify project draft" disabled={canEdit}>
            <Button
              size="xs"
              color="indigo"
              disabled={!canEdit || !result}
              leftSection={<Wand2 size={13} aria-hidden="true" />}
              onClick={handleApply}
            >
              {applyMode === 'SAVE_SCENARIO' ? 'Save Scenario to Draft' : 'Apply to Draft'}
            </Button>
          </Tooltip>
        </>
      }
    >
      <Stack gap="sm">
        <Group justify="space-between" align="center" wrap="wrap" gap="xs">
          <Text size="xs" c="dimmed">
            Compile a SQL view&apos;s join and filter predicates into deterministic base-table rules or a named
            scenario, and simulate projected output before applying.
          </Text>
          <Button
            size="compact-xs"
            variant="default"
            leftSection={<Sparkles size={12} aria-hidden="true" />}
            onClick={handleLoadSample}
          >
            Load Sample View
          </Button>
        </Group>

        <Group justify="space-between" align="center" wrap="wrap" gap="xs">
          <SegmentedControl
            size="xs"
            aria-label="SQL view input source"
            value={inputMode}
            onChange={(v) => {
              setInputMode(v as ViewInputMode);
              setError(null);
            }}
            data={[
              {
                value: 'paste',
                label: (
                  <Group gap={5} wrap="nowrap">
                    <Code2 size={12} aria-hidden="true" />
                    <span>Paste SQL Definition</span>
                  </Group>
                ),
              },
              {
                value: 'live',
                label: (
                  <Group gap={5} wrap="nowrap">
                    <Database size={12} aria-hidden="true" />
                    <span>Import View from Live DB</span>
                  </Group>
                ),
              },
            ]}
          />
          {loadedLiveViewName && inputMode === 'paste' && (
            <Badge size="xs" variant="light" color="teal">
              Editing imported view: {loadedLiveViewName}
            </Badge>
          )}
        </Group>

        {inputMode === 'paste' ? (
          <Textarea
            label="SQL View Definition"
            placeholder="CREATE VIEW v_active_orders AS SELECT ..."
            minRows={5}
            maxRows={10}
            autosize
            value={viewSql}
            onChange={(e) => handleViewSqlChange(e.currentTarget.value)}
            styles={{ input: { fontFamily: 'var(--mantine-font-family-monospace)', fontSize: 12 } }}
          />
        ) : (
          <Stack gap="xs">
            <LiveViewImportPanel
              workspace={workspace}
              dataSources={dataSources}
              defaultJdbcUrl={dataSources[0]?.jdbcUrl ?? ''}
              dialect={dataSources[0]?.dialect ?? config.dialect}
              selectedViewName={loadedLiveViewName}
              onSelectViewSql={(qualifiedName, sql) => {
                setLoadedLiveViewName(qualifiedName);
                setViewSql(sql);
                setResult(null);
                setError(null);
              }}
            />
            {loadedLiveViewName && viewSql.trim() && (
              <Paper
                withBorder
                p="xs"
                radius="md"
                style={{
                  borderColor: 'var(--mantine-color-indigo-5)',
                  background: 'var(--sdg-surface-subtle)',
                }}
              >
                <Stack gap={6}>
                  <Group justify="space-between" align="center" wrap="wrap" gap="xs">
                    <Group gap="xs">
                      <Badge size="xs" color="indigo" variant="filled">
                        Selected View
                      </Badge>
                      <Text size="xs" ff="monospace" fw={700}>
                        {loadedLiveViewName}
                      </Text>
                    </Group>
                    <Button
                      size="compact-xs"
                      variant="subtle"
                      leftSection={<Pencil size={11} aria-hidden="true" />}
                      onClick={() => setInputMode('paste')}
                    >
                      Edit SQL manually
                    </Button>
                  </Group>
                  <Code block fz="11px" style={{ maxHeight: 150, overflow: 'auto' }}>
                    {viewSql}
                  </Code>
                </Stack>
              </Paper>
            )}
          </Stack>
        )}

        <Group justify="space-between" align="flex-end" wrap="wrap" gap="sm">
          <Group gap="sm" align="flex-end" wrap="wrap">
            <div>
              <Text size="xs" fw={600} mb={4}>
                Apply Mode
              </Text>
              <SegmentedControl
                size="xs"
                aria-label="View synthesis apply mode"
                value={applyMode}
                onChange={(v) => {
                  setApplyMode(v as ViewApplyMode);
                  setResult(null);
                }}
                data={[
                  { value: 'MERGE_PROJECT_RULES', label: 'Apply to Project Rules' },
                  { value: 'SAVE_SCENARIO', label: 'Save as Named Scenario' },
                ]}
              />
            </div>

            {applyMode === 'SAVE_SCENARIO' && (
              <>
                <TextInput
                  size="xs"
                  w={200}
                  label="Scenario Name"
                  placeholder="e.g. active_vip_orders"
                  value={scenarioName}
                  onChange={(e) => {
                    setScenarioName(e.currentTarget.value);
                    setResult(null);
                  }}
                />
                <NumberInput
                  size="xs"
                  w={140}
                  label="Scenario Row Count"
                  min={1}
                  max={10000}
                  value={scenarioCount}
                  onChange={(v) => {
                    if (typeof v === 'number' && Number.isFinite(v)) setScenarioCount(v);
                  }}
                />
              </>
            )}
          </Group>

          <Button
            size="xs"
            color="indigo"
            loading={analyzing}
            leftSection={<Play size={13} aria-hidden="true" />}
            onClick={() => void handleAnalyze()}
          >
            Analyze &amp; Simulate Preview
          </Button>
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
          {result && (
            <Stack gap="xs">
              <Group gap="xs" wrap="wrap">
                <Badge size="xs" color="indigo" variant="filled">
                  {result.viewName}
                </Badge>
                <Badge size="xs" color="gray" variant="light">
                  {result.baseTables.length} base table{result.baseTables.length === 1 ? '' : 's'}
                </Badge>
                {result.requiredParentTables.length > 0 && (
                  <Badge size="xs" color="teal" variant="light">
                    +{result.requiredParentTables.length} FK parent
                    {result.requiredParentTables.length === 1 ? '' : 's'} auto-included
                  </Badge>
                )}
                <Badge
                  size="xs"
                  color={result.matchedRows > 0 ? 'teal' : 'orange'}
                  variant="light"
                  leftSection={<CheckCircle2 size={11} aria-hidden="true" />}
                >
                  {result.matchedRows} / {result.evaluatedRows} rows match view filters
                </Badge>
              </Group>

              {(result.warnings.length > 0 || result.unmappedTables.length > 0) && (
                <Alert color="orange" variant="light" py={6} icon={<AlertTriangle size={15} aria-hidden="true" />}>
                  {result.unmappedTables.length > 0 && (
                    <Text size="xs" fw={600}>
                      Unmapped table(s) not in workspace schema: {result.unmappedTables.join(', ')}
                    </Text>
                  )}
                  {withStableKeys(result.warnings, (w) => w).map(({ item: w, key }) => (
                    <Text key={key} size="xs">
                      • {w}
                    </Text>
                  ))}
                </Alert>
              )}
            </Stack>
          )}
        </div>

        {result && <ViewSynthesisResultsPanel result={result} />}
      </Stack>
    </StudioDrawer>
  );
}
