import {
  ActionIcon,
  Badge,
  Button,
  Group,
  NumberInput,
  Select,
  Stack,
  Table,
  Text,
  TextInput,
  Title,
} from '@mantine/core';
import { Check, CheckCircle2, Pencil, Plus, ShieldCheck, Trash2 } from 'lucide-react';
import { useState } from 'react';
import { type AssertionConfig, formatTableId, type ProjectConfig, type SchemaResponse } from '../../types';
import { withStableKeys } from '../../utils/listKeys';
import { INVARIANT_TYPE_LABELS } from '../RuleExamplePopover';
import { StudioDisclosureBand, StudioDrawer, StudioLedgerTable, StudioPageHeader } from '../ui';
import { formatSpelToPlainEnglish } from '../VisualConditionBuilder';

interface QualityGatesSectionProps {
  schema: SchemaResponse;
  config: ProjectConfig;
  canEdit: boolean;
  compactHeader?: boolean;
  onConfigChange: (updated: ProjectConfig) => void;
  onOpenBusinessRules?: () => void;
}

export function QualityGatesSection({
  schema,
  config,
  canEdit,
  compactHeader = false,
  onConfigChange,
  onOpenBusinessRules,
}: QualityGatesSectionProps) {
  const [drawerOpen, setDrawerOpen] = useState(false);
  const [editingIdx, setEditingIdx] = useState<number | null>(null);

  // New quality assertion drawer state
  const [asName, setAsName] = useState('');
  const [asTable, setAsTable] = useState<string | null>(null);
  const [asMinRows, setAsMinRows] = useState<number | string>('');
  const [asMaxRows, setAsMaxRows] = useState<number | string>('');
  const [asCol, setAsCol] = useState<string | null>(null);
  const [asMaxNullPct, setAsMaxNullPct] = useState<number | string>('');
  const [asMinDistinct, setAsMinDistinct] = useState<number | string>('');
  const [asMaxSw2, setAsMaxSw2] = useState<number | string>('');

  const assertions = config.assertions ?? [];
  const invariants = config.invariants ?? [];
  const tableOptions = schema.tables.map((t) => formatTableId(t.id));
  const selectedAsTableDef = schema.tables.find((t) => formatTableId(t.id) === asTable);

  const hasRowThreshold = asMinRows !== '' || asMaxRows !== '';
  const hasColThreshold = Boolean(asCol && (asMaxNullPct !== '' || asMinDistinct !== ''));
  const hasSw2Threshold = asMaxSw2 !== '';
  const hasValidThreshold = hasRowThreshold || hasColThreshold || hasSw2Threshold;

  function openNewAssertion() {
    setEditingIdx(null);
    setAsName('');
    setAsTable(null);
    setAsMinRows('');
    setAsMaxRows('');
    setAsCol(null);
    setAsMaxNullPct('');
    setAsMinDistinct('');
    setAsMaxSw2('');
    setDrawerOpen(true);
  }

  function openEditAssertion(a: AssertionConfig, idx: number) {
    setEditingIdx(idx);
    setAsName(a.name ?? '');
    setAsTable(a.table);
    setAsMinRows(a.minRows ?? '');
    setAsMaxRows(a.maxRows ?? '');
    setAsCol(a.column ?? null);
    setAsMaxNullPct(a.maxNullRate != null ? Math.round(a.maxNullRate * 100) : '');
    setAsMinDistinct(a.minDistinct ?? '');
    setAsMaxSw2(a.maxSlicedWasserstein ?? '');
    setDrawerOpen(true);
  }

  function handleSaveAssertion() {
    if (!asTable || !hasValidThreshold) return;
    const next: AssertionConfig = {
      name: asName.trim() || `Check ${asTable}`,
      table: asTable,
      column: asCol || undefined,
      minRows: asMinRows !== '' ? Number(asMinRows) : undefined,
      maxRows: asMaxRows !== '' ? Number(asMaxRows) : undefined,
      maxNullRate: asCol && asMaxNullPct !== '' ? Number(asMaxNullPct) / 100 : undefined,
      minDistinct: asCol && asMinDistinct !== '' ? Number(asMinDistinct) : undefined,
      maxSlicedWasserstein: asMaxSw2 !== '' ? Number(asMaxSw2) : undefined,
    };
    const updated =
      editingIdx != null ? assertions.map((item, i) => (i === editingIdx ? next : item)) : [...assertions, next];
    onConfigChange({ ...config, assertions: updated });
    setEditingIdx(null);
    setAsName('');
    setAsMinRows('');
    setAsMaxRows('');
    setAsCol(null);
    setAsMaxNullPct('');
    setAsMinDistinct('');
    setAsMaxSw2('');
    setDrawerOpen(false);
  }

  function handleQuickMinRowsGate(tableFq: string) {
    onConfigChange({
      ...config,
      assertions: [...assertions, { name: `Non-empty ${tableFq}`, table: tableFq, minRows: 1 }],
    });
  }

  return (
    <Stack gap="md">
      {/* Quality-Gate Assertions for CI/CD */}
      <section aria-label="Quality-Gate Assertions">
        <Stack gap="sm">
          {compactHeader ? (
            <Group justify="space-between" align="center" wrap="wrap" gap="xs">
              <Group gap="xs" wrap="wrap">
                <Title order={5} fz="sm" fw={600}>
                  Quality-Gate Assertions
                </Title>
                <Badge size="sm" variant="light" color="teal">
                  {assertions.length}
                </Badge>
              </Group>
              {canEdit && (
                <Button
                  size="xs"
                  color="indigo"
                  leftSection={<Plus size={13} aria-hidden="true" />}
                  onClick={openNewAssertion}
                >
                  Add Assertion
                </Button>
              )}
            </Group>
          ) : (
            <StudioPageHeader
              title="Quality-Gate Assertions"
              subtitle="Row-count, null-rate, and distinct-value thresholds evaluated on every run and enforced by sdg-cli in CI."
              icon={<CheckCircle2 size={16} aria-hidden="true" />}
              badges={
                <Badge size="sm" variant="light" color="teal">
                  {assertions.length}
                </Badge>
              }
              actions={
                canEdit ? (
                  <Button
                    size="xs"
                    color="indigo"
                    leftSection={<Plus size={13} aria-hidden="true" />}
                    onClick={openNewAssertion}
                  >
                    Add Assertion
                  </Button>
                ) : null
              }
            />
          )}

          <StudioLedgerTable
            ariaLabel="Quality-gate assertions table"
            isEmpty={assertions.length === 0}
            emptyContent={
              <Group justify="space-between" align="center" wrap="wrap" gap="xs">
                <Text size="xs" c="dimmed">
                  No quality-gate assertions configured.
                </Text>
                {canEdit && tableOptions.length > 0 && (
                  <Group gap={6} wrap="wrap">
                    {tableOptions.slice(0, 3).map((tbl) => (
                      <Button
                        key={tbl}
                        size="compact-xs"
                        variant="default"
                        leftSection={<Plus size={11} aria-hidden="true" />}
                        onClick={() => handleQuickMinRowsGate(tbl)}
                      >
                        Require rows on {tbl.split('.').pop()}
                      </Button>
                    ))}
                  </Group>
                )}
              </Group>
            }
          >
            <Table striped highlightOnHover fz="xs">
              <Table.Thead>
                <Table.Tr>
                  <Table.Th scope="col">Name</Table.Th>
                  <Table.Th scope="col">Table</Table.Th>
                  <Table.Th scope="col">Checks</Table.Th>
                  <Table.Th scope="col" w={84} ta="right">
                    Actions
                  </Table.Th>
                </Table.Tr>
              </Table.Thead>
              <Table.Tbody>
                {withStableKeys(assertions, (a) => `${a.name ?? ''}|${a.table}|${a.column ?? ''}`).map(
                  ({ item: a, key, index: idx }) => (
                    <Table.Tr key={key}>
                      <Table.Td fw={600}>{a.name || `Assertion ${idx + 1}`}</Table.Td>
                      <Table.Td ff="monospace">{a.table}</Table.Td>
                      <Table.Td ff="monospace" c="dimmed">
                        {[
                          a.minRows != null ? `minRows >= ${a.minRows}` : null,
                          a.maxRows != null ? `maxRows <= ${a.maxRows}` : null,
                          a.column && a.maxNullRate != null
                            ? `${a.column} null <= ${Math.round(a.maxNullRate * 100)}%`
                            : null,
                          a.column && a.minDistinct != null ? `${a.column} distinct >= ${a.minDistinct}` : null,
                          a.maxSlicedWasserstein != null ? `max SW2 <= ${a.maxSlicedWasserstein}` : null,
                        ]
                          .filter(Boolean)
                          .join(' · ')}
                      </Table.Td>
                      <Table.Td ta="right">
                        {canEdit && (
                          <Group gap={4} justify="flex-end" wrap="nowrap">
                            <ActionIcon
                              size="sm"
                              variant="subtle"
                              color="indigo"
                              aria-label={`Edit assertion for ${a.table}`}
                              onClick={() => openEditAssertion(a, idx)}
                            >
                              <Pencil size={13} />
                            </ActionIcon>
                            <ActionIcon
                              className="sdg-danger-hover"
                              size="sm"
                              variant="subtle"
                              color="gray"
                              aria-label={`Delete assertion for ${a.table}`}
                              onClick={() =>
                                onConfigChange({ ...config, assertions: assertions.filter((_, i) => i !== idx) })
                              }
                            >
                              <Trash2 size={14} />
                            </ActionIcon>
                          </Group>
                        )}
                      </Table.Td>
                    </Table.Tr>
                  )
                )}
              </Table.Tbody>
            </Table>
          </StudioLedgerTable>
        </Stack>
      </section>

      {/* Active Business-Rule Verification Checks — Collapsible Disclosure Band */}
      <StudioDisclosureBand
        title="Active Business-Rule Verification Checks"
        icon={<ShieldCheck size={14} color="var(--mantine-color-indigo-5)" aria-hidden="true" />}
        badge={
          <Badge size="xs" variant="light" color={invariants.length > 0 ? 'indigo' : 'gray'}>
            {invariants.length}
          </Badge>
        }
        summary={
          invariants.length === 0 ? 'Auto-attached from Cross-Table Rules' : `${invariants.length} CI invariant checks`
        }
        defaultOpened={invariants.length > 0}
        rightActions={
          onOpenBusinessRules ? (
            <Button size="compact-xs" variant="default" onClick={onOpenBusinessRules}>
              Manage in Cross-Table Rules →
            </Button>
          ) : null
        }
      >
        {invariants.length === 0 ? (
          <Text size="xs" c="dimmed">
            No business-rule verification checks attached — enable Auto-Verify on rules in Cross-Table Rules to verify 0
            violations on every run.
          </Text>
        ) : (
          <section aria-label="Active Business-Rule Verification Checks" className="sdg-table-region">
            <Table striped highlightOnHover fz="xs">
              <Table.Thead>
                <Table.Tr>
                  <Table.Th scope="col">Verification Check</Table.Th>
                  <Table.Th scope="col">Type</Table.Th>
                  <Table.Th scope="col">Target</Table.Th>
                  <Table.Th scope="col">Condition</Table.Th>
                  <Table.Th scope="col" w={84} ta="right">
                    Actions
                  </Table.Th>
                </Table.Tr>
              </Table.Thead>
              <Table.Tbody>
                {withStableKeys(
                  invariants,
                  (inv) => `${inv.name ?? ''}|${inv.type}|${inv.table}|${inv.childTable ?? ''}`
                ).map(({ item: inv, key, index: idx }) => (
                  <Table.Tr key={key}>
                    <Table.Td fw={600}>{inv.name || `Check ${idx + 1}`}</Table.Td>
                    <Table.Td>
                      <Badge size="xs" color={INVARIANT_TYPE_LABELS[inv.type]?.color ?? 'indigo'} variant="light">
                        {INVARIANT_TYPE_LABELS[inv.type]?.label ?? inv.type}
                      </Badge>
                    </Table.Td>
                    <Table.Td ff="monospace">
                      {inv.table}
                      {inv.childTable ? ` → ${inv.childTable}` : ''}
                    </Table.Td>
                    <Table.Td c="dimmed">
                      {[
                        inv.when ? `when ${formatSpelToPlainEnglish(inv.when)}` : null,
                        inv.minCount != null ? `min ${inv.minCount}` : null,
                        inv.maxCount != null ? `max ${inv.maxCount}` : null,
                        inv.expression ? formatSpelToPlainEnglish(inv.expression) : null,
                        inv.firstMatchExpression
                          ? `starts with ${formatSpelToPlainEnglish(inv.firstMatchExpression)}`
                          : null,
                        inv.sumColumn
                          ? `SUM(${inv.sumColumn}) = ${inv.expectedTotalExpression ? formatSpelToPlainEnglish(inv.expectedTotalExpression) : inv.expectedTotal}`
                          : null,
                        inv.type === 'SCOPED_FK' && inv.localColumn && inv.matchColumn
                          ? `FK [${(inv.fkColumns ?? []).join(', ')}] matches ${inv.localColumn} = parent.${inv.matchColumn}`
                          : null,
                        inv.type === 'STATE_MACHINE'
                          ? `state col ${inv.stateColumn || 'status'}${inv.initialState ? ` starts at ${inv.initialState}` : ''}`
                          : null,
                        inv.type === 'NON_OVERLAPPING_RANGE' && inv.startColumn && inv.endColumn
                          ? `[${inv.startColumn} .. ${inv.endColumn}] max ${inv.maxConcurrent ?? 1} concurrent${inv.columns?.length ? ` per (${inv.columns.join(', ')})` : ''}`
                          : null,
                        inv.type !== 'NON_OVERLAPPING_RANGE' && inv.columns?.length
                          ? `columns: [${inv.columns.join(', ')}]`
                          : null,
                      ]
                        .filter(Boolean)
                        .join(' · ')}
                    </Table.Td>
                    <Table.Td ta="right">
                      {canEdit && (
                        <ActionIcon
                          className="sdg-danger-hover"
                          size={24}
                          variant="subtle"
                          color="gray"
                          aria-label={`Delete invariant ${inv.name || inv.type}`}
                          onClick={() =>
                            onConfigChange({ ...config, invariants: invariants.filter((_, i) => i !== idx) })
                          }
                        >
                          <Trash2 size={14} />
                        </ActionIcon>
                      )}
                    </Table.Td>
                  </Table.Tr>
                ))}
              </Table.Tbody>
            </Table>
          </section>
        )}
      </StudioDisclosureBand>

      <StudioDrawer
        opened={drawerOpen}
        onClose={() => {
          setDrawerOpen(false);
          setEditingIdx(null);
        }}
        tier="narrow"
        title={editingIdx != null ? 'Edit Quality-Gate Assertion' : 'Add Quality-Gate Assertion'}
        subtitle="Enforce row count, null-rate, or distinct-value thresholds in Quality Reports and CI builds."
        icon={<CheckCircle2 size={16} aria-hidden="true" />}
        footer={
          <>
            <Button
              size="xs"
              variant="default"
              onClick={() => {
                setDrawerOpen(false);
                setEditingIdx(null);
              }}
            >
              Cancel
            </Button>
            <Button
              size="xs"
              color="indigo"
              leftSection={
                editingIdx != null ? <Check size={13} aria-hidden="true" /> : <Plus size={13} aria-hidden="true" />
              }
              disabled={!asTable || !hasValidThreshold}
              onClick={handleSaveAssertion}
            >
              {editingIdx != null ? 'Save Assertion' : 'Add Assertion'}
            </Button>
          </>
        }
      >
        <Stack gap="sm">
          <TextInput
            size="xs"
            label="Assertion Name"
            placeholder="At least 50 orders"
            value={asName}
            onChange={(e) => setAsName(e.currentTarget.value)}
          />
          <Select
            size="xs"
            label="Table"
            placeholder="Select table"
            searchable
            data={tableOptions}
            value={asTable}
            onChange={(v) => {
              setAsTable(v);
              setAsCol(null);
            }}
          />
          <Group grow>
            <NumberInput size="xs" label="Min Rows" min={0} value={asMinRows} onChange={setAsMinRows} />
            <NumberInput size="xs" label="Max Rows" min={0} value={asMaxRows} onChange={setAsMaxRows} />
          </Group>
          <Select
            size="xs"
            label="Column (optional)"
            clearable
            searchable
            data={(selectedAsTableDef?.columns ?? []).map((c) => c.name)}
            value={asCol}
            onChange={setAsCol}
            disabled={!selectedAsTableDef}
          />
          <Group grow>
            <NumberInput
              size="xs"
              label="Max Null %"
              min={0}
              max={100}
              value={asMaxNullPct}
              onChange={setAsMaxNullPct}
              disabled={!asCol}
            />
            <NumberInput
              size="xs"
              label="Min Distinct"
              min={1}
              value={asMinDistinct}
              onChange={setAsMinDistinct}
              disabled={!asCol}
            />
          </Group>
          <NumberInput
            size="xs"
            label="Max Sliced Wasserstein (SW₂)"
            description="Multivariate distribution drift ceiling (e.g. 0.25)"
            min={0.01}
            step={0.05}
            decimalScale={3}
            value={asMaxSw2}
            onChange={setAsMaxSw2}
          />
          {asTable && !hasValidThreshold && (
            <Text size="xs" c="orange">
              Specify at least one threshold (Min/Max Rows, Max SW₂, or select a column and set Max Null % or Min
              Distinct) to save this assertion.
            </Text>
          )}
        </Stack>
      </StudioDrawer>
    </Stack>
  );
}
