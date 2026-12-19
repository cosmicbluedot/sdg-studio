import { Badge, Button, Group, SegmentedControl, Select, Text, Tooltip } from '@mantine/core';
import { Download, RotateCcw, Search, ShieldCheck, SlidersHorizontal, Tag } from 'lucide-react';
import {
  type DataSourceConfig,
  formatDialectLabel,
  formatSqlTableName,
  formatTableId,
  type ProjectScopeFilter,
  type ResolvedProjectScope,
  type TableDef,
} from '../../types';
import { dataSourceColor } from '../DataSourcesView';
import { formatDataSourceBadge, type LayoutDirection } from './erLayoutAndExport';

export interface ErToolbarProps {
  isMultiDs: boolean;
  dataSources: DataSourceConfig[];
  projectScope: ResolvedProjectScope;
  scopeFilter: ProjectScopeFilter;
  onScopeFilterChange: (value: ProjectScopeFilter) => void;
  onOpenScopeModal?: () => void;
  hasAnyBusinessRules: boolean;
  showRulesOverlay: boolean;
  onToggleRulesOverlay: () => void;
  showColumnLabels: boolean;
  onToggleColumnLabels: () => void;
  tables: TableDef[];
  visibleTableIdSet: Set<string>;
  onFocusTable: (fq: string | null) => void;
  direction: LayoutDirection;
  onDirectionChange: (dir: LayoutDirection) => void;
  onExportSvg: () => void;
  onResetLayout: () => void;
}

export function ErToolbar({
  isMultiDs,
  dataSources,
  projectScope,
  scopeFilter,
  onScopeFilterChange,
  onOpenScopeModal,
  hasAnyBusinessRules,
  showRulesOverlay,
  onToggleRulesOverlay,
  showColumnLabels,
  onToggleColumnLabels,
  tables,
  visibleTableIdSet,
  onFocusTable,
  direction,
  onDirectionChange,
  onExportSvg,
  onResetLayout,
}: ErToolbarProps) {
  return (
    <Group justify="space-between" align="center" wrap="wrap" gap="xs">
      <Group gap={6} wrap="wrap" style={{ flex: '1 1 220px', minWidth: 0 }}>
        {isMultiDs &&
          dataSources.map((ds, i) => (
            <Tooltip key={ds.id} label={formatDataSourceBadge(ds.name, formatDialectLabel(ds.dialect))}>
              <Badge size="sm" color={dataSourceColor(i)} variant="light" style={{ flexShrink: 0, cursor: 'default' }}>
                {ds.id}
              </Badge>
            </Tooltip>
          ))}
        <Text size="xs" c="dimmed">
          Click column to edit rule · Click edge to inspect · Drag dots to link
        </Text>
      </Group>

      <Group gap={6} wrap="wrap" style={{ flexShrink: 0 }}>
        {projectScope.hasScope && (
          <SegmentedControl
            size="xs"
            color="indigo"
            value={scopeFilter}
            onChange={(v) => onScopeFilterChange(v as ProjectScopeFilter)}
            data={[
              { label: `Project (${projectScope.coreIds.size})`, value: 'project' },
              { label: `+ FK (${projectScope.corePlusFkIds.size})`, value: 'with_fk' },
              { label: `All (${tables.length})`, value: 'all' },
            ]}
          />
        )}
        {projectScope.hasScope && onOpenScopeModal && (
          <Button
            size="compact-xs"
            variant="light"
            color="indigo"
            leftSection={<SlidersHorizontal size={12} />}
            onClick={onOpenScopeModal}
          >
            Edit Scope
          </Button>
        )}
        {hasAnyBusinessRules && (
          <Tooltip label="Show active business rule chips directly on table cards">
            <Button
              size="compact-xs"
              variant={showRulesOverlay ? 'light' : 'default'}
              color={showRulesOverlay ? 'indigo' : 'gray'}
              leftSection={<ShieldCheck size={12} />}
              onClick={onToggleRulesOverlay}
            >
              Rules
            </Button>
          </Tooltip>
        )}
        <Tooltip
          label={
            showColumnLabels
              ? 'Showing column names on all edges (click for compact cardinality)'
              : 'Show FK column names on all edges'
          }
        >
          <Button
            size="compact-xs"
            variant={showColumnLabels ? 'light' : 'default'}
            color={showColumnLabels ? 'indigo' : 'gray'}
            leftSection={<Tag size={12} />}
            onClick={onToggleColumnLabels}
          >
            FK Labels
          </Button>
        </Tooltip>
        <Select
          size="xs"
          w={165}
          searchable
          clearable
          placeholder="Focus table..."
          leftSection={<Search size={12} />}
          data={tables
            .filter((t) => visibleTableIdSet.has(formatTableId(t.id)))
            .map((t) => ({
              value: formatTableId(t.id),
              label: isMultiDs ? `${t.id.name} (${t.id.dataSource})` : formatSqlTableName(t.id),
            }))}
          onChange={onFocusTable}
        />
        <SegmentedControl
          size="xs"
          value={direction}
          onChange={(v) => onDirectionChange(v as LayoutDirection)}
          data={[
            { label: 'Horizontal', value: 'LR' },
            { label: 'Vertical', value: 'TD' },
          ]}
        />
        <Button size="compact-xs" variant="default" leftSection={<Download size={12} />} onClick={onExportSvg}>
          SVG
        </Button>
        <Button size="compact-xs" variant="default" leftSection={<RotateCcw size={12} />} onClick={onResetLayout}>
          Reset
        </Button>
      </Group>
    </Group>
  );
}
