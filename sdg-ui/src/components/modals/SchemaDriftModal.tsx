import { Alert, Badge, Button, Group, Modal, Stack, Text } from '@mantine/core';
import { formatTableId, type SchemaDiff } from '../../types';

interface SchemaDriftModalProps {
  driftDiff: SchemaDiff | null;
  onClose: () => void;
}

export function SchemaDriftModal({ driftDiff, onClose }: SchemaDriftModalProps) {
  return (
    <Modal opened={driftDiff != null} onClose={onClose} title="Schema Drift Detected" size="lg">
      {driftDiff && (
        <Stack gap="sm">
          {driftDiff.hasBreakingChanges && (
            <Alert color="red" title="Breaking Schema Drift">
              Existing rules on preserved columns were kept intact. Review breaking column changes below.
            </Alert>
          )}
          {driftDiff.addedTables.length > 0 && (
            <Text size="sm">
              <b>Added tables:</b> {driftDiff.addedTables.map(formatTableId).join(', ')}
            </Text>
          )}
          {driftDiff.removedTables.length > 0 && (
            <Text size="sm" c="red">
              <b>Removed tables:</b> {driftDiff.removedTables.map(formatTableId).join(', ')}
            </Text>
          )}
          {driftDiff.columnChanges.map((cc, i) => (
            <Group key={i} gap="xs">
              <Badge color={cc.breaking ? 'red' : 'indigo'} size="xs">
                {cc.kind}
              </Badge>
              <Text size="xs" ff="monospace">
                {formatTableId(cc.tableId)}.{cc.columnName}: {cc.details}
              </Text>
            </Group>
          ))}
          <Group justify="flex-end">
            <Button onClick={onClose}>Acknowledge</Button>
          </Group>
        </Stack>
      )}
    </Modal>
  );
}
