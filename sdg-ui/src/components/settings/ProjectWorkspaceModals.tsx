import { Button, Group, Modal, Stack, Text, TextInput } from '@mantine/core';

interface ProjectWorkspaceModalsProps {
  workspace: string;
  renameModalOpen: boolean;
  renameValue: string;
  renaming: boolean;
  onRenameValueChange: (val: string) => void;
  onRenameSubmit: () => void;
  onRenameClose: () => void;
  cloneModalOpen: boolean;
  cloneValue: string;
  cloning: boolean;
  onCloneValueChange: (val: string) => void;
  onCloneSubmit: () => void;
  onCloneClose: () => void;
}

export function ProjectWorkspaceModals({
  workspace,
  renameModalOpen,
  renameValue,
  renaming,
  onRenameValueChange,
  onRenameSubmit,
  onRenameClose,
  cloneModalOpen,
  cloneValue,
  cloning,
  onCloneValueChange,
  onCloneSubmit,
  onCloneClose,
}: ProjectWorkspaceModalsProps) {
  return (
    <>
      <Modal opened={renameModalOpen} onClose={onRenameClose} title="Rename Project" size="sm">
        <Stack gap="sm">
          <Text size="xs" c="dimmed">
            Updates project ID across all metadata tables (files, revisions, memberships, runs, and API tokens)
            transactionally.
          </Text>
          <TextInput
            size="xs"
            label="New Project Name"
            value={renameValue}
            onChange={(e) => onRenameValueChange(e.currentTarget.value)}
            placeholder="new-project-name"
          />
          <Group justify="flex-end" gap="xs">
            <Button size="xs" variant="default" onClick={onRenameClose}>
              Cancel
            </Button>
            <Button
              size="xs"
              loading={renaming}
              disabled={!renameValue.trim() || renameValue.trim() === workspace}
              onClick={onRenameSubmit}
            >
              Rename Project
            </Button>
          </Group>
        </Stack>
      </Modal>

      <Modal opened={cloneModalOpen} onClose={onCloneClose} title="Duplicate Project" size="sm">
        <Stack gap="sm">
          <Text size="xs" c="dimmed">
            Creates a new private copy of <strong>{workspace}</strong>&apos;s YAML, DDLs, and CSVs with you as its
            PROJECT_ADMIN.
          </Text>
          <TextInput
            size="xs"
            label="New Copy Name"
            value={cloneValue}
            onChange={(e) => onCloneValueChange(e.currentTarget.value)}
            placeholder={`${workspace}-copy`}
          />
          <Group justify="flex-end" gap="xs">
            <Button size="xs" variant="default" onClick={onCloneClose}>
              Cancel
            </Button>
            <Button size="xs" color="indigo" loading={cloning} disabled={!cloneValue.trim()} onClick={onCloneSubmit}>
              Duplicate Project
            </Button>
          </Group>
        </Stack>
      </Modal>
    </>
  );
}
