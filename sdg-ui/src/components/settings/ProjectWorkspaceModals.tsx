import { Button, Stack, Text, TextInput } from '@mantine/core';
import { StudioDrawer } from '../ui';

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
      <StudioDrawer
        opened={renameModalOpen}
        onClose={onRenameClose}
        tier="narrow"
        title="Rename Project"
        footer={
          <>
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
          </>
        }
      >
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
        </Stack>
      </StudioDrawer>

      <StudioDrawer
        opened={cloneModalOpen}
        onClose={onCloneClose}
        tier="narrow"
        title="Duplicate Project"
        footer={
          <>
            <Button size="xs" variant="default" onClick={onCloneClose}>
              Cancel
            </Button>
            <Button size="xs" color="indigo" loading={cloning} disabled={!cloneValue.trim()} onClick={onCloneSubmit}>
              Duplicate Project
            </Button>
          </>
        }
      >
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
        </Stack>
      </StudioDrawer>
    </>
  );
}
