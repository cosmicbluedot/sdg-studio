import { useEffect, useMemo, useRef, useState } from 'react';
import {
  Alert,
  Badge,
  Button,
  Group,
  MultiSelect,
  NumberInput,
  Paper,
  ScrollArea,
  SegmentedControl,
  Select,
  SimpleGrid,
  Stack,
  Switch,
  Table,
  Text,
  TextInput,
  ThemeIcon,
} from '@mantine/core';
import { AlertTriangle, Calculator, GitFork, ShieldCheck } from 'lucide-react';
import { api } from '../../api';
import { withStableKeys } from '../../utils/listKeys';
import { RuleExamplePopover } from '../RuleExamplePopover';
import {
  formatTableId,
  type DialectType,
  type ProjectConfig,
  type StaticSubsetPlan,
  type SubsetConfig,
  type SubsetEstimate,
  type SubsetSampleMode,
  type TableDef,
} from '../../types';

const DEFAULT_SUBSET: SubsetConfig = {
  enabled: false,
  anchorTable: null,
  mode: 'PERCENT',
  percent: 10,
  rowCount: 500,
  whereClause: null,
  maxAnchorRows: 50000,
  includeDownward: true,
  includeUpward: true,
  includeSelfRefAncestors: true,
  maxDownwardDepth: null,
  maxChildrenPerParent: null,
  maxRowsPerTable: 100000,
  fullCopyTables: [],
  excludedTables: [],
  seed: null,
};

interface SmartSubsetPanelProps {
  workspace: string;
  scopedTables: TableDef[];
  config: ProjectConfig;
  subset: SubsetConfig | null | undefined;
  sourceUrl: string;
  sourceUser: string;
  sourcePass: string;
  sourceDialect?: DialectType;
  sourceDataSourceId?: string;
  seed: number;
  onChange: (next: SubsetConfig | null) => void;
}

function roleBadgeColor(role: string): string {
  switch (role) {
    case 'ANCHOR':
      return 'teal';
    case 'DOWNWARD_CHILD':
      return 'indigo';
    case 'DOWNWARD_AND_UPWARD':
      return 'violet';
    case 'UPWARD_PARENT':
      return 'blue';
    case 'FULL_COPY':
      return 'gray';
    default:
      return 'gray';
  }
}

