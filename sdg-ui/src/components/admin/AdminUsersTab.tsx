import { useCallback, useEffect, useState } from 'react';
import {
  ActionIcon,
  Badge,
  Button,
  Drawer,
  Group,
  Loader,
  Paper,
  Select,
  Stack,
  Switch,
  Table,
  Text,
  TextInput,
} from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { ChevronRight, Search, X } from 'lucide-react';
import { api } from '../../api';
import type { AdminUserRecord, AdminUserSummaryRow, PageResponse } from '../../types';
import { roleBadgeColor } from '../../utils/projectHelpers';
import { PaginationBar } from './PaginationBar';

export interface AdminUsersTabProps {
  active: boolean;
  refreshKey: number;
  currentUserId: string | null;
  teamNameOptions: string[];
}

export function AdminUsersTab({ active, refreshKey, currentUserId, teamNameOptions }: AdminUsersTabProps) {
  const [userQuery, setUserQuery] = useState('');
  const [userFilter, setUserFilter] = useState('ALL');
  const [userPageIdx, setUserPageIdx] = useState(0);
  const [userPage, setUserPage] = useState<PageResponse<AdminUserSummaryRow> | null>(null);
  const [loadingUsers, setLoadingUsers] = useState(false);

  // User Inspector Drawer (loaded on demand via GET /api/admin/users/{id})
  const [drawerUserId, setDrawerUserId] = useState<string | null>(null);
  const [drawerUserDetail, setDrawerUserDetail] = useState<AdminUserRecord | null>(null);
  const [drawerUserLoading, setDrawerUserLoading] = useState(false);
  const [drawerUserProjSearch, setDrawerUserProjSearch] = useState('');
  const [drawerUserAddTeam, setDrawerUserAddTeam] = useState<string | null>(null);
  const [drawerUserBusy, setDrawerUserBusy] = useState(false);

  const loadUsersPage = useCallback(
    async (p: number) => {
      setLoadingUsers(true);
      try {
        const res = await api.listAdminUsersPage({ q: userQuery, filter: userFilter, page: p, size: 15 });
        setUserPage(res);
      } catch (e) {
        notifications.show({ title: 'Failed loading users', message: String(e), color: 'red' });
      } finally {
        setLoadingUsers(false);
      }
    },
    [userQuery, userFilter]
  );

  useEffect(() => {
    if (!active || refreshKey < 0) return;
    void loadUsersPage(userPageIdx);
  }, [active, refreshKey, userPageIdx, loadUsersPage]);

  async function openUserDrawer(userId: string) {
    setDrawerUserId(userId);
    setDrawerUserProjSearch('');
    setDrawerUserAddTeam(null);
    setDrawerUserLoading(true);
    try {
      const detail = await api.getAdminUserDetail(userId);
      setDrawerUserDetail(detail);
    } catch (e) {
      notifications.show({ title: 'Load user failed', message: String(e), color: 'red' });
    } finally {
      setDrawerUserLoading(false);
    }
  }

  async function handleToggleUserAppAdmin(nextVal: boolean) {
    if (!drawerUserDetail) return;
    setDrawerUserBusy(true);
    try {
      await api.setUserAppAdmin(drawerUserDetail.userId, nextVal);
      notifications.show({
        title: nextVal ? 'Promoted to APP_ADMIN' : 'Removed APP_ADMIN',
        message: drawerUserDetail.email,
        color: 'teal',
      });
      await openUserDrawer(drawerUserDetail.userId);
      await loadUsersPage(userPageIdx);
    } catch (e) {
      notifications.show({ title: 'Update failed', message: String(e), color: 'red' });
    } finally {
      setDrawerUserBusy(false);
    }
  }

  async function handleAddDrawerUserToTeam() {
    if (!drawerUserDetail || !drawerUserAddTeam) return;
    setDrawerUserBusy(true);
    try {
      await api.addTeamMember(drawerUserAddTeam, drawerUserDetail.email);
      notifications.show({
        title: 'Added to team',
        message: `${drawerUserDetail.email} → ${drawerUserAddTeam}`,
        color: 'teal',
      });
      setDrawerUserAddTeam(null);
      await openUserDrawer(drawerUserDetail.userId);
      await loadUsersPage(userPageIdx);
    } catch (e) {
      notifications.show({ title: 'Add failed', message: String(e), color: 'red' });
    } finally {
      setDrawerUserBusy(false);
    }
  }

  async function handleRemoveDrawerUserFromTeam(teamName: string) {
    if (!drawerUserDetail) return;
    setDrawerUserBusy(true);
    try {
      await api.removeTeamMember(teamName, drawerUserDetail.email);
      notifications.show({
        title: 'Removed from team',
        message: `${drawerUserDetail.email} removed from ${teamName}`,
        color: 'gray',
      });
      await openUserDrawer(drawerUserDetail.userId);
      await loadUsersPage(userPageIdx);
    } catch (e) {
      notifications.show({ title: 'Remove failed', message: String(e), color: 'red' });
    } finally {
      setDrawerUserBusy(false);
    }
  }

  return (
    <>
      <Stack gap="sm">
        <Group justify="space-between" wrap="wrap" gap="xs">
          <Group gap="xs" wrap="wrap" style={{ flex: 1 }}>
            <TextInput
              size="xs"
              w={280}
              leftSection={<Search size={13} />}
              placeholder="Search users by name or email..."
              value={userQuery}
              onChange={(e) => {
                setUserQuery(e.currentTarget.value);
                setUserPageIdx(0);
              }}
            />
            <Select
              size="xs"
              w={180}
              value={userFilter}
              onChange={(v) => {
                setUserFilter(v ?? 'ALL');
                setUserPageIdx(0);
              }}
              data={[
                { value: 'ALL', label: 'All Users' },
                { value: 'APP_ADMIN', label: 'Global APP_ADMIN' },
                { value: 'ASSIGNED', label: 'With Project Access' },
                { value: 'UNASSIGNED', label: 'No Projects Assigned' },
              ]}
            />
          </Group>
          <Text size="xs" c="dimmed">
            Passwords stay in Entra ID / Keycloak · Click any user to inspect teams &amp; roles
          </Text>
        </Group>

        {loadingUsers && !userPage ? (
          <Group justify="center" py="lg">
            <Loader size="sm" />
          </Group>
        ) : (
          <Paper withBorder radius="md" style={{ overflow: 'hidden' }}>
            <section
              // biome-ignore lint/a11y/noNoninteractiveTabindex: Keyboard-scrollable overflow data region (WCAG 2.1.1)
              tabIndex={0}
              aria-label="Users directory"
              className="sdg-table-region"
            >
              <Table fz="xs" highlightOnHover className="sdg-fixed-table">
                <Table.Thead>
                  <Table.Tr>
                    <Table.Th scope="col">User</Table.Th>
                    <Table.Th scope="col" w={110}>
                      Teams
                    </Table.Th>
                    <Table.Th scope="col" w={140}>
                      Project Access
                    </Table.Th>
                    <Table.Th scope="col" w={120}>
                      Platform Role
                    </Table.Th>
                    <Table.Th scope="col" w={175}>
                      Last Login
                    </Table.Th>
                    <Table.Th scope="col" ta="right" w={110}>
                      Actions
                    </Table.Th>
                  </Table.Tr>
                </Table.Thead>
                <Table.Tbody>
                  {(userPage?.items ?? []).length === 0 ? (
                    <Table.Tr>
                      <Table.Td colSpan={6} ta="center" c="dimmed" py="md">
                        No matching users.
                      </Table.Td>
                    </Table.Tr>
                  ) : (
                    (userPage?.items ?? []).map((u) => {
                      const isSelf = u.userId === currentUserId;
                      return (
                        <Table.Tr
                          key={u.userId}
                          style={{ cursor: 'pointer' }}
                          onClick={() => void openUserDrawer(u.userId)}
                        >
                          <Table.Td>
                            <Group gap={6} wrap="nowrap" style={{ minWidth: 0 }}>
                              <Text size="xs" fw={600} truncate>
                                {u.displayName}
                              </Text>
                              {isSelf && (
                                <Badge size="xs" variant="dot" color="teal" style={{ flexShrink: 0 }}>
                                  You
                                </Badge>
                              )}
                            </Group>
                            <Text size="11px" ff="monospace" c="dimmed" truncate>
                              {u.email}
                            </Text>
                          </Table.Td>
                          <Table.Td>
                            {u.teamCount > 0 ? (
                              <Badge size="xs" variant="light" color="gray" tt="none">
                                {u.teamCount} {u.teamCount === 1 ? 'team' : 'teams'}
                              </Badge>
                            ) : (
                              <Text size="xs" c="dimmed">
                                —
                              </Text>
                            )}
                          </Table.Td>
                          <Table.Td>
                            {u.appAdmin ? (
                              <Text size="xs" fw={600} c="gray">
                                All projects
                              </Text>
                            ) : u.projectCount > 0 ? (
                              <Badge size="xs" variant="outline" color="indigo" tt="none">
                                {u.projectCount} {u.projectCount === 1 ? 'project' : 'projects'}
                              </Badge>
                            ) : (
                              <Text size="xs" c="dimmed" fs="italic">
                                None
                              </Text>
                            )}
                          </Table.Td>
                          <Table.Td>
                            {u.appAdmin ? (
                              <Badge size="xs" variant="light" color="gray">
                                APP_ADMIN
                              </Badge>
                            ) : (
                              <Text size="xs" c="dimmed">
                                Standard
                              </Text>
                            )}
                          </Table.Td>
                          <Table.Td c="dimmed" style={{ whiteSpace: 'nowrap' }}>
                            {u.lastLoginAt ? new Date(u.lastLoginAt).toLocaleString() : '—'}
                          </Table.Td>
                          <Table.Td ta="right" onClick={(e) => e.stopPropagation()}>
                            <Button
                              size="compact-xs"
                              variant="light"
                              rightSection={<ChevronRight size={12} />}
                              onClick={() => void openUserDrawer(u.userId)}
                            >
                              Inspect
                            </Button>
                          </Table.Td>
                        </Table.Tr>
                      );
                    })
                  )}
                </Table.Tbody>
              </Table>
            </section>
            {userPage && (
              <PaginationBar
                anchored
                page={userPage.page}
                totalPages={userPage.totalPages}
                totalElements={userPage.totalElements}
                size={userPage.size}
                onChange={setUserPageIdx}
              />
            )}
          </Paper>
        )}
      </Stack>

      {/* Right Slide-Over Drawer: User Access Inspector */}
      <Drawer
        opened={drawerUserId !== null}
        onClose={() => setDrawerUserId(null)}
        position="right"
        size="lg"
        title={
          <div>
            <Text size="10px" fw={700} tt="uppercase" c="dimmed">
              User Access Inspector
            </Text>
            <Text size="sm" fw={700}>
              {drawerUserDetail?.displayName ?? 'Loading...'}
            </Text>
          </div>
        }
      >
        {drawerUserLoading && !drawerUserDetail ? (
          <Group justify="center" py="lg">
            <Loader size="sm" />
          </Group>
        ) : drawerUserDetail ? (
          <Stack gap="md">
            <div>
              <Text size="xs" ff="monospace">
                {drawerUserDetail.email}
              </Text>
              <Text size="11px" c="dimmed">
                Issuer: {drawerUserDetail.issuer} · Last login:{' '}
                {drawerUserDetail.lastLoginAt ? new Date(drawerUserDetail.lastLoginAt).toLocaleString() : '—'}
              </Text>
            </div>

            <Paper withBorder p="sm" radius="md" style={{ background: 'var(--sdg-surface-subtle)' }}>
              <Group justify="space-between" wrap="nowrap">
                <div>
                  <Text size="xs" fw={700}>
                    Global APP_ADMIN Privilege
                  </Text>
                  <Text size="11px" c="dimmed">
                    Full governance across all projects, DB teams, users, audit log, and JDBC drivers.
                  </Text>
                </div>
                <Switch
                  size="sm"
                  color="gray"
                  checked={drawerUserDetail.appAdmin}
                  disabled={drawerUserBusy || (drawerUserDetail.userId === currentUserId && drawerUserDetail.appAdmin)}
                  onChange={(e) => void handleToggleUserAppAdmin(e.currentTarget.checked)}
                />
              </Group>
            </Paper>

            <Stack gap="xs">
              <Text size="xs" fw={700}>
                DB Team Memberships ({(drawerUserDetail.teams ?? []).length})
              </Text>
              <Group gap={6} wrap="wrap">
                {(drawerUserDetail.teams ?? []).length === 0 ? (
                  <Text size="xs" c="dimmed" fs="italic">
                    Not a member of any DB team yet.
                  </Text>
                ) : (
                  (drawerUserDetail.teams ?? []).map((tn) => (
                    <Badge
                      key={tn}
                      size="sm"
                      variant="light"
                      color="gray"
                      tt="none"
                      rightSection={
                        <ActionIcon
                          size={14}
                          variant="transparent"
                          color="gray"
                          onClick={() => void handleRemoveDrawerUserFromTeam(tn)}
                        >
                          <X size={10} />
                        </ActionIcon>
                      }
                    >
                      {tn}
                    </Badge>
                  ))
                )}
              </Group>
              <Group gap="xs" wrap="nowrap">
                <Select
                  size="xs"
                  style={{ flex: 1 }}
                  placeholder="Add user to a DB team..."
                  searchable
                  data={teamNameOptions.filter((t) => !(drawerUserDetail.teams ?? []).includes(t))}
                  value={drawerUserAddTeam}
                  onChange={setDrawerUserAddTeam}
                />
                <Button
                  size="xs"
                  variant="light"
                  loading={drawerUserBusy}
                  disabled={!drawerUserAddTeam}
                  onClick={() => void handleAddDrawerUserToTeam()}
                >
                  Add to Team
                </Button>
              </Group>
            </Stack>

            <Stack gap="xs">
              <Group justify="space-between" align="center">
                <Text size="xs" fw={700}>
                  Effective Project Access ({(drawerUserDetail.projectRoles ?? []).length})
                </Text>
                <TextInput
                  size="xs"
                  w={190}
                  leftSection={<Search size={12} />}
                  placeholder="Filter projects..."
                  value={drawerUserProjSearch}
                  onChange={(e) => setDrawerUserProjSearch(e.currentTarget.value)}
                />
              </Group>
              <Table fz="xs" withTableBorder>
                <Table.Thead>
                  <Table.Tr>
                    <Table.Th>Project</Table.Th>
                    <Table.Th w={135}>Effective Role</Table.Th>
                    <Table.Th w={160}>Granted Via</Table.Th>
                  </Table.Tr>
                </Table.Thead>
                <Table.Tbody>
                  {(drawerUserDetail.projectRoles ?? [])
                    .filter((pr) => {
                      const q = drawerUserProjSearch.trim().toLowerCase();
                      return (
                        !q ||
                        pr.projectName.toLowerCase().includes(q) ||
                        pr.role.toLowerCase().includes(q) ||
                        pr.source.toLowerCase().includes(q)
                      );
                    })
                    .map((pr) => (
                      <Table.Tr key={`${pr.projectName}:${pr.role}`}>
                        <Table.Td ff="monospace" fw={600}>
                          {pr.projectName}
                        </Table.Td>
                        <Table.Td>
                          <Badge size="xs" variant="light" color={roleBadgeColor(pr.role)}>
                            {pr.role}
                          </Badge>
                        </Table.Td>
                        <Table.Td c="dimmed" ff="monospace">
                          {pr.source}
                        </Table.Td>
                      </Table.Tr>
                    ))}
                </Table.Tbody>
              </Table>
            </Stack>
          </Stack>
        ) : null}
      </Drawer>
    </>
  );
}
