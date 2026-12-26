import {
  ActionIcon,
  Alert,
  Button,
  Group,
  MultiSelect,
  Select,
  SimpleGrid,
  Stack,
  Table,
  Text,
  TextInput,
} from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { ArrowRight, Link2, Pencil, Plus, Sparkles, Trash2 } from 'lucide-react';
import { useState } from 'react';
import { api } from '../../api';
import { formatTableId, type LogicalForeignKeyConfig, type TableDef } from '../../types';
import { StudioDrawer, StudioLedgerTable } from '../ui';
import type { SuggestedCrossMapping } from './sourceHelpers';

interface LogicalMappingsSectionProps {
  workspace: string;
  tables: TableDef[];
  mappings: LogicalForeignKeyConfig[];
  suggestedCrossMappings: SuggestedCrossMapping[];
  canEdit: boolean;
  onRefresh: () => Promise<void>;
}

export function LogicalMappingsSection({
  workspace,
  tables,
  mappings,
  suggestedCrossMappings,
  canEdit,
  onRefresh,
}: LogicalMappingsSectionProps) {
  const [mapOpen, setMapOpen] = useState(false);
  const [editingMappingName, setEditingMappingName] = useState<string | null>(null);
  const [mapName, setMapName] = useState('');
  const [srcTable, setSrcTable] = useState<string | null>(null);
  const [srcCols, setSrcCols] = useState<string[]>([]);
  const [tgtTable, setTgtTable] = useState<string | null>(null);
  const [tgtCols, setTgtCols] = useState<string[]>([]);
  const [busy, setBusy] = useState(false);

  const tableOptions = tables.map((t) => ({
    value: formatTableId(t.id),
    label: formatTableId(t.id),
  }));

  const srcTableDef = tables.find((t) => formatTableId(t.id) === srcTable);
  const tgtTableDef = tables.find((t) => formatTableId(t.id) === tgtTable);

  async function handleAcceptSuggestedMapping(s: SuggestedCrossMapping) {
    setBusy(true);
    try {
      await api.addMapping(workspace, {
        name: s.name,
        sourceTable: s.childTable,
        sourceColumns: [s.column],
        targetTable: s.parentTable,
        targetColumns: [s.column],
      });
      notifications.show({
        title: 'Cross-DB mapping linked',
        message: `${s.childTable}.${s.column} → ${s.parentTable}.${s.column}`,
        color: 'teal',
      });
      await onRefresh();
    } catch (e) {
      notifications.show({ title: 'Mapping failed', message: String(e), color: 'red' });
    } finally {
      setBusy(false);
    }
  }

  function openNewMapping() {
    setEditingMappingName(null);
    setMapName('');
    setSrcTable(null);
    setSrcCols([]);
    setTgtTable(null);
    setTgtCols([]);
    setMapOpen(true);
  }

  function openEditMapping(m: LogicalForeignKeyConfig) {
    setEditingMappingName(m.name);
    setMapName(m.name);
    setSrcTable(m.sourceTable);
    setSrcCols([...m.sourceColumns]);
    setTgtTable(m.targetTable);
    setTgtCols([...m.targetColumns]);
    setMapOpen(true);
  }

  async function handleSaveMapping() {
    if (!srcTable || !tgtTable || srcCols.length === 0 || srcCols.length !== tgtCols.length) {
      notifications.show({
        title: 'Invalid mapping',
        message: 'Select matching numbers of columns on both tables.',
        color: 'orange',
      });
      return;
    }
    const nextName = mapName.trim() || `MAP_${Date.now()}`;
    setBusy(true);
    try {
      if (editingMappingName) {
        await api.removeMapping(workspace, editingMappingName);
      }
      await api.addMapping(workspace, {
        name: nextName,
        sourceTable: srcTable,
        sourceColumns: srcCols,
        targetTable: tgtTable,
        targetColumns: tgtCols,
      });
      setMapOpen(false);
      setEditingMappingName(null);
      setMapName('');
      setSrcTable(null);
      setSrcCols([]);
      setTgtTable(null);
      setTgtCols([]);
      notifications.show({
        title: editingMappingName ? 'Mapping updated' : 'Mapping saved',
        message: 'Cross-table relationship updated in dependency graph.',
        color: 'teal',
      });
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
    <>
      <Stack gap="sm">
        <Group justify="space-between" align="flex-start" wrap="wrap" gap="md">
          <Text size="xs" c="dimmed" style={{ flex: 1, minWidth: 240 }}>
            Link columns across different databases (or unenforced relationships within one database) so synthetic IDs
            match 100%. Physical SQL foreign keys from your DDLs are already linked automatically.
          </Text>
          {canEdit && (
            <Button
              size="xs"
              variant="light"
              leftSection={<Plus size={14} aria-hidden="true" />}
              onClick={openNewMapping}
              disabled={tables.length < 2}
            >
              Add Mapping
            </Button>
          )}
        </Group>

        {canEdit && suggestedCrossMappings.length > 0 && (
          <Alert color="teal" variant="light" icon={<Sparkles size={16} />} title="Suggested Cross-Database Links">
            <Stack gap={6}>
              <Text size="xs">
                SDG detected matching key columns across your data sources. Click <b>Link</b> to connect them in one
                click:
              </Text>
              {suggestedCrossMappings.map((s) => (
                <Group key={s.name} justify="space-between" wrap="nowrap" gap="xs">
                  <Text size="xs" ff="monospace" truncate>
                    {s.childTable}.<b>{s.column}</b> → {s.parentTable}.<b>{s.column}</b>
                  </Text>
                  <Button
                    size="compact-xs"
                    variant="default"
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

        <StudioLedgerTable
          ariaLabel="Cross-database and logical mappings"
          isEmpty={mappings.length === 0}
          emptyContent={
            <Text size="xs" c="dimmed" py={4}>
              No custom cross-database or logical mappings configured yet.
            </Text>
          }
        >
          <Table striped highlightOnHover fz="xs" className="sdg-fixed-table">
            <Table.Thead>
              <Table.Tr>
                <Table.Th scope="col" w="22%">
                  Mapping Name
                </Table.Th>
                <Table.Th scope="col" w="31%">
                  Child Table &amp; Columns
                </Table.Th>
                <Table.Th scope="col" w={36} />
                <Table.Th scope="col" w="31%">
                  Parent Table &amp; Columns
                </Table.Th>
                <Table.Th scope="col" w={88} ta="right">
                  Actions
                </Table.Th>
              </Table.Tr>
            </Table.Thead>
            <Table.Tbody>
              {mappings.map((m) => (
                <Table.Tr key={m.name}>
                  <Table.Td fw={600}>
                    <div className="sdg-cell-ellipsis">{m.name}</div>
                  </Table.Td>
                  <Table.Td ff="monospace">
                    <div className="sdg-cell-ellipsis">
                      {m.sourceTable} ({m.sourceColumns.join(', ')})
                    </div>
                  </Table.Td>
                  <Table.Td>
                    <ArrowRight size={14} aria-hidden="true" />
                  </Table.Td>
                  <Table.Td ff="monospace">
                    <div className="sdg-cell-ellipsis">
                      {m.targetTable} ({m.targetColumns.join(', ')})
                    </div>
                  </Table.Td>
                  <Table.Td ta="right">
                    {canEdit && (
                      <Group gap={4} justify="flex-end" wrap="nowrap">
                        <ActionIcon
                          variant="subtle"
                          color="indigo"
                          size="sm"
                          aria-label={`Edit mapping ${m.name}`}
                          onClick={() => openEditMapping(m)}
                        >
                          <Pencil size={13} />
                        </ActionIcon>
                        <ActionIcon
                          className="sdg-danger-hover"
                          variant="subtle"
                          color="gray"
                          size="sm"
                          aria-label={`Remove mapping ${m.name}`}
                          onClick={() => handleRemoveMapping(m.name)}
                        >
                          <Trash2 size={14} />
                        </ActionIcon>
                      </Group>
                    )}
                  </Table.Td>
                </Table.Tr>
              ))}
            </Table.Tbody>
          </Table>
        </StudioLedgerTable>
      </Stack>

      <StudioDrawer
        opened={mapOpen}
        onClose={() => {
          setMapOpen(false);
          setEditingMappingName(null);
        }}
        tier="medium"
        title={
          editingMappingName ? `Edit Mapping — ${editingMappingName}` : 'Create Cross-DataSource / Logical Mapping'
        }
        icon={<Link2 size={16} aria-hidden="true" />}
        footer={
          <>
            <Button
              size="xs"
              variant="default"
              onClick={() => {
                setMapOpen(false);
                setEditingMappingName(null);
              }}
            >
              Cancel
            </Button>
            <Button
              size="xs"
              color="indigo"
              loading={busy}
              disabled={!srcTable || !tgtTable || srcCols.length === 0 || srcCols.length !== tgtCols.length}
              onClick={() => void handleSaveMapping()}
            >
              {editingMappingName ? 'Update Mapping' : 'Save Mapping'}
            </Button>
          </>
        }
      >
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
        </Stack>
      </StudioDrawer>
    </>
  );
}
