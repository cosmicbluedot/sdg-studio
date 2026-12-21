import { Badge, ScrollArea, Stack, Table, Text } from '@mantine/core';
import type { AuditEvent } from '../../types';

interface ProjectAuditTabProps {
  workspace: string;
  auditEvents: AuditEvent[];
}

export function ProjectAuditTab({ workspace, auditEvents }: ProjectAuditTabProps) {
  return (
    <Stack gap="sm">
      <Text size="xs" c="dimmed">
        Governance &amp; security audit trail for <strong>{workspace}</strong> (access changes, masking runs, schema
        updates, and denied attempts). For YAML snapshot diffs and rollbacks, see{' '}
        <strong>YAML &amp; CI/CD → Version History</strong>.
      </Text>
      {auditEvents.length === 0 ? (
        <Text size="xs" c="dimmed" py="md" ta="center">
          No audit events recorded for {workspace} yet.
        </Text>
      ) : (
        <ScrollArea mah={420} offsetScrollbars>
          <Table fz="xs" withTableBorder highlightOnHover>
            <Table.Thead>
              <Table.Tr>
                <Table.Th>Time</Table.Th>
                <Table.Th>Action</Table.Th>
                <Table.Th>Actor</Table.Th>
                <Table.Th>Details</Table.Th>
              </Table.Tr>
            </Table.Thead>
            <Table.Tbody>
              {auditEvents.map((ev) => (
                <Table.Tr key={ev.eventId}>
                  <Table.Td style={{ whiteSpace: 'nowrap' }}>{new Date(ev.occurredAt).toLocaleString()}</Table.Td>
                  <Table.Td>
                    <Badge
                      size="xs"
                      variant="light"
                      color={
                        ev.action.includes('DENIED') || ev.action.includes('VIOLATION') || ev.action.includes('DELETE')
                          ? 'red'
                          : ev.action.includes('MASK')
                            ? 'teal'
                            : 'indigo'
                      }
                    >
                      {ev.action}
                    </Badge>
                  </Table.Td>
                  <Table.Td>{ev.actorEmail || ev.actorId || 'system'}</Table.Td>
                  <Table.Td ff="monospace" c="dimmed">
                    {ev.metadata && Object.keys(ev.metadata).length > 0 ? JSON.stringify(ev.metadata) : '—'}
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
