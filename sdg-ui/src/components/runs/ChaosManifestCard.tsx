import { Badge, Code, Group, Paper, SimpleGrid, Stack, Table, Text, ThemeIcon } from '@mantine/core';
import { Zap } from 'lucide-react';
import type { ChaosManifest } from '../../types';
import { withStableKeys } from '../../utils/listKeys';

export interface ChaosManifestCardProps {
  manifest: ChaosManifest;
}

export function ChaosManifestCard({ manifest }: ChaosManifestCardProps) {
  const modeEntries = Object.entries(manifest.countsByMode ?? {});
  const tableEntries = Object.entries(manifest.countsByTable ?? {});
  const injections = manifest.injections ?? [];
  const ratePct = (manifest.configuredRate * 100).toFixed(2).replace(/\.00$/, '');

  return (
    <Paper withBorder p="sm" radius="md" component="section" aria-label="Chaos Injection Manifest">
      <Stack gap="sm">
        <Group justify="space-between" align="center" wrap="wrap" gap="xs">
          <Group gap="xs">
            <ThemeIcon size="sm" variant="light" color="orange">
              <Zap size={13} aria-hidden="true" />
            </ThemeIcon>
            <Text size="sm" fw={700}>
              Chaos Injection Manifest
            </Text>
          </Group>
          <Group gap={6} wrap="wrap">
            <Badge size="xs" variant="light" color="orange">
              Rate: {ratePct}%
            </Badge>
            <Badge size="xs" variant="filled" color="orange">
              {manifest.totalInjections.toLocaleString()} injection{manifest.totalInjections === 1 ? '' : 's'}
            </Badge>
            <Badge size="xs" variant="light" color="gray">
              {manifest.totalRowsObserved.toLocaleString()} rows observed
            </Badge>
          </Group>
        </Group>

        {(modeEntries.length > 0 || tableEntries.length > 0) && (
          <SimpleGrid cols={{ base: 1, sm: 2 }} spacing="sm">
            <Stack gap={4}>
              <Text size="xs" fw={700} tt="uppercase" c="dimmed">
                Counts by Mode
              </Text>
              <Group gap={6} wrap="wrap">
                {modeEntries.length === 0 ? (
                  <Text size="xs" c="dimmed">
                    None recorded
                  </Text>
                ) : (
                  modeEntries.map(([mode, count]) => (
                    <Badge key={mode} size="xs" variant="outline" color="orange" style={{ textTransform: 'none' }}>
                      {mode}: {count.toLocaleString()}
                    </Badge>
                  ))
                )}
              </Group>
            </Stack>

            <Stack gap={4}>
              <Text size="xs" fw={700} tt="uppercase" c="dimmed">
                Counts by Table
              </Text>
              <Group gap={6} wrap="wrap">
                {tableEntries.length === 0 ? (
                  <Text size="xs" c="dimmed">
                    None recorded
                  </Text>
                ) : (
                  tableEntries.map(([table, count]) => (
                    <Badge
                      key={table}
                      size="xs"
                      variant="light"
                      color="gray"
                      style={{ textTransform: 'none', fontFamily: 'var(--mantine-font-family-monospace)' }}
                    >
                      {table}: {count.toLocaleString()}
                    </Badge>
                  ))
                )}
              </Group>
            </Stack>
          </SimpleGrid>
        )}

        {injections.length > 0 && (
          <Stack gap={4}>
            <Text size="xs" fw={700} tt="uppercase" c="dimmed">
              Sample Coordinates ({injections.length})
            </Text>
            <section
              // biome-ignore lint/a11y/noNoninteractiveTabindex: Keyboard-scrollable overflow data region (WCAG 2.1.1)
              tabIndex={0}
              aria-label="Chaos injection sample coordinates"
              className="sdg-table-region"
              style={{ maxHeight: 220, overflow: 'auto' }}
            >
              <Table striped withTableBorder fz="xs">
                <Table.Thead style={{ position: 'sticky', top: 0, zIndex: 1, background: 'var(--sdg-surface-bg)' }}>
                  <Table.Tr>
                    <Table.Th scope="col">Table</Table.Th>
                    <Table.Th scope="col" ta="right">
                      Row
                    </Table.Th>
                    <Table.Th scope="col">Column</Table.Th>
                    <Table.Th scope="col">Mode</Table.Th>
                    <Table.Th scope="col">Original → Injected</Table.Th>
                  </Table.Tr>
                </Table.Thead>
                <Table.Tbody>
                  {withStableKeys(
                    injections,
                    (rec) => `${rec.table}|${rec.rowIndex}|${rec.column}|${rec.mode}|${rec.injectedValue}`
                  ).map(({ item: rec, key }) => (
                    <Table.Tr key={key}>
                      <Table.Td ff="monospace">{rec.table}</Table.Td>
                      <Table.Td ta="right" className="sdg-num">
                        {rec.rowIndex.toLocaleString()}
                      </Table.Td>
                      <Table.Td ff="monospace">{rec.column}</Table.Td>
                      <Table.Td>
                        <Badge size="xs" variant="light" color="orange" style={{ textTransform: 'none' }}>
                          {rec.mode}
                        </Badge>
                      </Table.Td>
                      <Table.Td>
                        <Group gap={4} wrap="nowrap">
                          <Code>{rec.originalValue ?? 'NULL'}</Code>
                          <Text size="xs" c="dimmed">
                            →
                          </Text>
                          <Code fw={600}>{rec.injectedValue}</Code>
                        </Group>
                      </Table.Td>
                    </Table.Tr>
                  ))}
                </Table.Tbody>
              </Table>
            </section>
          </Stack>
        )}
      </Stack>
    </Paper>
  );
}
