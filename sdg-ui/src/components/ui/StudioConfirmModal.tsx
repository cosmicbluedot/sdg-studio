import { Button, Group, Modal, Stack, Text } from '@mantine/core';
import type { ReactNode } from 'react';

export interface StudioConfirmModalProps {
  opened: boolean;
  onClose: () => void;
  onConfirm: () => void | Promise<void>;
  title: string;
  description: ReactNode;
  confirmLabel?: string;
  cancelLabel?: string;
  confirmColor?: string;
  confirmDisabled?: boolean;
  loading?: boolean;
  children?: ReactNode;
}

/**
 * Centered modal reserved strictly for atomic destructive or blocking confirmation interrupts
 * (e.g., Delete Project, Rollback Target DB, Clean & Reload confirmation).
 */
export function StudioConfirmModal({
  opened,
  onClose,
  onConfirm,
  title,
  description,
  confirmLabel = 'Confirm',
  cancelLabel = 'Cancel',
  confirmColor = 'red',
  confirmDisabled = false,
  loading = false,
  children,
}: StudioConfirmModalProps) {
  return (
    <Modal opened={opened} onClose={onClose} title={title} size="sm" centered>
      <Stack gap="md">
        {typeof description === 'string' ? (
          <Text size="xs" c="dimmed">
            {description}
          </Text>
        ) : (
          description
        )}
        {children}
        <Group justify="flex-end" gap="xs">
          <Button size="xs" variant="default" onClick={onClose} disabled={loading}>
            {cancelLabel}
          </Button>
          <Button
            size="xs"
            color={confirmColor}
            loading={loading}
            disabled={confirmDisabled}
            onClick={() => void onConfirm()}
          >
            {confirmLabel}
          </Button>
        </Group>
      </Stack>
    </Modal>
  );
}
