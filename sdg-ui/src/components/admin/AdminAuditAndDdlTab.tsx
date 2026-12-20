import { useCallback, useEffect, useState } from 'react';
import { Badge, Button, Group, Loader, Menu, Select, Stack, Table, TextInput } from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { Download, Search } from 'lucide-react';
import { api } from '../../api';
import type { AuditEvent, PageResponse } from '../../types';
import { PaginationBar } from './PaginationBar';

const METADATA_DDL_DIALECTS: [string, string][] = [
  ['postgresql', 'PostgreSQL (.sql)'],
  ['mssql', 'SQL Server (.sql)'],
  ['db2', 'IBM DB2 LUW (.sql)'],
  ['db2_zos', 'IBM DB2 z/OS (.sql)'],
  ['oracle', 'Oracle (.sql)'],
  ['mysql', 'MySQL 8.4 (.sql)'],
];

function formatAuditSummary(ev: AuditEvent): string {
  const m = ev.metadata ?? {};
  const entries = Object.entries(m);
  if (entries.length === 0) return '—';
  return entries
    .slice(0, 3)
    .map(([k, v]) => `${k}: ${typeof v === 'string' ? v : JSON.stringify(v)}`)
    .join(' · ');
}

export function MetadataDdlExportMenu() {
  return (
    <Menu position="bottom-end" shadow="md" width={220}>
      <Menu.Target>
        <Button size="xs" variant="default" leftSection={<Download size={13} />}>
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
            leftSection={<Download size={13} />}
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
  const [auditPage, setAuditPage] = useState<PageResponse<AuditEvent> | null>(null);
  const [loadingAudit, setLoadingAudit] = useState(false);

  const loadAuditPage = useCallback(
    async (p: number) => {
      setLoadingAudit(true);
      try {
        const res = await api.listAdminAuditPage({ q: auditQuery, category: auditCat, page: p, size: 15 });
        setAuditPage(res);
      } catch (e) {
        notifications.show({ title: 'Failed loading audit log', message: String(e), color: 'red' });
      } finally {
        setLoadingAudit(false);
      }
    },
    [auditQuery, auditCat]
  );

  useEffect(() => {
    if (!active || refreshKey < 0) return;
    void loadAuditPage(auditPageIdx);
  }, [active, refreshKey, auditPageIdx, loadAuditPage]);

  return (
    <Stack gap="sm">
      <Group gap="xs" wrap="wrap">
        <TextInput
          size="xs"
          w={280}
          leftSection={<Search size={13} />}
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

      {loadingAudit && !auditPage ? (
        <Group justify="center" py="lg">
          <Loader size="sm" />
        </Group>
      ) : (
        <>
          <Table fz="xs" highlightOnHover withTableBorder>
            <Table.Thead>
              <Table.Tr>
                <Table.Th w={165}>Time</Table.Th>
                <Table.Th w={210}>Event</Table.Th>
                <Table.Th w={170}>Project</Table.Th>
                <Table.Th w={175}>Actor</Table.Th>
                <Table.Th>Summary</Table.Th>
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
                (auditPage?.items ?? []).map((ev) => (
                  <Table.Tr key={ev.eventId}>
                    <Table.Td c="dimmed" style={{ whiteSpace: 'nowrap' }}>
                      {new Date(ev.occurredAt).toLocaleString()}
                    </Table.Td>
                    <Table.Td>
                      <Badge
                        size="xs"
                        variant="light"
                        color={
                          ev.action.includes('DENIED') ||
                          ev.action.includes('VIOLATION') ||
                          ev.action.includes('DELETE')
                            ? 'red'
                            : ev.action.includes('TEAM') ||
                                ev.action.includes('MEMBER') ||
                                ev.action.includes('APP_ADMIN')
                              ? 'gray'
                              : 'teal'
                        }
                      >
                        {ev.action}
                      </Badge>
                    </Table.Td>
                    <Table.Td ff="monospace">{ev.projectName || '—'}</Table.Td>
                    <Table.Td ff="monospace" c="dimmed">
                      {ev.actorEmail || ev.actorId || 'system'}
                    </Table.Td>
                    <Table.Td>{formatAuditSummary(ev)}</Table.Td>
                  </Table.Tr>
                ))
              )}
            </Table.Tbody>
          </Table>
          {auditPage && (
            <PaginationBar
              page={auditPage.page}
              totalPages={auditPage.totalPages}
              totalElements={auditPage.totalElements}
              size={auditPage.size}
              onChange={setAuditPageIdx}
            />
          )}
        </>
      )}
    </Stack>
  );
}
