import { useMemo, useState } from 'react';
import {
  ActionIcon,
  Alert,
  Badge,
  Button,
  Card,
  Code,
  Divider,
  Group,
  Modal,
  MultiSelect,
  Paper,
  SegmentedControl,
  Select,
  SimpleGrid,
  Stack,
  Table,
  Tabs,
  Text,
  TextInput,
  ThemeIcon,
  Title,
  Tooltip,
} from '@mantine/core';
import { notifications } from '@mantine/notifications';
import {
  Activity,
  ArrowRight,
  Columns3,
  Database,
  LayoutGrid,
  Link2,
  List,
  Plus,
  Search,
  ShieldAlert,
  ShieldCheck,
  SlidersHorizontal,
  Sparkles,
  Table2,
  Trash2,
  Upload,
} from 'lucide-react';
import { api } from '../api';
import {
  formatDialectLabel,
  formatSqlTableName,
  formatTableId,
  resolveProjectScope,
  type DataSourceConfig,
  type DialectType,
  type ProjectConfig,
  type ProjectScopeFilter,
  type SchemaResponse,
  type TableDef,
} from '../types';
import type { BusinessRuleSectionId } from './BusinessRulesPanel';

const DIALECT_OPTIONS: { value: DialectType; label: string }[] = [
  { value: 'DB2_ZOS', label: 'IBM DB2 for z/OS' },
  { value: 'DB2_LUW', label: 'IBM DB2 LUW (Linux/Unix/Windows)' },
  { value: 'SQL_SERVER', label: 'Microsoft SQL Server' },
  { value: 'POSTGRESQL', label: 'PostgreSQL' },
  { value: 'MYSQL', label: 'MySQL / MariaDB' },
  { value: 'ORACLE', label: 'Oracle Database' },
  { value: 'GENERIC', label: 'Generic SQL' },
];

const DS_COLORS = ['indigo', 'teal', 'violet', 'orange', 'cyan', 'grape'];

export function dataSourceColor(index: number): string {
  return DS_COLORS[index % DS_COLORS.length];
}

interface DataSourcesViewProps {
  workspace: string;
  schema: SchemaResponse;
  config: ProjectConfig;
  canEdit?: boolean;
  onRefresh: () => Promise<void>;
  onOpenUploadDdl: (dataSourceId?: string) => void;
  onOpenLiveDb: (dataSourceId?: string, dialect?: DialectType) => void;
  onOpenZeroPiiProfiler?: () => void;
  onOpenAutoPii?: () => void;
  onOpenScopeModal?: () => void;
  onSelectTable: (tableKey: string, focusSection?: BusinessRuleSectionId) => void;
}

function summarizeJdbcUrl(url?: string): string | null {
  if (!url) return null;
  const cleaned = url.replace(/^jdbc:/i, '').split('?')[0];
  return cleaned.length > 54 ? cleaned.slice(0, 51) + '...' : cleaned;
}

interface TableRuleBadge {
  label: string;
  color: string;
  section: BusinessRuleSectionId;
}

function getTableRuleBadges(t: TableDef, config: ProjectConfig): TableRuleBadge[] {
  const fq = formatTableId(t.id);
  const tc = config.tables?.[fq] ?? config.tables?.[formatSqlTableName(t.id)] ?? config.tables?.[t.id.name];
  if (!tc) return [];
  const tags: TableRuleBadge[] = [];
  if (tc.lifecycleChain?.steps?.length) {
    tags.push({ label: `Step History (${tc.lifecycleChain.steps.length})`, color: 'teal', section: 'lifecycle' });
  }
  if (tc.stateMachine?.states?.length) {
    tags.push({ label: `Branching Flow (${tc.stateMachine.states.length})`, color: 'lime', section: 'state-machine' });
  }
  if ((tc.parentCardinalityRules?.length ?? 0) > 0) {
    tags.push({ label: `Child Count (${tc.parentCardinalityRules!.length})`, color: 'indigo', section: 'cardinality' });
  }
  if ((tc.siblingSplits?.length ?? 0) > 0) {
    tags.push({ label: 'Exact Total', color: 'violet', section: 'splits' });
  }
  if ((tc.scopedForeignKeys?.length ?? 0) > 0) {
    tags.push({ label: `Same Owner (${tc.scopedForeignKeys!.length})`, color: 'grape', section: 'scoped-fk' });
  }
  if ((tc.nonOverlappingRanges?.length ?? 0) > 0) {
    tags.push({ label: `No Overlap (${tc.nonOverlappingRanges!.length})`, color: 'yellow', section: 'intervals' });
  }
  if ((tc.exclusiveGroups?.length ?? 0) > 0) {
    tags.push({ label: 'Either / Or', color: 'orange', section: 'xor' });
  }
  if ((tc.logicalUniqueKeys?.length ?? 0) > 0) {
    tags.push({ label: 'No Duplicates', color: 'cyan', section: 'unique' });
  }
  if ((tc.rowInvariants?.length ?? 0) > 0) {
    tags.push({ label: `Row Check (${tc.rowInvariants!.length})`, color: 'pink', section: 'row-rules' });
  }
  if ((tc.linkedColumns?.length ?? 0) > 0) {
    tags.push({ label: `Linked Stats (${tc.linkedColumns!.length})`, color: 'indigo', section: 'linked-columns' });
  }
  if ((tc.nullGroups?.length ?? 0) > 0) {
    tags.push({ label: `Blank Group (${tc.nullGroups!.length})`, color: 'gray', section: 'null-groups' });
  }
  if ((tc.timeSeriesDrifts?.length ?? 0) > 0) {
    tags.push({ label: `Time Drift (${tc.timeSeriesDrifts!.length})`, color: 'cyan', section: 'time-series' });
  }
  if ((tc.categoricalDependencies?.length ?? 0) > 0) {
    tags.push({ label: `Category CPT (${tc.categoricalDependencies!.length})`, color: 'grape', section: 'cat-deps' });
  }
  if (tc.selfRefHierarchy != null) {
    tags.push({ label: `Tree ≤ ${tc.selfRefHierarchy.maxDepth ?? 5}`, color: 'blue', section: 'hierarchy' });
  }
  return tags;
}

