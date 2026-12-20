import { Badge, Button, Card, Group, ScrollArea, Table, Text } from '@mantine/core';
import { Sparkles } from 'lucide-react';
import type { PreviewResponse } from '../../types';
import { withStableKeys } from '../../utils/listKeys';

interface SamplePreviewCardProps {
  preview: PreviewResponse;
  activeColumn?: string | null;
  onSelectColumn?: (columnName: string) => void;
  onHide: () => void;
}

export function SamplePreviewCard({ preview, activeColumn, onSelectColumn, onHide }: SamplePreviewCardProps) {
  const activeUpper = activeColumn?.toUpperCase() ?? null;
  return (
    <Card withBorder padding="md">
      <Group justify="space-between" mb="xs">
        <Group gap="xs">
          <Sparkles size={15} color="var(--mantine-color-indigo-6)" />
          <Text fw={600} size="sm">
            Sample Preview — {preview.table} ({preview.rows.length} rows)
          </Text>
          {activeColumn && (
            <Badge size="xs" variant="light" color="indigo" ff="monospace">
              Highlighting {activeColumn}
            </Badge>
          )}
        </Group>
        <Button size="compact-xs" variant="subtle" color="gray" onClick={onHide}>
          Hide Preview
        </Button>
      </Group>
      <section aria-label={`Sample preview rows for ${preview.table}`} className="sdg-preview-scroll">
        <ScrollArea type="auto" offsetScrollbars viewportProps={{ tabIndex: 0 }}>
          <Table withTableBorder fz="xs" highlightOnHover>
            <Table.Thead>
              <Table.Tr>
                {preview.columns.map((c) => {
                  const isActive = activeUpper != null && c.toUpperCase() === activeUpper;
                  return (
                    <Table.Th
                      key={c}
                      className={isActive ? 'sdg-preview-col-active' : undefined}
                      style={{ cursor: onSelectColumn ? 'pointer' : undefined }}
                      onClick={onSelectColumn ? () => onSelectColumn(c) : undefined}
                    >
                      {c}
                    </Table.Th>
                  );
                })}
              </Table.Tr>
            </Table.Thead>
            <Table.Tbody>
              {withStableKeys(preview.rows, (r) => preview.columns.map((c) => String(r[c] ?? '')).join('\x1f')).map(
                ({ item: r, key }) => (
                  <Table.Tr key={key}>
                    {preview.columns.map((c) => {
                      const isActive = activeUpper != null && c.toUpperCase() === activeUpper;
                      return (
                        <Table.Td key={c} ff="monospace" className={isActive ? 'sdg-preview-col-active' : undefined}>
                          {r[c] == null ? (
                            <Text span c="dimmed" fs="italic">
                              NULL
                            </Text>
                          ) : (
                            String(r[c])
                          )}
                        </Table.Td>
                      );
                    })}
                  </Table.Tr>
                )
              )}
            </Table.Tbody>
          </Table>
        </ScrollArea>
      </section>
    </Card>
  );
}
