import {
  Badge,
  Button,
  Group,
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
  UnstyledButton,
} from '@mantine/core';
import { KeyRound, Lock, Search, Sparkles, Table2 } from 'lucide-react';
import { useMemo, useState } from 'react';
import type { PiiPolicyReport } from '../../api/runsApi';
import { useVirtualRows } from '../../hooks/useVirtualRows';
import { type FpeColumnConfig, formatTableId, type MaskingConfig, type MaskStrategy, type TableDef } from '../../types';
import { formatSqlType } from '../../utils/sqlTypeFormat';
import { RuleExamplePopover } from '../RuleExamplePopover';
import { CopyMaskFpeOptionsPopover } from './CopyMaskFpeOptionsPopover';
import { type AutoMaskFindingTarget, CopyMaskPiiMatrix } from './CopyMaskPiiMatrix';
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
  piiTableFilter: 'selected' | 'all' | 'pii' | 'blockers';
  blockerCount?: number;
  scanningPii: boolean;
  canEditPolicy?: boolean;
  savedMaskingTables?: Record<string, Record<string, MaskStrategy>>;
  migrationScopeResolved: { ids: Set<string>; fkParentIds: Set<string>; isSubset: boolean };
  policyReport?: PiiPolicyReport | null;
  policyReportLoading?: boolean;
  onSearchChange: (val: string) => void;
  onFilterChange: (val: 'selected' | 'all' | 'pii' | 'blockers') => void;
  onSelectTable: (fq: string) => void;
  onSelectTableFromMatrix?: (fq: string) => void;
  onAutoMaskUnmasked?: (targets: AutoMaskFindingTarget[]) => void;
  onSetColumnMask: (tableFq: string, colName: string, strategy: MaskStrategy | null) => void;
  onSetColumnFpe: (tableFq: string, colName: string, cfg: FpeColumnConfig | null) => void;
  onClearTableMasks: (tableFq: string) => void;
  onAutoDetectPii: () => void;
}

