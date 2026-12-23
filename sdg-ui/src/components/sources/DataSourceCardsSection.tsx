import { useState } from 'react';
import {
  ActionIcon,
  Badge,
  Button,
  Code,
  Group,
  Modal,
  Paper,
  Select,
  SimpleGrid,
  Stack,
  Text,
  TextInput,
  ThemeIcon,
  Title,
  Tooltip,
} from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { Activity, Database, Plus, ShieldAlert, SlidersHorizontal, Trash2, Upload, Wand2 } from 'lucide-react';
import { api } from '../../api';
import {
  formatDialectLabel,
  type DataSourceConfig,
  type DialectType,
  type ResolvedProjectScope,
  type TableDef,
} from '../../types';
import { DIALECT_OPTIONS, dataSourceColor, summarizeJdbcUrl } from './sourceHelpers';

interface DataSourceCardsSectionProps {
  workspace: string;
  dataSources: DataSourceConfig[];
  tables: TableDef[];
  tablesWithRulesCount: number;
  projectScope: ResolvedProjectScope;
  canEdit: boolean;
  onRefresh: () => Promise<void>;
  onOpenUploadDdl: (dataSourceId?: string) => void;
  onOpenLiveDb: (dataSourceId?: string, dialect?: DialectType) => void;
  onOpenZeroPiiProfiler?: () => void;
  onOpenAutoPii?: () => void;
  onOpenViewSynthesis?: () => void;
  onOpenScopeModal?: () => void;
}

export function DataSourceCardsSection({
  workspace,
  dataSources,
  tables,
  tablesWithRulesCount,
  projectScope,
  canEdit,
  onRefresh,
  onOpenUploadDdl,
  onOpenLiveDb,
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
      notifications.show({ title: 'Data source removed', message: id, color: 'gray' });
      await onRefresh();
    } catch (e) {
      notifications.show({ title: 'Error', message: String(e), color: 'red' });
    }
  }

  return (
    <>
      <Stack gap="xs">
        <Group justify="space-between" align="center" wrap="wrap" gap="sm">
          <div>
            <Group gap="xs">
              <Title order={4}>Data Sources &amp; Tables</Title>
              <Badge size="sm" variant="light" color="indigo">
                {tables.length.toLocaleString()} table{tables.length === 1 ? '' : 's'}
              </Badge>
              {projectScope.hasScope && (
                <Badge size="sm" variant="filled" color="indigo">
                  {projectScope.coreIds.size.toLocaleString()} in Project Scope
                  {projectScope.fkDepIds.size > 0 ? ` (+${projectScope.fkDepIds.size} FK)` : ''}
                </Badge>
              )}
              {tablesWithRulesCount > 0 && (
                <Badge size="sm" variant="light" color="teal">
                  {tablesWithRulesCount.toLocaleString()} with business rules
                </Badge>
              )}
            </Group>
            <Text size="xs" c="dimmed" mt={2}>
              Connect one or more databases, inspect your schema tables, configure column or business rules, and link
              cross-DB keys.
            </Text>
          </div>
          <Group gap="xs" wrap="wrap">
            {canEdit && onOpenZeroPiiProfiler && (
              <Tooltip label="Learn curves, categories, correlations, and PII from a live DB, CSV, or air-gapped profile.json without storing raw rows">
                <Button
                  size="xs"
                  variant="default"
                  leftSection={<Activity size={13} />}
                  onClick={onOpenZeroPiiProfiler}
                >
                  Zero-PII Profile
                </Button>
              </Tooltip>
            )}
            {onOpenAutoPii && tables.length > 0 && (
              <Tooltip label="Scan schema columns for PII and bind safe synthetic Faker rules or masking strategies">
                <Button size="xs" variant="default" leftSection={<ShieldAlert size={13} />} onClick={onOpenAutoPii}>
                  Auto-PII Scan
                </Button>
              </Tooltip>
            )}
            {onOpenViewSynthesis && tables.length > 0 && (
              <Tooltip label="Compile a SQL CREATE VIEW or SELECT query into base-table rules or a named scenario">
                <Button
                  size="xs"
                  variant="default"
                  leftSection={<Wand2 size={13} aria-hidden="true" />}
                  onClick={onOpenViewSynthesis}
                >
                  From SQL View
                </Button>
              </Tooltip>
            )}
            {canEdit && onOpenScopeModal && tables.length > 1 && (
              <Tooltip label="Open Bulk Project Table Scope manager (Dual-Pane Catalog, Wildcards, Bulk Paste)">
                <Button
                  size="xs"
                  variant={projectScope.hasScope ? 'light' : 'default'}
                  color={projectScope.hasScope ? 'indigo' : undefined}
                  leftSection={<SlidersHorizontal size={13} aria-hidden="true" />}
                  onClick={onOpenScopeModal}
                >
                  Bulk Scope
                  {projectScope.hasScope
                    ? ` (${projectScope.coreIds.size.toLocaleString()}/${tables.length.toLocaleString()})`
                    : ''}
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
            const dsTables = dataSources.length > 1 ? tables.filter((t) => t.id.dataSource === ds.id) : tables;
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
                          {!ds.name ||
                          ds.name.toUpperCase() === ds.dialect.toUpperCase() ||
                          ds.name.toLowerCase() === formatDialectLabel(ds.dialect).toLowerCase()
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
                        {ds.jdbcUrl && <Code fz="10px">{summarizeJdbcUrl(ds.jdbcUrl)}</Code>}
                      </Group>
                    </div>
                  </Group>

                  <Group gap={6} wrap="nowrap">
                    {canEdit && (
                      <>
                        <Button
                          size="compact-xs"
                          variant="light"
                          color="indigo"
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
                        className="sdg-danger-hover"
                        size="sm"
                        variant="subtle"
                        color="gray"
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
    </>
  );
}
