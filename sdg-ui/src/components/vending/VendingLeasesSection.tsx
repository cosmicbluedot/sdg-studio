import { Badge, Button, Code, Group, Paper, ScrollArea, Select, Stack, Table, Text } from '@mantine/core';
import { Clock, RotateCcw } from 'lucide-react';
import type { VendLeaseView, VendScenarioSummary } from '../../types';
import { leaseStatusColor, summarizeRowCounts } from './vendingHelpers';

interface VendingLeasesSectionProps {
  scenarios: VendScenarioSummary[];
  leases: VendLeaseView[];
  leaseFilter: string | null;
  canRun: boolean;
  onLeaseFilterChange: (slug: string | null) => void;
  onRenew: (leaseId: string) => void;
  onRequestRelease: (lease: VendLeaseView) => void;
}

export function VendingLeasesSection({
  scenarios,
  leases,
  leaseFilter,
  canRun,
  onLeaseFilterChange,
  onRenew,
  onRequestRelease,
}: VendingLeasesSectionProps) {
  return (
    <Stack gap="sm">
      <Group justify="space-between" wrap="wrap">
        <Select
          size="xs"
          w={240}
          clearable
          placeholder="Filter by scenario..."
          data={scenarios.map((s) => ({
            value: s.scenario.slug,
            label: `${s.scenario.displayName} (${s.scenario.slug})`,
          }))}
          value={leaseFilter}
          onChange={onLeaseFilterChange}
        />
        <Text size="11px" c="dimmed">
          Overdue leases are automatically reaped every 30 seconds.
        </Text>
      </Group>

      {leases.length === 0 ? (
        <Paper withBorder p="lg" radius="md" ta="center">
          <Text size="xs" c="dimmed">
            No pool items or leases yet. Refill or check out a scenario to populate this table.
          </Text>
        </Paper>
      ) : (
        <ScrollArea>
          <Table striped withTableBorder fz="xs">
            <Table.Thead>
              <Table.Tr>
                <Table.Th>Lease ID</Table.Th>
                <Table.Th>Scenario</Table.Th>
                <Table.Th>Status</Table.Th>
                <Table.Th>Holder / Seed</Table.Th>
                <Table.Th>Expires</Table.Th>
                <Table.Th ta="right">Actions</Table.Th>
              </Table.Tr>
            </Table.Thead>
            <Table.Tbody>
              {leases.map((l) => (
                <Table.Tr key={l.leaseId}>
                  <Table.Td>
                    <Code fz="10px">{l.leaseId}</Code>
                    {l.manifestRunId && (
                      <Badge size="xs" color="orange" variant="outline" ml={4}>
                        DB: {l.manifestRunId}
                      </Badge>
                    )}
                  </Table.Td>
                  <Table.Td>{l.scenarioSlug}</Table.Td>
                  <Table.Td>
                    <Badge
                      size="xs"
                      color={leaseStatusColor(l.status)}
                      variant={l.status === 'EXPIRED_PENDING_ROLLBACK' ? 'filled' : 'light'}
                    >
                      {l.status}
                    </Badge>
                  </Table.Td>
                  <Table.Td>
                    <Text size="11px">{l.holder || '—'}</Text>
                    <Text size="10px" c="dimmed">
                      seed {l.seed} · {summarizeRowCounts(l.rowCounts)}
                    </Text>
                  </Table.Td>
                  <Table.Td>
                    <Text size="11px" c="dimmed">
                      {l.expiresAt ? new Date(l.expiresAt).toLocaleTimeString() : '—'}
                    </Text>
                  </Table.Td>
                  <Table.Td ta="right">
                    {canRun && (l.status === 'CHECKED_OUT' || l.status === 'EXPIRED_PENDING_ROLLBACK') && (
                      <Group gap={4} justify="flex-end" wrap="nowrap">
                        {l.status === 'CHECKED_OUT' && (
                          <Button
                            size="compact-xs"
                            variant="subtle"
                            leftSection={<Clock size={11} />}
                            onClick={() => onRenew(l.leaseId)}
                          >
                            Renew
                          </Button>
                        )}
                        <Button
                          size="compact-xs"
                          variant="light"
                          color={l.manifestRunId ? 'orange' : 'gray'}
                          leftSection={<RotateCcw size={11} />}
                          onClick={() => onRequestRelease(l)}
                        >
                          {l.manifestRunId ? 'Release / Rollback' : 'Release'}
                        </Button>
                      </Group>
                    )}
                  </Table.Td>
                </Table.Tr>
              ))}
            </Table.Tbody>
          </Table>
        </ScrollArea>
      )}
    </Stack>
  );
}
