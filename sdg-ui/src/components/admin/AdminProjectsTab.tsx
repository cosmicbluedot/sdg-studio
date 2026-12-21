import { useCallback, useEffect, useRef, useState } from 'react';
import {
  ActionIcon,
  Autocomplete,
  Badge,
  Button,
  Drawer,
  Group,
  Loader,
  Modal,
  Paper,
  SegmentedControl,
  Select,
  Stack,
  Table,
  Text,
  TextInput,
  Tooltip,
} from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { ChevronRight, Edit3, Plus, Search, Trash2 } from 'lucide-react';
import { api } from '../../api';
import type { AdminProjectSummaryRow, MembershipRecord, PageResponse, ProjectRole } from '../../types';
import { PaginationBar } from './PaginationBar';

export interface AdminProjectsTabProps {
  active: boolean;
  refreshKey: number;
  onOpenProjectAccess: (projectName: string) => void;
  onProjectDeleted: (projectName: string) => void;
  onOpenProject: (projectName: string) => Promise<void>;
  onBackToWorkspace: () => void;
  onWorkspacesChanged: (selectName?: string) => Promise<void>;
  onSummaryChanged: () => Promise<void>;
  onProjectsLoaded?: (items: AdminProjectSummaryRow[]) => void;
}

export function AdminProjectsTab({
  active,
  refreshKey,
  onOpenProjectAccess,
  onProjectDeleted,
  onOpenProject,
  onBackToWorkspace,
  onWorkspacesChanged,
  onSummaryChanged,
  onProjectsLoaded,
}: AdminProjectsTabProps) {
  const [projQuery, setProjQuery] = useState('');
  const [projDialect, setProjDialect] = useState('ALL');
  const [projPageIdx, setProjPageIdx] = useState(0);
  const [projPage, setProjPage] = useState<PageResponse<AdminProjectSummaryRow> | null>(null);
  const [loadingProjects, setLoadingProjects] = useState(false);

  const [renameTarget, setRenameTarget] = useState<string | null>(null);
  const [renameNewName, setRenameNewName] = useState('');
  const [renaming, setRenaming] = useState(false);

  const onProjectsLoadedRef = useRef(onProjectsLoaded);
  onProjectsLoadedRef.current = onProjectsLoaded;

  const loadProjectsPage = useCallback(
    async (p: number) => {
      setLoadingProjects(true);
      try {
        const res = await api.listAdminProjectsPage({ q: projQuery, dialect: projDialect, page: p, size: 10 });
        setProjPage(res);
        onProjectsLoadedRef.current?.(res.items);
      } catch (e) {
        notifications.show({ title: 'Failed loading projects', message: String(e), color: 'red' });
      } finally {
        setLoadingProjects(false);
      }
    },
    [projQuery, projDialect]
  );

  useEffect(() => {
    if (!active || refreshKey < 0) return;
    void loadProjectsPage(projPageIdx);
  }, [active, refreshKey, projPageIdx, loadProjectsPage]);

  async function handleRenameSubmit() {
    if (!renameTarget || !renameNewName.trim()) return;
    setRenaming(true);
    try {
      const renamed = await api.renameWorkspace(renameTarget, renameNewName.trim());
      notifications.show({
        title: 'Project renamed',
        message: `"${renameTarget}" → "${renamed.name}"`,
        color: 'teal',
      });
      setRenameTarget(null);
      await loadProjectsPage(projPageIdx);
      await onWorkspacesChanged(renamed.name);
    } catch (e) {
      notifications.show({ title: 'Rename failed', message: String(e), color: 'red' });
    } finally {
      setRenaming(false);
    }
  }

  async function handleDeleteProject(name: string) {
    if (!window.confirm(`Permanently delete project "${name}" and all its revisions/runs?`)) return;
    try {
      await api.deleteWorkspace(name);
      onProjectDeleted(name);
      notifications.show({ title: 'Project deleted', message: name, color: 'gray' });
      await onSummaryChanged();
      await loadProjectsPage(projPageIdx);
      await onWorkspacesChanged();
    } catch (e) {
      notifications.show({ title: 'Delete failed', message: String(e), color: 'red' });
    }
  }

  return (
    <>
      <Stack gap="sm">
        <Group justify="space-between" wrap="wrap" gap="xs">
          <Group gap="xs" wrap="wrap" style={{ flex: 1 }}>
            <TextInput
              size="xs"
              w={260}
              leftSection={<Search size={13} />}
              placeholder="Search projects..."
              value={projQuery}
              onChange={(e) => {
                setProjQuery(e.currentTarget.value);
                setProjPageIdx(0);
              }}
            />
            <Select
              size="xs"
              w={150}
              aria-label="Filter projects by dialect"
              value={projDialect}
              onChange={(v) => {
                setProjDialect(v ?? 'ALL');
                setProjPageIdx(0);
              }}
              data={[
                { value: 'ALL', label: 'All Dialects' },
                { value: 'POSTGRESQL', label: 'PostgreSQL' },
                { value: 'SQL_SERVER', label: 'SQL Server' },
                { value: 'DB2_ZOS', label: 'DB2 z/OS' },
                { value: 'DB2_LUW', label: 'DB2 LUW' },
                { value: 'MYSQL', label: 'MySQL' },
                { value: 'ORACLE', label: 'Oracle' },
              ]}
            />
          </Group>
          <Text size="xs" c="dimmed">
            Click any row or <strong>Access</strong> to manage teams &amp; users
          </Text>
        </Group>

        {loadingProjects && !projPage ? (
          <Group justify="center" py="lg">
            <Loader size="sm" />
          </Group>
        ) : (
          <>
            <Table fz="xs" highlightOnHover withTableBorder>
              <Table.Thead>
                <Table.Tr>
                  <Table.Th>Project</Table.Th>
                  <Table.Th w={120}>Dialect</Table.Th>
                  <Table.Th w={75}>Version</Table.Th>
                  <Table.Th w={200}>Access Summary</Table.Th>
                  <Table.Th ta="right" w={250}>
                    Actions
                  </Table.Th>
                </Table.Tr>
              </Table.Thead>
              <Table.Tbody>
                {(projPage?.items ?? []).length === 0 ? (
                  <Table.Tr>
                    <Table.Td colSpan={5} ta="center" c="dimmed" py="md">
                      No matching projects.
                    </Table.Td>
                  </Table.Tr>
                ) : (
                  (projPage?.items ?? []).map((p) => {
                    const parts: string[] = [];
                    if (p.teamCount > 0) parts.push(`${p.teamCount} ${p.teamCount === 1 ? 'team' : 'teams'}`);
                    if (p.userCount > 0) parts.push(`${p.userCount} ${p.userCount === 1 ? 'user' : 'users'}`);
                    const accessText = parts.length > 0 ? parts.join(' · ') : 'Private (APP_ADMIN only)';

                    return (
                      <Table.Tr key={p.name} style={{ cursor: 'pointer' }} onClick={() => onOpenProjectAccess(p.name)}>
                        <Table.Td>
                          <Group gap={6} wrap="nowrap">
                            <Text size="xs" fw={700} ff="monospace">
                              {p.name}
                            </Text>
                            {p.sample && (
                              <Badge size="xs" color="gray" variant="light">
                                Sample
                              </Badge>
                            )}
                          </Group>
                        </Table.Td>
                        <Table.Td c="dimmed">{p.dialect}</Table.Td>
                        <Table.Td>
                          <Badge size="xs" variant="light" color="indigo">
                            v{p.version}
                          </Badge>
                        </Table.Td>
                        <Table.Td>
                          <Badge
                            size="xs"
                            variant={p.memberCount > 0 ? 'outline' : 'light'}
                            color={p.memberCount > 0 ? 'indigo' : 'gray'}
                            tt="none"
                          >
                            {accessText}
                          </Badge>
                        </Table.Td>
                        <Table.Td ta="right" onClick={(e) => e.stopPropagation()}>
                          <Group gap={6} justify="flex-end" wrap="nowrap">
                            <Button
                              size="compact-xs"
                              variant="light"
                              color="indigo"
                              rightSection={<ChevronRight size={12} />}
                              onClick={() => onOpenProjectAccess(p.name)}
                            >
                              Access
                            </Button>
                            <Button
                              size="compact-xs"
                              variant="default"
                              leftSection={<Edit3 size={12} />}
                              onClick={() => {
                                setRenameTarget(p.name);
                                setRenameNewName(p.name);
                              }}
                            >
                              Rename
                            </Button>
                            <Button
                              size="compact-xs"
                              variant="subtle"
                              onClick={async () => {
                                await onOpenProject(p.name);
                                onBackToWorkspace();
                              }}
                            >
                              Open
                            </Button>
                            <Tooltip label="Delete project">
                              <ActionIcon
                                className="sdg-danger-hover"
                                size={24}
                                variant="subtle"
                                color="gray"
                                aria-label={`Delete project ${p.name}`}
                                onClick={() => void handleDeleteProject(p.name)}
                              >
                                <Trash2 size={13} />
                              </ActionIcon>
                            </Tooltip>
                          </Group>
                        </Table.Td>
                      </Table.Tr>
                    );
                  })
                )}
              </Table.Tbody>
            </Table>
            {projPage && (
              <PaginationBar
                page={projPage.page}
                totalPages={projPage.totalPages}
                totalElements={projPage.totalElements}
                size={projPage.size}
                onChange={setProjPageIdx}
              />
            )}
          </>
        )}
      </Stack>

      {/* Rename Project Modal */}
      <Modal
        opened={renameTarget !== null}
        onClose={() => setRenameTarget(null)}
        title={`Rename Project — ${renameTarget}`}
      >
        <Stack gap="sm">
          <TextInput
            label="New Project Name"
            value={renameNewName}
            onChange={(e) => setRenameNewName(e.currentTarget.value)}
            placeholder="my-renamed-project"
          />
          <Group justify="flex-end" gap="xs">
            <Button size="xs" variant="default" onClick={() => setRenameTarget(null)}>
              Cancel
            </Button>
            <Button
              size="xs"
              loading={renaming}
              disabled={!renameNewName.trim() || renameNewName.trim() === renameTarget}
              onClick={() => void handleRenameSubmit()}
            >
              Rename Project
            </Button>
          </Group>
        </Stack>
      </Modal>
    </>
  );
}

