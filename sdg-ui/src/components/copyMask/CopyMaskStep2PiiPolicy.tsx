import { useState } from 'react';
import {
  ActionIcon,
  Badge,
  Button,
  Grid,
  Group,
  NumberInput,
  Paper,
  Popover,
  ScrollArea,
  SegmentedControl,
  Select,
  SimpleGrid,
  Stack,
  Switch,
  Table,
  Text,
  TextInput,
  Tooltip,
} from '@mantine/core';
import { ArrowRight, KeyRound, Lock, Search, Settings2, Sparkles, Table2 } from 'lucide-react';
import { formatTableId, type FpeColumnConfig, type MaskingConfig, type MaskStrategy, type TableDef } from '../../types';
import { RuleExamplePopover } from '../RuleExamplePopover';
import { formatSqlType } from '../../utils/sqlTypeFormat';
import { guessDefaultMaskStrategy, isFpeStrategy, MASK_STRATEGIES } from './copyMaskConstants';
import { FpeTesterModal } from './FpeTesterModal';

interface CopyMaskStep2PiiPolicyProps {
  workspace: string;
  seed: number;
  maskSecret: string;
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
  onSetColumnFpe: (tableFq: string, colName: string, cfg: FpeColumnConfig | null) => void;
  onClearTableMasks: (tableFq: string) => void;
  onAutoDetectPii: () => void;
  onBack: () => void;
  onNext: () => void;
}

