import { useEffect, useMemo, useRef, useState } from 'react';
import {
  Badge,
  Button,
  Code,
  Group,
  Modal,
  Paper,
  Select,
  Stack,
  Table,
  Text,
  TextInput,
  Tooltip,
} from '@mantine/core';
import { Search } from 'lucide-react';
import type { AuditEvent } from '../../types';
import { PaginationBar } from '../admin/PaginationBar';

const PROJECT_AUDIT_PAGE_SIZES = [10, 15, 25, 50];

interface ProjectAuditTabProps {
  workspace: string;
  auditEvents: AuditEvent[];
}

function formatDetailsSummary(ev: AuditEvent): string {
  const m = ev.metadata ?? {};
  const entries = Object.entries(m);
  if (entries.length === 0) return '—';
  return entries
    .slice(0, 3)
    .map(([k, v]) => `${k}: ${typeof v === 'string' ? v : JSON.stringify(v)}`)
    .join(' · ');
}

function projectAuditBadgeColor(action: string): string {
  if (action.includes('DENIED') || action.includes('VIOLATION') || action.includes('DELETE')) return 'red';
  if (action.includes('MASK')) return 'teal';
  if (action.includes('TEAM') || action.includes('MEMBER') || action.includes('APP_ADMIN')) return 'gray';
  return 'indigo';
}

function matchesCategory(action: string, category: string): boolean {
  if (category === 'ALL') return true;
  const a = action.toUpperCase();
  if (category === 'SECURITY')
    return a.includes('DENIED') || a.includes('VIOLATION') || a.includes('TOKEN') || a.includes('AUTH');
  if (category === 'RBAC')
    return a.includes('MEMBER') || a.includes('TEAM') || a.includes('ROLE') || a.includes('ADMIN');
  if (category === 'PROJECT')
    return (
      a.includes('PROJECT') ||
      a.includes('RUN') ||
      a.includes('MASK') ||
      a.includes('SCHEMA') ||
      a.includes('VEND') ||
      a.includes('WEBHOOK')
    );
  return true;
}