function getTableRowSummary(t: TableDef, config: ProjectConfig): { text: string; muted?: boolean } {
  const fq = formatTableId(t.id);
  const tc = config.tables?.[fq] ?? config.tables?.[formatSqlTableName(t.id)] ?? config.tables?.[t.id.name];
  const mode = tc?.mode ?? 'GENERATE';
  if (mode === 'SKIP') return { text: 'Skipped', muted: true };
  if (mode === 'SEED_FILE') return { text: `CSV (${tc?.seedFile || 'seed'})` };
  if (mode === 'EXISTING_DB') return { text: 'Live DB lookup' };
  if (tc?.lifecycleChain?.steps?.length) return { text: 'Auto (lifecycle)' };
  if (tc?.stateMachine?.states?.length) return { text: 'Auto (state machine)' };
  if ((tc?.parentCardinalityRules?.length ?? 0) > 0) return { text: 'Auto (conditional)' };
  if (tc?.minPerParent != null && tc?.maxPerParent != null) {
    return { text: `${tc.minPerParent}–${tc.maxPerParent}× / parent` };
  }
  return { text: `${tc?.rows ?? config.defaultRows ?? 100} rows` };
}

export function DataSourcesView({
  workspace,
  schema,
  config,
  canEdit = true,
  onRefresh,
  onOpenUploadDdl,
  onOpenLiveDb,
  onOpenZeroPiiProfiler,
  onOpenAutoPii,
  onOpenScopeModal,
  onSelectTable,
}: DataSourcesViewProps) {
  const dataSources: DataSourceConfig[] = schema.dataSources ?? [];
  const mappings = config.logicalForeignKeys ?? [];
  const projectScope = useMemo(
    () => resolveProjectScope(schema.tables ?? [], config.projectTables),
    [schema.tables, config.projectTables]
  );

  // Explorer UI state
  const [activeTab, setActiveTab] = useState<string>('tables');
  const [tableSearch, setTableSearch] = useState('');
  const [dsFilter, setDsFilter] = useState<string>('ALL');
  const [roleFilter, setRoleFilter] = useState<'all' | 'rules' | 'roots' | 'children'>('all');
  const [scopeFilter, setScopeFilter] = useState<ProjectScopeFilter>('project');
  const [viewMode, setViewMode] = useState<'cards' | 'list'>(() =>
    schema.tables.length > 24 ? 'list' : 'cards'
  );

  // Add Data Source modal state
  const [addDsOpen, setAddDsOpen] = useState(false);
  const [dsId, setDsId] = useState('');
  const [dsName, setDsName] = useState('');
  const [dsDialect, setDsDialect] = useState<DialectType>('SQL_SERVER');
  const [busy, setBusy] = useState(false);

  // Add Mapping modal state
  const [mapOpen, setMapOpen] = useState(false);
  const [mapName, setMapName] = useState('');
  const [srcTable, setSrcTable] = useState<string | null>(null);
  const [srcCols, setSrcCols] = useState<string[]>([]);
  const [tgtTable, setTgtTable] = useState<string | null>(null);
  const [tgtCols, setTgtCols] = useState<string[]>([]);

  const tableOptions = schema.tables.map((t) => ({
    value: formatTableId(t.id),
    label: formatTableId(t.id),
  }));

  const srcTableDef = schema.tables.find((t) => formatTableId(t.id) === srcTable);
  const tgtTableDef = schema.tables.find((t) => formatTableId(t.id) === tgtTable);

  const dsIndexById = useMemo(() => {
    const map = new Map<string, number>();
    dataSources.forEach((d, i) => map.set(d.id, i));
    return map;
  }, [dataSources]);

  const filteredTables = useMemo(() => {
    const q = tableSearch.trim().toLowerCase();
    return (schema.tables ?? []).filter((t) => {
      const fq = formatTableId(t.id);
      if (projectScope.hasScope && scopeFilter === 'project' && !projectScope.coreIds.has(fq)) return false;
      if (projectScope.hasScope && scopeFilter === 'with_fk' && !projectScope.corePlusFkIds.has(fq)) return false;
      if (dataSources.length > 1 && dsFilter !== 'ALL' && t.id.dataSource !== dsFilter) return false;

      const extFks = t.foreignKeys.filter((fk) => formatTableId(fk.targetTable) !== fq);
      const ruleBadges = getTableRuleBadges(t, config);
      if (roleFilter === 'rules' && ruleBadges.length === 0) return false;
      if (roleFilter === 'roots' && extFks.length > 0) return false;
      if (roleFilter === 'children' && extFks.length === 0) return false;

      if (!q) return true;
      return (
        t.id.name.toLowerCase().includes(q) ||
        (t.id.schema ?? '').toLowerCase().includes(q) ||
        (t.id.dataSource ?? '').toLowerCase().includes(q) ||
        ruleBadges.some((b) => b.label.toLowerCase().includes(q))
      );
    });
  }, [schema.tables, projectScope, scopeFilter, dataSources.length, dsFilter, roleFilter, tableSearch, config]);

  const tablesWithRulesCount = useMemo(
    () => (schema.tables ?? []).filter((t) => getTableRuleBadges(t, config).length > 0).length,
    [schema.tables, config]
  );

  // Auto-detect likely cross-DB column matches
  const suggestedCrossMappings = useMemo(() => {
    if (dataSources.length < 2) return [];
    const existingPairs = new Set(
      mappings.map((m) => `${m.sourceTable.toLowerCase()}|${m.sourceColumns.join(',').toLowerCase()}|${m.targetTable.toLowerCase()}`)
    );
    const keySuffix = /(_code|_no|_num|_number|_key|_id)$/i;
    const out: { name: string; childTable: string; parentTable: string; column: string }[] = [];

    for (const parent of schema.tables) {
      const parentFq = formatTableId(parent.id);
      const parentNameClean = parent.id.name.toLowerCase().replace(/s$/, '');
      for (const pCol of parent.columns) {
        if (!keySuffix.test(pCol.name)) continue;
        const colStem = pCol.name.toLowerCase().replace(keySuffix, '');
        if (!colStem || (!parentNameClean.includes(colStem) && !colStem.includes(parentNameClean))) continue;

        for (const child of schema.tables) {
          if (child.id.dataSource === parent.id.dataSource) continue;
          const childFq = formatTableId(child.id);
          const matchingChildCol = child.columns.find((c) => c.name.toLowerCase() === pCol.name.toLowerCase());
          if (!matchingChildCol) continue;

          const pairKey = `${childFq.toLowerCase()}|${matchingChildCol.name.toLowerCase()}|${parentFq.toLowerCase()}`;
          if (existingPairs.has(pairKey)) continue;
          existingPairs.add(pairKey);

          out.push({
            name: `MAP_${child.id.name.toUpperCase()}_TO_${parent.id.name.toUpperCase()}`,
            childTable: childFq,
            parentTable: parentFq,
            column: matchingChildCol.name,
          });
        }
      }
    }
    return out.slice(0, 6);
  }, [schema.tables, dataSources.length, mappings]);

  async function handleAcceptSuggestedMapping(s: { name: string; childTable: string; parentTable: string; column: string }) {
    setBusy(true);
    try {
      await api.addMapping(workspace, {
        name: s.name,
        sourceTable: s.childTable,
        sourceColumns: [s.column],
        targetTable: s.parentTable,
        targetColumns: [s.column],
      });
      notifications.show({ title: 'Cross-DB mapping linked', message: `${s.childTable}.${s.column} → ${s.parentTable}.${s.column}`, color: 'teal' });
      await onRefresh();
    } catch (e) {
      notifications.show({ title: 'Mapping failed', message: String(e), color: 'red' });
    } finally {
      setBusy(false);
    }
  }

  async function handleAddDataSource() {
    setBusy(true);
    try {
      await api.addDataSource(workspace, {
        id: dsId.trim() || dsName.trim().toLowerCase().replace(/[^a-z0-9]+/g, '-'),
        name: dsName.trim() || dsId.trim(),
        dialect: dsDialect,
      });
      setAddDsOpen(false);
      setDsId('');
      setDsName('');
      notifications.show({ title: 'Data source added', message: 'You can now upload DDLs or connect a live DB to it.', color: 'green' });
      await onRefresh();
    } catch (e) {
      notifications.show({ title: 'Could not add data source', message: String(e), color: 'red' });
    } finally {
      setBusy(false);
    }
  }

  async function handleRemoveDataSource(id: string) {
    try {
      await api.removeDataSource(workspace, id);
      notifications.show({ title: 'Data source removed', message: id, color: 'gray' });
      await onRefresh();
    } catch (e) {
      notifications.show({ title: 'Error', message: String(e), color: 'red' });
    }
  }

  async function handleAddMapping() {
    if (!srcTable || !tgtTable || srcCols.length === 0 || srcCols.length !== tgtCols.length) {
      notifications.show({
        title: 'Invalid mapping',
        message: 'Select matching numbers of columns on both tables.',
        color: 'orange',
      });
      return;
    }
    setBusy(true);
    try {
      await api.addMapping(workspace, {
        name: mapName.trim() || `MAP_${Date.now()}`,
        sourceTable: srcTable,
        sourceColumns: srcCols,
        targetTable: tgtTable,
        targetColumns: tgtCols,
      });
      setMapOpen(false);
      setMapName('');
      setSrcTable(null);
      setSrcCols([]);
      setTgtTable(null);
      setTgtCols([]);
      notifications.show({ title: 'Mapping saved', message: 'Cross-table relationship added to dependency graph.', color: 'green' });
      await onRefresh();
    } catch (e) {
      notifications.show({ title: 'Mapping failed', message: String(e), color: 'red' });
    } finally {
      setBusy(false);
    }
  }

  async function handleRemoveMapping(name: string) {
    try {
      await api.removeMapping(workspace, name);
      notifications.show({ title: 'Mapping removed', message: name, color: 'gray' });
      await onRefresh();
    } catch (e) {
      notifications.show({ title: 'Error', message: String(e), color: 'red' });
    }
  }

  return (
    <Stack gap="md">
      {/* Compact Connected Data Sources Strip */}
      <Stack gap="xs">
        <Group justify="space-between" align="center" wrap="wrap" gap="sm">
          <div>
            <Group gap="xs">
              <Title order={4}>Data Sources &amp; Tables</Title>
              <Badge size="sm" variant="light" color="indigo">
                {schema.tables.length} table{schema.tables.length === 1 ? '' : 's'}
              </Badge>
              {tablesWithRulesCount > 0 && (
                <Badge size="sm" variant="light" color="teal">
                  {tablesWithRulesCount} with business rules
                </Badge>
              )}
            </Group>
            <Text size="xs" c="dimmed" mt={2}>
              Connect one or more databases, inspect your schema tables, configure column or business rules, and link cross-DB keys.
            </Text>
          </div>
          <Group gap="xs" wrap="wrap">
            {canEdit && onOpenZeroPiiProfiler && (
              <Tooltip label="Learn curves, categories, correlations, and PII from a live DB, CSV, or air-gapped profile.json without storing raw rows">
                <Button size="xs" variant="light" color="teal" leftSection={<Activity size={13} />} onClick={onOpenZeroPiiProfiler}>
                  Zero-PII Profile
                </Button>
              </Tooltip>
            )}
            {onOpenAutoPii && schema.tables.length > 0 && (
              <Tooltip label="Scan schema columns for PII and bind safe synthetic Faker rules or masking strategies">
                <Button size="xs" variant="default" leftSection={<ShieldAlert size={13} />} onClick={onOpenAutoPii}>
                  Auto-PII Scan
                </Button>
              </Tooltip>
            )}
            {canEdit && onOpenScopeModal && schema.tables.length > 1 && (
              <Tooltip label="Choose which core tables belong to your project scope">
                <Button size="xs" variant="default" leftSection={<SlidersHorizontal size={13} />} onClick={onOpenScopeModal}>
                  Table Scope{projectScope.hasScope ? ` (${projectScope.coreIds.size}/${schema.tables.length})` : ''}
                </Button>
              </Tooltip>
            )}
            {canEdit && (
              <Button size="xs" leftSection={<Plus size={14} />} onClick={() => setAddDsOpen(true)}>
                Add Data Source
              </Button>
            )}
          </Group>
        </Group>

        <SimpleGrid cols={{ base: 1, md: dataSources.length > 1 ? 2 : 1 }} spacing="sm">
          {dataSources.map((ds, idx) => {
            const dsTables =
              dataSources.length > 1
                ? schema.tables.filter((t) => t.id.dataSource === ds.id)
                : schema.tables;
            const color = dataSourceColor(idx);

            return (
              <Paper
                key={ds.id}
                withBorder
                p="sm"
                radius="md"
                style={{ borderLeft: `3px solid var(--mantine-color-${color}-6)` }}
              >
                <Group justify="space-between" align="center" wrap="wrap" gap="sm">
                  <Group gap="sm" wrap="nowrap" style={{ minWidth: 0 }}>
                    <ThemeIcon size="md" radius="md" variant="light" color={color} style={{ flexShrink: 0 }}>
                      <Database size={16} />
                    </ThemeIcon>
                    <div style={{ minWidth: 0 }}>
                      <Group gap={6} wrap="wrap">
                        <Text fw={700} size="sm" truncate>
                          {!ds.name || ds.name.toUpperCase() === ds.dialect.toUpperCase() || ds.name.toLowerCase() === formatDialectLabel(ds.dialect).toLowerCase()
                            ? 'Primary Database'
                            : ds.name}
                        </Text>
                        <Badge size="xs" color={color} variant="light">
                          {formatDialectLabel(ds.dialect)}
                        </Badge>
                        {ds.jdbcUrl && (ds.ddlFiles?.length ?? 0) === 0 && dsTables.length > 0 && (
                          <Badge size="xs" variant="dot" color="teal">
                            Live snapshot
                          </Badge>
                        )}
                      </Group>
                      <Group gap={6} wrap="wrap" mt={2}>
                        <Text size="11px" c="dimmed">
                          <code>{ds.id}</code> · {dsTables.length} tables · {ds.ddlFiles?.length ?? 0} DDL file(s)
                        </Text>
                        {ds.jdbcUrl && (
                          <Code fz="10px">{summarizeJdbcUrl(ds.jdbcUrl)}</Code>
                        )}
                      </Group>
                    </div>
                  </Group>

                  <Group gap={6} wrap="nowrap">
                    {canEdit && (
                      <>
                        <Button
                          size="compact-xs"
                          variant="light"
                          color={color}
                          leftSection={<Upload size={12} />}
                          onClick={() => onOpenUploadDdl(dataSources.length > 1 ? ds.id : undefined)}
                        >
                          Upload DDL
                        </Button>
                        <Button
                          size="compact-xs"
                          variant="default"
                          leftSection={<Database size={12} />}
                          onClick={() => onOpenLiveDb(dataSources.length > 1 ? ds.id : undefined, ds.dialect)}
                        >
                          Live DB
                        </Button>
                      </>
                    )}
                    {canEdit && dataSources.length > 1 && (
                      <ActionIcon
                        size="sm"
                        variant="subtle"
                        color="red"
                        aria-label="Remove data source"
                        onClick={() => handleRemoveDataSource(ds.id)}
                      >
                        <Trash2 size={14} />
                      </ActionIcon>
                    )}
                  </Group>
                </Group>
              </Paper>
            );
          })}
        </SimpleGrid>
      </Stack>

      {/* Main Workspace Tabs: Tables Explorer | Key Mappings */}
      <Card withBorder shadow="xs" padding="md">
        <Tabs value={activeTab} onChange={(v) => setActiveTab(v ?? 'tables')}>
          <Group justify="space-between" align="center" mb="md" wrap="wrap" gap="xs">
            <Tabs.List>
              <Tabs.Tab value="tables" leftSection={<Table2 size={14} />}>
                Tables ({filteredTables.length}{filteredTables.length !== schema.tables.length ? ` / ${schema.tables.length}` : ''})
              </Tabs.Tab>
              <Tabs.Tab value="mappings" leftSection={<Link2 size={14} />}>
                Logical &amp; Cross-DB Mappings ({mappings.length})
                {suggestedCrossMappings.length > 0 && (
                  <Badge size="xs" color="teal" variant="filled" ml={6}>
                    {suggestedCrossMappings.length} suggested
                  </Badge>
                )}
              </Tabs.Tab>
            </Tabs.List>

            {activeTab === 'tables' && schema.tables.length > 0 && (
              <SegmentedControl
                size="xs"
                value={viewMode}
                onChange={(v) => setViewMode(v as 'cards' | 'list')}
                data={[
                  {
                    value: 'cards',
                    label: (
                      <Group gap={4} wrap="nowrap">
                        <LayoutGrid size={12} />
                        <span>Cards</span>
                      </Group>
                    ),
                  },
                  {
                    value: 'list',
                    label: (
                      <Group gap={4} wrap="nowrap">
                        <List size={12} />
                        <span>List</span>
                      </Group>
                    ),
                  },
                ]}
              />
            )}
          </Group>

          {/* TAB 1: MODERN TABLES EXPLORER */}
          <Tabs.Panel value="tables">
            <Stack gap="md">
              {schema.tables.length === 0 ? (
                <Alert variant="light" color="indigo" icon={<Database size={16} />} title="No tables loaded yet">
                  <Text size="xs">
                    Upload a SQL DDL file or connect a live database using the Data Source card above to populate your schema tables.
                  </Text>
                </Alert>
              ) : (
                <>
                  {/* Filter & Search Toolbar */}
                  <Group justify="space-between" wrap="wrap" gap="xs">
                    <Group gap="xs" wrap="wrap" style={{ flex: 1, minWidth: 240 }}>
                      <TextInput
                        size="xs"
                        w={260}
                        placeholder="Search tables, schemas, or rules..."
                        leftSection={<Search size={13} />}
                        value={tableSearch}
                        onChange={(e) => setTableSearch(e.currentTarget.value)}
                      />
                      {dataSources.length > 1 && (
                        <Select
                          size="xs"
                          w={170}
                          value={dsFilter}
                          onChange={(v) => setDsFilter(v ?? 'ALL')}
                          data={[
                            { value: 'ALL', label: `All DBs (${dataSources.length})` },
                            ...dataSources.map((d) => ({ value: d.id, label: d.id })),
                          ]}
                        />
                      )}
                      {projectScope.hasScope && (
                        <SegmentedControl
                          size="xs"
                          value={scopeFilter}
                          onChange={(v) => setScopeFilter(v as ProjectScopeFilter)}
                          data={[
                            { label: `Scope (${projectScope.coreIds.size})`, value: 'project' },
                            { label: `+FK (${projectScope.corePlusFkIds.size})`, value: 'with_fk' },
                            { label: `All (${schema.tables.length})`, value: 'all' },
                          ]}
                        />
                      )}
                    </Group>

                    <SegmentedControl
                      size="xs"
                      value={roleFilter}
                      onChange={(v) => setRoleFilter(v as 'all' | 'rules' | 'roots' | 'children')}
                      data={[
                        { label: 'All', value: 'all' },
                        { label: `With Rules (${tablesWithRulesCount})`, value: 'rules' },
                        { label: 'Root Tables', value: 'roots' },
                        { label: 'Child Tables', value: 'children' },
                      ]}
                    />
                  </Group>

                  {filteredTables.length === 0 ? (
                    <Text size="xs" c="dimmed" ta="center" py="lg">
                      No tables match the current filter. Try clearing the search box or switching filters.
                    </Text>
                  ) : viewMode === 'cards' ? (
                    /* MODERN CARDS GRID VIEW */
                    <SimpleGrid cols={{ base: 1, sm: 2, lg: 3 }} spacing="sm">
                      {filteredTables.map((t) => {
                        const fq = formatTableId(t.id);
                        const dsIdx = t.id.dataSource ? (dsIndexById.get(t.id.dataSource) ?? 0) : 0;
                        const accent = dataSourceColor(dsIdx);
                        const ruleBadges = getTableRuleBadges(t, config);
                        const rowSummary = getTableRowSummary(t, config);
                        const extFks = t.foreignKeys.filter((fk) => formatTableId(fk.targetTable) !== fq);
                        const tc = config.tables?.[fq] ?? config.tables?.[formatSqlTableName(t.id)] ?? config.tables?.[t.id.name];
                        const rollupCount = tc?.rollups?.length ?? 0;
                        const isFkRef = projectScope.hasScope && projectScope.fkDepIds.has(fq);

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
                              transition: 'border-color 120ms ease, box-shadow 120ms ease',
                            }}
                            onClick={() => onSelectTable(fq)}
                            onMouseEnter={(e) => {
                              e.currentTarget.style.borderColor = `var(--mantine-color-${accent}-5)`;
                              e.currentTarget.style.boxShadow = 'var(--mantine-shadow-xs)';
                            }}
                            onMouseLeave={(e) => {
                              e.currentTarget.style.borderColor = '';
                              e.currentTarget.style.boxShadow = '';
                            }}
                          >
                            <Stack gap={8}>
                              <Group justify="space-between" align="flex-start" wrap="nowrap" gap="xs">
                                <div style={{ minWidth: 0 }}>
                                  <Group gap={6} wrap="nowrap">
                                    <Table2 size={14} color={`var(--mantine-color-${accent}-6)`} style={{ flexShrink: 0 }} />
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
                                        FK Ref
                                      </Badge>
                                    )}
                                  </Group>
                                </div>
                                <Badge
                                  size="xs"
                                  variant="light"
                                  color={rowSummary.muted ? 'gray' : accent}
                                  style={{ flexShrink: 0 }}
                                >
                                  {rowSummary.text}
                                </Badge>
                              </Group>

                              {/* Structure metadata */}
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
                              </Group>

                              {/* Active Business Rule Badges */}
                              {ruleBadges.length > 0 ? (
                                <Group gap={4} wrap="wrap">
                                  {ruleBadges.map((b, i) => (
                                    <Badge
                                      key={i}
                                      size="xs"
                                      variant="light"
                                      color={b.color}
                                      style={{ cursor: 'pointer' }}
                                      onClick={(e) => {
                                        e.stopPropagation();
                                        onSelectTable(fq, b.section);
                                      }}
                                    >
                                      {b.label}
                                    </Badge>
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
                              <Group justify="space-between" gap="xs">
                                <Button
                                  size="compact-xs"
                                  variant="subtle"
                                  color="gray"
                                  leftSection={<Columns3 size={12} />}
                                  onClick={(e) => {
                                    e.stopPropagation();
                                    onSelectTable(fq);
                                  }}
                                >
                                  Columns
                                </Button>
                                <Button
                                  size="compact-xs"
                                  variant={ruleBadges.length > 0 ? 'light' : 'subtle'}
                                  color="indigo"
                                  leftSection={<ShieldCheck size={12} />}
                                  onClick={(e) => {
                                    e.stopPropagation();
                                    onSelectTable(fq, ruleBadges[0]?.section ?? (extFks.length > 0 ? 'cardinality' : 'unique'));
                                  }}
                                >
                                  Business Rules{ruleBadges.length > 0 ? ` (${ruleBadges.length})` : ''}
                                </Button>
                              </Group>
                            </div>
                          </Paper>
                        );
                      })}
                    </SimpleGrid>
                  ) : (
                    /* COMPACT TABLE LIST VIEW (Great for 50–1,000+ table schemas) */
                    <Table striped highlightOnHover withTableBorder fz="xs">
                      <Table.Thead>
                        <Table.Tr>
                          <Table.Th>Table</Table.Th>
                          {dataSources.length > 1 && <Table.Th>Data Source</Table.Th>}
                          <Table.Th>Structure</Table.Th>
                          <Table.Th>Rows / Mode</Table.Th>
                          <Table.Th>Active Business Rules</Table.Th>
                          <Table.Th w={190} ta="right">
                            Configure
                          </Table.Th>
                        </Table.Tr>
                      </Table.Thead>
                      <Table.Tbody>
                        {filteredTables.map((t) => {
                          const fq = formatTableId(t.id);
                          const dsIdx = t.id.dataSource ? (dsIndexById.get(t.id.dataSource) ?? 0) : 0;
                          const accent = dataSourceColor(dsIdx);
                          const ruleBadges = getTableRuleBadges(t, config);
                          const rowSummary = getTableRowSummary(t, config);
                          const extFks = t.foreignKeys.filter((fk) => formatTableId(fk.targetTable) !== fq);
                          return (
                            <Table.Tr
                              key={fq}
                              style={{ cursor: 'pointer' }}
                              onClick={() => onSelectTable(fq)}
                            >
                              <Table.Td>
                                <Text size="xs" fw={600}>
                                  {t.id.name}
                                </Text>
                                {t.id.schema && (
                                  <Text size="10px" c="dimmed" ff="monospace">
                                    {t.id.schema}
                                  </Text>
                                )}
                              </Table.Td>
                              {dataSources.length > 1 && (
                                <Table.Td>
                                  <Badge size="xs" variant="dot" color={accent}>
                                    {t.id.dataSource}
                                  </Badge>
                                </Table.Td>
                              )}
                              <Table.Td c="dimmed">
                                {t.columns.length} cols · {extFks.length === 0 ? 'Root' : `${extFks.length} FK`}
                              </Table.Td>
                              <Table.Td>
                                <Badge size="xs" variant="light" color={rowSummary.muted ? 'gray' : accent}>
                                  {rowSummary.text}
                                </Badge>
                              </Table.Td>
                              <Table.Td>
                                {ruleBadges.length > 0 ? (
                                  <Group gap={4} wrap="wrap">
                                    {ruleBadges.map((b, i) => (
                                      <Badge
                                        key={i}
                                        size="xs"
                                        variant="light"
                                        color={b.color}
                                        onClick={(e) => {
                                          e.stopPropagation();
                                          onSelectTable(fq, b.section);
                                        }}
                                      >
                                        {b.label}
                                      </Badge>
                                    ))}
                                  </Group>
                                ) : (
                                  <Text size="11px" c="dimmed">—</Text>
                                )}
                              </Table.Td>
                              <Table.Td ta="right">
                                <Group gap={4} justify="flex-end" wrap="nowrap">
                                  <Button
                                    size="compact-xs"
                                    variant="subtle"
                                    color="gray"
                                    onClick={(e) => {
                                      e.stopPropagation();
                                      onSelectTable(fq);
                                    }}
                                  >
                                    Columns
                                  </Button>
                                  <Button
                                    size="compact-xs"
                                    variant="light"
                                    color="indigo"
                                    onClick={(e) => {
                                      e.stopPropagation();
                                      onSelectTable(fq, ruleBadges[0]?.section ?? (extFks.length > 0 ? 'cardinality' : 'unique'));
                                    }}
                                  >
                                    Rules
                                  </Button>
                                </Group>
                              </Table.Td>
                            </Table.Tr>
                          );
                        })}
                      </Table.Tbody>
                    </Table>
                  )}
                </>
              )}
            </Stack>
          </Tabs.Panel>

          {/* TAB 2: CROSS-DATASOURCE & LOGICAL KEY MAPPINGS */}
          <Tabs.Panel value="mappings">
            <Stack gap="sm">
              <Group justify="space-between" align="flex-start" wrap="wrap" gap="md">
                <Text size="xs" c="dimmed" style={{ flex: 1, minWidth: 240 }}>
                  Link columns across different databases (or unenforced relationships within one database) so synthetic IDs match 100%.
                  Physical SQL foreign keys from your DDLs are already linked automatically.
                </Text>
                {canEdit && (
                  <Button
                    size="xs"
                    variant="light"
                    leftSection={<Plus size={14} />}
                    onClick={() => setMapOpen(true)}
                    disabled={schema.tables.length < 2}
                  >
                    Add Mapping
                  </Button>
                )}
              </Group>

              {canEdit && suggestedCrossMappings.length > 0 && (
                <Alert color="teal" variant="light" icon={<Sparkles size={16} />} title="Suggested Cross-Database Links">
                  <Stack gap={6}>
                    <Text size="xs">
                      SDG detected matching key columns across your data sources. Click <b>Link</b> to connect them in one click:
                    </Text>
                    {suggestedCrossMappings.map((s) => (
                      <Group key={s.name} justify="space-between" wrap="nowrap" gap="xs">
                        <Text size="xs" ff="monospace" truncate>
                          {s.childTable}.<b>{s.column}</b> → {s.parentTable}.<b>{s.column}</b>
                        </Text>
                        <Button
                          size="compact-xs"
                          color="teal"
                          variant="light"
                          loading={busy}
                          leftSection={<Link2 size={12} />}
                          onClick={() => handleAcceptSuggestedMapping(s)}
                        >
                          Link
                        </Button>
                      </Group>
                    ))}
                  </Stack>
                </Alert>
              )}

              {mappings.length === 0 ? (
                <Text size="xs" c="dimmed" py="sm">
                  No custom cross-database or logical mappings configured yet.
                </Text>
              ) : (
                <Table striped highlightOnHover withTableBorder fz="xs">
                  <Table.Thead>
                    <Table.Tr>
                      <Table.Th>Mapping Name</Table.Th>
                      <Table.Th>Child Table &amp; Columns</Table.Th>
                      <Table.Th w={32} />
                      <Table.Th>Parent Table &amp; Columns</Table.Th>
                      <Table.Th w={50} />
                    </Table.Tr>
                  </Table.Thead>
                  <Table.Tbody>
                    {mappings.map((m) => (
                      <Table.Tr key={m.name}>
                        <Table.Td fw={600}>{m.name}</Table.Td>
                        <Table.Td ff="monospace">
                          {m.sourceTable} ({m.sourceColumns.join(', ')})
                        </Table.Td>
                        <Table.Td>
                          <ArrowRight size={14} />
                        </Table.Td>
                        <Table.Td ff="monospace">
                          {m.targetTable} ({m.targetColumns.join(', ')})
                        </Table.Td>
                        <Table.Td>
                          {canEdit && (
                            <ActionIcon variant="subtle" color="red" size="sm" onClick={() => handleRemoveMapping(m.name)}>
                              <Trash2 size={14} />
                            </ActionIcon>
                          )}
                        </Table.Td>
                      </Table.Tr>
                    ))}
                  </Table.Tbody>
                </Table>
              )}
            </Stack>
          </Tabs.Panel>
        </Tabs>
      </Card>

      {/* Add Data Source Modal */}
      <Modal opened={addDsOpen} onClose={() => setAddDsOpen(false)} title="Add Data Source to Project">
        <Stack gap="sm">
          <TextInput
            label="Display Name"
            placeholder="Billing Service (SQL Server)"
            value={dsName}
            onChange={(e) => setDsName(e.currentTarget.value)}
          />
          <TextInput
            label="Short ID (used in YAML & cross-mappings)"
            placeholder="billing-mssql"
            value={dsId}
            onChange={(e) => setDsId(e.currentTarget.value)}
          />
          <Select
            label="Database Dialect"
            data={DIALECT_OPTIONS}
            value={dsDialect}
            onChange={(v) => setDsDialect((v as DialectType) ?? 'SQL_SERVER')}
          />
          <Group justify="flex-end" mt="xs">
            <Button variant="default" onClick={() => setAddDsOpen(false)}>
              Cancel
            </Button>
            <Button loading={busy} disabled={!dsName.trim() && !dsId.trim()} onClick={handleAddDataSource}>
              Add Data Source
            </Button>
          </Group>
        </Stack>
      </Modal>

      {/* Add Cross-Source Mapping Modal */}
      <Modal opened={mapOpen} onClose={() => setMapOpen(false)} title="Create Cross-DataSource / Logical Mapping" size="lg">
        <Stack gap="sm">
          <TextInput
            label="Mapping Name"
            placeholder="MAP_ORDER_TO_ACCOUNT"
            value={mapName}
            onChange={(e) => setMapName(e.currentTarget.value)}
          />
          <SimpleGrid cols={2} spacing="md">
            <Stack gap="xs">
              <Select
                label="Child Table (receives matching values)"
                searchable
                data={tableOptions}
                value={srcTable}
                onChange={(v) => {
                  setSrcTable(v);
                  setSrcCols([]);
                }}
              />
              <MultiSelect
                label="Child Column(s) (order matters for composite keys)"
                data={(srcTableDef?.columns ?? []).map((c) => c.name)}
                value={srcCols}
                onChange={setSrcCols}
                disabled={!srcTableDef}
              />
            </Stack>
            <Stack gap="xs">
              <Select
                label="Parent Table (source of truth)"
                searchable
                data={tableOptions.filter((o) => o.value !== srcTable)}
                value={tgtTable}
                onChange={(v) => {
                  setTgtTable(v);
                  setTgtCols([]);
                }}
              />
              <MultiSelect
                label="Parent Column(s)"
                data={(tgtTableDef?.columns ?? []).map((c) => c.name)}
                value={tgtCols}
                onChange={setTgtCols}
                disabled={!tgtTableDef}
              />
            </Stack>
          </SimpleGrid>
          <Group justify="flex-end" mt="sm">
            <Button variant="default" onClick={() => setMapOpen(false)}>
              Cancel
            </Button>
            <Button
              loading={busy}
              disabled={!srcTable || !tgtTable || srcCols.length === 0 || srcCols.length !== tgtCols.length}
              onClick={handleAddMapping}
            >
              Save Mapping
            </Button>
          </Group>
        </Stack>
      </Modal>
    </Stack>
  );
}