export function CopyMaskStep2PiiPolicy({
  workspace,
  seed,
  maskSecret,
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
  onSetColumnFpe,
  onClearTableMasks,
  onAutoDetectPii,
  onBack,
  onNext,
}: CopyMaskStep2PiiPolicyProps) {
  const [testerOpen, setTesterOpen] = useState(false);
  const [testerStrategy, setTesterStrategy] = useState<MaskStrategy>('FPE_FORMAT');
  const [testerCfg, setTesterCfg] = useState<FpeColumnConfig | null>(null);

  function openTester(strategy: MaskStrategy = 'FPE_FORMAT', cfg: FpeColumnConfig | null = null) {
    setTesterStrategy(strategy);
    setTesterCfg(cfg);
    setTesterOpen(true);
  }

  return (
    <Stack gap="md">
      <Group justify="space-between" align="flex-start" wrap="nowrap" gap="md">
        <div style={{ flex: 1, minWidth: 0 }}>
          <Group gap={6}>
            <Text size="sm" fw={700}>
              Per-Table PII Masking Policy
            </Text>
            <RuleExamplePopover ruleId="fpe-masking" />
          </Group>
          <Text size="xs" c="dimmed">
            Toggle masking per column and pick a strategy. Identical original values mask identically across every table
            via keyed HMAC-SHA256 or reversible bijective FPE (zero collisions, ideal for UNIQUE/PK/FK columns).
          </Text>
        </div>
        <Group gap="xs" wrap="nowrap" style={{ flexShrink: 0 }}>
          <Button
            size="xs"
            variant="default"
            leftSection={<KeyRound size={13} />}
            onClick={() => openTester('FPE_FORMAT', null)}
          >
            Test FPE
          </Button>
          {canEditPolicy && (
            <Button
              size="xs"
              variant="default"
              leftSection={<Sparkles size={13} />}
              loading={scanningPii}
              onClick={onAutoDetectPii}
            >
              Auto-Detect PII Columns
            </Button>
          )}
        </Group>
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
                          borderColor: isSelected ? 'var(--mantine-color-indigo-5)' : undefined,
                          background: isSelected ? 'var(--mantine-color-indigo-light)' : undefined,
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
                          <Badge
                            size="xs"
                            color={piiCount > 0 ? 'teal' : 'gray'}
                            variant={piiCount > 0 ? 'filled' : 'light'}
                          >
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
                    {canEditPolicy &&
                      Object.keys(masking.tables?.[formatTableId(selectedTableDef.id)] ?? {}).length > 0 && (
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
                        <Table.Th w={270}>Masking Strategy</Table.Th>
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
                                color="indigo"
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
                                  <Badge size="xs" color="orange" variant="light">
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
                              {formatSqlType(col)}
                            </Table.Td>
                            <Table.Td>
                              {activeStrategy ? (
                                <Group gap={4} wrap="nowrap">
                                  <Select
                                    size="xs"
                                    style={{ flex: 1, minWidth: 0 }}
                                    disabled={!canEditPolicy}
                                    searchable
                                    maxDropdownHeight={300}
                                    nothingFoundMessage="No matching strategy"
                                    data={MASK_STRATEGIES}
                                    value={activeStrategy}
                                    onChange={(v) => {
                                      if (v) onSetColumnMask(fq, col.name, v as MaskStrategy);
                                    }}
                                  />
                                  {isFpeStrategy(activeStrategy) &&
                                    (() => {
                                      const fpeCfg: FpeColumnConfig = masking.fpeOptions?.[fq]?.[col.name] ?? {};
                                      const hasCustom = Boolean(
                                        fpeCfg.tweak ||
                                          fpeCfg.preservePrefix != null ||
                                          fpeCfg.preserveSuffix != null ||
                                          fpeCfg.minValue != null ||
                                          fpeCfg.maxValue != null ||
                                          fpeCfg.preserveCheckDigit === false
                                      );
                                      const updateFpe = (partial: Partial<FpeColumnConfig>) => {
                                        const next: FpeColumnConfig = { ...fpeCfg, ...partial };
                                        const empty =
                                          !next.tweak &&
                                          next.preservePrefix == null &&
                                          next.preserveSuffix == null &&
                                          next.minValue == null &&
                                          next.maxValue == null &&
                                          next.preserveCheckDigit !== false;
                                        onSetColumnFpe(fq, col.name, empty ? null : next);
                                      };
                                      return (
                                        <Popover width={290} position="bottom-end" withArrow shadow="md">
                                          <Popover.Target>
                                            <Tooltip
                                              label={
                                                hasCustom
                                                  ? `FPE options (tweak: ${fpeCfg.tweak || activeStrategy})`
                                                  : 'Configure FPE tweak & prefix/suffix'
                                              }
                                            >
                                              <ActionIcon
                                                size="sm"
                                                variant={hasCustom ? 'light' : 'subtle'}
                                                color={hasCustom ? 'indigo' : 'gray'}
                                                aria-label={`Configure FPE options for ${col.name}`}
                                              >
                                                <Settings2 size={13} />
                                              </ActionIcon>
                                            </Tooltip>
                                          </Popover.Target>
                                          <Popover.Dropdown>
                                            <Stack gap="xs">
                                              <Group justify="space-between">
                                                <Group gap={4}>
                                                  <Text size="xs" fw={700}>
                                                    FPE Options · {col.name}
                                                  </Text>
                                                  <RuleExamplePopover
                                                    ruleId="fpe-masking"
                                                    zIndex={460}
                                                    withinPortal={false}
                                                  />
                                                </Group>
                                                <Badge size="xs" color="teal" variant="light">
                                                  Bijective
                                                </Badge>
                                              </Group>
                                              <TextInput
                                                size="xs"
                                                disabled={!canEditPolicy}
                                                label="Shared Tweak / Domain"
                                                description="Share one tweak across linked PK/FK columns so joins stay consistent."
                                                placeholder={activeStrategy}
                                                value={fpeCfg.tweak ?? ''}
                                                onChange={(e) => updateFpe({ tweak: e.currentTarget.value || null })}
                                              />
                                              {activeStrategy !== 'FPE_INTEGER' ? (
                                                <SimpleGrid cols={2} spacing="xs">
                                                  <NumberInput
                                                    size="xs"
                                                    disabled={!canEditPolicy}
                                                    label="Keep Prefix"
                                                    placeholder={activeStrategy === 'FPE_CREDIT_CARD' ? '6' : '0'}
                                                    min={0}
                                                    max={64}
                                                    value={fpeCfg.preservePrefix ?? ''}
                                                    onChange={(v) =>
                                                      updateFpe({ preservePrefix: typeof v === 'number' ? v : null })
                                                    }
                                                  />
                                                  <NumberInput
                                                    size="xs"
                                                    disabled={!canEditPolicy}
                                                    label="Keep Suffix"
                                                    placeholder="0"
                                                    min={0}
                                                    max={64}
                                                    value={fpeCfg.preserveSuffix ?? ''}
                                                    onChange={(v) =>
                                                      updateFpe({ preserveSuffix: typeof v === 'number' ? v : null })
                                                    }
                                                  />
                                                </SimpleGrid>
                                              ) : (
                                                <SimpleGrid cols={2} spacing="xs">
                                                  <NumberInput
                                                    size="xs"
                                                    disabled={!canEditPolicy}
                                                    label="Min Value (opt)"
                                                    placeholder="Auto"
                                                    value={fpeCfg.minValue ?? ''}
                                                    onChange={(v) =>
                                                      updateFpe({ minValue: typeof v === 'number' ? v : null })
                                                    }
                                                  />
                                                  <NumberInput
                                                    size="xs"
                                                    disabled={!canEditPolicy}
                                                    label="Max Value (opt)"
                                                    placeholder="Auto"
                                                    value={fpeCfg.maxValue ?? ''}
                                                    onChange={(v) =>
                                                      updateFpe({ maxValue: typeof v === 'number' ? v : null })
                                                    }
                                                  />
                                                </SimpleGrid>
                                              )}
                                              {(activeStrategy === 'FPE_CREDIT_CARD' ||
                                                activeStrategy === 'FPE_IBAN') && (
                                                <Switch
                                                  size="xs"
                                                  color="indigo"
                                                  disabled={!canEditPolicy}
                                                  label={
                                                    activeStrategy === 'FPE_CREDIT_CARD'
                                                      ? 'Keep valid Luhn check digit'
                                                      : 'Keep valid mod-97 check digits'
                                                  }
                                                  checked={fpeCfg.preserveCheckDigit ?? true}
                                                  onChange={(e) =>
                                                    updateFpe({ preserveCheckDigit: e.currentTarget.checked })
                                                  }
                                                />
                                              )}
                                              <Group justify="space-between">
                                                {canEditPolicy && hasCustom ? (
                                                  <Button
                                                    size="compact-xs"
                                                    variant="subtle"
                                                    color="gray"
                                                    onClick={() => onSetColumnFpe(fq, col.name, null)}
                                                  >
                                                    Reset
                                                  </Button>
                                                ) : (
                                                  <span />
                                                )}
                                                <Button
                                                  size="compact-xs"
                                                  variant="default"
                                                  leftSection={<KeyRound size={11} />}
                                                  onClick={() => openTester(activeStrategy, fpeCfg)}
                                                >
                                                  Test this rule
                                                </Button>
                                              </Group>
                                            </Stack>
                                          </Popover.Dropdown>
                                        </Popover>
                                      );
                                    })()}
                                </Group>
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
        <Button rightSection={<ArrowRight size={14} />} color="indigo" onClick={onNext}>
          Next: Dry-Run Preview
        </Button>
      </Group>

      <FpeTesterModal
        opened={testerOpen}
        workspace={workspace}
        seed={seed}
        maskSecret={maskSecret}
        initialStrategy={testerStrategy}
        initialConfig={testerCfg}
        onClose={() => setTesterOpen(false)}
      />
    </Stack>
  );
}
