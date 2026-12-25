import {
  ActionIcon,
  Badge,
  Button,
  Divider,
  Group,
  NumberInput,
  Paper,
  Select,
  Stack,
  Table,
  Text,
  TextInput,
  Title,
} from '@mantine/core';
import { Plus, ShieldCheck, Trash2 } from 'lucide-react';
import { useState } from 'react';
import { type AssertionConfig, formatTableId, type ProjectConfig, type SchemaResponse } from '../../types';
import { withStableKeys } from '../../utils/listKeys';
import { INVARIANT_TYPE_LABELS } from '../RuleExamplePopover';
import { formatSpelToPlainEnglish } from '../VisualConditionBuilder';

interface QualityGatesSectionProps {
  schema: SchemaResponse;
  config: ProjectConfig;
  canEdit: boolean;
  onConfigChange: (updated: ProjectConfig) => void;
  onOpenBusinessRules?: () => void;
}

export function QualityGatesSection({
  schema,
  config,
  canEdit,
  onConfigChange,
  onOpenBusinessRules,
}: QualityGatesSectionProps) {
  const [showAssertionForm, setShowAssertionForm] = useState(false);

  // New quality assertion state
  const [asName, setAsName] = useState('');
  const [asTable, setAsTable] = useState<string | null>(null);
  const [asMinRows, setAsMinRows] = useState<number | string>('');
  const [asMaxRows, setAsMaxRows] = useState<number | string>('');
  const [asCol, setAsCol] = useState<string | null>(null);
  const [asMaxNullPct, setAsMaxNullPct] = useState<number | string>('');
  const [asMinDistinct, setAsMinDistinct] = useState<number | string>('');

  const assertions = config.assertions ?? [];
  const invariants = config.invariants ?? [];
  const tableOptions = schema.tables.map((t) => formatTableId(t.id));
  const selectedAsTableDef = schema.tables.find((t) => formatTableId(t.id) === asTable);

  function handleAddAssertion() {
    if (!asTable) return;
    const next: AssertionConfig = {
      name: asName.trim() || `Check ${asTable}`,
      table: asTable,
      column: asCol || undefined,
      minRows: asMinRows !== '' ? Number(asMinRows) : undefined,
      maxRows: asMaxRows !== '' ? Number(asMaxRows) : undefined,
      maxNullRate: asMaxNullPct !== '' ? Number(asMaxNullPct) / 100 : undefined,
      minDistinct: asMinDistinct !== '' ? Number(asMinDistinct) : undefined,
    };
    onConfigChange({ ...config, assertions: [...assertions, next] });
    setAsName('');
    setAsMinRows('');
    setAsMaxRows('');
    setAsCol(null);
    setAsMaxNullPct('');
    setAsMinDistinct('');
  }

  function handleQuickMinRowsGate(tableFq: string) {
    onConfigChange({
      ...config,
      assertions: [...assertions, { name: `Non-empty ${tableFq}`, table: tableFq, minRows: 1 }],
    });
  }

  return (
    <Stack gap="lg">
      {/* Quality-Gate Assertions for CI/CD */}
      <section aria-label="Quality-Gate Assertions">
        <Stack gap="sm">
          <Group justify="space-between" align="flex-start" wrap="wrap" gap="xs">
            <div style={{ minWidth: 0 }}>
              <Group gap="xs">
                <ShieldCheck size={15} color="var(--mantine-color-teal-5)" aria-hidden="true" />
                <Title order={5}>Quality-Gate Assertions ({assertions.length})</Title>
              </Group>
              <Text size="xs" c="dimmed" mt={2}>
                Row-count, null-rate, and distinct-value thresholds evaluated on every run and enforced by{' '}
                <code>sdg-cli</code> in CI.
              </Text>
            </div>
            {canEdit && assertions.length === 0 && !showAssertionForm && (
              <Button
                size="xs"
                variant="light"
                color="teal"
                leftSection={<Plus size={13} aria-hidden="true" />}
                onClick={() => setShowAssertionForm(true)}
              >
                Add Quality Assertion
              </Button>
            )}
          </Group>

          {assertions.length > 0 && (
            <Table striped withTableBorder fz="xs">
              <Table.Thead>
                <Table.Tr>
                  <Table.Th>Name</Table.Th>
                  <Table.Th>Table</Table.Th>
                  <Table.Th>Checks</Table.Th>
                  <Table.Th w={48} />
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
                        ]
                          .filter(Boolean)
                          .join(' · ')}
                      </Table.Td>
                      <Table.Td>
                        <ActionIcon
                          className="sdg-danger-hover"
                          size={24}
                          variant="subtle"
                          color="gray"
                          aria-label={`Delete assertion for ${a.table}`}
                          onClick={() =>
                            onConfigChange({ ...config, assertions: assertions.filter((_, i) => i !== idx) })
                          }
                        >
                          <Trash2 size={14} />
                        </ActionIcon>
                      </Table.Td>
                    </Table.Tr>
                  )
                )}
              </Table.Tbody>
            </Table>
          )}

          {assertions.length === 0 && !showAssertionForm ? (
            <Paper
              px="sm"
              py="xs"
              radius="md"
              style={{ background: 'var(--sdg-surface-subtle)', border: '1px solid var(--sdg-border)' }}
            >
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
            </Paper>
          ) : (
            <Paper
              p="sm"
              radius="md"
              style={{ background: 'var(--sdg-surface-subtle)', border: '1px solid var(--sdg-border)' }}
            >
              <Group align="flex-end" gap="xs" wrap="wrap">
                <TextInput
                  size="xs"
                  label="Assertion Name"
                  placeholder="At least 50 orders"
                  w={170}
                  value={asName}
                  onChange={(e) => setAsName(e.currentTarget.value)}
                />
                <Select
                  size="xs"
                  label="Table"
                  placeholder="Select table"
                  searchable
                  w={210}
                  data={tableOptions}
                  value={asTable}
                  onChange={(v) => {
                    setAsTable(v);
                    setAsCol(null);
                  }}
                />
                <NumberInput size="xs" label="Min Rows" w={95} min={0} value={asMinRows} onChange={setAsMinRows} />
                <NumberInput size="xs" label="Max Rows" w={95} min={0} value={asMaxRows} onChange={setAsMaxRows} />
                <Select
                  size="xs"
                  label="Column (opt)"
                  clearable
                  w={140}
                  data={(selectedAsTableDef?.columns ?? []).map((c) => c.name)}
                  value={asCol}
                  onChange={setAsCol}
                  disabled={!selectedAsTableDef}
                />
                <NumberInput
                  size="xs"
                  label="Max Null %"
                  w={90}
                  min={0}
                  max={100}
                  value={asMaxNullPct}
                  onChange={setAsMaxNullPct}
                  disabled={!asCol}
                />
                <NumberInput
                  size="xs"
                  label="Min Distinct"
                  w={100}
                  min={1}
                  value={asMinDistinct}
                  onChange={setAsMinDistinct}
                  disabled={!asCol}
                />
                <Button
                  size="xs"
                  variant="light"
                  color="teal"
                  leftSection={<Plus size={13} aria-hidden="true" />}
                  disabled={!asTable}
                  onClick={handleAddAssertion}
                >
                  Add Assertion
                </Button>
                {assertions.length === 0 && (
                  <Button size="xs" variant="subtle" color="gray" onClick={() => setShowAssertionForm(false)}>
                    Cancel
                  </Button>
                )}
              </Group>
            </Paper>
          )}
        </Stack>
      </section>

      <Divider />

      {/* Active Business-Rule Verification Checks */}
      <section aria-label="Active Business-Rule Verification Checks">
        <Stack gap="sm">
          <Group justify="space-between" align="center" wrap="wrap" gap="xs">
            <div style={{ minWidth: 0 }}>
              <Group gap="xs">
                <ShieldCheck size={15} color="var(--mantine-color-indigo-5)" aria-hidden="true" />
                <Title order={5}>Active Business-Rule Verification Checks ({invariants.length})</Title>
              </Group>
              <Text size="xs" c="dimmed" mt={2}>
                {invariants.length === 0
                  ? 'No business-rule verification checks attached — enable Auto-Verify on rules in Cross-Table Rules.'
                  : 'Automatically verified after every generation run in the Quality Report & CI pipeline.'}
              </Text>
            </div>
            {onOpenBusinessRules && (
              <Button size="xs" variant="default" onClick={onOpenBusinessRules}>
                Manage in Business Rules →
              </Button>
            )}
          </Group>

          {invariants.length > 0 && (
            <Table striped withTableBorder fz="xs">
              <Table.Thead>
                <Table.Tr>
                  <Table.Th>Verification Check</Table.Th>
                  <Table.Th>Type</Table.Th>
                  <Table.Th>Target</Table.Th>
                  <Table.Th>Condition</Table.Th>
                  <Table.Th w={48} />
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
                    <Table.Td>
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
                    </Table.Td>
                  </Table.Tr>
                ))}
              </Table.Tbody>
            </Table>
          )}
        </Stack>
      </section>
    </Stack>
  );
}
