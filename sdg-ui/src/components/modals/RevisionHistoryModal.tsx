import {
  Badge,
  Button,
  Code,
  Grid,
  Group,
  Loader,
  Modal,
  Paper,
  ScrollArea,
  Stack,
  Table,
  Tabs,
  Text,
  UnstyledButton,
} from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { Database, History, RotateCcw, ShieldCheck } from 'lucide-react';
import { useCallback, useEffect, useState } from 'react';
import { api } from '../../api';
import type { AuditEvent, ProjectRevision } from '../../types';

interface RevisionHistoryModalProps {
  opened: boolean;
  workspace: string | null;
  currentVersion: number | null;
  storageMode: string;
  storageEngine: string;
  canRestore?: boolean;
  canViewAudit?: boolean;
  onClose: () => void;
  onRestored: (newVersion: number | null) => Promise<void>;
}

export function RevisionHistoryModal({
  opened,
  workspace,
  currentVersion,
  storageMode,
  storageEngine,
  canRestore = true,
  canViewAudit = true,
  onClose,
  onRestored,
}: RevisionHistoryModalProps) {
  const [tab, setTab] = useState<string>('revisions');
  const [revisions, setRevisions] = useState<ProjectRevision[]>([]);
  const [auditEvents, setAuditEvents] = useState<AuditEvent[]>([]);
  const [loading, setLoading] = useState(false);
  const [selectedRevNo, setSelectedRevNo] = useState<number | null>(null);
  const [selectedYaml, setSelectedYaml] = useState<string | null>(null);
  const [loadingYaml, setLoadingYaml] = useState(false);
  const [restoring, setRestoring] = useState(false);

  const loadRevisionYaml = useCallback(async (ws: string, revNo: number) => {
    setSelectedRevNo(revNo);
    setLoadingYaml(true);
    try {
      const full = await api.getRevision(ws, revNo);
      setSelectedYaml(full.configYaml ?? '');
    } catch (e) {
      setSelectedYaml(`# Could not load YAML for v${revNo}: ${String(e)}`);
    } finally {
      setLoadingYaml(false);
    }
  }, []);

  useEffect(() => {
    if (!opened || !workspace) return;
    setLoading(true);
    setSelectedRevNo(null);
    setSelectedYaml(null);
    Promise.all([
      api.listRevisions(workspace),
      canViewAudit ? api.listWorkspaceAudit(workspace, 50).catch(() => []) : Promise.resolve([]),
    ])
      .then(([revs, audits]) => {
        setRevisions(revs);
        setAuditEvents(audits);
        if (revs.length > 0) {
          void loadRevisionYaml(workspace, revs[0].revNo);
        }
      })
      .catch((e) => notifications.show({ title: 'Could not load version history', message: String(e), color: 'red' }))
      .finally(() => setLoading(false));
  }, [opened, workspace, canViewAudit, loadRevisionYaml]);

  async function handleRestore(revNo: number) {
    if (!workspace) return;
    setRestoring(true);
    try {
      const { version } = await api.restoreRevision(workspace, revNo);
      notifications.show({
        title: `Restored revision v${revNo}`,
        message: `Created new version v${version ?? (currentVersion ?? 0) + 1} non-destructively.`,
        color: 'teal',
      });
      await onRestored(version);
      onClose();
    } catch (e) {
      notifications.show({ title: 'Restore failed', message: String(e), color: 'red' });
    } finally {
      setRestoring(false);
    }
  }

  const selectedRev = revisions.find((r) => r.revNo === selectedRevNo) ?? null;

  return (
    <Modal
      opened={opened}
      onClose={onClose}
      size="xl"
      title={
        <Group gap="xs" wrap="nowrap">
          <History size={16} />
          <Text fw={700} size="sm">
            Version History &amp; Audit — {workspace}
          </Text>
          <Badge
            size="xs"
            variant="light"
            color={storageMode === 'database' ? 'teal' : 'gray'}
            leftSection={<Database size={10} />}
          >
            {storageEngine}
          </Badge>
        </Group>
      }
    >
      <Tabs value={tab} onChange={(v) => setTab(v ?? 'revisions')}>
        <Tabs.List mb="md">
          <Tabs.Tab value="revisions" leftSection={<History size={14} />}>
            Revisions ({revisions.length})
          </Tabs.Tab>
          {canViewAudit && (
            <Tabs.Tab value="audit" leftSection={<ShieldCheck size={14} />}>
              Audit Trail ({auditEvents.length})
            </Tabs.Tab>
          )}
        </Tabs.List>

        <Tabs.Panel value="revisions">
          {loading ? (
            <Group justify="center" py="xl">
              <Loader size="sm" />
            </Group>
          ) : revisions.length === 0 ? (
            <Text size="sm" c="dimmed" ta="center" py="xl">
              No saved revisions recorded yet. Save any project rule or YAML change to create a snapshot.
            </Text>
          ) : (
            <Grid gutter="md">
              <Grid.Col span={{ base: 12, md: 5 }}>
                <ScrollArea h={420} offsetScrollbars>
                  <Stack gap={6}>
                    {revisions.map((rev, idx) => {
                      const isCurrent = rev.revNo === currentVersion || idx === 0;
                      const isSelected = rev.revNo === selectedRevNo;
                      return (
                        <UnstyledButton
                          key={rev.revisionId}
                          onClick={() => workspace && loadRevisionYaml(workspace, rev.revNo)}
                          style={{ width: '100%' }}
                        >
                          <Paper
                            withBorder
                            p="xs"
                            radius="md"
                            style={{
                              borderColor: isSelected ? 'var(--mantine-color-indigo-5)' : undefined,
                              background: isSelected ? 'var(--mantine-color-indigo-light)' : undefined,
                            }}
                          >
                            <Group justify="space-between" wrap="nowrap" gap={6} mb={2}>
                              <Group gap={6} wrap="nowrap">
                                <Badge
                                  size="xs"
                                  variant={isCurrent ? 'filled' : 'light'}
                                  color={isCurrent ? 'indigo' : 'gray'}
                                >
                                  v{rev.revNo}
                                </Badge>
                                {isCurrent && (
                                  <Badge size="xs" variant="dot" color="teal">
                                    Current
                                  </Badge>
                                )}
                              </Group>
                              <Text size="10px" ff="monospace" c="dimmed">
                                {rev.contentHash.slice(0, 8)}
                              </Text>
                            </Group>
                            <Text size="xs" fw={500} lineClamp={1}>
                              {rev.changeSummary || 'Updated configuration'}
                            </Text>
                            <Group justify="space-between" mt={4}>
                              <Text size="10px" c="dimmed">
                                {rev.createdBy || 'local-user'}
                              </Text>
                              <Text size="10px" c="dimmed">
                                {new Date(rev.createdAt).toLocaleString()}
                              </Text>
                            </Group>
                          </Paper>
                        </UnstyledButton>
                      );
                    })}
                  </Stack>
                </ScrollArea>
              </Grid.Col>

              <Grid.Col span={{ base: 12, md: 7 }}>
                <Paper withBorder p="sm" radius="md" h={420} style={{ display: 'flex', flexDirection: 'column' }}>
                  <Group justify="space-between" mb="xs" wrap="nowrap">
                    <Group gap="xs" wrap="nowrap">
                      <Text size="xs" fw={700}>
                        {selectedRev ? `sdg-project.yaml — v${selectedRev.revNo}` : 'Select a revision'}
                      </Text>
                      {selectedRev && (
                        <Text size="10px" ff="monospace" c="dimmed">
                          sha256:{selectedRev.contentHash.slice(0, 12)}
                        </Text>
                      )}
                    </Group>
                    {canRestore && selectedRev && selectedRev.revNo !== currentVersion && (
                      <Button
                        size="compact-xs"
                        variant="default"
                        leftSection={<RotateCcw size={12} />}
                        loading={restoring}
                        onClick={() => handleRestore(selectedRev.revNo)}
                      >
                        Restore v{selectedRev.revNo}
                      </Button>
                    )}
                  </Group>
                  {loadingYaml ? (
                    <Group justify="center" py="xl" style={{ flex: 1 }}>
                      <Loader size="xs" />
                    </Group>
                  ) : (
                    <ScrollArea style={{ flex: 1 }} offsetScrollbars>
                      <Code block style={{ fontSize: 11, whiteSpace: 'pre' }}>
                        {selectedYaml ?? ''}
                      </Code>
                    </ScrollArea>
                  )}
                </Paper>
              </Grid.Col>
            </Grid>
          )}
        </Tabs.Panel>

        <Tabs.Panel value="audit">
          <ScrollArea h={420} offsetScrollbars>
            {auditEvents.length === 0 ? (
              <Text size="sm" c="dimmed" ta="center" py="xl">
                No audit events recorded for this project yet.
              </Text>
            ) : (
              <Table fz="xs" highlightOnHover withTableBorder>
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
                            ev.action.includes('DELETE') || ev.action.includes('FAILED')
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
                      <Table.Td>
                        <Text size="xs" ff="monospace" c="dimmed" lineClamp={2}>
                          {ev.metadata && Object.keys(ev.metadata).length > 0 ? JSON.stringify(ev.metadata) : '—'}
                        </Text>
                      </Table.Td>
                    </Table.Tr>
                  ))}
                </Table.Tbody>
              </Table>
            )}
          </ScrollArea>
        </Tabs.Panel>
      </Tabs>
    </Modal>
  );
}
