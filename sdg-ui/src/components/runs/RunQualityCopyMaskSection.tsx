import { Badge, Group, Paper, SimpleGrid, Stack, Table, Text } from '@mantine/core';
import { formatDurationSeconds, type RunStatusResponse } from '../../types';
import { BulkLoadReportCard } from '../BulkLoadReportCard';

interface RunQualityCopyMaskSectionProps {
  audit: NonNullable<RunStatusResponse['copyMaskAudit']>;
  postLoadCounts?: Record<string, number>;
  fallbackBulkLoadReport?: RunStatusResponse['bulkLoadReport'];
}

export function RunQualityCopyMaskSection({
  audit,
  postLoadCounts,
  fallbackBulkLoadReport,
}: RunQualityCopyMaskSectionProps) {
  const hasLiveCounts = Boolean(postLoadCounts && Object.keys(postLoadCounts).length > 0);

  return (
    <Stack gap="md">
      <SimpleGrid cols={{ base: 2, sm: 4 }} spacing="sm">
        <Paper withBorder p="sm" radius="md">
          <Text size="xs" c="dimmed">
            Rows Copied
          </Text>
          <Text fw={700} size="lg">
            {audit.totalRowsCopied.toLocaleString()}
          </Text>
        </Paper>
        <Paper withBorder p="sm" radius="md">
          <Text size="xs" c="dimmed">
            PII Masked
          </Text>
          <Text fw={700} size="lg" c="teal">
            {audit.totalValuesMasked.toLocaleString()}
          </Text>
        </Paper>
        <Paper withBorder p="sm" radius="md">
          <Text size="xs" c="dimmed">
            Duration
          </Text>
          <Text fw={700} size="lg">
            {formatDurationSeconds(audit.durationMs ?? 0)}
          </Text>
          <Text size="xs" c="dimmed">
            {(audit.durationMs ?? 0).toLocaleString()} ms
          </Text>
        </Paper>
        <Paper withBorder p="sm" radius="md">
          <Text size="xs" c="dimmed">
            Throughput
          </Text>
          <Text fw={700} size="md" c="indigo" style={{ whiteSpace: 'nowrap' }}>
            {Math.round(audit.rowsPerSecond ?? 0).toLocaleString()} rows/s
          </Text>
          <Text size="xs" c="dimmed" truncate>
            {audit.parallelismUsed ?? 1}x · {audit.fkMode}
          </Text>
        </Paper>
      </SimpleGrid>

      <Table striped withTableBorder fz="xs">
        <Table.Thead>
          <Table.Tr>
            <Table.Th>Table</Table.Th>
            <Table.Th ta="right">Rows Copied</Table.Th>
            {hasLiveCounts && <Table.Th ta="right">Live DB Count</Table.Th>}
          </Table.Tr>
        </Table.Thead>
        <Table.Tbody>
          {Object.entries(audit.rowsByTable ?? {}).map(([tbl, cnt]) => (
            <Table.Tr key={tbl}>
              <Table.Td ff="monospace" fw={500}>
                {tbl}
              </Table.Td>
              <Table.Td ta="right" fw={600}>
                {cnt.toLocaleString()}
              </Table.Td>
              {hasLiveCounts && postLoadCounts && (
                <Table.Td ta="right">
                  <Badge size="xs" color="teal" variant="light">
                    {(postLoadCounts[tbl] ?? 0).toLocaleString()}
                  </Badge>
                </Table.Td>
              )}
            </Table.Tr>
          ))}
        </Table.Tbody>
      </Table>

      <BulkLoadReportCard report={audit.bulkLoadReport ?? fallbackBulkLoadReport} />

      {(audit.maskedColumns?.length ?? 0) > 0 && (
        <Group gap={6}>
          {audit.maskedColumns.map((mc) => (
            <Badge key={mc} size="xs" color="teal" variant="outline">
              {mc}
            </Badge>
          ))}
        </Group>
      )}
    </Stack>
  );
}
