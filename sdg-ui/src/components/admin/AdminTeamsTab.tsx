import { useCallback, useEffect, useState } from 'react';
import {
  ActionIcon,
  Autocomplete,
  Badge,
  Button,
  Code,
  Drawer,
  Group,
  Loader,
  Modal,
  Paper,
  Stack,
  Table,
  Tabs,
  Text,
  TextInput,
  Tooltip,
} from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { ChevronRight, Plus, Search, Trash2, UserPlus } from 'lucide-react';
import { api } from '../../api';
import type { PageResponse, TeamDetailPageResponse, TeamSummaryRecord } from '../../types';
import { roleBadgeColor } from '../../utils/projectHelpers';
import { PaginationBar } from './PaginationBar';

export interface AdminTeamsTabProps {
  active: boolean;
  refreshKey: number;
  userEmailOptions: string[];
  onSummaryChanged: () => Promise<void>;
  onInspectProject: (projectName: string) => void;
}

export function AdminTeamsTab({
  active,
  refreshKey,
  userEmailOptions,
  onSummaryChanged,
  onInspectProject,
}: AdminTeamsTabProps) {
  const [teamQuery, setTeamQuery] = useState('');
  const [teamPageIdx, setTeamPageIdx] = useState(0);
  const [teamPage, setTeamPage] = useState<PageResponse<TeamSummaryRecord> | null>(null);
  const [loadingTeams, setLoadingTeams] = useState(false);

  // Team Inspector Drawer (with server-paginated members!)
  const [drawerTeamName, setDrawerTeamName] = useState<string | null>(null);
  const [drawerTeamTab, setDrawerTeamTab] = useState<'members' | 'projects'>('members');
  const [drawerTeamQuery, setDrawerTeamQuery] = useState('');
  const [drawerTeamPageIdx, setDrawerTeamPageIdx] = useState(0);
  const [drawerTeamDetail, setDrawerTeamDetail] = useState<TeamDetailPageResponse | null>(null);
  const [drawerTeamLoading, setDrawerTeamLoading] = useState(false);
  const [drawerNewMemberEmail, setDrawerNewMemberEmail] = useState('');
  const [drawerTeamBusy, setDrawerTeamBusy] = useState(false);

  // Create Team Modal
  const [createTeamOpen, setCreateTeamOpen] = useState(false);
  const [newTeamName, setNewTeamName] = useState('');
  const [newTeamDesc, setNewTeamDesc] = useState('');
  const [creatingTeam, setCreatingTeam] = useState(false);

  const loadTeamsPage = useCallback(
    async (p: number) => {
      setLoadingTeams(true);
      try {
        const res = await api.listAdminTeamsPage({ q: teamQuery, page: p, size: 10 });
        setTeamPage(res);
      } catch (e) {
        notifications.show({ title: 'Failed loading teams', message: String(e), color: 'red' });
      } finally {
        setLoadingTeams(false);
      }
    },
    [teamQuery]
  );

  useEffect(() => {
    if (!active || refreshKey < 0) return;
    void loadTeamsPage(teamPageIdx);
  }, [active, refreshKey, teamPageIdx, loadTeamsPage]);

  const loadTeamDrawer = useCallback(async (teamName: string, q: string, p: number) => {
    setDrawerTeamLoading(true);
    try {
      const res = await api.getAdminTeamMembersPage(teamName, { q, page: p, size: 15 });
      setDrawerTeamDetail(res);
    } catch (e) {
      notifications.show({ title: 'Load team failed', message: String(e), color: 'red' });
    } finally {
      setDrawerTeamLoading(false);
    }
  }, []);

  function openTeamDrawer(teamName: string) {
    setDrawerTeamName(teamName);
    setDrawerTeamTab('members');
    setDrawerTeamQuery('');
    setDrawerTeamPageIdx(0);
    setDrawerNewMemberEmail('');
  }

  useEffect(() => {
    if (drawerTeamName) {
      void loadTeamDrawer(drawerTeamName, drawerTeamQuery, drawerTeamPageIdx);
    }
  }, [drawerTeamName, drawerTeamQuery, drawerTeamPageIdx, loadTeamDrawer]);

  async function handleAddMemberToDrawerTeam() {
    if (!drawerTeamName || !drawerNewMemberEmail.trim()) return;
    setDrawerTeamBusy(true);
    try {
      await api.addTeamMember(drawerTeamName, drawerNewMemberEmail.trim());
      setDrawerNewMemberEmail('');
      notifications.show({ title: 'Member added', message: `Added to ${drawerTeamName}`, color: 'teal' });
      await loadTeamDrawer(drawerTeamName, drawerTeamQuery, drawerTeamPageIdx);
      await loadTeamsPage(teamPageIdx);
    } catch (e) {
      notifications.show({ title: 'Add failed', message: String(e), color: 'red' });
    } finally {
      setDrawerTeamBusy(false);
    }
  }

  async function handleRemoveMemberFromDrawerTeam(email: string) {
    if (!drawerTeamName) return;
    setDrawerTeamBusy(true);
    try {
      await api.removeTeamMember(drawerTeamName, email);
      notifications.show({
        title: 'Member removed',
        message: `${email} removed from ${drawerTeamName}`,
        color: 'gray',
      });
      await loadTeamDrawer(drawerTeamName, drawerTeamQuery, drawerTeamPageIdx);
      await loadTeamsPage(teamPageIdx);
    } catch (e) {
      notifications.show({ title: 'Remove failed', message: String(e), color: 'red' });
    } finally {
      setDrawerTeamBusy(false);
    }
  }

  async function handleCreateTeam() {
    if (!newTeamName.trim()) return;
    setCreatingTeam(true);
    try {
      const created = await api.createTeam({ teamName: newTeamName.trim(), description: newTeamDesc.trim() });
      setCreateTeamOpen(false);
      setNewTeamName('');
      setNewTeamDesc('');
      notifications.show({ title: 'Team created', message: created.teamName, color: 'teal' });
      await onSummaryChanged();
      await loadTeamsPage(0);
      openTeamDrawer(created.teamName);
    } catch (e) {
      notifications.show({ title: 'Create team failed', message: String(e), color: 'red' });
    } finally {
      setCreatingTeam(false);
    }
  }

  async function handleDeleteTeam(teamName: string) {
    if (!window.confirm(`Delete team "${teamName}" and revoke its group grants across all projects?`)) return;
    try {
      await api.deleteTeam(teamName);
      if (drawerTeamName === teamName) setDrawerTeamName(null);
      notifications.show({ title: 'Team deleted', message: teamName, color: 'gray' });
      await onSummaryChanged();
      await loadTeamsPage(teamPageIdx);
    } catch (e) {
      notifications.show({ title: 'Delete team failed', message: String(e), color: 'red' });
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
              placeholder="Search teams by name or description..."
              value={teamQuery}
              onChange={(e) => {
                setTeamQuery(e.currentTarget.value);
                setTeamPageIdx(0);
              }}
            />
            <Text size="xs" c="dimmed">
              Stored in <Code fz="11px">sdg_teams</Code> — works with zero Entra ID group claims
            </Text>
          </Group>
          <Button size="xs" color="indigo" leftSection={<Plus size={13} />} onClick={() => setCreateTeamOpen(true)}>
            New Team
          </Button>
        </Group>

        {loadingTeams && !teamPage ? (
          <Group justify="center" py="lg">
            <Loader size="sm" />
          </Group>
        ) : (
          <Paper withBorder radius="md" style={{ overflow: 'hidden' }}>
            <section
              // biome-ignore lint/a11y/noNoninteractiveTabindex: Keyboard-scrollable overflow data region (WCAG 2.1.1)
              tabIndex={0}
              aria-label="Teams directory"
              className="sdg-table-region"
            >
              <Table fz="xs" highlightOnHover className="sdg-fixed-table">
                <Table.Thead>
                  <Table.Tr>
                    <Table.Th scope="col" w={210}>
                      Team Name
                    </Table.Th>
                    <Table.Th scope="col">Description</Table.Th>
                    <Table.Th scope="col" w={130}>
                      Members
                    </Table.Th>
                    <Table.Th scope="col" w={140}>
                      Assigned Projects
                    </Table.Th>
                    <Table.Th scope="col" ta="right" w={140}>
                      Actions
                    </Table.Th>
                  </Table.Tr>
                </Table.Thead>
                <Table.Tbody>
                  {(teamPage?.items ?? []).length === 0 ? (
                    <Table.Tr>
                      <Table.Td colSpan={5} ta="center" c="dimmed" py="md">
                        No teams found.
                      </Table.Td>
                    </Table.Tr>
                  ) : (
                    (teamPage?.items ?? []).map((t) => (
                      <Table.Tr
                        key={t.teamName}
                        style={{ cursor: 'pointer' }}
                        onClick={() => openTeamDrawer(t.teamName)}
                      >
                        <Table.Td fw={700} ff="monospace">
                          <Tooltip label={t.teamName} openDelay={250}>
                            <span className="sdg-cell-ellipsis">{t.teamName}</span>
                          </Tooltip>
                        </Table.Td>
                        <Table.Td c="dimmed">
                          <Tooltip
                            label={t.description || '—'}
                            multiline
                            maw={380}
                            openDelay={250}
                            disabled={!t.description}
                          >
                            <span className="sdg-cell-ellipsis">{t.description || '—'}</span>
                          </Tooltip>
                        </Table.Td>
                        <Table.Td>
                          <Badge size="xs" variant="light" color="indigo" tt="none">
                            {t.memberCount.toLocaleString()} {t.memberCount === 1 ? 'member' : 'members'}
                          </Badge>
                        </Table.Td>
                        <Table.Td>
                          <Badge size="xs" variant="outline" color="gray" tt="none">
                            {t.projectCount.toLocaleString()} {t.projectCount === 1 ? 'project' : 'projects'}
                          </Badge>
                        </Table.Td>
                        <Table.Td ta="right" onClick={(e) => e.stopPropagation()}>
                          <Group gap={6} justify="flex-end" wrap="nowrap">
                            <Button
                              size="compact-xs"
                              variant="light"
                              rightSection={<ChevronRight size={12} />}
                              onClick={() => openTeamDrawer(t.teamName)}
                            >
                              Manage
                            </Button>
                            <Tooltip label="Delete team">
                              <ActionIcon
                                className="sdg-danger-hover"
                                size="sm"
                                variant="subtle"
                                color="gray"
                                onClick={() => void handleDeleteTeam(t.teamName)}
                              >
                                <Trash2 size={13} />
                              </ActionIcon>
                            </Tooltip>
                          </Group>
                        </Table.Td>
                      </Table.Tr>
                    ))
                  )}
                </Table.Tbody>
              </Table>
            </section>
            {teamPage && (
              <PaginationBar
                anchored
                page={teamPage.page}
                totalPages={teamPage.totalPages}
                totalElements={teamPage.totalElements}
                size={teamPage.size}
                onChange={setTeamPageIdx}
              />
            )}
          </Paper>
        )}
      </Stack>

      {/* Right Slide-Over Drawer: Internal DB Team Inspector */}
      <Drawer
        opened={drawerTeamName !== null}
        onClose={() => setDrawerTeamName(null)}
        position="right"
        size="lg"
        title={
          <div>
            <Text size="10px" fw={700} tt="uppercase" c="dimmed">
              Internal DB Team Inspector
            </Text>
            <Text size="sm" fw={700} ff="monospace">
              {drawerTeamName}
            </Text>
          </div>
        }
      >
        {drawerTeamLoading && !drawerTeamDetail ? (
          <Group justify="center" py="lg">
            <Loader size="sm" />
          </Group>
        ) : drawerTeamDetail ? (
          <Stack gap="md">
            {drawerTeamDetail.description && (
              <Text size="xs" c="dimmed">
                {drawerTeamDetail.description}
              </Text>
            )}

            <Tabs value={drawerTeamTab} onChange={(v) => setDrawerTeamTab((v as 'members' | 'projects') ?? 'members')}>
              <Tabs.List mb="sm">
                <Tabs.Tab value="members">Members ({drawerTeamDetail.members.totalElements.toLocaleString()})</Tabs.Tab>
                <Tabs.Tab value="projects">Assigned Projects ({drawerTeamDetail.assignedProjects.length})</Tabs.Tab>
              </Tabs.List>

              <Tabs.Panel value="members">
                <Stack gap="sm">
                  <Group gap="xs" wrap="nowrap">
                    <Autocomplete
                      size="xs"
                      style={{ flex: 1 }}
                      placeholder="Add corporate/SSO email (e.g. alice@company.com)"
                      data={userEmailOptions}
                      value={drawerNewMemberEmail}
                      onChange={setDrawerNewMemberEmail}
                    />
                    <Button
                      size="xs"
                      color="indigo"
                      leftSection={<UserPlus size={13} />}
                      loading={drawerTeamBusy}
                      disabled={!drawerNewMemberEmail.trim()}
                      onClick={() => void handleAddMemberToDrawerTeam()}
                    >
                      Add
                    </Button>
                  </Group>

                  <TextInput
                    size="xs"
                    leftSection={<Search size={13} />}
                    placeholder="Filter team members..."
                    value={drawerTeamQuery}
                    onChange={(e) => {
                      setDrawerTeamQuery(e.currentTarget.value);
                      setDrawerTeamPageIdx(0);
                    }}
                  />

                  <Table fz="xs" withTableBorder>
                    <Table.Tbody>
                      {drawerTeamDetail.members.items.length === 0 ? (
                        <Table.Tr>
                          <Table.Td ta="center" c="dimmed" py="md">
                            No members match this filter.
                          </Table.Td>
                        </Table.Tr>
                      ) : (
                        drawerTeamDetail.members.items.map((email) => (
                          <Table.Tr key={email}>
                            <Table.Td ff="monospace">{email}</Table.Td>
                            <Table.Td ta="right" w={80}>
                              <Button
                                size="compact-xs"
                                variant="subtle"
                                color="red"
                                loading={drawerTeamBusy}
                                onClick={() => void handleRemoveMemberFromDrawerTeam(email)}
                              >
                                Remove
                              </Button>
                            </Table.Td>
                          </Table.Tr>
                        ))
                      )}
                    </Table.Tbody>
                  </Table>

                  <PaginationBar
                    page={drawerTeamDetail.members.page}
                    totalPages={drawerTeamDetail.members.totalPages}
                    totalElements={drawerTeamDetail.members.totalElements}
                    size={drawerTeamDetail.members.size}
                    onChange={setDrawerTeamPageIdx}
                  />
                </Stack>
              </Tabs.Panel>

              <Tabs.Panel value="projects">
                <Table fz="xs" highlightOnHover withTableBorder>
                  <Table.Thead>
                    <Table.Tr>
                      <Table.Th>Project</Table.Th>
                      <Table.Th w={150}>Granted Role</Table.Th>
                    </Table.Tr>
                  </Table.Thead>
                  <Table.Tbody>
                    {drawerTeamDetail.assignedProjects.length === 0 ? (
                      <Table.Tr>
                        <Table.Td colSpan={2} ta="center" c="dimmed" py="md">
                          Not bound to any project yet. Assign it from the Projects tab.
                        </Table.Td>
                      </Table.Tr>
                    ) : (
                      drawerTeamDetail.assignedProjects.map((ap) => (
                        <Table.Tr
                          key={ap.projectName}
                          style={{ cursor: 'pointer' }}
                          onClick={() => {
                            setDrawerTeamName(null);
                            onInspectProject(ap.projectName);
                          }}
                        >
                          <Table.Td ff="monospace" fw={600}>
                            {ap.projectName}
                          </Table.Td>
                          <Table.Td>
                            <Badge size="xs" variant="light" color={roleBadgeColor(ap.role)}>
                              {ap.role}
                            </Badge>
                          </Table.Td>
                        </Table.Tr>
                      ))
                    )}
                  </Table.Tbody>
                </Table>
              </Tabs.Panel>
            </Tabs>
          </Stack>
        ) : null}
      </Drawer>

      {/* Create Team Modal */}
      <Modal
        opened={createTeamOpen}
        onClose={() => setCreateTeamOpen(false)}
        title="Create Internal SDG Team"
        size="md"
      >
        <Stack gap="sm">
          <Text size="xs" c="dimmed">
            Stored in <Code fz="11px">sdg_teams</Code>. Add any SSO/corporate user email — works even when Entra ID
            emits zero group/role claims.
          </Text>
          <TextInput
            size="xs"
            label="Team Name"
            placeholder="e.g. payments-devs"
            value={newTeamName}
            onChange={(e) => setNewTeamName(e.currentTarget.value)}
          />
          <TextInput
            size="xs"
            label="Description"
            placeholder="What this team owns or tests"
            value={newTeamDesc}
            onChange={(e) => setNewTeamDesc(e.currentTarget.value)}
          />
          <Group justify="flex-end" gap="xs" mt="xs">
            <Button size="xs" variant="default" onClick={() => setCreateTeamOpen(false)}>
              Cancel
            </Button>
            <Button
              size="xs"
              color="indigo"
              loading={creatingTeam}
              disabled={!newTeamName.trim()}
              onClick={() => void handleCreateTeam()}
            >
              Create Team
            </Button>
          </Group>
        </Stack>
      </Modal>
    </>
  );
}
