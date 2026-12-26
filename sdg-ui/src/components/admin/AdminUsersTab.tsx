import { Badge, Button, Group, Loader, Paper, Select, Stack, Table, Text, TextInput, Tooltip } from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { ChevronRight, Search } from 'lucide-react';
import { useCallback, useEffect, useRef, useState } from 'react';
import { api } from '../../api';
import type { AdminUserRecord, AdminUserSummaryRow, PageResponse } from '../../types';
import { StudioConfirmModal } from '../ui';
import { PaginationBar } from './PaginationBar';
import { UserInspectorDrawer } from './UserInspectorDrawer';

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

  const [drawerUserId, setDrawerUserId] = useState<string | null>(null);
  const [drawerUserDetail, setDrawerUserDetail] = useState<AdminUserRecord | null>(null);
  const [drawerUserLoading, setDrawerUserLoading] = useState(false);
  const [drawerUserProjSearch, setDrawerUserProjSearch] = useState('');
  const [drawerUserAddTeam, setDrawerUserAddTeam] = useState<string | null>(null);
  const [drawerUserBusy, setDrawerUserBusy] = useState(false);
  const [confirmAdminNext, setConfirmAdminNext] = useState<boolean | null>(null);

  const reqSeqRef = useRef(0);
  const detailSeqRef = useRef(0);

  const loadUsersPage = useCallback(
    async (p: number) => {
      const seq = ++reqSeqRef.current;
      setLoadingUsers(true);
      try {
        const res = await api.listAdminUsersPage({ q: userQuery, filter: userFilter, page: p, size: 15 });
        if (seq !== reqSeqRef.current) return;
        setUserPage(res);
        if (res.page !== p) setUserPageIdx(res.page);
      } catch (e) {
        if (seq !== reqSeqRef.current) return;
        notifications.show({ title: 'Failed loading users', message: String(e), color: 'red' });
      } finally {
        if (seq === reqSeqRef.current) setLoadingUsers(false);
      }
    },
    [userQuery, userFilter]
  );

  useEffect(() => {
    if (!active || refreshKey < 0) return;
    void loadUsersPage(userPageIdx);
  }, [active, refreshKey, userPageIdx, loadUsersPage]);

  async function openUserDrawer(userId: string) {
    const seq = ++detailSeqRef.current;
    setDrawerUserId(userId);
    setDrawerUserDetail(null);
    setDrawerUserProjSearch('');
    setDrawerUserAddTeam(null);
    setDrawerUserLoading(true);
    try {
      const detail = await api.getAdminUserDetail(userId);
      if (seq !== detailSeqRef.current) return;
      setDrawerUserDetail(detail);
    } catch (e) {
      if (seq !== detailSeqRef.current) return;
      notifications.show({ title: 'Load user failed', message: String(e), color: 'red' });
    } finally {
      if (seq === detailSeqRef.current) setDrawerUserLoading(false);
    }
  }

  async function handleConfirmToggleAppAdmin() {
    if (!drawerUserDetail || confirmAdminNext === null) return;
    const nextVal = confirmAdminNext;
    setDrawerUserBusy(true);
    try {
      await api.setUserAppAdmin(drawerUserDetail.userId, nextVal);
      setConfirmAdminNext(null);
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
              leftSection={<Search size={13} aria-hidden="true" />}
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
              aria-label="Filter users by platform role"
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
          <Group justify="center" py="lg" mih={240}>
            <Loader size="sm" />
          </Group>
        ) : (
          <Paper
            withBorder
            radius="md"
            mih={240}
            style={{ overflow: 'hidden', opacity: loadingUsers ? 0.6 : 1, transition: 'opacity 120ms' }}
          >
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
                    <Table.Th scope="col" w={95}>
                      Teams
                    </Table.Th>
                    <Table.Th scope="col" w={130}>
                      Project Access
                    </Table.Th>
                    <Table.Th scope="col" w={115}>
                      Platform Role
                    </Table.Th>
                    <Table.Th scope="col" w={165}>
                      Last Login
                    </Table.Th>
                    <Table.Th scope="col" ta="right" w={100}>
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
                      const isDevPersona = u.issuer === 'dev-switcher';
                      return (
                        <Table.Tr
                          key={u.userId}
                          tabIndex={0}
                          style={{ cursor: 'pointer' }}
                          onClick={() => void openUserDrawer(u.userId)}
                          onKeyDown={(e) => {
                            if (e.key === 'Enter' || e.key === ' ') {
                              e.preventDefault();
                              void openUserDrawer(u.userId);
                            }
                          }}
                        >
                          <Table.Td>
                            <Group gap={6} wrap="nowrap" style={{ minWidth: 0 }}>
                              <Text size="xs" fw={600} truncate>
                                {u.displayName}
                              </Text>
                              <Tooltip label={u.issuer} withArrow>
                                <Badge
                                  size="xs"
                                  variant="outline"
                                  color={isDevPersona ? 'orange' : 'indigo'}
                                  style={{ flexShrink: 0 }}
                                  tt="none"
                                >
                                  {isDevPersona ? 'Dev Persona' : 'OIDC'}
                                </Badge>
                              </Tooltip>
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
                              rightSection={<ChevronRight size={12} aria-hidden="true" />}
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

      <UserInspectorDrawer
        opened={drawerUserId !== null}
        onClose={() => setDrawerUserId(null)}
        userDetail={drawerUserDetail}
        loading={drawerUserLoading}
        busy={drawerUserBusy}
        currentUserId={currentUserId}
        teamNameOptions={teamNameOptions}
        projSearch={drawerUserProjSearch}
        onProjSearchChange={setDrawerUserProjSearch}
        addTeam={drawerUserAddTeam}
        onAddTeamChange={setDrawerUserAddTeam}
        onRequestToggleAppAdmin={(nextVal) => setConfirmAdminNext(nextVal)}
        onAddToTeam={() => void handleAddDrawerUserToTeam()}
        onRemoveFromTeam={(tn) => void handleRemoveDrawerUserFromTeam(tn)}
      />

      <StudioConfirmModal
        opened={confirmAdminNext !== null}
        onClose={() => setConfirmAdminNext(null)}
        onConfirm={handleConfirmToggleAppAdmin}
        title={confirmAdminNext ? 'Promote to APP_ADMIN?' : 'Remove APP_ADMIN Privilege?'}
        description={
          <Text size="xs" c="dimmed">
            {confirmAdminNext ? (
              <>
                Grant full platform administration rights (all projects, teams, users, audit logs, and JDBC drivers) to{' '}
                <strong>{drawerUserDetail?.email}</strong>?
              </>
            ) : (
              <>
                Revoke platform-wide <strong>APP_ADMIN</strong> access from <strong>{drawerUserDetail?.email}</strong>?
                They will retain only explicit project/team grants.
              </>
            )}
          </Text>
        }
        confirmLabel={confirmAdminNext ? 'Promote to APP_ADMIN' : 'Remove APP_ADMIN'}
        confirmColor={confirmAdminNext ? 'indigo' : 'red'}
        loading={drawerUserBusy}
      />
    </>
  );
}
