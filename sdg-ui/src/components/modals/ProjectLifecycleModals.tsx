import { Alert, Badge, Button, Group, Modal, MultiSelect, Select, Stack, Text, TextInput } from '@mantine/core';
import { AlertTriangle, Trash2 } from 'lucide-react';
import { formatTableId, resolveProjectScope, type DialectType, type TableDef } from '../../types';

export const DIALECT_OPTIONS: { value: DialectType; label: string }[] = [
  { value: 'DB2_ZOS', label: 'IBM DB2 for z/OS' },
  { value: 'DB2_LUW', label: 'IBM DB2 LUW' },
  { value: 'SQL_SERVER', label: 'SQL Server' },
  { value: 'POSTGRESQL', label: 'PostgreSQL' },
  { value: 'MYSQL', label: 'MySQL / MariaDB' },
  { value: 'ORACLE', label: 'Oracle' },
  { value: 'GENERIC', label: 'Generic SQL' },
];

export function ProjectScopeModal({
  opened,
  tables,
  scopeDraft,
  saving,
  onClose,
  onChange,
  onSave,
}: {
  opened: boolean;
  tables: TableDef[];
  scopeDraft: string[];
  saving: boolean;
  onClose: () => void;
  onChange: (vals: string[]) => void;
  onSave: () => void;
}) {
  const preview = scopeDraft.length > 0 ? resolveProjectScope(tables, scopeDraft) : null;
  return (
    <Modal opened={opened} onClose={onClose} size="lg" title="Manage Project Table Scope">
      <Stack gap="md">
        <Alert color="indigo" variant="light" py={8}>
          <Text size="xs">
            Pick the core tables your project actually uses (e.g., 30 tables out of a 1,000-table schema).{' '}
            <b>Schema</b>, <b>Graph</b>, <b>Runs</b>, and <b>Migrate</b> will default to your project scope while
            letting you toggle to <b>+ FK Dependencies</b> or <b>All Tables</b> anytime.
          </Text>
        </Alert>

        <MultiSelect
          label={`Core Project Tables (${scopeDraft.length} selected of ${tables.length})`}
          placeholder="Leave empty to include all tables..."
          searchable
          clearable
          maxDropdownHeight={280}
          data={tables.map((t) => formatTableId(t.id))}
          value={scopeDraft}
          onChange={onChange}
        />

        {preview && (
          <Group gap="xs">
            <Badge size="sm" color="indigo" variant="filled">
              {preview.coreIds.size} Core Project Tables
            </Badge>
            {preview.fkDepIds.size > 0 && (
              <Badge size="sm" color="teal" variant="light">
                +{preview.fkDepIds.size} Auto-Resolved FK Parent{preview.fkDepIds.size === 1 ? '' : 's'}
              </Badge>
            )}
            <Badge size="sm" color="gray" variant="light">
              {tables.length - preview.corePlusFkIds.size} Hidden by Default
            </Badge>
          </Group>
        )}

        <Group justify="space-between" mt="xs">
          <Button variant="subtle" size="xs" color="gray" onClick={() => onChange([])}>
            Clear Scope (Show All)
          </Button>
          <Group gap="xs">
            <Button variant="default" size="xs" onClick={onClose}>
              Cancel
            </Button>
            <Button color="indigo" size="xs" loading={saving} onClick={onSave}>
              Save Project Scope
            </Button>
          </Group>
        </Group>
      </Stack>
    </Modal>
  );
}

export function DeleteProjectModal({
  opened,
  projectName,
  deleting,
  onClose,
  onConfirm,
}: {
  opened: boolean;
  projectName: string | null;
  deleting: boolean;
  onClose: () => void;
  onConfirm: () => void;
}) {
  return (
    <Modal opened={opened} onClose={onClose} title="Delete Project">
      <Stack gap="sm">
        <Alert color="red" icon={<AlertTriangle size={16} />} title="Permanent Action">
          Are you sure you want to permanently delete project <b>{projectName}</b> along with its saved DDLs, column
          rules, and configuration?
        </Alert>
        <Text size="xs" c="dimmed">
          Tip: In shared or production deployments, project deletion can be restricted via{' '}
          <code>SDG_ALLOW_PROJECT_DELETE=false</code> and RBAC.
        </Text>
        <Group justify="flex-end" mt="xs">
          <Button variant="default" onClick={onClose}>
            Cancel
          </Button>
          <Button color="red" loading={deleting} leftSection={<Trash2 size={14} />} onClick={onConfirm}>
            Delete Project
          </Button>
        </Group>
      </Stack>
    </Modal>
  );
}

export function NewProjectModal({
  opened,
  name,
  dialect,
  onClose,
  onNameChange,
  onDialectChange,
  onCreate,
}: {
  opened: boolean;
  name: string;
  dialect: DialectType;
  onClose: () => void;
  onNameChange: (val: string) => void;
  onDialectChange: (val: DialectType) => void;
  onCreate: () => void;
}) {
  return (
    <Modal opened={opened} onClose={onClose} title="Create New Project">
      <Stack gap="sm">
        <TextInput
          label="Project Name"
          placeholder="claims-platform"
          value={name}
          onChange={(e) => onNameChange(e.currentTarget.value)}
        />
        <Select
          label="Primary SQL Dialect (you can add more data sources after creation)"
          data={DIALECT_OPTIONS}
          value={dialect}
          onChange={(v) => onDialectChange((v as DialectType) ?? 'DB2_ZOS')}
        />
        <Group justify="flex-end" mt="xs">
          <Button variant="default" onClick={onClose}>
            Cancel
          </Button>
          <Button onClick={onCreate} disabled={!name.trim()}>
            Create Project
          </Button>
        </Group>
      </Stack>
    </Modal>
  );
}
