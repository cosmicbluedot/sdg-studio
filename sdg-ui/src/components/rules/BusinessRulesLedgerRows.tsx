import { ActionIcon, Badge, Button, Group, Popover, Stack, Switch, Table, Text, Tooltip } from '@mantine/core';
import { ExternalLink, Pencil, Trash2 } from 'lucide-react';
import { useState } from 'react';
import type { BusinessRuleSectionId } from '../BusinessRulesPanel';
import type { RuleRowSummary } from './ruleOverviewSummaries';

interface BusinessRulesLedgerRowsProps {
  summaries: RuleRowSummary[];
  canEdit: boolean;
  onEditRule: (tableKey: string, sectionId: BusinessRuleSectionId) => void;
  onJumpToTable: (tableKey: string, focusSection?: BusinessRuleSectionId) => void;
}

export function BusinessRulesLedgerRows({
  summaries,
  canEdit,
  onEditRule,
  onJumpToTable,
}: BusinessRulesLedgerRowsProps) {
  const [confirmDeleteId, setConfirmDeleteId] = useState<string | null>(null);

  return (
    <Table striped highlightOnHover fz="xs">
      <Table.Thead>
        <Table.Tr>
          <Table.Th scope="col">Table</Table.Th>
          <Table.Th scope="col">Rule Pattern</Table.Th>
          <Table.Th scope="col">What It Does</Table.Th>
          <Table.Th scope="col" w={118}>
            Quality Check
          </Table.Th>
          <Table.Th scope="col" w={164} ta="right">
            Actions
          </Table.Th>
        </Table.Tr>
      </Table.Thead>
      <Table.Tbody>
        {summaries.length === 0 ? (
          <Table.Tr>
            <Table.Td colSpan={5}>
              <Text size="xs" c="dimmed" ta="center" py="md">
                No rules match your current search or category filter.
              </Text>
            </Table.Td>
          </Table.Tr>
        ) : (
          summaries.map((s) => (
            <Table.Tr key={s.id}>
              <Table.Td ff="monospace" fw={600}>
                {s.tableLabel}
              </Table.Td>
              <Table.Td>
                <Badge size="xs" variant="light" color={s.badgeColor}>
                  {s.category}
                </Badge>
              </Table.Td>
              <Table.Td>
                <Text size="xs" fw={500}>
                  {s.summary}
                </Text>
                <Text size="11px" c="dimmed">
                  {s.detail}
                </Text>
              </Table.Td>
              <Table.Td>
                {s.onToggleVerify && canEdit ? (
                  <Tooltip
                    label={
                      s.verified
                        ? 'Verified in Quality Reports (click to disable)'
                        : 'Click to attach Quality Report verification check'
                    }
                  >
                    <Switch
                      size="xs"
                      color="indigo"
                      checked={s.verified}
                      label={s.verified ? 'Verified' : 'Off'}
                      onChange={() => s.onToggleVerify?.()}
                    />
                  </Tooltip>
                ) : (
                  <Tooltip
                    label={
                      s.verified
                        ? ['linked-columns', 'null-groups', 'time-series', 'cat-deps'].includes(s.sectionId)
                          ? 'Automatically measured in Quality Report → Statistical Fidelity'
                          : 'Automatically enforced during generation'
                        : 'No check attached'
                    }
                  >
                    <Badge size="xs" variant="light" color={s.verified ? 'teal' : 'gray'}>
                      {s.verified ? 'Built-in ✓' : '—'}
                    </Badge>
                  </Tooltip>
                )}
              </Table.Td>
              <Table.Td ta="right">
                <Group gap={4} justify="flex-end" wrap="nowrap">
                  <Button
                    size="compact-xs"
                    variant="light"
                    color="indigo"
                    leftSection={<Pencil size={11} aria-hidden="true" />}
                    onClick={() => onEditRule(s.tableKey, s.sectionId)}
                  >
                    Edit Rule
                  </Button>
                  <Tooltip label="Open full table editor">
                    <ActionIcon
                      size={24}
                      variant="subtle"
                      color="gray"
                      onClick={() => onJumpToTable(s.tableKey, s.sectionId)}
                      aria-label="Open full table editor"
                    >
                      <ExternalLink size={12} />
                    </ActionIcon>
                  </Tooltip>
                  {canEdit &&
                    (s.confirmDeleteLabel ? (
                      <Popover
                        opened={confirmDeleteId === s.id}
                        onChange={(o) => setConfirmDeleteId(o ? s.id : null)}
                        position="bottom-end"
                        withArrow
                        shadow="md"
                      >
                        <Popover.Target>
                          <Tooltip label="Delete this rule">
                            <ActionIcon
                              className="sdg-danger-hover"
                              size={24}
                              variant="subtle"
                              color="gray"
                              aria-label="Delete this rule"
                              onClick={() => setConfirmDeleteId(s.id)}
                            >
                              <Trash2 size={13} />
                            </ActionIcon>
                          </Tooltip>
                        </Popover.Target>
                        <Popover.Dropdown p="xs">
                          <Stack gap={6}>
                            <Text size="xs" fw={600}>
                              {s.confirmDeleteLabel}
                            </Text>
                            <Group justify="flex-end" gap={6}>
                              <Button size="compact-xs" variant="default" onClick={() => setConfirmDeleteId(null)}>
                                Cancel
                              </Button>
                              <Button
                                size="compact-xs"
                                color="red"
                                onClick={() => {
                                  setConfirmDeleteId(null);
                                  s.onDelete();
                                }}
                              >
                                Delete
                              </Button>
                            </Group>
                          </Stack>
                        </Popover.Dropdown>
                      </Popover>
                    ) : (
                      <Tooltip label="Delete this rule">
                        <ActionIcon
                          className="sdg-danger-hover"
                          size={24}
                          variant="subtle"
                          color="gray"
                          aria-label="Delete this rule"
                          onClick={s.onDelete}
                        >
                          <Trash2 size={13} />
                        </ActionIcon>
                      </Tooltip>
                    ))}
                </Group>
              </Table.Td>
            </Table.Tr>
          ))
        )}
      </Table.Tbody>
    </Table>
  );
}
