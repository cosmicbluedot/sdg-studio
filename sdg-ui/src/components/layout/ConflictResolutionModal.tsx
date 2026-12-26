import { Alert, Button, Group, Modal, Stack, Text } from '@mantine/core';
import { AlertTriangle } from 'lucide-react';
import { useState } from 'react';
import type { ProjectConfig } from '../../types';

export interface ConflictState {
  message: string;
  currentVersion: number | null;
  pendingKind: 'config' | 'yaml';
  pendingConfig?: ProjectConfig;
  pendingYaml?: string;
}

interface ConflictResolutionModalProps {
  conflict: ConflictState | null;
  onClose: () => void;
  onReloadLatest: () => Promise<void>;
  onForceSave: (pending: ConflictState) => Promise<void>;
}

export function ConflictResolutionModal({
  conflict,
  onClose,
  onReloadLatest,
  onForceSave,
}: ConflictResolutionModalProps) {
  const [busyAction, setBusyAction] = useState<'reload' | 'overwrite' | null>(null);

  return (
    <Modal
      opened={conflict !== null}
      onClose={() => {
        if (!busyAction) onClose();
      }}
      closeOnClickOutside={!busyAction}
      closeOnEscape={!busyAction}
      title={
        <Group gap="xs">
          <AlertTriangle size={16} color="var(--mantine-color-orange-6)" aria-hidden="true" />
          <Text fw={700} size="sm">
            Concurrent Edit Conflict (409)
          </Text>
        </Group>
      }
    >
      <Stack gap="sm">
        <Alert color="orange" variant="light">
          {conflict?.message}
        </Alert>
        <Text size="xs" c="dimmed">
          Another tab or teammate saved version <strong>v{conflict?.currentVersion ?? '?'}</strong> while you were
          editing. Reload the latest version to avoid overwriting their work, or force-save your local changes on top.
        </Text>
        <Group justify="flex-end" gap="xs" mt="xs">
          <Button
            size="xs"
            variant="default"
            loading={busyAction === 'reload'}
            disabled={busyAction !== null && busyAction !== 'reload'}
            onClick={async () => {
              setBusyAction('reload');
              try {
                await onReloadLatest();
                onClose();
              } finally {
                setBusyAction(null);
              }
            }}
          >
            Reload Latest
          </Button>
          <Button
            size="xs"
            color="orange"
            loading={busyAction === 'overwrite'}
            disabled={busyAction !== null && busyAction !== 'overwrite'}
            onClick={async () => {
              if (!conflict) return;
              const pending = conflict;
              setBusyAction('overwrite');
              try {
                await onForceSave(pending);
                onClose();
              } finally {
                setBusyAction(null);
              }
            }}
          >
            Overwrite Anyway
          </Button>
        </Group>
      </Stack>
    </Modal>
  );
}
