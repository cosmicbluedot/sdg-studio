import { Badge, Box, Button, Group, Paper, Stack, Text } from '@mantine/core';
import { Database, GitBranch, Upload } from 'lucide-react';
import type { EdgeMeta } from './erLayoutAndExport';

export function ErHoveredEdgeHud({ meta }: { meta: EdgeMeta }) {
  return (
    <Box
      pos="absolute"
      bottom={14}
      left={56}
      px="sm"
      py={6}
      style={{
        pointerEvents: 'none',
        background: 'var(--sdg-surface-bg)',
        border: '1px solid var(--sdg-border-strong)',
        borderRadius: 8,
        boxShadow: 'var(--sdg-shadow-md)',
        zIndex: 30,
      }}
    >
      <Group gap="xs" wrap="nowrap">
        <Badge size="xs" variant="light" color={meta.crossSource ? 'teal' : 'indigo'}>
          {meta.crossSource ? 'Cross-DB / Mapped' : meta.isSelf ? 'Self-Ref' : 'SQL FK'}
        </Badge>
        <Text size="xs" ff="monospace" fw={600}>
          {meta.parentTable} ({meta.parentCols.join(', ')}) → {meta.childTable} ({meta.childCols.join(', ')})
        </Text>
        <Badge size="xs" variant="default" color="gray">
          {meta.cardinalityLabel}
        </Badge>
      </Group>
    </Box>
  );
}

interface ErEmptyStateProps {
  canEdit: boolean;
  onOpenUploadDdl?: () => void;
  onOpenLiveDb?: () => void;
}

export function ErEmptyState({ canEdit, onOpenUploadDdl, onOpenLiveDb }: ErEmptyStateProps) {
  return (
    <Paper
      withBorder
      p="xl"
      radius="md"
      style={{ borderColor: 'var(--sdg-border)', background: 'var(--sdg-surface-bg)' }}
    >
      <Stack align="center" gap="sm" py="lg">
        <GitBranch size={28} color="var(--mantine-color-indigo-5)" aria-hidden="true" />
        <Text fw={700} size="sm">
          No tables loaded yet
        </Text>
        <Text size="xs" c="dimmed" ta="center" maw={440}>
          Upload a SQL DDL file or connect a live database to visualize your schema relationships, foreign keys, and
          business rules.
        </Text>
        {canEdit && (
          <Group gap="xs" mt={4}>
            <Button
              size="xs"
              color="indigo"
              leftSection={<Upload size={13} aria-hidden="true" />}
              disabled={!onOpenUploadDdl}
              onClick={onOpenUploadDdl}
            >
              Upload DDL
            </Button>
            <Button
              size="xs"
              variant="default"
              leftSection={<Database size={13} aria-hidden="true" />}
              disabled={!onOpenLiveDb}
              onClick={onOpenLiveDb}
            >
              Connect Live DB
            </Button>
          </Group>
        )}
      </Stack>
    </Paper>
  );
}