export function ProjectAuditTab({ workspace, auditEvents }: ProjectAuditTabProps) {
  const [query, setQuery] = useState('');
  const [category, setCategory] = useState('ALL');
  const [pageIdx, setPageIdx] = useState(0);
  const [pageSize, setPageSize] = useState(15);
  const [selectedEvent, setSelectedEvent] = useState<AuditEvent | null>(null);
  const prevWorkspaceRef = useRef(workspace);

  useEffect(() => {
    if (prevWorkspaceRef.current !== workspace) {
      prevWorkspaceRef.current = workspace;
      setQuery('');
      setCategory('ALL');
      setPageIdx(0);
      setSelectedEvent(null);
    }
  }, [workspace]);

  const filtered = useMemo(() => {
    const q = query.trim().toLowerCase();
    return auditEvents.filter((ev) => {
      if (!matchesCategory(ev.action, category)) return false;
      if (!q) return true;
      const actor = (ev.actorEmail || ev.actorId || 'system').toLowerCase();
      const details = ev.metadata ? JSON.stringify(ev.metadata).toLowerCase() : '';
      return ev.action.toLowerCase().includes(q) || actor.includes(q) || details.includes(q);
    });
  }, [auditEvents, query, category]);

  const totalPages = Math.max(1, Math.ceil(filtered.length / pageSize));
  const safePageIdx = Math.min(pageIdx, totalPages - 1);
  const pageItems = useMemo(() => {
    const start = safePageIdx * pageSize;
    return filtered.slice(start, start + pageSize);
  }, [filtered, safePageIdx, pageSize]);

  return (
    <>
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
          <>
            <Group justify="space-between" wrap="wrap" gap="xs">
              <Group gap="xs" wrap="wrap">
                <TextInput
                  size="xs"
                  w={270}
                  aria-label="Search project audit events"
                  leftSection={<Search size={13} aria-hidden="true" />}
                  placeholder="Search actor, action, or details..."
                  value={query}
                  onChange={(e) => {
                    setQuery(e.currentTarget.value);
                    setPageIdx(0);
                  }}
                />
                <Select
                  size="xs"
                  w={185}
                  aria-label="Filter project audit events by category"
                  value={category}
                  onChange={(v) => {
                    setCategory(v ?? 'ALL');
                    setPageIdx(0);
                  }}
                  data={[
                    { value: 'ALL', label: 'All Categories' },
                    { value: 'SECURITY', label: 'Security & Denials' },
                    { value: 'RBAC', label: 'RBAC & Members' },
                    { value: 'PROJECT', label: 'Projects & Runs' },
                  ]}
                />
              </Group>
              <Text size="xs" c="dimmed">
                Click any row to inspect full metadata
              </Text>
            </Group>

            <Paper withBorder radius="md" style={{ overflow: 'hidden' }}>
              <section
                // biome-ignore lint/a11y/noNoninteractiveTabindex: Keyboard-scrollable overflow data region (WCAG 2.1.1)
                tabIndex={0}
                aria-label="Project audit log entries"
                className="sdg-table-region"
              >
                <Table fz="xs" highlightOnHover className="sdg-fixed-table">
                  <Table.Thead>
                    <Table.Tr>
                      <Table.Th scope="col" w={170}>
                        Time
                      </Table.Th>
                      <Table.Th scope="col" w={195}>
                        Action
                      </Table.Th>
                      <Table.Th scope="col" w={185}>
                        Actor
                      </Table.Th>
                      <Table.Th scope="col">Details</Table.Th>
                    </Table.Tr>
                  </Table.Thead>
                  <Table.Tbody>
                    {pageItems.length === 0 ? (
                      <Table.Tr>
                        <Table.Td colSpan={4} ta="center" c="dimmed" py="md">
                          No matching audit events.
                        </Table.Td>
                      </Table.Tr>
                    ) : (
                      pageItems.map((ev) => {
                        const actorText = ev.actorEmail || ev.actorId || 'system';
                        const detailsText = formatDetailsSummary(ev);
                        return (
                          <Table.Tr key={ev.eventId} style={{ cursor: 'pointer' }} onClick={() => setSelectedEvent(ev)}>
                            <Table.Td c="dimmed" style={{ whiteSpace: 'nowrap' }}>
                              {new Date(ev.occurredAt).toLocaleString()}
                            </Table.Td>
                            <Table.Td>
                              <Badge size="xs" variant="light" color={projectAuditBadgeColor(ev.action)}>
                                {ev.action}
                              </Badge>
                            </Table.Td>
                            <Table.Td ff="monospace" c="dimmed">
                              <Tooltip label={actorText} openDelay={250}>
                                <span className="sdg-cell-ellipsis">{actorText}</span>
                              </Tooltip>
                            </Table.Td>
                            <Table.Td ff="monospace" c="dimmed">
                              <Tooltip
                                label={detailsText}
                                multiline
                                maw={440}
                                openDelay={250}
                                disabled={detailsText === '—'}
                              >
                                <span className="sdg-cell-ellipsis">{detailsText}</span>
                              </Tooltip>
                            </Table.Td>
                          </Table.Tr>
                        );
                      })
                    )}
                  </Table.Tbody>
                </Table>
              </section>
              <PaginationBar
                anchored
                page={safePageIdx}
                totalPages={totalPages}
                totalElements={filtered.length}
                size={pageSize}
                pageSizeOptions={PROJECT_AUDIT_PAGE_SIZES}
                onSizeChange={(nextSize) => {
                  setPageSize(nextSize);
                  setPageIdx(0);
                }}
                onChange={setPageIdx}
              />
            </Paper>
          </>
        )}
      </Stack>

      <Modal
        opened={selectedEvent !== null}
        onClose={() => setSelectedEvent(null)}
        size="md"
        closeButtonProps={{ 'aria-label': 'Close project audit event details' }}
        title={
          selectedEvent ? (
            <Group gap="xs">
              <Badge size="xs" variant="dot" color={projectAuditBadgeColor(selectedEvent.action)}>
                {selectedEvent.action}
              </Badge>
              <Text size="sm" fw={700}>
                Audit Event Details
              </Text>
            </Group>
          ) : (
            'Audit Event Details'
          )
        }
      >
        {selectedEvent && (
          <Stack gap="xs">
            <Group justify="space-between" wrap="wrap" gap="xs">
              <Text size="xs" c="dimmed">
                Occurred: <strong>{new Date(selectedEvent.occurredAt).toLocaleString()}</strong>
              </Text>
              <Text size="xs" c="dimmed" ff="monospace">
                {selectedEvent.eventId}
              </Text>
            </Group>
            <Paper withBorder p="xs" radius="md" style={{ background: 'var(--sdg-surface-subtle)' }}>
              <Stack gap={4}>
                <Text size="xs">
                  <strong>Actor:</strong> <code>{selectedEvent.actorEmail || selectedEvent.actorId || 'system'}</code>
                </Text>
                <Text size="xs">
                  <strong>Project:</strong> <code>{selectedEvent.projectName || workspace}</code>
                </Text>
                {selectedEvent.targetEnv && (
                  <Text size="xs">
                    <strong>Target Env:</strong> <code>{selectedEvent.targetEnv}</code>
                  </Text>
                )}
              </Stack>
            </Paper>
            <div>
              <Text size="xs" fw={600} mb={4}>
                Metadata
              </Text>
              <Code block fz="11px" style={{ maxHeight: 260, overflow: 'auto' }}>
                {JSON.stringify(selectedEvent.metadata ?? {}, null, 2)}
              </Code>
            </div>
            <Group justify="flex-end" mt="xs">
              <Button size="xs" variant="default" onClick={() => setSelectedEvent(null)}>
                Close
              </Button>
            </Group>
          </Stack>
        )}
      </Modal>
    </>
  );
}
