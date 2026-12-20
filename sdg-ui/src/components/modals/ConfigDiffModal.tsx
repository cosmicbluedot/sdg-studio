import { useMemo } from 'react';
import { Badge, Box, Button, Group, Modal, ScrollArea, Stack, Text } from '@mantine/core';
import { GitCompareArrows, Save } from 'lucide-react';
import { collapseDiffContext, computeLineDiff } from '../../utils/lineDiff';
import { withStableKeys } from '../../utils/listKeys';

interface ConfigDiffModalProps {
  opened: boolean;
  title: string;
  beforeText: string;
  afterText: string;
  saving?: boolean;
  onClose: () => void;
  onSave: () => void;
}

export function ConfigDiffModal({
  opened,
  title,
  beforeText,
  afterText,
  saving = false,
  onClose,
  onSave,
}: ConfigDiffModalProps) {
  const diff = useMemo(() => computeLineDiff(beforeText, afterText), [beforeText, afterText]);
  const collapsed = useMemo(() => collapseDiffContext(diff.lines, 3), [diff.lines]);
  const hasChanges = diff.added > 0 || diff.removed > 0;

  return (
    <Modal
      opened={opened}
      onClose={onClose}
      size="xl"
      title={
        <Group gap="xs">
          <GitCompareArrows size={16} />
          <Text fw={600} size="sm">
            {title}
          </Text>
          {hasChanges && (
            <Group gap={4}>
              <Badge size="xs" color="teal" variant="light">
                +{diff.added}
              </Badge>
              <Badge size="xs" color="red" variant="light">
                -{diff.removed}
              </Badge>
            </Group>
          )}
        </Group>
      }
    >
      <Stack gap="sm">
        {!hasChanges ? (
          <Text size="xs" c="dimmed" py="md" ta="center">
            No differences from the last saved version.
          </Text>
        ) : (
          <ScrollArea h={420} type="auto" offsetScrollbars>
            <Box
              ff="monospace"
              fz="11.5px"
              style={{
                border: '1px solid var(--sdg-border)',
                borderRadius: 8,
                overflow: 'hidden',
                lineHeight: 1.55,
              }}
            >
              {withStableKeys(collapsed, (item) =>
                item.type === 'hunk'
                  ? `hunk:${item.skipped}`
                  : `${item.type}:${item.oldLine ?? ''}:${item.newLine ?? ''}:${item.text}`
              ).map(({ item, key }) => {
                if (item.type === 'hunk') {
                  return (
                    <Box
                      key={key}
                      px="sm"
                      py={2}
                      c="dimmed"
                      style={{
                        background: 'var(--sdg-surface-subtle)',
                        borderTop: '1px solid var(--sdg-border)',
                        borderBottom: '1px solid var(--sdg-border)',
                        fontSize: '10.5px',
                      }}
                    >
                      ··· {item.skipped} unchanged line{item.skipped === 1 ? '' : 's'} ···
                    </Box>
                  );
                }
                const bg =
                  item.type === 'add'
                    ? 'var(--mantine-color-teal-light)'
                    : item.type === 'remove'
                      ? 'var(--mantine-color-red-light)'
                      : 'transparent';
                const prefix = item.type === 'add' ? '+' : item.type === 'remove' ? '−' : ' ';
                return (
                  <Box
                    key={key}
                    px="xs"
                    style={{
                      display: 'flex',
                      gap: 10,
                      background: bg,
                      whiteSpace: 'pre',
                    }}
                  >
                    <Text span w={32} ta="right" c="dimmed" fz="10.5px" style={{ userSelect: 'none', flexShrink: 0 }}>
                      {item.oldLine ?? ''}
                    </Text>
                    <Text span w={32} ta="right" c="dimmed" fz="10.5px" style={{ userSelect: 'none', flexShrink: 0 }}>
                      {item.newLine ?? ''}
                    </Text>
                    <Text
                      span
                      w={12}
                      fw={700}
                      c={item.type === 'add' ? 'teal' : item.type === 'remove' ? 'red' : 'dimmed'}
                      style={{ userSelect: 'none', flexShrink: 0 }}
                    >
                      {prefix}
                    </Text>
                    <Text span fz="11.5px">
                      {item.text || ' '}
                    </Text>
                  </Box>
                );
              })}
            </Box>
          </ScrollArea>
        )}
        <Group justify="flex-end" gap="xs">
          <Button size="xs" variant="default" onClick={onClose}>
            Close
          </Button>
          <Button
            size="xs"
            color="indigo"
            leftSection={<Save size={13} />}
            disabled={!hasChanges}
            loading={saving}
            onClick={onSave}
          >
            Save Changes
          </Button>
        </Group>
      </Stack>
    </Modal>
  );
}
