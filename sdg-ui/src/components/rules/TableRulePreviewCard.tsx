import { ActionIcon, Alert, Badge, Button, Card, Code, Group, ScrollArea, Stack, Table, Text } from '@mantine/core';
import { RefreshCw, X } from 'lucide-react';
import type { PreviewResponse } from '../../types';
import { withStableKeys } from '../../utils/listKeys';

interface TableRulePreviewCardProps {
  tableName: string;
  preview: PreviewResponse | null;
  loading: boolean;
  error: string | null;
  onRefresh: () => void;
  onClose: () => void;
}

export function TableRulePreviewCard({
  tableName,
  preview,
  loading,
  error,
  onRefresh,
  onClose,
}: TableRulePreviewCardProps) {
  return (
    <>
      {error && (
        <Alert color="red" variant="light" withCloseButton onClose={onClose} py={8}>
          <Text size="xs">{error}</Text>
        </Alert>
      )}
      {preview && (
        <Card withBorder p="xs" radius="sm" bg="var(--sdg-surface-bg)" style={{ borderColor: 'var(--sdg-border)' }}>
          <Stack gap={6}>
            <Group justify="space-between" wrap="wrap" gap="xs">
              <Group gap="xs">
                <Badge size="xs" color="teal" variant="light">
                  Live Rule Preview ({preview.rows.length} rows)
                </Badge>
                <Text size="xs" c="dimmed">
                  Generated live from your draft rules for <Code>{tableName}</Code>
                </Text>
              </Group>
              <Group gap={4}>
                <Button
                  size="compact-xs"
                  variant="subtle"
                  leftSection={<RefreshCw size={11} aria-hidden="true" />}
                  loading={loading}
                  onClick={onRefresh}
                >
                  Refresh
                </Button>
                <ActionIcon size="sm" variant="subtle" color="gray" onClick={onClose} aria-label="Close preview">
                  <X size={12} />
                </ActionIcon>
              </Group>
            </Group>
            {preview.rows.length === 0 ? (
              <Text size="xs" c="dimmed" fs="italic">
                0 rows generated in this sample.
              </Text>
            ) : (
              <ScrollArea mah={190}>
                <Table striped withTableBorder fz="11px" verticalSpacing={4}>
                  <Table.Thead>
                    <Table.Tr>
                      {preview.columns.map((c) => (
                        <Table.Th key={c} ff="monospace">
                          {c}
                        </Table.Th>
                      ))}
                    </Table.Tr>
                  </Table.Thead>
                  <Table.Tbody>
                    {withStableKeys(preview.rows, (row) =>
                      preview.columns.map((c) => String(row[c] ?? '')).join('\x1f')
                    ).map(({ item: row, key }) => (
                      <Table.Tr key={key}>
                        {preview.columns.map((c) => (
                          <Table.Td key={c} ff="monospace">
                            {row[c] == null ? (
                              <Text span c="dimmed" fs="italic">
                                NULL
                              </Text>
                            ) : (
                              String(row[c])
                            )}
                          </Table.Td>
                        ))}
                      </Table.Tr>
                    ))}
                  </Table.Tbody>
                </Table>
              </ScrollArea>
            )}
          </Stack>
        </Card>
      )}
    </>
  );
}
