import { useMemo, useState } from 'react';
import {
  ActionIcon,
  Alert,
  Badge,
  Button,
  Card,
  Code,
  Group,
  Modal,
  MultiSelect,
  Select,
  SimpleGrid,
  Stack,
  Table,
  Text,
  TextInput,
  ThemeIcon,
  Title,
  Tooltip,
} from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { ArrowRight, Database, Link2, Plus, Sparkles, Trash2, Upload } from 'lucide-react';
import { api } from '../api';
import {
  formatDialectLabel,
  formatSqlTableName,
  formatTableId,
  type DataSourceConfig,
  type DialectType,
  type ProjectConfig,
  type SchemaResponse,
} from '../types';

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
  onSelectTable: (tableKey: string) => void;
}

function summarizeJdbcUrl(url?: string): string | null {
  if (!url) return null;
  const cleaned = url.replace(/^jdbc:/i, '').split('?')[0];
  return cleaned.length > 54 ? cleaned.slice(0, 51) + '...' : cleaned;
}

export function DataSourcesView({
  workspace,
  schema,
  config,
  canEdit = true,
  onRefresh,
  onOpenUploadDdl,
  onOpenLiveDb,
  onSelectTable,
}: DataSourcesViewProps) {
  const dataSources: DataSourceConfig[] = schema.dataSources ?? [];
  const mappings = config.logicalForeignKeys ?? [];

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

  // Auto-detect likely cross-DB column matches (e.g. shipments.customer_code -> customers.customer_code)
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
    <Stack gap="lg">
      {/* Data Sources Section */}
      <Stack gap="sm">
        <Group justify="space-between" align="flex-start" wrap="nowrap" gap="md">
          <div style={{ flex: 1, minWidth: 0 }}>
            <Title order={4}>Data Sources ({dataSources.length})</Title>
            <Text size="sm" c="dimmed">
              A project can contain one database or multiple databases (e.g., DB2 z/OS + SQL Server) generated together with matching keys.
            </Text>
          </div>
          {canEdit && (
            <Button size="sm" style={{ flexShrink: 0 }} leftSection={<Plus size={15} />} onClick={() => setAddDsOpen(true)}>
              Add Data Source
            </Button>
          )}
        </Group>

        <SimpleGrid cols={{ base: 1, md: dataSources.length > 1 ? 2 : 1 }} spacing="md">
          {dataSources.map((ds, idx) => {
            const dsTables =
              dataSources.length > 1
                ? schema.tables.filter((t) => t.id.dataSource === ds.id)
                : schema.tables;
            const color = dataSourceColor(idx);

            return (
              <Card key={ds.id} withBorder shadow="xs" padding="md">
                <Stack gap="sm">
                  <Group justify="space-between" align="flex-start">
                    <Group gap="sm">
                      <ThemeIcon size="lg" radius="md" variant="light" color={color}>
                        <Database size={18} />
                      </ThemeIcon>
                      <div>
                        <Group gap={8}>
                          <Text fw={700} size="md">
                            {!ds.name || ds.name.toUpperCase() === ds.dialect.toUpperCase() || ds.name.toLowerCase() === formatDialectLabel(ds.dialect).toLowerCase()
                              ? 'Primary Database'
                              : ds.name}
                          </Text>
                          <Badge color={color} variant="light">
                            {formatDialectLabel(ds.dialect)}
                          </Badge>
                        </Group>
                        <Text size="xs" c="dimmed">
                          ID: <code>{ds.id}</code> · {dsTables.length} table(s) · {ds.ddlFiles?.length ?? 0} DDL file(s)
                        </Text>
                      </div>
                    </Group>

                    {canEdit && dataSources.length > 1 && (
                      <ActionIcon
                        variant="subtle"
                        color="red"
                        aria-label="Remove data source"
                        onClick={() => handleRemoveDataSource(ds.id)}
                      >
                        <Trash2 size={15} />
                      </ActionIcon>
                    )}
                  </Group>

                  {ds.jdbcUrl && (
                    <Group gap={6} wrap="wrap">
                      <Code fz={11}>{summarizeJdbcUrl(ds.jdbcUrl)}</Code>
                      {(ds.schemas ?? []).map((sch) => (
                        <Badge key={sch} size="xs" variant="dot" color={color}>
                          {sch}
                        </Badge>
                      ))}
                      {(ds.ddlFiles?.length ?? 0) === 0 && dsTables.length > 0 && (
                        <Badge size="xs" variant="light" color="teal">
                          Live snapshot saved
                        </Badge>
                      )}
                    </Group>
                  )}

                  {dsTables.length > 0 && (
                    <Group gap={6} wrap="wrap">
                      {dsTables.map((t) => {
                        const fq = formatTableId(t.id);
                        return (
                          <Tooltip key={fq} label={`Click to edit rules for ${formatSqlTableName(t.id)}`}>
                            <Badge
                              size="sm"
                              variant="outline"
                              color={color}
                              style={{ cursor: 'pointer', textTransform: 'none', fontFamily: 'var(--mantine-font-family-monospace)' }}
                              onClick={() => onSelectTable(fq)}
                            >
                              {t.id.name}
                            </Badge>
                          </Tooltip>
                        );
                      })}
                    </Group>
                  )}

                  {canEdit && (
                    <Group gap="xs" mt={4}>
                      <Button
                        size="xs"
                        variant="light"
                        leftSection={<Upload size={13} />}
                        onClick={() => onOpenUploadDdl(dataSources.length > 1 ? ds.id : undefined)}
                      >
                        Upload / Paste DDL
                      </Button>
                      <Button
                        size="xs"
                        variant="default"
                        leftSection={<Database size={13} />}
                        onClick={() => onOpenLiveDb(dataSources.length > 1 ? ds.id : undefined, ds.dialect)}
                      >
                        Connect Live DB / Auto-Profile
                      </Button>
                    </Group>
                  )}
                </Stack>
              </Card>
            );
          })}
        </SimpleGrid>
      </Stack>

      {/* Cross-DataSource & Logical Relationship Mappings */}
      <Card withBorder shadow="xs" padding="md">
        <Stack gap="sm">
          <Group justify="space-between" align="flex-start" wrap="nowrap" gap="md">
            <div style={{ flex: 1, minWidth: 0 }}>
              <Group gap="xs">
                <Link2 size={17} />
                <Title order={5}>Cross-DataSource &amp; Logical Key Mappings ({mappings.length})</Title>
              </Group>
              <Text size="xs" c="dimmed">
                Link columns across different databases (or unenforced relationships within one database) so synthetic IDs match 100%.
              </Text>
            </div>
            {canEdit && (
              <Button
                size="xs"
                variant="light"
                style={{ flexShrink: 0 }}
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
            <Text size="sm" c="dimmed" py="xs">
              No custom cross-database or logical mappings yet. Physical SQL foreign keys from your DDLs are already linked automatically.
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
      </Card>

      {/* Add Data Source Modal */}
      <Modal opened={addDsOpen} onClose={() => setAddDsOpen(false)} title="Add Data Source to Project">
        <Stack gap="sm">
          <TextInput
            label="Display Name"
            placeholder="Claims Service (SQL Server)"
            value={dsName}
            onChange={(e) => setDsName(e.currentTarget.value)}
          />
          <TextInput
            label="Short ID (used in YAML & cross-mappings)"
            placeholder="claims-mssql"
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
            placeholder="MAP_CLAIM_TO_DB2_MEMBER"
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
