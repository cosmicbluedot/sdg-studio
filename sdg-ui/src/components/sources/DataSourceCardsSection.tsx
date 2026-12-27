import {
  ActionIcon,
  Badge,
  Button,
  Code,
  Group,
  Select,
  Stack,
  Text,
  TextInput,
  Tooltip,
  UnstyledButton,
} from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { Database, Trash2, Upload } from 'lucide-react';
import { useState } from 'react';
import { api } from '../../api';
import { useOptionalAppMetadata } from '../../hooks/useProjectQueries';
import {
  type DataSourceConfig,
  type DialectType,
  formatDialectLabel,
  type ResolvedProjectScope,
  type TableDef,
} from '../../types';
import { StudioDrawer } from '../ui';
import { SourcesHeaderSection } from './SourcesHeaderSection';
import { buildDialectOptions, dataSourceColor, summarizeJdbcUrl } from './sourceHelpers';

interface DataSourceCardsSectionProps {
  workspace: string;
  dataSources: DataSourceConfig[];
  tables: TableDef[];
  tablesWithRulesCount: number;
  projectScope: ResolvedProjectScope;
  canEdit: boolean;
  dsFilter?: string;
  onDsFilterChange?: (dsId: string) => void;
  onRefresh: () => Promise<void>;
  onOpenUploadDdl: (dataSourceId?: string) => void;
  onOpenLiveDb: (dataSourceId?: string, dialect?: DialectType) => void;
  onOpenSmartRules?: () => void;
  onOpenZeroPiiProfiler?: () => void;
  onOpenAutoPii?: () => void;
  onOpenViewSynthesis?: () => void;
  onOpenScopeModal?: () => void;
}

function resolveDisplayName(ds: DataSourceConfig): string {
  if (
    !ds.name ||
    ds.name.toUpperCase() === ds.dialect.toUpperCase() ||
    ds.name.toLowerCase() === formatDialectLabel(ds.dialect).toLowerCase()
  ) {
    return 'Primary Database';
  }
  return ds.name;
}

