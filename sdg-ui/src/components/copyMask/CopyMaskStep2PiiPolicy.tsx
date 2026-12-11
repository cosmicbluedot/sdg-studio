import {
  Badge,
  Button,
  Grid,
  Group,
  Paper,
  ScrollArea,
  SegmentedControl,
  Select,
  Stack,
  Switch,
  Table,
  Text,
  TextInput,
} from '@mantine/core';
import { ArrowRight, Lock, Search, Sparkles, Table2 } from 'lucide-react';
import { formatTableId, type MaskingConfig, type MaskStrategy, type TableDef } from '../../types';
import { guessDefaultMaskStrategy, MASK_STRATEGIES } from './copyMaskConstants';

interface CopyMaskStep2PiiPolicyProps {
  scopedTablesForSource: TableDef[];
  filteredPiiTables: TableDef[];
  selectedTableDef: TableDef | null;
  activePiiTable: string | null;
  masking: MaskingConfig;
  piiTableSearch: string;
  piiTableFilter: 'selected' | 'all' | 'pii';
  scanningPii: boolean;
  canEditPolicy?: boolean;
  savedMaskingTables?: Record<string, Record<string, MaskStrategy>>;
  migrationScopeResolved: { ids: Set<string>; fkParentIds: Set<string>; isSubset: boolean };
  onSearchChange: (val: string) => void;
  onFilterChange: (val: 'selected' | 'all' | 'pii') => void;
  onSelectTable: (fq: string) => void;
  onSetColumnMask: (tableFq: string, colName: string, strategy: MaskStrategy | null) => void;
  onClearTableMasks: (tableFq: string) => void;
  onAutoDetectPii: () => void;
  onBack: () => void;
  onNext: () => void;
}

