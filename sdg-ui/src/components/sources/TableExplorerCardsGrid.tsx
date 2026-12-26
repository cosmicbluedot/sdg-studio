import { Badge, Button, Divider, Group, Paper, SimpleGrid, Stack, Text, Tooltip } from '@mantine/core';
import { Check, Columns3, Plus, ShieldCheck, Table2 } from 'lucide-react';
import {
  type DataSourceConfig,
  formatSqlTableName,
  formatTableId,
  type ProjectConfig,
  type ResolvedProjectScope,
  type TableDef,
} from '../../types';
import type { BusinessRuleSectionId } from '../BusinessRulesPanel';
import { dataSourceColor, getTableRowSummary, getTableRuleBadges } from './sourceHelpers';

export interface TableExplorerCardsGridProps {
  tables: TableDef[];
  dataSources: DataSourceConfig[];
  dsIndexById: Map<string, number>;
  config: ProjectConfig;
  projectScope: ResolvedProjectScope;
  canEdit: boolean;
  onSelectTable: (tableKey: string, focusSection?: BusinessRuleSectionId) => void;
  onOpenTableRules?: (tableKey: string, focusSection?: BusinessRuleSectionId | null) => void;
  onToggleTableScope?: (tableKey: string) => void;
}

export function TableExplorerCardsGrid({
  tables,
  dataSources,
  dsIndexById,
  config,
  projectScope,
  canEdit,
  onSelectTable,
  onOpenTableRules,
  onToggleTableScope,
}: TableExplorerCardsGridProps) {
  return (
    <SimpleGrid cols={{ base: 1, sm: 2, lg: 3 }} spacing="sm">
      {tables.map((t) => {
        const fq = formatTableId(t.id);
        const dsIdx = t.id.dataSource ? (dsIndexById.get(t.id.dataSource) ?? 0) : 0;
        const accent = dataSourceColor(dsIdx);
        const ruleBadges = getTableRuleBadges(t, config);
        const rowSummary = getTableRowSummary(t, config);
        const extFks = t.foreignKeys.filter((fk) => formatTableId(fk.targetTable) !== fq);
        const tc = config.tables?.[fq] ?? config.tables?.[formatSqlTableName(t.id)] ?? config.tables?.[t.id.name];
        const rollupCount = tc?.rollups?.length ?? 0;
        const inCoreScope = projectScope.hasScope && projectScope.coreIds.has(fq);
        const isFkRef = projectScope.hasScope && !inCoreScope && projectScope.fkDepIds.has(fq);

        return (
          <Paper
            key={fq}
            withBorder
            p="sm"
            radius="md"
            style={{
              cursor: 'pointer',
              display: 'flex',
              flexDirection: 'column',
              justifyContent: 'space-between',
              borderColor: inCoreScope ? `var(--mantine-color-${accent}-5)` : undefined,
              transition: 'border-color 120ms ease, box-shadow 120ms ease',
            }}
            onClick={() => onSelectTable(fq)}
            onMouseEnter={(e) => {
              e.currentTarget.style.borderColor = `var(--mantine-color-${accent}-5)`;
              e.currentTarget.style.boxShadow = 'var(--mantine-shadow-xs)';
            }}
            onMouseLeave={(e) => {
              e.currentTarget.style.borderColor = inCoreScope ? `var(--mantine-color-${accent}-5)` : '';
              e.currentTarget.style.boxShadow = '';
            }}
          >
            <Stack gap={8}>
              <Group justify="space-between" align="flex-start" wrap="nowrap" gap="xs">
                <div style={{ minWidth: 0 }}>
                  <Group gap={6} wrap="nowrap">
                    <Table2
                      size={14}
                      color={`var(--mantine-color-${accent}-6)`}
                      style={{ flexShrink: 0 }}
                      aria-hidden="true"
                    />
                    <Text fw={700} size="sm" truncate>
                      {t.id.name}
                    </Text>
                  </Group>
                  <Group gap={5} mt={2} wrap="wrap">
                    {t.id.schema && (
                      <Text size="11px" c="dimmed" ff="monospace">
                        {t.id.schema}
                      </Text>
                    )}
                    {dataSources.length > 1 && t.id.dataSource && (
                      <Badge size="xs" variant="dot" color={accent}>
                        {t.id.dataSource}
                      </Badge>
                    )}
                    {isFkRef && (
                      <Badge size="xs" variant="light" color="teal">
                        Auto FK Parent
                      </Badge>
                    )}
                  </Group>
                </div>
                <Badge size="xs" variant="light" color={rowSummary.muted ? 'gray' : accent} style={{ flexShrink: 0 }}>
                  {rowSummary.text}
                </Badge>
              </Group>

              <Group gap={10} wrap="wrap">
                <Text size="11px" c="dimmed">
                  <strong>{t.columns.length}</strong> cols
                </Text>
                <Text size="11px" c="dimmed">
                  {extFks.length === 0 ? (
                    'Root table'
                  ) : (
                    <>
                      <strong>{extFks.length}</strong> parent FK{extFks.length === 1 ? '' : 's'}
                    </>
                  )}
                </Text>
                {rollupCount > 0 && (
                  <Text size="11px" c="dimmed">
                    <strong>{rollupCount}</strong> rollup{rollupCount === 1 ? '' : 's'}
                  </Text>
                )}
                {ruleBadges.length > 0 && (
                  <Badge size="xs" variant="light" color="teal">
                    {ruleBadges.length} rule{ruleBadges.length === 1 ? '' : 's'}
                  </Badge>
                )}
              </Group>

              {ruleBadges.length > 0 ? (
                <Group gap={4} wrap="wrap">
                  {ruleBadges.map((b) => (
                    <Button
                      key={b.section}
                      size="compact-xs"
                      variant="light"
                      color={b.color}
                      style={{ minHeight: 24 }}
                      onClick={(e) => {
                        e.stopPropagation();
                        if (onOpenTableRules) onOpenTableRules(fq, b.section);
                        else onSelectTable(fq, b.section);
                      }}
                    >
                      {b.label}
                    </Button>
                  ))}
                </Group>
              ) : (
                <Text size="11px" c="dimmed" fs="italic">
                  Standard column generation
                </Text>
              )}
            </Stack>

            <div>
              <Divider my={8} />
              <Group justify="space-between" gap="xs" wrap="nowrap">
                <Group gap={4} wrap="nowrap">
                  <Button
                    size="compact-xs"
                    variant="subtle"
                    color="gray"
                    leftSection={<Columns3 size={12} aria-hidden="true" />}
                    onClick={(e) => {
                      e.stopPropagation();
                      onSelectTable(fq);
                    }}
                  >
                    Columns
                  </Button>
                  {canEdit && onToggleTableScope && (
                    <Tooltip
                      label={
                        inCoreScope
                          ? 'Remove from Project Scope'
                          : projectScope.hasScope
                            ? 'Add to Project Scope'
                            : 'Start a Project Scope shortlist with this table'
                      }
                    >
                      <Button
                        size="compact-xs"
                        variant={inCoreScope ? 'filled' : 'default'}
                        color={inCoreScope ? 'indigo' : undefined}
                        aria-label={inCoreScope ? `In Scope — remove ${fq} from project scope` : `Add ${fq} to scope`}
                        leftSection={
                          inCoreScope ? <Check size={11} aria-hidden="true" /> : <Plus size={11} aria-hidden="true" />
                        }
                        onClick={(e) => {
                          e.stopPropagation();
                          onToggleTableScope(fq);
                        }}
                      >
                        {inCoreScope ? 'In Scope' : 'Scope'}
                      </Button>
                    </Tooltip>
                  )}
                </Group>
                <Button
                  size="compact-xs"
                  variant={ruleBadges.length > 0 ? 'light' : 'subtle'}
                  color="indigo"
                  leftSection={<ShieldCheck size={12} aria-hidden="true" />}
                  onClick={(e) => {
                    e.stopPropagation();
                    if (onOpenTableRules) onOpenTableRules(fq, null);
                    else onSelectTable(fq, ruleBadges[0]?.section ?? (extFks.length > 0 ? 'cardinality' : 'unique'));
                  }}
                >
                  Rules{ruleBadges.length > 0 ? ` (${ruleBadges.length})` : ''}
                </Button>
              </Group>
            </div>
          </Paper>
        );
      })}
    </SimpleGrid>
  );
}
