import {
  ActionIcon,
  Badge,
  Button,
  Card,
  Group,
  NumberInput,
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
import { EmptyState } from '../ui/EmptyState';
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

  return (
    <>
      {/* Quality-Gate Assertions for CI/CD */}
      <Card withBorder padding="md">
        <Stack gap="md">
          <div>
            <Group gap="xs">
              <ShieldCheck size={17} color="var(--mantine-color-teal-6)" />
              <Title order={5}>Quality-Gate Assertions ({assertions.length})</Title>
            </Group>
            <Text size="xs" c="dimmed">
              Evaluated after every generation run in the Quality Report — and causes <code>sdg-cli</code> to fail CI
              builds if any assertion is violated.
            </Text>
          </div>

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
            <EmptyState
              compact
              icon={<ShieldCheck size={16} />}
              title="No quality-gate assertions configured"
              description="Add row-count, null-rate, or distinct-value thresholds enforced in Quality Reports and CI builds."
              action={
                canEdit ? (
                  <Button
                    size="xs"
                    variant="light"
                    leftSection={<Plus size={13} />}
                    onClick={() => setShowAssertionForm(true)}
                  >
                    Add Quality Assertion
                  </Button>
                ) : undefined
              }
            />
          ) : (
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
                leftSection={<Plus size={13} />}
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
          )}
        </Stack>
      </Card>

      {/* Active Business-Rule Verification Checks (managed from Business Rules & Lifecycles) */}
      <Card withBorder padding="md">
        <Stack gap="md">
          <Group justify="space-between" align="flex-start" wrap="wrap" gap="xs">
            <div>
              <Group gap="xs">
                <ShieldCheck size={17} color="var(--mantine-color-indigo-6)" />
                <Title order={5}>Active Business-Rule Verification Checks ({invariants.length})</Title>
              </Group>
              <Text size="xs" c="dimmed">
                Automatically verified after every generation run in the Quality Report &amp; CI pipeline. Create or
                edit rules in <strong>Business Rules &amp; Lifecycles</strong> — checks are attached automatically.
              </Text>
            </div>
            {onOpenBusinessRules && (
              <Button size="xs" variant="light" color="indigo" onClick={onOpenBusinessRules}>
                Manage in Business Rules →
              </Button>
            )}
          </Group>

          {invariants.length === 0 ? (
            <EmptyState
              compact
              icon={<ShieldCheck size={16} />}
              title="No business-rule verification checks attached"
              description="Add rules in Business Rules & Lifecycles with Auto-Verify enabled to check them on every run."
            />
          ) : (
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
      </Card>
    </>
  );
}
