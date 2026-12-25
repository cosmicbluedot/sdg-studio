import { Badge, Button, Group, Kbd, Paper, Text, Tooltip } from '@mantine/core';
import { GitCompareArrows, RotateCcw, Save, Undo2 } from 'lucide-react';

interface UnsavedChangesBarProps {
  activeWs: string;
  isYamlContext: boolean;
  undoCount: number;
  saving: boolean;
  onUndo: () => void;
  onReviewDiff: () => void;
  onDiscard: () => void;
  onSave: () => void;
}

export function UnsavedChangesBar({
  activeWs,
  isYamlContext,
  undoCount,
  saving,
  onUndo,
  onReviewDiff,
  onDiscard,
  onSave,
}: UnsavedChangesBarProps) {
  return (
    <Paper
      withBorder
      shadow="md"
      radius="md"
      px="md"
      py="xs"
      mt="md"
      style={{
        position: 'sticky',
        bottom: 12,
        zIndex: 150,
        borderColor: 'var(--mantine-color-indigo-5)',
        background: 'var(--mantine-color-body)',
      }}
    >
      <Group justify="space-between" wrap="wrap" gap="xs">
        <Group gap="xs">
          <Badge color="orange" variant="filled" size="sm">
            Unsaved Changes
          </Badge>
          <Text size="xs" c="dimmed">
            {isYamlContext
              ? `You have unsaved edits in sdg-project.yaml for ${activeWs}.`
              : `You have unsaved rule changes in ${activeWs}.`}
          </Text>
        </Group>
        <Group gap="xs">
          {!isYamlContext && undoCount > 0 && (
            <Tooltip label={`Undo last rule edit (${undoCount} available) · ⌘Z`} withArrow>
              <Button size="xs" variant="default" leftSection={<Undo2 size={13} />} onClick={onUndo}>
                Undo
              </Button>
            </Tooltip>
          )}
          <Button size="xs" variant="default" leftSection={<GitCompareArrows size={13} />} onClick={onReviewDiff}>
            Review diff
          </Button>
          <Button size="xs" variant="light" color="red" leftSection={<RotateCcw size={13} />} onClick={onDiscard}>
            Discard Changes
          </Button>
          <Button
            size="xs"
            color="indigo"
            leftSection={<Save size={13} aria-hidden="true" />}
            rightSection={
              <Kbd size="xs" aria-hidden="true">
                ⌘S
              </Kbd>
            }
            aria-keyshortcuts="Meta+s Control+s"
            loading={saving}
            onClick={onSave}
          >
            Save Changes
          </Button>
        </Group>
      </Group>
    </Paper>
  );
}
