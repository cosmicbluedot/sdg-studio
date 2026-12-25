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
import { ArrowRight, Link2, Plus, Sparkles, Trash2 } from 'lucide-react';
import { useState } from 'react';
import { api } from '../../api';
import { formatTableId, type LogicalForeignKeyConfig, type TableDef } from '../../types';
import { StudioDrawer } from '../ui';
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
      notifications.show({
        title: 'Mapping saved',
        message: 'Cross-table relationship added to dependency graph.',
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
              leftSection={<Plus size={14} />}
              onClick={() => setMapOpen(true)}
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
                      <ActionIcon
                        className="sdg-danger-hover"
                        variant="subtle"
                        color="gray"
                        size="sm"
                        aria-label="Remove mapping"
                        onClick={() => handleRemoveMapping(m.name)}
                      >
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

      <StudioDrawer
        opened={mapOpen}
        onClose={() => setMapOpen(false)}
        tier="medium"
        title="Create Cross-DataSource / Logical Mapping"
        icon={<Link2 size={16} aria-hidden="true" />}
        footer={
          <>
            <Button size="xs" variant="default" onClick={() => setMapOpen(false)}>
              Cancel
            </Button>
            <Button
              size="xs"
              color="indigo"
              loading={busy}
              disabled={!srcTable || !tgtTable || srcCols.length === 0 || srcCols.length !== tgtCols.length}
              onClick={handleAddMapping}
            >
              Save Mapping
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