export function DataSourceCardsSection({
  workspace,
  dataSources,
  tables,
  tablesWithRulesCount,
  projectScope,
  canEdit,
  dsFilter = 'ALL',
  onDsFilterChange,
  onRefresh,
  onOpenUploadDdl,
  onOpenLiveDb,
  onOpenSmartRules,
  onOpenZeroPiiProfiler,
  onOpenAutoPii,
  onOpenViewSynthesis,
  onOpenScopeModal,
}: DataSourceCardsSectionProps) {
  const [addDsOpen, setAddDsOpen] = useState(false);
  const [dsId, setDsId] = useState('');
  const [dsName, setDsName] = useState('');
  const [dsDialect, setDsDialect] = useState<DialectType>('SQL_SERVER');
  const [busy, setBusy] = useState(false);
  const metadata = useOptionalAppMetadata();
  const dialectOptions = buildDialectOptions(metadata?.dialects);

  async function handleAddDataSource() {
    setBusy(true);
    try {
      await api.addDataSource(workspace, {
        id:
          dsId.trim() ||
          dsName
            .trim()
            .toLowerCase()
            .replace(/[^a-z0-9]+/g, '-'),
        name: dsName.trim() || dsId.trim(),
        dialect: dsDialect,
      });
      setAddDsOpen(false);
      setDsId('');
      setDsName('');
      notifications.show({
        title: 'Data source added',
        message: 'You can now upload DDLs or connect a live DB to it.',
        color: 'teal',
      });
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
      if (dsFilter === id) onDsFilterChange?.('ALL');
      notifications.show({ title: 'Data source removed', message: id, color: 'gray' });
      await onRefresh();
    } catch (e) {
      notifications.show({ title: 'Error', message: String(e), color: 'red' });
    }
  }

  const singleSource = dataSources.length === 1 ? dataSources[0] : null;

  return (
    <>
      <Stack gap="xs">
        <SourcesHeaderSection
          workspace={workspace}
          tables={tables}
          tablesWithRulesCount={tablesWithRulesCount}
          projectScope={projectScope}
          canEdit={canEdit}
          onOpenSmartRules={onOpenSmartRules}
          onOpenZeroPiiProfiler={onOpenZeroPiiProfiler}
          onOpenAutoPii={onOpenAutoPii}
          onOpenViewSynthesis={onOpenViewSynthesis}
          onOpenScopeModal={onOpenScopeModal}
          onOpenAddDataSource={() => setAddDsOpen(true)}
        />

        {singleSource && (
          <Group className="sdg-source-strip" justify="space-between" align="center" wrap="wrap" gap="xs">
            <Group gap={8} wrap="wrap" style={{ minWidth: 0 }}>
              <span
                aria-hidden="true"
                style={{
                  width: 8,
                  height: 8,
                  borderRadius: '50%',
                  background: 'var(--mantine-color-indigo-6)',
                  flexShrink: 0,
                }}
              />
              <Text size="xs" fw={700} truncate>
                {resolveDisplayName(singleSource)}
              </Text>
              <Badge size="xs" color="indigo" variant="light">
                {formatDialectLabel(singleSource.dialect)}
              </Badge>
              <Text size="xs" c="dimmed" className="sdg-num">
                {tables.length.toLocaleString()} table{tables.length === 1 ? '' : 's'}
                {(singleSource.ddlFiles?.length ?? 0) > 0
                  ? ` · ${singleSource.ddlFiles!.length} DDL`
                  : singleSource.jdbcUrl && tables.length > 0
                    ? ' · Live snapshot'
                    : ''}
              </Text>
              {singleSource.jdbcUrl && <Code fz="10px">{summarizeJdbcUrl(singleSource.jdbcUrl)}</Code>}
            </Group>

            {canEdit && (
              <Group gap={6} wrap="nowrap">
                <Button
                  size="compact-xs"
                  variant="light"
                  color="indigo"
                  leftSection={<Upload size={12} aria-hidden="true" />}
                  onClick={() => onOpenUploadDdl(undefined)}
                >
                  Upload DDL
                </Button>
                <Button
                  size="compact-xs"
                  variant="default"
                  leftSection={<Database size={12} aria-hidden="true" />}
                  onClick={() => onOpenLiveDb(undefined, singleSource.dialect)}
                >
                  Live DB
                </Button>
              </Group>
            )}
          </Group>
        )}

        {dataSources.length > 1 && (
          <Group gap="xs" wrap="wrap" align="center">
            {onDsFilterChange && (
              <Button
                size="compact-xs"
                variant={dsFilter === 'ALL' ? 'filled' : 'default'}
                color={dsFilter === 'ALL' ? 'indigo' : undefined}
                onClick={() => onDsFilterChange('ALL')}
              >
                All DBs ({tables.length.toLocaleString()})
              </Button>
            )}
            {dataSources.map((ds, idx) => {
              const dsTables = tables.filter((t) => t.id.dataSource === ds.id);
              const color = dataSourceColor(idx);
              const isSelected = dsFilter === ds.id;
              return (
                <Group
                  key={ds.id}
                  className="sdg-source-strip"
                  gap={8}
                  wrap="nowrap"
                  style={{
                    borderColor: isSelected ? `var(--mantine-color-${color}-6)` : undefined,
                    borderLeft: `3px solid var(--mantine-color-${color}-6)`,
                  }}
                >
                  <UnstyledButton
                    type="button"
                    aria-pressed={isSelected}
                    onClick={() => onDsFilterChange?.(isSelected ? 'ALL' : ds.id)}
                    style={{ display: 'inline-flex', alignItems: 'center', gap: 6 }}
                  >
                    <Text size="xs" fw={700}>
                      {resolveDisplayName(ds)}
                    </Text>
                    <Badge size="xs" color={color} variant="light">
                      {formatDialectLabel(ds.dialect)}
                    </Badge>
                    <Text size="11px" c="dimmed" className="sdg-num">
                      {dsTables.length}
                    </Text>
                  </UnstyledButton>
                  {canEdit && (
                    <Group gap={4} wrap="nowrap">
                      <Button
                        size="compact-xs"
                        variant="subtle"
                        color="indigo"
                        leftSection={<Upload size={11} aria-hidden="true" />}
                        onClick={() => onOpenUploadDdl(ds.id)}
                      >
                        Upload DDL
                      </Button>
                      <Button
                        size="compact-xs"
                        variant="subtle"
                        color="gray"
                        leftSection={<Database size={11} aria-hidden="true" />}
                        onClick={() => onOpenLiveDb(ds.id, ds.dialect)}
                      >
                        Live DB
                      </Button>
                      <Tooltip label={`Remove ${resolveDisplayName(ds)}`}>
                        <ActionIcon
                          className="sdg-danger-hover"
                          size="xs"
                          variant="subtle"
                          color="gray"
                          aria-label="Remove data source"
                          onClick={() => handleRemoveDataSource(ds.id)}
                        >
                          <Trash2 size={13} />
                        </ActionIcon>
                      </Tooltip>
                    </Group>
                  )}
                </Group>
              );
            })}
          </Group>
        )}
      </Stack>

      <StudioDrawer
        opened={addDsOpen}
        onClose={() => setAddDsOpen(false)}
        tier="narrow"
        title="Add Data Source to Project"
        subtitle="Register another database dialect so you can upload its DDL, introspect live tables, and link cross-DB keys."
        icon={<Database size={16} aria-hidden="true" />}
        footer={
          <>
            <Button size="xs" variant="default" onClick={() => setAddDsOpen(false)}>
              Cancel
            </Button>
            <Button
              size="xs"
              color="indigo"
              loading={busy}
              disabled={!dsName.trim() && !dsId.trim()}
              onClick={handleAddDataSource}
            >
              Add Data Source
            </Button>
          </>
        }
      >
        <Stack gap="sm">
          <TextInput
            size="xs"
            label="Display Name"
            placeholder="Billing Service (SQL Server)"
            value={dsName}
            onChange={(e) => setDsName(e.currentTarget.value)}
          />
          <TextInput
            size="xs"
            label="Short ID (used in YAML & cross-mappings)"
            placeholder="billing-mssql"
            value={dsId}
            onChange={(e) => setDsId(e.currentTarget.value)}
          />
          <Select
            size="xs"
            label="Database Dialect"
            searchable
            data={dialectOptions}
            value={dsDialect}
            onChange={(v) => setDsDialect((v as DialectType) ?? 'SQL_SERVER')}
          />
        </Stack>
      </StudioDrawer>
    </>
  );
}