export function CopyMaskStep2PiiPolicy({
  scopedTablesForSource,
  filteredPiiTables,
  selectedTableDef,
  activePiiTable,
  masking,
  piiTableSearch,
  piiTableFilter,
  scanningPii,
  canEditPolicy = true,
  savedMaskingTables = {},
  migrationScopeResolved,
  onSearchChange,
  onFilterChange,
  onSelectTable,
  onSetColumnMask,
  onClearTableMasks,
  onAutoDetectPii,
  onBack,
  onNext,
}: CopyMaskStep2PiiPolicyProps) {
  return (
    <Stack gap="md">
      <Group justify="space-between" align="flex-start" wrap="nowrap" gap="md">
        <div style={{ flex: 1, minWidth: 0 }}>
          <Text size="sm" fw={700}>
            Per-Table PII Masking Policy
          </Text>
          <Text size="xs" c="dimmed">
            Toggle masking per column and pick a strategy. Identical original values mask identically across every table via keyed HMAC-SHA256.
          </Text>
        </div>
        {canEditPolicy && (
          <Button
            size="xs"
            variant="light"
            color="teal"
            style={{ flexShrink: 0 }}
            leftSection={<Sparkles size={13} />}
            loading={scanningPii}
            onClick={onAutoDetectPii}
          >
            Auto-Detect PII Columns
          </Button>
        )}
      </Group>

      <Grid gutter="md" align="flex-start">
        <Grid.Col span={{ base: 12, md: 4 }}>
          <Paper withBorder p="sm" radius="md">
            <Stack gap="xs">
              <TextInput
                size="xs"
                placeholder="Filter tables..."
                leftSection={<Search size={12} />}
                value={piiTableSearch}
                onChange={(e) => onSearchChange(e.currentTarget.value)}
              />
              <SegmentedControl
                size="xs"
                value={piiTableFilter}
                onChange={(v) => onFilterChange(v as 'selected' | 'all' | 'pii')}
                data={[
                  { value: 'selected', label: `In Scope (${migrationScopeResolved.ids.size})` },
                  ...(migrationScopeResolved.isSubset
                    ? [{ value: 'all', label: `All (${scopedTablesForSource.length})` }]
                    : []),
                  { value: 'pii', label: 'Has PII' },
                ]}
              />
              <ScrollArea mah={420}>
                <Stack gap={4}>
                  {filteredPiiTables.map((t) => {
                    const fq = formatTableId(t.id);
                    const piiCount = Object.keys(masking.tables?.[fq] ?? {}).length;
                    const isSelected = activePiiTable === fq;
                    const isAutoFkParent = migrationScopeResolved.fkParentIds.has(fq);
                    return (
                      <Paper
                        key={fq}
                        withBorder
                        p="xs"
                        radius="sm"
                        onClick={() => onSelectTable(fq)}
                        style={{
                          cursor: 'pointer',
                          borderColor: isSelected ? 'var(--mantine-color-teal-5)' : undefined,
                          background: isSelected ? 'var(--mantine-color-teal-light)' : undefined,
                        }}
                      >
                        <Group justify="space-between" wrap="nowrap" gap={6}>
                          <Group gap={6} wrap="nowrap" style={{ minWidth: 0 }}>
                            <Table2 size={13} />
                            <Text size="xs" fw={600} ff="monospace" truncate>
                              {t.id.schema ? `${t.id.schema}.${t.id.name}` : t.id.name}
                            </Text>
                            {isAutoFkParent && (
                              <Badge size="xs" color="indigo" variant="light">
                                FK Parent
                              </Badge>
                            )}
                          </Group>
                          <Badge size="xs" color={piiCount > 0 ? 'teal' : 'gray'} variant={piiCount > 0 ? 'filled' : 'light'}>
                            {piiCount} PII
                          </Badge>
                        </Group>
                      </Paper>
                    );
                  })}
                </Stack>
              </ScrollArea>
            </Stack>
          </Paper>
        </Grid.Col>

        <Grid.Col span={{ base: 12, md: 8 }}>
          <Paper withBorder p="sm" radius="md" h="100%">
            {!selectedTableDef ? (
              <Text size="xs" c="dimmed" ta="center" py="xl">
                Select a table on the left to configure its PII columns.
              </Text>
            ) : (
              <Stack gap="sm">
                <Group justify="space-between" wrap="wrap">
                  <Group gap="xs">
                    <Text size="sm" fw={700} ff="monospace">
                      {formatTableId(selectedTableDef.id)}
                    </Text>
                    <Badge size="xs" variant="light">
                      {selectedTableDef.columns.length} columns
                    </Badge>
                  </Group>
                  <Group gap="xs">
                    {canEditPolicy && Object.keys(masking.tables?.[formatTableId(selectedTableDef.id)] ?? {}).length > 0 && (
                      <Button
                        size="compact-xs"
                        variant="light"
                        color="red"
                        onClick={() => onClearTableMasks(formatTableId(selectedTableDef.id))}
                      >
                        Clear Table Masks
                      </Button>
                    )}
                    <Text size="xs" c="dimmed">
                      PKs &amp; FKs stay unmasked by default
                    </Text>
                  </Group>
                </Group>

                <ScrollArea mah={420}>
                  <Table striped withTableBorder fz="xs">
                    <Table.Thead>
                      <Table.Tr>
                        <Table.Th w={52}>Mask</Table.Th>
                        <Table.Th>Column</Table.Th>
                        <Table.Th>SQL Type</Table.Th>
                        <Table.Th w={230}>Masking Strategy</Table.Th>
                      </Table.Tr>
                    </Table.Thead>
                    <Table.Tbody>
                      {selectedTableDef.columns.map((col) => {
                        const fq = formatTableId(selectedTableDef.id);
                        const activeStrategy = masking.tables?.[fq]?.[col.name] ?? null;
                        const isPk = selectedTableDef.primaryKeyColumns.some(
                          (p) => p.toUpperCase() === col.name.toUpperCase()
                        );
                        const isFk = selectedTableDef.foreignKeys.some((fk) =>
                          fk.sourceColumns.some((sc) => sc.toUpperCase() === col.name.toUpperCase())
                        );
                        const isSystem = col.computed || col.temporal;
                        const isPolicyLocked = !canEditPolicy && Boolean(savedMaskingTables?.[fq]?.[col.name]);

                        return (
                          <Table.Tr key={col.name}>
                            <Table.Td>
                              <Switch
                                size="xs"
                                color="teal"
                                disabled={isSystem || isPolicyLocked || (!canEditPolicy && activeStrategy === null)}
                                checked={activeStrategy !== null}
                                onChange={(e) => {
                                  if (e.currentTarget.checked) {
                                    onSetColumnMask(fq, col.name, guessDefaultMaskStrategy(col));
                                  } else {
                                    onSetColumnMask(fq, col.name, null);
                                  }
                                }}
                              />
                            </Table.Td>
                            <Table.Td>
                              <Group gap={6} wrap="nowrap">
                                <Text size="xs" ff="monospace" fw={activeStrategy ? 700 : 500}>
                                  {col.name}
                                </Text>
                                {isPolicyLocked && (
                                  <Badge size="xs" color="teal" variant="light" leftSection={<Lock size={9} />}>
                                    Policy Locked
                                  </Badge>
                                )}
                                {isPk && (
                                  <Badge size="xs" color="yellow" variant="light">
                                    PK
                                  </Badge>
                                )}
                                {isFk && (
                                  <Badge size="xs" color="indigo" variant="light">
                                    FK
                                  </Badge>
                                )}
                                {isSystem && (
                                  <Badge size="xs" color="gray" variant="light">
                                    DB Managed
                                  </Badge>
                                )}
                              </Group>
                            </Table.Td>
                            <Table.Td ff="monospace" c="dimmed">
                              {col.rawSqlType}
                            </Table.Td>
                            <Table.Td>
                              {activeStrategy ? (
                                <Select
                                  size="xs"
                                  disabled={!canEditPolicy}
                                  data={MASK_STRATEGIES}
                                  value={activeStrategy}
                                  onChange={(v) => {
                                    if (v) onSetColumnMask(fq, col.name, v as MaskStrategy);
                                  }}
                                />
                              ) : (
                                <Text size="xs" c="dimmed">
                                  Keep original
                                </Text>
                              )}
                            </Table.Td>
                          </Table.Tr>
                        );
                      })}
                    </Table.Tbody>
                  </Table>
                </ScrollArea>
              </Stack>
            )}
          </Paper>
        </Grid.Col>
      </Grid>

      <Group justify="space-between">
        <Button variant="default" size="xs" onClick={onBack}>
          Back
        </Button>
        <Button rightSection={<ArrowRight size={14} />} color="teal" onClick={onNext}>
          Next: Dry-Run Preview
        </Button>
      </Group>
    </Stack>
  );
}
