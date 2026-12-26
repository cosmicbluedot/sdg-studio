import { ActionIcon, Badge, Button, Code, Group, Loader, Stack, Table, Text, Tooltip } from '@mantine/core';
import { Pencil, Plus, Trash2 } from 'lucide-react';
import type { VendScenarioSummary } from '../../types';
import { RuleExamplePopover } from '../RuleExamplePopover';
import { StudioLedgerTable } from '../ui';

interface VendingScenariosSectionProps {
  scenarios: VendScenarioSummary[];
  loading: boolean;
  canEdit: boolean;
  canRun: boolean;
  busySlug: string | null;
  onCreate: () => void;
  onEdit: (summary: VendScenarioSummary) => void;
  onDelete: (slug: string) => void;
  onRefill: (slug: string, count?: number) => void;
  onCheckout: (slug: string) => void;
}

export function VendingScenariosSection({
  scenarios,
  loading,
  canEdit,
  canRun,
  busySlug,
  onCreate,
  onEdit,
  onDelete,
  onRefill,
  onCheckout,
}: VendingScenariosSectionProps) {
  return (
    <Stack gap="sm">
      <Group justify="space-between" align="center">
        <Group gap={6}>
          <Text size="xs" fw={600}>
            Saved Reusable Scenarios
          </Text>
          <RuleExamplePopover ruleId="vending-pools" />
        </Group>
        {canEdit && (
          <Button size="xs" color="indigo" leftSection={<Plus size={13} />} onClick={onCreate}>
            New Scenario
          </Button>
        )}
      </Group>

      {loading && scenarios.length === 0 ? (
        <Group justify="center" py="lg">
          <Loader size="sm" />
        </Group>
      ) : (
        <StudioLedgerTable
          ariaLabel="Saved vending scenarios"
          isEmpty={scenarios.length === 0}
          emptyContent={
            <Stack gap={2} align="center" py="md">
              <Text size="sm" fw={500}>
                No vending scenarios saved yet
              </Text>
              <Text size="xs" c="dimmed">
                Create a scenario to pre-warm exclusive slices for parallel test workers, or use Try It &amp; Snippets
                for stateless vending.
              </Text>
            </Stack>
          }
        >
          <Table striped fz="xs">
            <Table.Thead>
              <Table.Tr>
                <Table.Th scope="col">Scenario / Slug</Table.Th>
                <Table.Th scope="col">Config</Table.Th>
                <Table.Th scope="col">Pool Status</Table.Th>
                <Table.Th scope="col" ta="right">
                  Actions
                </Table.Th>
              </Table.Tr>
            </Table.Thead>
            <Table.Tbody>
              {scenarios.map((sum) => {
                const s = sum.scenario;
                const c = sum.counts;
                const isBusy = busySlug === s.slug;
                return (
                  <Table.Tr key={s.scenarioId}>
                    <Table.Td>
                      <Text size="xs" fw={600}>
                        {s.displayName}
                      </Text>
                      <Code fz="10px">{s.slug}</Code>
                      {s.description && (
                        <Text size="10px" c="dimmed" mt={2}>
                          {s.description}
                        </Text>
                      )}
                    </Table.Td>
                    <Table.Td>
                      <Text size="11px">
                        {s.rowsPerTable} row(s)/tbl · {s.outputFormat} · {s.seedMode}
                      </Text>
                      <Text size="10px" c="dimmed">
                        TTL {s.defaultTtlSeconds}s · target {s.poolTargetSize}
                        {s.burnAfterUse ? ' · burn-after-use' : ''}
                        {s.autoReplenish ? ' · auto-refill' : ''}
                      </Text>
                    </Table.Td>
                    <Table.Td>
                      <Group gap={4} wrap="wrap">
                        <Badge size="xs" color="teal" variant="light">
                          {c.available} avail
                        </Badge>
                        <Badge size="xs" color="indigo" variant="light">
                          {c.checkedOut} out
                        </Badge>
                        {c.consumed > 0 && (
                          <Badge size="xs" color="gray" variant="light">
                            {c.consumed} used
                          </Badge>
                        )}
                        {c.expiredPendingRollback > 0 && (
                          <Badge size="xs" color="orange" variant="filled">
                            {c.expiredPendingRollback} rollback
                          </Badge>
                        )}
                      </Group>
                    </Table.Td>
                    <Table.Td ta="right">
                      <Group gap={4} justify="flex-end" wrap="nowrap">
                        {canRun && (
                          <>
                            <Button
                              size="compact-xs"
                              variant="default"
                              loading={isBusy}
                              onClick={() => onRefill(s.slug, s.poolTargetSize > 0 ? undefined : 1)}
                            >
                              Refill
                            </Button>
                            <Button
                              size="compact-xs"
                              variant="filled"
                              color="indigo"
                              loading={isBusy}
                              onClick={() => onCheckout(s.slug)}
                            >
                              Checkout
                            </Button>
                          </>
                        )}
                        {canEdit && (
                          <>
                            <Tooltip label="Edit scenario">
                              <ActionIcon
                                size="sm"
                                variant="subtle"
                                aria-label={`Edit ${s.slug}`}
                                onClick={() => onEdit(sum)}
                              >
                                <Pencil size={13} />
                              </ActionIcon>
                            </Tooltip>
                            <Tooltip label="Delete scenario">
                              <ActionIcon
                                className="sdg-danger-hover"
                                size="sm"
                                variant="subtle"
                                color="gray"
                                aria-label={`Delete ${s.slug}`}
                                onClick={() => onDelete(s.slug)}
                              >
                                <Trash2 size={13} />
                              </ActionIcon>
                            </Tooltip>
                          </>
                        )}
                      </Group>
                    </Table.Td>
                  </Table.Tr>
                );
              })}
            </Table.Tbody>
          </Table>
        </StudioLedgerTable>
      )}
    </Stack>
  );
}