export interface ProjectAccessDrawerProps {
  projectName: string | null;
  onClose: () => void;
  teamNameOptions: string[];
  userEmailOptions: string[];
  onMembershipChanged: () => void;
}

export function ProjectAccessDrawer({
  projectName,
  onClose,
  teamNameOptions,
  userEmailOptions,
  onMembershipChanged,
}: ProjectAccessDrawerProps) {
  const [members, setMembers] = useState<MembershipRecord[]>([]);
  const [loading, setLoading] = useState(false);
  const [search, setSearch] = useState('');
  const [grantType, setGrantType] = useState<'USER' | 'GROUP'>('GROUP');
  const [grantPrincipal, setGrantPrincipal] = useState('');
  const [grantRole, setGrantRole] = useState<ProjectRole>('EDITOR');
  const [grantSaving, setGrantSaving] = useState(false);

  const loadMembers = useCallback(async (name: string) => {
    setLoading(true);
    try {
      const res = await api.listMemberships(name);
      setMembers(res.memberships);
    } catch (e) {
      notifications.show({ title: 'Load failed', message: String(e), color: 'red' });
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    if (!projectName) return;
    setSearch('');
    setGrantPrincipal('');
    void loadMembers(projectName);
  }, [projectName, loadMembers]);

  async function handleGrantProjectMember() {
    if (!projectName || !grantPrincipal.trim()) return;
    setGrantSaving(true);
    try {
      await api.grantMembership(projectName, {
        principalType: grantType,
        principalId: grantPrincipal.trim(),
        role: grantRole,
      });
      setGrantPrincipal('');
      notifications.show({
        title: 'Access granted',
        message: `${grantPrincipal.trim()} → ${grantRole} on ${projectName}`,
        color: 'teal',
      });
      await loadMembers(projectName);
      onMembershipChanged();
    } catch (e) {
      notifications.show({ title: 'Grant failed', message: String(e), color: 'red' });
    } finally {
      setGrantSaving(false);
    }
  }

  async function handleChangeProjectRole(m: MembershipRecord, nextRole: ProjectRole) {
    if (!projectName || nextRole === m.role) return;
    try {
      await api.grantMembership(projectName, {
        principalType: m.principalType,
        principalId: m.principalId,
        role: nextRole,
      });
      notifications.show({ title: 'Role updated', message: `${m.principalId} is now ${nextRole}`, color: 'teal' });
      await loadMembers(projectName);
      onMembershipChanged();
    } catch (e) {
      notifications.show({ title: 'Update failed', message: String(e), color: 'red' });
    }
  }

  async function handleRevokeProjectMember(membershipId: string) {
    if (!projectName) return;
    try {
      await api.revokeMembership(projectName, membershipId);
      notifications.show({ title: 'Access removed', message: 'Membership revoked.', color: 'gray' });
      await loadMembers(projectName);
      onMembershipChanged();
    } catch (e) {
      notifications.show({ title: 'Revoke failed', message: String(e), color: 'red' });
    }
  }

  const filteredMembers = members.filter((m) => {
    const q = search.trim().toLowerCase();
    return !q || m.principalId.toLowerCase().includes(q) || m.role.toLowerCase().includes(q);
  });

  return (
    <Drawer
      opened={projectName !== null}
      onClose={onClose}
      position="right"
      size="lg"
      title={
        <div>
          <Text size="10px" fw={700} tt="uppercase" c="dimmed">
            Project Access Inspector
          </Text>
          <Text size="sm" fw={700} ff="monospace">
            {projectName}
          </Text>
        </div>
      }
    >
      <Stack gap="md">
        <Paper withBorder p="sm" radius="md" style={{ background: 'var(--sdg-surface-subtle)' }}>
          <Stack gap="xs">
            <Text size="xs" fw={600}>
              Grant Access to a Team or User
            </Text>
            <Group gap="xs" wrap="nowrap" align="center">
              <SegmentedControl
                size="xs"
                value={grantType}
                onChange={(v) => {
                  setGrantType(v as 'USER' | 'GROUP');
                  setGrantPrincipal('');
                }}
                data={[
                  { value: 'GROUP', label: 'Team' },
                  { value: 'USER', label: 'User' },
                ]}
              />
              <Autocomplete
                size="xs"
                style={{ flex: 1, minWidth: 160 }}
                placeholder={grantType === 'GROUP' ? 'Pick SDG team or group' : 'Pick or type user email'}
                data={grantType === 'GROUP' ? teamNameOptions : userEmailOptions}
                value={grantPrincipal}
                onChange={setGrantPrincipal}
              />
              <Select
                size="xs"
                w={140}
                data={['PROJECT_ADMIN', 'EDITOR', 'RUNNER', 'VIEWER']}
                value={grantRole}
                onChange={(v) => setGrantRole((v as ProjectRole) ?? 'EDITOR')}
              />
              <Button
                size="xs"
                style={{ flexShrink: 0 }}
                leftSection={<Plus size={13} />}
                loading={grantSaving}
                disabled={!grantPrincipal.trim()}
                onClick={() => void handleGrantProjectMember()}
              >
                Grant
              </Button>
            </Group>
          </Stack>
        </Paper>

        {members.length > 5 && (
          <TextInput
            size="xs"
            leftSection={<Search size={13} />}
            placeholder="Filter project grants..."
            value={search}
            onChange={(e) => setSearch(e.currentTarget.value)}
          />
        )}

        {loading ? (
          <Group justify="center" py="lg">
            <Loader size="sm" />
          </Group>
        ) : (
          <Table fz="xs" withTableBorder>
            <Table.Thead>
              <Table.Tr>
                <Table.Th w={72}>Type</Table.Th>
                <Table.Th>Principal</Table.Th>
                <Table.Th w={165}>Role</Table.Th>
                <Table.Th w={44} />
              </Table.Tr>
            </Table.Thead>
            <Table.Tbody>
              {filteredMembers.length === 0 ? (
                <Table.Tr>
                  <Table.Td colSpan={4} ta="center" c="dimmed" py="md">
                    No members assigned yet (APP_ADMIN only).
                  </Table.Td>
                </Table.Tr>
              ) : (
                filteredMembers.map((m) => (
                  <Table.Tr key={m.membershipId}>
                    <Table.Td>
                      <Badge size="xs" variant="outline" color={m.principalType === 'GROUP' ? 'gray' : 'gray'}>
                        {m.principalType === 'GROUP' ? 'TEAM' : 'USER'}
                      </Badge>
                    </Table.Td>
                    <Table.Td ff="monospace">{m.principalId}</Table.Td>
                    <Table.Td>
                      <Select
                        size="xs"
                        data={['PROJECT_ADMIN', 'EDITOR', 'RUNNER', 'VIEWER']}
                        value={m.role}
                        onChange={(v) => {
                          if (v) void handleChangeProjectRole(m, v as ProjectRole);
                        }}
                      />
                    </Table.Td>
                    <Table.Td ta="right">
                      <ActionIcon
                        className="sdg-danger-hover"
                        size="sm"
                        variant="subtle"
                        color="gray"
                        onClick={() => void handleRevokeProjectMember(m.membershipId)}
                      >
                        <Trash2 size={13} />
                      </ActionIcon>
                    </Table.Td>
                  </Table.Tr>
                ))
              )}
            </Table.Tbody>
          </Table>
        )}
      </Stack>
    </Drawer>
  );
}
