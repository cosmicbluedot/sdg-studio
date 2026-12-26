import {
  Badge,
  Button,
  Code,
  Group,
  Loader,
  Menu,
  Paper,
  Select,
  Stack,
  Table,
  Text,
  TextInput,
  Tooltip,
  UnstyledButton,
} from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { Download, Search } from 'lucide-react';
import { useCallback, useEffect, useRef, useState } from 'react';
import { api } from '../../api';
import type { AuditEvent, PageResponse } from '../../types';
import { StudioDrawer } from '../ui';
import { auditEventBadgeColor, formatAuditDetailsSummary } from './auditHelpers';
import { PaginationBar } from './PaginationBar';

const METADATA_DDL_DIALECTS: [string, string][] = [
  ['postgresql', 'PostgreSQL (.sql)'],
  ['mssql', 'SQL Server (.sql)'],
  ['db2', 'IBM DB2 LUW (.sql)'],
  ['db2_zos', 'IBM DB2 z/OS (.sql)'],
  ['oracle', 'Oracle (.sql)'],
  ['mysql', 'MySQL 8.4 (.sql)'],
];

const AUDIT_PAGE_SIZES = [15, 25, 50];

export function MetadataDdlExportMenu() {
  return (
    <Menu position="bottom-end" shadow="md" width={220}>
      <Menu.Target>
        <Button size="xs" variant="default" leftSection={<Download size={13} aria-hidden="true" />}>
          DBA DDL
        </Button>
      </Menu.Target>
      <Menu.Dropdown>
        <Menu.Label>Offline Metadata SQL for DBAs</Menu.Label>
        {METADATA_DDL_DIALECTS.map(([dialect, label]) => (
          <Menu.Item
            key={dialect}
            component="a"
            href={api.exportMetaDdlUrl(dialect)}
            leftSection={<Download size={13} aria-hidden="true" />}
          >
            {label}
          </Menu.Item>
        ))}
      </Menu.Dropdown>
    </Menu>
  );
}

export interface AdminAuditAndDdlTabProps {
  active: boolean;
  refreshKey: number;
}

