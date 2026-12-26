import { ActionIcon, Button, Card, Group, NumberInput, Select, SimpleGrid, Stack, Text } from '@mantine/core';
import { Plus, Trash2 } from 'lucide-react';
import type { BracketTier, ColumnDef, ColumnRuleConfig, TableDef } from '../../types';
import { useStableRowIds } from '../../utils/listKeys';

const DEFAULT_BRACKETS: BracketTier[] = [
  { upTo: 1000, rate: 0.05, flatFee: 0 },
  { upTo: null, rate: 0.1, flatFee: 0 },
];

export function defaultTieredBrackets(): BracketTier[] {
  return DEFAULT_BRACKETS.map((b) => ({ ...b }));
}

export function TieredBracketControls({
  col,
  rule,
  table,
  onPatch,
}: {
  col: ColumnDef;
  rule: ColumnRuleConfig;
  table: TableDef;
  onPatch: (patch: Partial<ColumnRuleConfig>) => void;
}) {
  const brackets: BracketTier[] = rule.brackets && rule.brackets.length > 0 ? rule.brackets : DEFAULT_BRACKETS;
  const rowIds = useStableRowIds(brackets.length, 'bracket');
  const numericCols = table.columns
    .filter(
      (c) =>
        c.name !== col.name && !c.systemManaged && ['INTEGER', 'BIGINT', 'DECIMAL', 'DOUBLE'].includes(c.logicalType)
    )
    .map((c) => c.name);
  const inputOptions =
    numericCols.length > 0 ? numericCols : table.columns.filter((c) => c.name !== col.name).map((c) => c.name);

  const saveBrackets = (next: BracketTier[]) => onPatch({ brackets: next });

  return (
    <Stack gap="xs">
      <Text size="xs" c="dimmed">
        Compute progressive marginal slabs over a numeric input column (e.g. income tax, tiered commission, or volume
        discount fees). Leave <strong>Up To</strong> blank for the open-ended top bracket.
      </Text>
      <Select
        size="xs"
        label="Input Column"
        placeholder="Select numeric column"
        data={inputOptions}
        value={rule.inputColumn ?? null}
        onChange={(v) => onPatch({ inputColumn: v ?? undefined })}
      />
      <Group justify="space-between">
        <Text size="xs" fw={600} c="dimmed">
          Marginal Brackets ({brackets.length})
        </Text>
        <Button
          size="compact-xs"
          variant="light"
          leftSection={<Plus size={12} aria-hidden="true" />}
          onClick={() => saveBrackets([...brackets, { upTo: null, rate: 0.15, flatFee: 0 }])}
        >
          Add Bracket
        </Button>
      </Group>
      {brackets.map((tier, idx) => (
        <Card key={rowIds.ids[idx]} withBorder p="xs" radius="sm">
          <Group align="flex-end" gap="xs" wrap="nowrap">
            <SimpleGrid cols={3} spacing="xs" style={{ flex: 1 }}>
              <NumberInput
                size="xs"
                label={`Slab ${idx + 1} Up To (blank = ∞)`}
                placeholder="Open-ended"
                value={tier.upTo ?? ''}
                onChange={(val) => {
                  const next = brackets.map((item, i) =>
                    i === idx ? { ...item, upTo: val === '' ? null : Number(val) } : item
                  );
                  saveBrackets(next);
                }}
              />
              <NumberInput
                size="xs"
                label="Marginal Rate"
                step={0.01}
                decimalScale={6}
                value={tier.rate ?? 0}
                onChange={(val) => {
                  const next = brackets.map((item, i) =>
                    i === idx ? { ...item, rate: val === '' ? 0 : Number(val) } : item
                  );
                  saveBrackets(next);
                }}
              />
              <NumberInput
                size="xs"
                label="Flat Fee (opt)"
                step={1}
                decimalScale={4}
                value={tier.flatFee ?? 0}
                onChange={(val) => {
                  const next = brackets.map((item, i) =>
                    i === idx ? { ...item, flatFee: val === '' ? 0 : Number(val) } : item
                  );
                  saveBrackets(next);
                }}
              />
            </SimpleGrid>
            <ActionIcon
              className="sdg-danger-hover"
              size="sm"
              variant="subtle"
              color="gray"
              aria-label="Remove bracket"
              disabled={brackets.length <= 1}
              onClick={() => {
                rowIds.removeAt(idx);
                saveBrackets(brackets.filter((_, i) => i !== idx));
              }}
            >
              <Trash2 size={13} aria-hidden="true" />
            </ActionIcon>
          </Group>
        </Card>
      ))}
    </Stack>
  );
}
