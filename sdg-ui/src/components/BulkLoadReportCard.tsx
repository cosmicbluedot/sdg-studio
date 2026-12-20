import { Badge, Group, Paper, Stack, Table, Text, Tooltip } from '@mantine/core';
import { Zap } from 'lucide-react';
import type { BulkLoadReport } from '../types';
import { withStableKeys } from '../utils/listKeys';

function loaderColor(loader: string): string {
  if (loader === 'PG_COPY' || loader === 'MYSQL_LOAD_DATA' || loader === 'MSSQL_BULK_COPY') return 'teal';
  if (loader === 'JDBC_BATCH_TUNED') return 'indigo';
  return 'gray';
}

export function BulkLoadReportCard({ report }: { report: BulkLoadReport | null | undefined }) {
  if (!report || report.tables.length === 0) return null;
  const nativeCount = report.tables.filter(
    (t) => t.loader === 'PG_COPY' || t.loader === 'MYSQL_LOAD_DATA' || t.loader === 'MSSQL_BULK_COPY'
  ).length;

  return (
    <Paper withBorder p="xs" radius="md">
      <Stack gap={6}>
        <Group justify="space-between" wrap="wrap" gap="xs">
          <Group gap={6}>
            <Zap size={13} color="var(--mantine-color-teal-6)" />
            <Text size="xs" fw={700} tt="uppercase" c="dimmed">
              Bulk Loader Telemetry ({report.requestedMode})
            </Text>
          </Group>
          <Group gap={6}>
            <Badge size="xs" variant="light" color={nativeCount > 0 ? 'teal' : 'indigo'}>
              {nativeCount}/{report.tables.length} native
            </Badge>
            <Badge size="xs" variant="outline" color="teal">
              {Math.round(report.rowsPerSecond).toLocaleString()} rows/s
            </Badge>
          </Group>
        </Group>

        <Table striped withTableBorder fz="xs" verticalSpacing={4}>
          <Table.Thead>
            <Table.Tr>
              <Table.Th>Table</Table.Th>
              <Table.Th>Loader</Table.Th>
              <Table.Th ta="right">Rows</Table.Th>
              <Table.Th ta="right">Speed</Table.Th>
            </Table.Tr>
          </Table.Thead>
          <Table.Tbody>
            {report.tables.map((t) => (
              <Table.Tr key={t.table}>
                <Table.Td ff="monospace">{t.table}</Table.Td>
                <Table.Td>
                  {t.fallbackReason ? (
                    <Tooltip label={t.fallbackReason} multiline maw={300} withArrow>
                      <Badge size="xs" variant="light" color={loaderColor(t.loader)}>
                        {t.loader}
                      </Badge>
                    </Tooltip>
                  ) : (
                    <Badge size="xs" variant="filled" color={loaderColor(t.loader)}>
                      {t.loader}
                    </Badge>
                  )}
                </Table.Td>
                <Table.Td ta="right">{t.rows.toLocaleString()}</Table.Td>
                <Table.Td ta="right">{Math.round(t.rowsPerSecond).toLocaleString()} /s</Table.Td>
              </Table.Tr>
            ))}
          </Table.Tbody>
        </Table>

        {report.notes.length > 0 && (
          <Stack gap={2}>
            {withStableKeys(report.notes, (n) => n).map(({ item: n, key }) => (
              <Text key={key} size="11px" c="dimmed">
                • {n}
              </Text>
            ))}
          </Stack>
        )}
      </Stack>
    </Paper>
  );
}