export function AdminAuditAndDdlTab({ active, refreshKey }: AdminAuditAndDdlTabProps) {
  const [auditQuery, setAuditQuery] = useState('');
  const [auditCat, setAuditCat] = useState('ALL');
  const [auditPageIdx, setAuditPageIdx] = useState(0);
  const [auditPageSize, setAuditPageSize] = useState(15);
  const [auditPage, setAuditPage] = useState<PageResponse<AuditEvent> | null>(null);
  const [loadingAudit, setLoadingAudit] = useState(false);
  const [selectedEvent, setSelectedEvent] = useState<AuditEvent | null>(null);
  const reqSeqRef = useRef(0);

  const loadAuditPage = useCallback(
    async (p: number, sz: number) => {
      const seq = ++reqSeqRef.current;
      setLoadingAudit(true);
      try {
        const res = await api.listAdminAuditPage({ q: auditQuery, category: auditCat, page: p, size: sz });
        if (seq !== reqSeqRef.current) return;
        setAuditPage(res);
        if (res.page !== p) setAuditPageIdx(res.page);
      } catch (e) {
        if (seq !== reqSeqRef.current) return;
        notifications.show({ title: 'Failed loading audit log', message: String(e), color: 'red' });
      } finally {
        if (seq === reqSeqRef.current) setLoadingAudit(false);
      }
    },
    [auditQuery, auditCat]
  );

  useEffect(() => {
    if (!active || refreshKey < 0) return;
    void loadAuditPage(auditPageIdx, auditPageSize);
  }, [active, refreshKey, auditPageIdx, auditPageSize, loadAuditPage]);

  return (
    <>
      <Stack gap="sm">
        <Group justify="space-between" wrap="wrap" gap="xs">
          <Group gap="xs" wrap="wrap">
            <TextInput
              size="xs"
              w={280}
              aria-label="Search audit events"
              leftSection={<Search size={13} aria-hidden="true" />}
              placeholder="Search actor, project, or action..."
              value={auditQuery}
              onChange={(e) => {
                setAuditQuery(e.currentTarget.value);
                setAuditPageIdx(0);
              }}
            />
            <Select
              size="xs"
              w={190}
              aria-label="Filter audit events by category"
              value={auditCat}
              onChange={(v) => {
                setAuditCat(v ?? 'ALL');
                setAuditPageIdx(0);
              }}
              data={[
                { value: 'ALL', label: 'All Categories' },
                { value: 'SECURITY', label: 'Security & Denials' },
                { value: 'RBAC', label: 'RBAC & Teams' },
                { value: 'PROJECT', label: 'Projects & Runs' },
              ]}
            />
          </Group>
          <Text size="xs" c="dimmed">
            Click any row to inspect full event metadata
          </Text>
        </Group>

        {loadingAudit && !auditPage ? (
          <Group justify="center" py="lg" mih={240}>
            <Loader size="sm" />
          </Group>
        ) : (
          <Paper
            withBorder
            radius="md"
            mih={240}
            style={{ overflow: 'hidden', opacity: loadingAudit ? 0.6 : 1, transition: 'opacity 120ms' }}
          >
            <section
              // biome-ignore lint/a11y/noNoninteractiveTabindex: Keyboard-scrollable overflow data region (WCAG 2.1.1)
              tabIndex={0}
              aria-label="Audit log entries"
              className="sdg-table-region"
            >
              <Table fz="xs" highlightOnHover className="sdg-fixed-table">
                <Table.Thead>
                  <Table.Tr>
                    <Table.Th scope="col" w={165}>
                      Time
                    </Table.Th>
                    <Table.Th scope="col" w={195}>
                      Event
                    </Table.Th>
                    <Table.Th scope="col" w={185}>
                      Project
                    </Table.Th>
                    <Table.Th scope="col" w={175}>
                      Actor
                    </Table.Th>
                    <Table.Th scope="col">Summary</Table.Th>
                  </Table.Tr>
                </Table.Thead>
                <Table.Tbody>
                  {(auditPage?.items ?? []).length === 0 ? (
                    <Table.Tr>
                      <Table.Td colSpan={5} ta="center" c="dimmed" py="md">
                        No matching audit events.
                      </Table.Td>
                    </Table.Tr>
                  ) : (
                    (auditPage?.items ?? []).map((ev) => {
                      const summaryText = formatAuditDetailsSummary(ev);
                      const projectText = ev.projectName || '—';
                      const actorText = ev.actorEmail || ev.actorId || 'system';
                      return (
                        <Table.Tr key={ev.eventId}>
                          <Table.Td c="dimmed" style={{ whiteSpace: 'nowrap' }}>
                            <UnstyledButton
                              type="button"
                              onClick={() => setSelectedEvent(ev)}
                              aria-label={`Inspect audit event ${ev.action} at ${new Date(ev.occurredAt).toLocaleString()}`}
                              style={{ font: 'inherit', color: 'inherit', textAlign: 'left', width: '100%' }}
                            >
                              {new Date(ev.occurredAt).toLocaleString()}
                            </UnstyledButton>
                          </Table.Td>
                          <Table.Td>
                            <Badge size="xs" variant="light" color={auditEventBadgeColor(ev.action, 'teal')}>
                              {ev.action}
                            </Badge>
                          </Table.Td>
                          <Table.Td ff="monospace">
                            <Tooltip label={projectText} openDelay={250} disabled={!ev.projectName}>
                              <UnstyledButton
                                type="button"
                                tabIndex={-1}
                                onClick={() => setSelectedEvent(ev)}
                                style={{ font: 'inherit', color: 'inherit', textAlign: 'left', width: '100%' }}
                              >
                                <span className="sdg-cell-ellipsis">{projectText}</span>
                              </UnstyledButton>
                            </Tooltip>
                          </Table.Td>
                          <Table.Td ff="monospace" c="dimmed">
                            <Tooltip label={actorText} openDelay={250}>
                              <span className="sdg-cell-ellipsis">{actorText}</span>
                            </Tooltip>
                          </Table.Td>
                          <Table.Td>
                            <Tooltip
                              label={summaryText}
                              multiline
                              maw={420}
                              openDelay={250}
                              disabled={summaryText === '—'}
                            >
                              <UnstyledButton
                                type="button"
                                tabIndex={-1}
                                onClick={() => setSelectedEvent(ev)}
                                style={{ font: 'inherit', color: 'inherit', textAlign: 'left', width: '100%' }}
                              >
                                <span className="sdg-cell-ellipsis">{summaryText}</span>
                              </UnstyledButton>
                            </Tooltip>
                          </Table.Td>
                        </Table.Tr>
                      );
                    })
                  )}
                </Table.Tbody>
              </Table>
            </section>
            {auditPage && (
              <PaginationBar
                anchored
                page={auditPage.page}
                totalPages={auditPage.totalPages}
                totalElements={auditPage.totalElements}
                size={auditPage.size}
                pageSizeOptions={AUDIT_PAGE_SIZES}
                onSizeChange={(nextSize) => {
                  setAuditPageSize(nextSize);
                  setAuditPageIdx(0);
                }}
                onChange={setAuditPageIdx}
              />
            )}
          </Paper>
        )}
      </Stack>

      <StudioDrawer
        opened={selectedEvent !== null}
        onClose={() => setSelectedEvent(null)}
        tier="narrow"
        title="Audit Event Details"
        badge={
          selectedEvent ? (
            <Badge size="xs" variant="dot" color={auditEventBadgeColor(selectedEvent.action, 'teal')}>
              {selectedEvent.action}
            </Badge>
          ) : undefined
        }
        footer={
          <Button size="xs" variant="default" onClick={() => setSelectedEvent(null)}>
            Close
          </Button>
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
                  <strong>Project:</strong> <code>{selectedEvent.projectName || '—'}</code>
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
              <Code block fz="11px" style={{ maxHeight: 360, overflow: 'auto' }}>
                {JSON.stringify(selectedEvent.metadata ?? {}, null, 2)}
              </Code>
            </div>
          </Stack>
        )}
      </StudioDrawer>
    </>
  );
}
