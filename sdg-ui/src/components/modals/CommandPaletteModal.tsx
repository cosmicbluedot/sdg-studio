import { Badge, Modal, NavLink, ScrollArea, Stack, Text, TextInput } from '@mantine/core';
import { FolderKanban, Search, Table2 } from 'lucide-react';
import { formatTableId, type TableDef, type WorkspaceSummary } from '../../types';

interface PaletteAction {
  label: string;
  group: string;
  run: () => void;
}

interface CommandPaletteModalProps {
  opened: boolean;
  query: string;
  activeWs: string | null;
  tables: TableDef[];
  workspaces: WorkspaceSummary[];
  actions: PaletteAction[];
  onQueryChange: (q: string) => void;
  onClose: () => void;
  onSelectTable: (fq: string) => void;
  onSwitchProject: (name: string) => void;
}

export function CommandPaletteModal({
  opened,
  query,
  activeWs,
  tables,
  workspaces,
  actions,
  onQueryChange,
  onClose,
  onSelectTable,
  onSwitchProject,
}: CommandPaletteModalProps) {
  const q = query.trim().toLowerCase();
  const filteredActions = actions.filter((a) => !q || a.label.toLowerCase().includes(q));
  const filteredTables = tables
    .filter(
      (t) =>
        !q ||
        t.id.name.toLowerCase().includes(q) ||
        (t.id.schema ?? '').toLowerCase().includes(q) ||
        (t.id.dataSource ?? '').toLowerCase().includes(q)
    )
    .slice(0, 12);
  const matchingProjects = workspaces.filter((w) => w.name !== activeWs && (!q || w.name.toLowerCase().includes(q)));

  return (
    <Modal opened={opened} onClose={onClose} withCloseButton={false} size="md" padding="sm">
      <Stack gap="xs">
        <TextInput
          autoFocus
          placeholder="Jump to table, project, or action..."
          leftSection={<Search size={15} />}
          value={query}
          onChange={(e) => onQueryChange(e.currentTarget.value)}
        />
        <ScrollArea.Autosize mah={360}>
          <Stack gap={4}>
            {filteredTables.length > 0 && (
              <>
                <Text size="xs" fw={700} c="dimmed" px="xs" pt={4}>
                  Tables in {activeWs}
                </Text>
                {filteredTables.map((t) => {
                  const fq = formatTableId(t.id);
                  return (
                    <NavLink
                      key={fq}
                      label={t.id.name}
                      description={
                        t.id.dataSource ? `${t.id.dataSource} · ${t.id.schema ?? ''}` : (t.id.schema ?? undefined)
                      }
                      leftSection={<Table2 size={14} />}
                      onClick={() => {
                        onSelectTable(fq);
                        onClose();
                      }}
                    />
                  );
                })}
              </>
            )}
            {filteredActions.length > 0 && (
              <>
                <Text size="xs" fw={700} c="dimmed" px="xs" pt={4}>
                  Actions &amp; Views
                </Text>
                {filteredActions.map((a) => (
                  <NavLink
                    key={a.label}
                    label={a.label}
                    rightSection={
                      <Badge size="xs" variant="light" color="gray">
                        {a.group}
                      </Badge>
                    }
                    onClick={() => {
                      onClose();
                      a.run();
                    }}
                  />
                ))}
              </>
            )}
            {matchingProjects.length > 0 && (
              <>
                <Text size="xs" fw={700} c="dimmed" px="xs" pt={4}>
                  Switch Project
                </Text>
                {matchingProjects.map((w) => (
                  <NavLink
                    key={w.name}
                    label={w.name}
                    leftSection={<FolderKanban size={14} />}
                    onClick={() => {
                      onClose();
                      onSwitchProject(w.name);
                    }}
                  />
                ))}
              </>
            )}
          </Stack>
        </ScrollArea.Autosize>
      </Stack>
    </Modal>
  );
}
