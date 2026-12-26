import { Alert, Button, Group, Modal, Select, Stack, Text, TextInput } from '@mantine/core';
import { AlertTriangle, Trash2 } from 'lucide-react';
import type { DialectType } from '../../types';
import { StudioDrawer } from '../ui';

export { ProjectScopeModal } from './ProjectScopeModal';

export const DIALECT_OPTIONS: { value: DialectType; label: string }[] = [
  { value: 'DB2_ZOS', label: 'IBM DB2 for z/OS' },
  { value: 'DB2_LUW', label: 'IBM DB2 LUW' },
  { value: 'SQL_SERVER', label: 'SQL Server' },
  { value: 'POSTGRESQL', label: 'PostgreSQL' },
  { value: 'MYSQL', label: 'MySQL / MariaDB' },
  { value: 'ORACLE', label: 'Oracle' },
  { value: 'GENERIC', label: 'Generic SQL' },
];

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
    <Modal opened={opened} onClose={onClose} title="Delete Project" centered>
      <Stack gap="sm">
        <Alert color="red" icon={<AlertTriangle size={16} aria-hidden="true" />} title="Permanent Action">
          Are you sure you want to permanently delete project <b>{projectName}</b> along with its saved DDLs, column
          rules, and configuration?
        </Alert>
        <Text size="xs" c="dimmed">
          Tip: In shared or production deployments, project deletion can be restricted via{' '}
          <code>SDG_ALLOW_PROJECT_DELETE=false</code> and RBAC.
        </Text>
        <Group justify="flex-end" mt="xs" gap="xs">
          <Button size="xs" variant="default" onClick={onClose} disabled={deleting}>
            Cancel
          </Button>
          <Button
            size="xs"
            color="red"
            loading={deleting}
            leftSection={<Trash2 size={14} aria-hidden="true" />}
            onClick={onConfirm}
          >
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
    <StudioDrawer
      opened={opened}
      onClose={onClose}
      tier="narrow"
      title="Create New Project"
      footer={
        <>
          <Button size="xs" variant="default" onClick={onClose}>
            Cancel
          </Button>
          <Button size="xs" color="indigo" onClick={onCreate} disabled={!name.trim()}>
            Create Project
          </Button>
        </>
      }
    >
      <Stack gap="sm">
        <TextInput
          size="xs"
          label="Project Name"
          placeholder="claims-platform"
          value={name}
          onChange={(e) => onNameChange(e.currentTarget.value)}
        />
        <Select
          size="xs"
          label="Primary SQL Dialect (you can add more data sources after creation)"
          data={DIALECT_OPTIONS}
          value={dialect}
          onChange={(v) => onDialectChange((v as DialectType) ?? 'DB2_ZOS')}
        />
      </Stack>
    </StudioDrawer>
  );
}