function formatCleanTableTitle(id: TableDef['id']): string {
  return id.schema ? `${id.schema}.${id.name}` : id.name;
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
  blockerCount = 0,
  scanningPii,
  canEditPolicy = true,
  savedMaskingTables = {},
  migrationScopeResolved,
  policyReport = null,
  policyReportLoading = false,
  onSearchChange,
  onFilterChange,
  onSelectTable,
  onSelectTableFromMatrix,
  onAutoMaskUnmasked,
  onSetColumnMask,
  onSetColumnFpe,
  onClearTableMasks,
  onAutoDetectPii,
}: CopyMaskStep2PiiPolicyProps) {
  const [testerOpen, setTesterOpen] = useState(false);
  const [testerStrategy, setTesterStrategy] = useState<MaskStrategy>('FPE_FORMAT');
  const [testerCfg, setTesterCfg] = useState<FpeColumnConfig | null>(null);

  const selectedColumns = useMemo(() => selectedTableDef?.columns ?? [], [selectedTableDef]);
  const { containerRef, virtualItems, topSpacerHeight, bottomSpacerHeight, isVirtualized, onScroll } = useVirtualRows<
    TableDef['columns'][number],
    HTMLElement
  >({
    items: selectedColumns,
    itemHeight: 46,
    containerHeight: 460,
    overscan: 6,
    threshold: 60,
  });

  const knownTableFqs = useMemo(() => scopedTablesForSource.map((t) => formatTableId(t.id)), [scopedTablesForSource]);
  const hasMultiDs = useMemo(() => {
    const sources = new Set(scopedTablesForSource.map((t) => t.id.dataSource).filter(Boolean));
    return sources.size > 1;
  }, [scopedTablesForSource]);

  const unmaskedByTable = useMemo(() => {
    const counts = new Map<string, number>();
    for (const f of policyReport?.findings ?? []) {
      if (f.status !== 'UNMASKED_BLOCKER') continue;
      const key = f.table.toUpperCase();
      counts.set(key, (counts.get(key) ?? 0) + 1);
      const bareKey = key.includes('::') ? key.split('::').slice(1).join('::') : key;
      if (bareKey !== key) counts.set(bareKey, (counts.get(bareKey) ?? 0) + 1);
    }
    return counts;
  }, [policyReport]);

  function getTableUnmaskedCount(t: TableDef): number {
    const fqKey = formatTableId(t.id).toUpperCase();
    const cleanKey = formatCleanTableTitle(t.id).toUpperCase();
    return unmaskedByTable.get(fqKey) ?? unmaskedByTable.get(cleanKey) ?? 0;
  }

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
            leftSection={<KeyRound size={13} aria-hidden="true" />}
            onClick={() => openTester('FPE_FORMAT', null)}
          >
            Test FPE
          </Button>
          {canEditPolicy && (
            <Button
              size="xs"
              variant="default"
              leftSection={<Sparkles size={13} aria-hidden="true" />}
              loading={scanningPii}
              onClick={onAutoDetectPii}
            >
              Auto-Detect PII Columns
            </Button>
          )}
        </Group>
      </Group>

      <CopyMaskPiiMatrix
        report={policyReport}
        loading={policyReportLoading}
        activeTable={activePiiTable}
        knownTables={knownTableFqs}
        canEdit={canEditPolicy}
        onSelectTable={onSelectTableFromMatrix ?? onSelectTable}
        onAutoMaskUnmasked={onAutoMaskUnmasked ?? (() => undefined)}
      />

      <Stack gap="md">
        <Paper withBorder p="sm" radius="md">
          <Stack gap="xs">
            <Group justify="space-between" wrap="wrap" gap="xs">
              <TextInput
                size="xs"
                w={{ base: '100%', sm: 240 }}
                placeholder="Filter tables..."
                leftSection={<Search size={12} aria-hidden="true" />}
                value={piiTableSearch}
                onChange={(e) => onSearchChange(e.currentTarget.value)}
              />
              <SegmentedControl
                size="xs"
                value={piiTableFilter}
                onChange={(v) => onFilterChange(v as 'selected' | 'all' | 'pii' | 'blockers')}
                data={[
                  { value: 'selected', label: `In Scope (${migrationScopeResolved.ids.size})` },
                  ...(migrationScopeResolved.isSubset
                    ? [{ value: 'all', label: `All (${scopedTablesForSource.length})` }]
                    : []),
                  { value: 'pii', label: 'Has PII' },
                  ...(blockerCount > 0 ? [{ value: 'blockers', label: `Blockers (${blockerCount})` }] : []),
                ]}
              />
            </Group>
            <ScrollArea.Autosize mah={220} offsetScrollbars="y">
              {filteredPiiTables.length === 0 ? (
                <Text size="xs" c="dimmed" ta="center" py="md">
                  No tables match this filter.
                </Text>
              ) : (
                <SimpleGrid cols={{ base: 1, sm: 2, lg: 3 }} spacing="xs">
                  {filteredPiiTables.map((t) => {
                    const fq = formatTableId(t.id);
                    const cleanTitle = formatCleanTableTitle(t.id);
                    const maskedCount = Object.keys(masking.tables?.[fq] ?? {}).length;
                    const tableUnmaskedCount = getTableUnmaskedCount(t);
                    const isSelected = activePiiTable === fq;
                    const isAutoFkParent = migrationScopeResolved.fkParentIds.has(fq);
                    return (
                      <UnstyledButton
                        key={fq}
                        type="button"
                        aria-pressed={isSelected}
                        onClick={() => onSelectTable(fq)}
                        style={{
                          width: '100%',
                          padding: '8px 10px',
                          borderRadius: 'var(--mantine-radius-sm)',
                          border: `1px solid ${isSelected ? 'var(--mantine-color-indigo-5)' : 'var(--sdg-border)'}`,
                          background: isSelected ? 'var(--mantine-color-indigo-light)' : 'var(--sdg-surface-bg)',
                          textAlign: 'left',
                        }}
                      >
                        <Group justify="space-between" wrap="nowrap" gap={6}>
                          <Group gap={6} wrap="nowrap" style={{ minWidth: 0 }}>
                            <Table2 size={13} style={{ flexShrink: 0 }} aria-hidden="true" />
                            <Text size="xs" fw={600} ff="monospace" truncate>
                              {cleanTitle}
                            </Text>
                            {hasMultiDs && t.id.dataSource && (
                              <Badge size="xs" color="gray" variant="outline">
                                {t.id.dataSource}
                              </Badge>
                            )}
                            {isAutoFkParent && (
                              <Badge size="xs" color="indigo" variant="light">
                                FK Parent
                              </Badge>
                            )}
                          </Group>
                          {tableUnmaskedCount > 0 ? (
                            <Badge size="xs" color="red" variant="filled">
                              {tableUnmaskedCount} unmasked
                            </Badge>
                          ) : maskedCount > 0 ? (
                            <Badge size="xs" color="teal" variant="light">
                              {maskedCount} masked
                            </Badge>
                          ) : (
                            <Badge size="xs" color="gray" variant="light">
                              0 PII
                            </Badge>
                          )}
                        </Group>
                      </UnstyledButton>
                    );
                  })}
                </SimpleGrid>
              )}
            </ScrollArea.Autosize>
          </Stack>
        </Paper>

        <Paper withBorder p="sm" radius="md">
          {!selectedTableDef ? (
            <Text size="xs" c="dimmed" ta="center" py="xl">
              Select a table above to configure its PII columns.
            </Text>
          ) : (
            <Stack gap="sm">
              <Group justify="space-between" wrap="wrap">
                <Group gap="xs">
                  <Text size="sm" fw={700} ff="monospace">
                    {formatCleanTableTitle(selectedTableDef.id)}
                  </Text>
                  {hasMultiDs && selectedTableDef.id.dataSource && (
                    <Badge size="xs" color="gray" variant="outline">
                      {selectedTableDef.id.dataSource}
                    </Badge>
                  )}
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

              <section
                ref={containerRef}
                onScroll={onScroll}
                // biome-ignore lint/a11y/noNoninteractiveTabindex: Keyboard-scrollable overflow data region (WCAG 2.1.1)
                tabIndex={0}
                aria-label={`PII masking columns for ${formatCleanTableTitle(selectedTableDef.id)}`}
                className="sdg-table-region"
                style={{ maxHeight: 'calc(100vh - 300px)', overflow: 'auto' }}
              >
                <Table striped withTableBorder fz="xs" className="sdg-fixed-table" style={{ minWidth: 580 }}>
                  <Table.Thead style={{ position: 'sticky', top: 0, zIndex: 1, background: 'var(--sdg-surface-bg)' }}>
                    <Table.Tr>
                      <Table.Th scope="col" w={56}>
                        Mask
                      </Table.Th>
                      <Table.Th scope="col" w="34%">
                        Column
                      </Table.Th>
                      <Table.Th scope="col" w={128}>
                        SQL Type
                      </Table.Th>
                      <Table.Th scope="col">Masking Strategy</Table.Th>
                    </Table.Tr>
                  </Table.Thead>
                  <Table.Tbody>
                    {isVirtualized && topSpacerHeight > 0 && (
                      <Table.Tr aria-hidden="true" role="presentation">
                        <Table.Td
                          colSpan={4}
                          style={{ height: topSpacerHeight, padding: 0, border: 0, lineHeight: 0 }}
                        />
                      </Table.Tr>
                    )}
                    {virtualItems.map(({ item: col }) => {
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
                              aria-label={`Mask column ${col.name}`}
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
                                <Badge
                                  size="xs"
                                  color="teal"
                                  variant="light"
                                  leftSection={<Lock size={9} aria-hidden="true" />}
                                >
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
                                {isFpeStrategy(activeStrategy) && (
                                  <CopyMaskFpeOptionsPopover
                                    tableFq={fq}
                                    colName={col.name}
                                    activeStrategy={activeStrategy}
                                    fpeCfg={masking.fpeOptions?.[fq]?.[col.name] ?? {}}
                                    canEditPolicy={canEditPolicy}
                                    onSetColumnFpe={onSetColumnFpe}
                                    onOpenTester={openTester}
                                  />
                                )}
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
                    {isVirtualized && bottomSpacerHeight > 0 && (
                      <Table.Tr aria-hidden="true" role="presentation">
                        <Table.Td
                          colSpan={4}
                          style={{ height: bottomSpacerHeight, padding: 0, border: 0, lineHeight: 0 }}
                        />
                      </Table.Tr>
                    )}
                  </Table.Tbody>
                </Table>
              </section>
            </Stack>
          )}
        </Paper>
      </Stack>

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
