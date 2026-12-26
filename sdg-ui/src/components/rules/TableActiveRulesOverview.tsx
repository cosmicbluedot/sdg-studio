import { Badge, Button, Group, Stack, Table, Text } from '@mantine/core';
import { CheckCircle2, Eye, Pencil, Plus, ShieldCheck, Trash2 } from 'lucide-react';
import type { BusinessRuleSectionId } from '../BusinessRulesPanel';
import { StudioLedgerTable } from '../ui';
import type { RuleRowSummary } from './ruleOverviewSummaries';

export interface TableActiveRulesOverviewProps {
  tableName: string;
  rows: RuleRowSummary[];
  canEdit: boolean;
  onEditSection: (sectionId: BusinessRuleSectionId) => void;
  onAddFirstRule: () => void;
}

export function TableActiveRulesOverview({
  tableName,
  rows,
  canEdit,
  onEditSection,
  onAddFirstRule,
}: TableActiveRulesOverviewProps) {
  return (
    <Stack gap="sm">
      <Group justify="space-between" align="center" wrap="wrap" gap="xs">
        <Group gap={6}>
          <ShieldCheck size={15} color="var(--mantine-color-indigo-6)" aria-hidden="true" />
          <Text size="sm" fw={700}>
            Active Rules on {tableName}
          </Text>
          <Badge size="xs" variant="light" color="indigo">
            {rows.length}
          </Badge>
        </Group>
        <Text size="xs" c="dimmed">
          Click Edit on any rule or pick a pattern on the left to add another.
        </Text>
      </Group>

      <StudioLedgerTable
        ariaLabel={`Active business rules on ${tableName}`}
        isEmpty={rows.length === 0}
        emptyContent={
          <Stack gap="xs" align="center" py="sm">
            <Text size="xs" c="dimmed">
              No business rules configured on {tableName} yet.
            </Text>
            {canEdit && (
              <Button
                size="xs"
                color="indigo"
                leftSection={<Plus size={13} aria-hidden="true" />}
                onClick={onAddFirstRule}
              >
                Add First Rule
              </Button>
            )}
          </Stack>
        }
      >
        <Table striped highlightOnHover verticalSpacing="xs" fz="xs">
          <Table.Thead>
            <Table.Tr>
              <Table.Th scope="col" w={150}>
                Pattern
              </Table.Th>
              <Table.Th scope="col">Configuration</Table.Th>
              <Table.Th scope="col" w={100}>
                Gate
              </Table.Th>
              <Table.Th scope="col" ta="right" w={132}>
                Actions
              </Table.Th>
            </Table.Tr>
          </Table.Thead>
          <Table.Tbody>
            {rows.map((row) => (
              <Table.Tr key={row.id}>
                <Table.Td>
                  <Badge size="xs" variant="light" color={row.badgeColor}>
                    {row.category}
                  </Badge>
                </Table.Td>
                <Table.Td>
                  <Text size="xs" fw={600} lh={1.3}>
                    {row.summary}
                  </Text>
                  <Text size="11px" c="dimmed" ff="monospace" lh={1.3}>
                    {row.detail}
                  </Text>
                </Table.Td>
                <Table.Td>
                  {row.verified ? (
                    <Badge
                      size="xs"
                      color="teal"
                      variant="light"
                      leftSection={<CheckCircle2 size={10} aria-hidden="true" />}
                    >
                      Verified
                    </Badge>
                  ) : (
                    <Badge size="xs" color="gray" variant="light">
                      Not gated
                    </Badge>
                  )}
                </Table.Td>
                <Table.Td ta="right">
                  <Group gap={4} justify="flex-end" wrap="nowrap">
                    <Button
                      size="compact-xs"
                      variant="subtle"
                      color="indigo"
                      leftSection={
                        canEdit ? <Pencil size={11} aria-hidden="true" /> : <Eye size={11} aria-hidden="true" />
                      }
                      onClick={() => onEditSection(row.sectionId)}
                    >
                      {canEdit ? 'Edit' : 'View'}
                    </Button>
                    {canEdit && (
                      <Button
                        size="compact-xs"
                        variant="subtle"
                        color="red"
                        aria-label={`Remove ${row.summary}`}
                        leftSection={<Trash2 size={11} aria-hidden="true" />}
                        onClick={row.onDelete}
                      >
                        Remove
                      </Button>
                    )}
                  </Group>
                </Table.Td>
              </Table.Tr>
            ))}
          </Table.Tbody>
        </Table>
      </StudioLedgerTable>
    </Stack>
  );
}
