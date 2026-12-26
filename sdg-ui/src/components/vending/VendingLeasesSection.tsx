import { Badge, Button, Code, Group, Select, Stack, Table, Text } from '@mantine/core';
import { Clock, RotateCcw } from 'lucide-react';
import type { VendLeaseView, VendScenarioSummary } from '../../types';
import { StudioLedgerTable } from '../ui';
import { formatLeaseStatus, leaseStatusColor, summarizeRowCounts } from './vendingHelpers';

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

      <StudioLedgerTable
        ariaLabel="Vending leases and pool items"
        isEmpty={leases.length === 0}
        emptyContent={
          <Text size="xs" c="dimmed" ta="center" py="md">
            No pool items or leases yet. Refill or check out a scenario to populate this table.
          </Text>
        }
      >
        <Table striped fz="xs">
          <Table.Thead>
            <Table.Tr>
              <Table.Th scope="col">Lease ID</Table.Th>
              <Table.Th scope="col">Scenario</Table.Th>
              <Table.Th scope="col">Status</Table.Th>
              <Table.Th scope="col">Holder / Seed</Table.Th>
              <Table.Th scope="col">Expires</Table.Th>
              <Table.Th scope="col" ta="right">
                Actions
              </Table.Th>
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
                    {formatLeaseStatus(l.status)}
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
                          leftSection={<Clock size={11} aria-hidden="true" />}
                          onClick={() => onRenew(l.leaseId)}
                        >
                          Renew
                        </Button>
                      )}
                      <Button
                        size="compact-xs"
                        variant="light"
                        color={l.manifestRunId ? 'orange' : 'gray'}
                        leftSection={<RotateCcw size={11} aria-hidden="true" />}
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
      </StudioLedgerTable>
    </Stack>
  );
}