export function SmartSubsetPanel({
  workspace,
  scopedTables,
  config,
  subset,
  sourceUrl,
  sourceUser,
  sourcePass,
  sourceDialect,
  sourceDataSourceId,
  seed,
  onChange,
}: SmartSubsetPanelProps) {
  const effective: SubsetConfig = { ...DEFAULT_SUBSET, ...(subset ?? {}) };
  const [planning, setPlanning] = useState(false);
  const [estimating, setEstimating] = useState(false);
  const [plan, setPlan] = useState<StaticSubsetPlan | null>(null);
  const [estimate, setEstimate] = useState<SubsetEstimate | null>(null);
  const [error, setError] = useState<string | null>(null);
  const abortRef = useRef<AbortController | null>(null);

  useEffect(() => {
    if (!workspace) return;
    abortRef.current?.abort();
    setPlan(null);
    setEstimate(null);
    setError(null);
  }, [workspace]);

  function patch(partial: Partial<SubsetConfig>) {
    setEstimate(null);
    setError(null);
    onChange({ ...effective, ...partial });
  }

  const tableOptions = useMemo(
    () =>
      scopedTables.map((t) => {
        const fq = formatTableId(t.id);
        const pk = t.primaryKeyColumns.length > 0 ? `PK: ${t.primaryKeyColumns.join(', ')}` : 'no PK';
        return { value: fq, label: `${fq} (${pk})` };
      }),
    [scopedTables]
  );

  const selectedAnchorDef = useMemo(
    () => scopedTables.find((t) => formatTableId(t.id) === effective.anchorTable) ?? null,
    [scopedTables, effective.anchorTable]
  );
  const anchorMissingPk = Boolean(selectedAnchorDef && selectedAnchorDef.primaryKeyColumns.length === 0);

  function nextSignal(): AbortSignal {
    abortRef.current?.abort();
    const ctrl = new AbortController();
    abortRef.current = ctrl;
    return ctrl.signal;
  }

  async function handlePreviewPlan() {
    if (!effective.anchorTable) {
      setError('Pick an anchor table first.');
      return;
    }
    setPlanning(true);
    setError(null);
    try {
      const res = await api.planSubset(
        workspace,
        { subset: { ...effective, enabled: true }, dataSourceId: sourceDataSourceId, configOverride: config },
        nextSignal()
      );
      setPlan(res);
      setEstimate(null);
    } catch (e) {
      if ((e as Error)?.name !== 'AbortError') setError(String(e));
    } finally {
      setPlanning(false);
    }
  }

  async function handleEstimateLive() {
    if (!effective.anchorTable) {
      setError('Pick an anchor table first.');
      return;
    }
    if (!sourceUrl.trim()) {
      setError('Enter a Source JDBC URL above to estimate live row counts.');
      return;
    }
    setEstimating(true);
    setError(null);
    try {
      const res = await api.estimateSubset(
        workspace,
        {
          sourceJdbcUrl: sourceUrl.trim(),
          sourceUsername: sourceUser,
          sourcePassword: sourcePass,
          sourceDialect,
          sourceDataSourceId,
          seed,
          subset: { ...effective, enabled: true },
          configOverride: config,
        },
        nextSignal()
      );
      setEstimate(res);
      setPlan(null);
    } catch (e) {
      if ((e as Error)?.name !== 'AbortError') setError(String(e));
    } finally {
      setEstimating(false);
    }
  }

  const displayedTables = estimate?.tables ?? plan?.tables ?? [];
  const displayedWarnings = estimate?.warnings ?? plan?.warnings ?? [];
  const mode: SubsetSampleMode = effective.mode ?? 'PERCENT';

  return (
    <Paper
      withBorder
      p="md"
      radius="md"
      style={effective.enabled ? { borderColor: 'var(--mantine-color-indigo-5)' } : undefined}
    >
      <Stack gap="sm">
        <Group justify="space-between" align="flex-start" wrap="nowrap" gap="md">
          <Group gap="xs" align="flex-start" style={{ flex: 1, minWidth: 0 }}>
            <ThemeIcon size="sm" color="indigo" variant="light" mt={2}>
              <GitFork size={14} />
            </ThemeIcon>
            <div style={{ minWidth: 0 }}>
              <Group gap={6}>
                <Text size="sm" fw={700}>
                  Smart Relational Subsetting (Anchor Slice)
                </Text>
                <RuleExamplePopover ruleId="smart-subset" />
                {effective.enabled && effective.anchorTable && (
                  <Badge size="xs" color="indigo" variant="light">
                    Active · {effective.anchorTable}
                  </Badge>
                )}
              </Group>
              <Text size="xs" c="dimmed">
                Slice from one anchor table (e.g. 5% of orders or a single tenant), pull related child rows downward,
                and transitively close all required parent FKs upward (including self-referencing hierarchies) without
                expanding into unrelated rows.
              </Text>
            </div>
          </Group>
          <Switch
            size="sm"
            color="indigo"
            aria-label="Enable Smart Relational Subsetting"
            checked={effective.enabled}
            onChange={(e) => {
              const on = e.currentTarget.checked;
              patch({
                enabled: on,
                anchorTable: on && !effective.anchorTable ? (tableOptions[0]?.value ?? null) : effective.anchorTable,
              });
            }}
          />
        </Group>

        {effective.enabled && (
          <Stack gap="sm">
            <SimpleGrid cols={{ base: 1, md: 3 }} spacing="sm">
              <Select
                size="xs"
                required
                searchable
                label="Anchor Table"
                description="Starting table for sampling & filtering"
                placeholder="Pick anchor table..."
                data={tableOptions}
                value={effective.anchorTable ?? null}
                error={anchorMissingPk ? 'Anchor table must declare a PRIMARY KEY' : undefined}
                onChange={(v) => patch({ anchorTable: v })}
              />
              <Stack gap={4}>
                <Text size="xs" fw={500}>
                  Sampling Mode
                </Text>
                <Text size="11px" c="dimmed" mt={-4}>
                  Deterministic via mask seed
                </Text>
                <SegmentedControl
                  size="xs"
                  color="indigo"
                  value={mode}
                  onChange={(v) => patch({ mode: v as SubsetSampleMode })}
                  data={[
                    { value: 'PERCENT', label: '% of Anchor' },
                    { value: 'ROW_COUNT', label: 'Row Count' },
                    { value: 'WHERE_ONLY', label: 'WHERE Only' },
                  ]}
                />
              </Stack>
              {mode === 'PERCENT' ? (
                <NumberInput
                  size="xs"
                  label="Anchor Sample (%)"
                  description="0.01% – 100% via reservoir sampling"
                  min={0.01}
                  max={100}
                  step={1}
                  decimalScale={2}
                  suffix="%"
                  value={effective.percent ?? 10}
                  onChange={(v) => patch({ percent: typeof v === 'number' ? v : 10 })}
                />
              ) : mode === 'ROW_COUNT' ? (
                <NumberInput
                  size="xs"
                  label="Target Anchor Rows"
                  description="Exact deterministic reservoir cap"
                  min={1}
                  max={1000000}
                  step={50}
                  value={effective.rowCount ?? 500}
                  onChange={(v) => patch({ rowCount: typeof v === 'number' ? v : 500 })}
                />
              ) : (
                <NumberInput
                  size="xs"
                  label="Max Anchor Rows Cap"
                  description="0 = unlimited matching rows"
                  min={0}
                  max={1000000}
                  value={effective.maxAnchorRows ?? 50000}
                  onChange={(v) => patch({ maxAnchorRows: typeof v === 'number' ? v : 50000 })}
                />
              )}
            </SimpleGrid>

            <TextInput
              size="xs"
              label="Optional Anchor SQL WHERE Filter"
              description="Sanitized read-only predicate (applied before sampling)"
              placeholder="e.g. tenant_id = 'ACME' AND created_at >= '2026-01-01'"
              value={effective.whereClause ?? ''}
              onChange={(e) => patch({ whereClause: e.currentTarget.value || null })}
            />

            <SimpleGrid cols={{ base: 1, md: 2 }} spacing="sm">
              <MultiSelect
                size="xs"
                searchable
                clearable
                label="Full-Copy Reference Tables"
                description="Lookup tables copied in full (e.g. countries, currencies)"
                placeholder="Pick reference tables..."
                data={scopedTables.map((t) => formatTableId(t.id))}
                value={effective.fullCopyTables ?? []}
                onChange={(v) => patch({ fullCopyTables: v })}
              />
              <MultiSelect
                size="xs"
                searchable
                clearable
                label="Exclude Tables from Downward Walk"
                description="Skip noisy audit/log child tables"
                placeholder="Pick tables to skip..."
                data={scopedTables.map((t) => formatTableId(t.id)).filter((fq) => fq !== effective.anchorTable)}
                value={effective.excludedTables ?? []}
                onChange={(v) => patch({ excludedTables: v })}
              />
            </SimpleGrid>

            <Group gap="lg" wrap="wrap">
              <Switch
                size="xs"
                color="indigo"
                label="Include child descendants (downward)"
                checked={effective.includeDownward ?? true}
                onChange={(e) => patch({ includeDownward: e.currentTarget.checked })}
              />
              <Switch
                size="xs"
                color="indigo"
                label="Include required parents (upward fixpoint)"
                checked={effective.includeUpward ?? true}
                onChange={(e) => patch({ includeUpward: e.currentTarget.checked })}
              />
              <Switch
                size="xs"
                color="indigo"
                label="Include self-referencing ancestors"
                checked={effective.includeSelfRefAncestors ?? true}
                onChange={(e) => patch({ includeSelfRefAncestors: e.currentTarget.checked })}
              />
            </Group>

            <SimpleGrid cols={{ base: 1, sm: 3 }} spacing="sm">
              <NumberInput
                size="xs"
                label="Max Downward Depth (opt)"
                placeholder="Unlimited"
                min={0}
                max={20}
                value={effective.maxDownwardDepth ?? ''}
                onChange={(v) => patch({ maxDownwardDepth: typeof v === 'number' ? v : null })}
              />
              <NumberInput
                size="xs"
                label="Max Children / Parent (opt)"
                placeholder="Unlimited"
                min={1}
                max={100000}
                value={effective.maxChildrenPerParent ?? ''}
                onChange={(v) => patch({ maxChildrenPerParent: typeof v === 'number' ? v : null })}
              />
              <NumberInput
                size="xs"
                label="Safety Cap / Table (0 = all)"
                min={0}
                max={5000000}
                step={5000}
                value={effective.maxRowsPerTable ?? 100000}
                onChange={(v) => patch({ maxRowsPerTable: typeof v === 'number' ? v : 100000 })}
              />
            </SimpleGrid>

            <Group gap="xs" wrap="wrap">
              <Button
                size="xs"
                variant="default"
                loading={planning}
                disabled={!effective.anchorTable || anchorMissingPk}
                leftSection={<GitFork size={13} />}
                onClick={() => void handlePreviewPlan()}
              >
                Preview Graph Plan (Offline)
              </Button>
              <Button
                size="xs"
                variant="default"
                loading={estimating}
                disabled={!effective.anchorTable || anchorMissingPk || !sourceUrl.trim()}
                leftSection={<Calculator size={13} />}
                onClick={() => void handleEstimateLive()}
              >
                Estimate Live Row Counts
              </Button>
              <Text size="11px" c="dimmed">
                Estimate returns aggregate row counts only — zero raw rows or primary keys leave the server.
              </Text>
            </Group>

            {error && (
              <Alert color="red" icon={<AlertTriangle size={14} />} py={6} role="alert" aria-live="polite">
                <Text size="xs">{error}</Text>
              </Alert>
            )}

            {displayedTables.length > 0 && (
              <Stack gap="xs">
                <Group gap={6} wrap="wrap">
                  <Badge size="xs" color="indigo" variant="light">
                    {displayedTables.length} table(s) in insert order
                  </Badge>
                  {estimate && (
                    <>
                      <Badge size="xs" color="teal" variant="filled">
                        {estimate.totalSelectedRows.toLocaleString()} / {estimate.totalSourceRows.toLocaleString()} rows
                        ({estimate.reductionPct.toFixed(1)}% reduction)
                      </Badge>
                      <Badge
                        size="xs"
                        color={estimate.zeroOrphanGuaranteed ? 'teal' : 'orange'}
                        variant="light"
                        leftSection={
                          estimate.zeroOrphanGuaranteed ? <ShieldCheck size={11} /> : <AlertTriangle size={11} />
                        }
                      >
                        {estimate.zeroOrphanGuaranteed ? 'Zero-orphan guaranteed' : 'Check warnings'}
                      </Badge>
                    </>
                  )}
                  {(estimate?.hasSelfReferences ?? plan?.hasSelfReferences) && (
                    <Badge size="xs" color="indigo" variant="outline">
                      Self-ref root-first order
                    </Badge>
                  )}
                  {(estimate?.hasCycles ?? plan?.hasCycles) && (
                    <Badge size="xs" color="gray" variant="outline">
                      Cycle fixpoint closure
                    </Badge>
                  )}
                </Group>

                {displayedWarnings.length > 0 && (
                  <Alert color="orange" icon={<AlertTriangle size={14} />} py={6}>
                    <Stack gap={2}>
                      {withStableKeys(displayedWarnings, (w) => w).map(({ item: w, key }) => (
                        <Text key={key} size="xs">
                          • {w}
                        </Text>
                      ))}
                    </Stack>
                  </Alert>
                )}

                <ScrollArea.Autosize mah={220} offsetScrollbars>
                  <Table striped withTableBorder fz="xs" verticalSpacing={4}>
                    <Table.Thead>
                      <Table.Tr>
                        <Table.Th>Table</Table.Th>
                        <Table.Th>Role</Table.Th>
                        {estimate && <Table.Th ta="right">Selected / Source</Table.Th>}
                        <Table.Th>Reason</Table.Th>
                      </Table.Tr>
                    </Table.Thead>
                    <Table.Tbody>
                      {displayedTables.map((pt) => {
                        const sel = estimate?.selectedRowCounts?.[pt.table];
                        const src = estimate?.sourceRowCounts?.[pt.table];
                        return (
                          <Table.Tr key={pt.table}>
                            <Table.Td ff="monospace" fz="11px">
                              {pt.table}
                            </Table.Td>
                            <Table.Td>
                              <Badge size="xs" variant="light" color={roleBadgeColor(pt.role)}>
                                {pt.role}
                              </Badge>
                            </Table.Td>
                            {estimate && (
                              <Table.Td ta="right" ff="monospace" fz="11px">
                                {sel != null && sel >= 0 ? sel.toLocaleString() : 'FK-filtered'} /{' '}
                                {(src ?? 0).toLocaleString()}
                              </Table.Td>
                            )}
                            <Table.Td fz="11px" c="dimmed">
                              {pt.reason}
                            </Table.Td>
                          </Table.Tr>
                        );
                      })}
                    </Table.Tbody>
                  </Table>
                </ScrollArea.Autosize>
              </Stack>
            )}
          </Stack>
        )}
      </Stack>
    </Paper>
  );
}
