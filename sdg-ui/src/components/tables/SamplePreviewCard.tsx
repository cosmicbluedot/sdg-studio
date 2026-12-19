import { Button, Card, Group, ScrollArea, Table, Text } from '@mantine/core';
import { Sparkles } from 'lucide-react';
import type { PreviewResponse } from '../../types';

interface SamplePreviewCardProps {
  preview: PreviewResponse;
  onHide: () => void;
}

export function SamplePreviewCard({ preview, onHide }: SamplePreviewCardProps) {
  return (
    <Card withBorder padding="md">
      <Group justify="space-between" mb="xs">
        <Group gap="xs">
          <Sparkles size={15} color="var(--mantine-color-indigo-6)" />
          <Text fw={600} size="sm">
            Sample Preview — {preview.table} ({preview.rows.length} rows)
          </Text>
        </Group>
        <Button size="compact-xs" variant="subtle" color="gray" onClick={onHide}>
          Hide Preview
        </Button>
      </Group>
      <ScrollArea type="auto" offsetScrollbars className="sdg-preview-scroll">
        <Table withTableBorder fz="xs" highlightOnHover>
          <Table.Thead>
            <Table.Tr>
              {preview.columns.map((c) => (
                <Table.Th key={c}>{c}</Table.Th>
              ))}
            </Table.Tr>
          </Table.Thead>
          <Table.Tbody>
            {preview.rows.map((r, i) => (
              <Table.Tr key={i}>
                {preview.columns.map((c) => (
                  <Table.Td key={c} ff="monospace">
                    {r[c] == null ? (
                      <Text span c="dimmed" fs="italic">
                        NULL
                      </Text>
                    ) : (
                      String(r[c])
                    )}
                  </Table.Td>
                ))}
              </Table.Tr>
            ))}
          </Table.Tbody>
        </Table>
      </ScrollArea>
    </Card>
  );
}
