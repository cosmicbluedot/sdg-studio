import {
  ActionIcon,
  Badge,
  Button,
  Code,
  Group,
  Loader,
  Paper,
  Stack,
  Table,
  Text,
  TextInput,
  Tooltip,
} from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { ChevronRight, Plus, Search, Trash2 } from 'lucide-react';
import { useCallback, useEffect, useRef, useState } from 'react';
import { api } from '../../api';
import type { PageResponse, TeamDetailPageResponse, TeamSummaryRecord } from '../../types';
import { StudioConfirmModal, StudioDrawer } from '../ui';
import { PaginationBar } from './PaginationBar';
import { TeamInspectorDrawer } from './TeamInspectorDrawer';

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

  const [drawerTeamName, setDrawerTeamName] = useState<string | null>(null);
  const [drawerTeamTab, setDrawerTeamTab] = useState<'members' | 'projects'>('members');
  const [drawerTeamQuery, setDrawerTeamQuery] = useState('');
  const [drawerTeamPageIdx, setDrawerTeamPageIdx] = useState(0);
  const [drawerTeamDetail, setDrawerTeamDetail] = useState<TeamDetailPageResponse | null>(null);
  const [drawerTeamLoading, setDrawerTeamLoading] = useState(false);
  const [drawerNewMemberEmail, setDrawerNewMemberEmail] = useState('');
  const [drawerTeamBusy, setDrawerTeamBusy] = useState(false);

  const [createTeamOpen, setCreateTeamOpen] = useState(false);
  const [newTeamName, setNewTeamName] = useState('');
  const [newTeamDesc, setNewTeamDesc] = useState('');
  const [creatingTeam, setCreatingTeam] = useState(false);

  const [deleteTarget, setDeleteTarget] = useState<string | null>(null);
  const [deleting, setDeleting] = useState(false);

  const reqSeqRef = useRef(0);
  const detailSeqRef = useRef(0);

  const loadTeamsPage = useCallback(
    async (p: number) => {
      const seq = ++reqSeqRef.current;
      setLoadingTeams(true);
      try {
        const res = await api.listAdminTeamsPage({ q: teamQuery, page: p, size: 10 });
        if (seq !== reqSeqRef.current) return;
        setTeamPage(res);
        if (res.page !== p) setTeamPageIdx(res.page);
      } catch (e) {
        if (seq !== reqSeqRef.current) return;
        notifications.show({ title: 'Failed loading teams', message: String(e), color: 'red' });
      } finally {
        if (seq === reqSeqRef.current) setLoadingTeams(false);
      }
    },
    [teamQuery]
  );

  useEffect(() => {
    if (!active || refreshKey < 0) return;
    void loadTeamsPage(teamPageIdx);
  }, [active, refreshKey, teamPageIdx, loadTeamsPage]);

  const loadTeamDrawer = useCallback(async (teamName: string, q: string, p: number) => {
    const seq = ++detailSeqRef.current;
    setDrawerTeamLoading(true);
    try {
      const res = await api.getAdminTeamMembersPage(teamName, { q, page: p, size: 15 });
      if (seq !== detailSeqRef.current) return;
      setDrawerTeamDetail(res);
      if (res.members.page !== p) setDrawerTeamPageIdx(res.members.page);
    } catch (e) {
      if (seq !== detailSeqRef.current) return;
      notifications.show({ title: 'Load team failed', message: String(e), color: 'red' });
    } finally {
      if (seq === detailSeqRef.current) setDrawerTeamLoading(false);
    }
  }, []);

  function openTeamDrawer(teamName: string) {
    setDrawerTeamDetail(null);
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

  async function handleConfirmDeleteTeam() {
    if (!deleteTarget) return;
    setDeleting(true);
    try {
      await api.deleteTeam(deleteTarget);
      if (drawerTeamName === deleteTarget) setDrawerTeamName(null);
      notifications.show({ title: 'Team deleted', message: deleteTarget, color: 'gray' });
      setDeleteTarget(null);
      await onSummaryChanged();
      await loadTeamsPage(teamPageIdx);
    } catch (e) {
      notifications.show({ title: 'Delete team failed', message: String(e), color: 'red' });
    } finally {
      setDeleting(false);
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
          <Button
            size="xs"
            color="indigo"
            leftSection={<Plus size={13} aria-hidden="true" />}
            onClick={() => setCreateTeamOpen(true)}
          >
            New Team
          </Button>
        </Group>

        {loadingTeams && !teamPage ? (
          <Group justify="center" py="lg" mih={240}>
            <Loader size="sm" />
          </Group>
        ) : (
          <Paper
            withBorder
            radius="md"
            mih={240}
            style={{ overflow: 'hidden', opacity: loadingTeams ? 0.6 : 1, transition: 'opacity 120ms' }}
          >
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
                    <Table.Th scope="col" w={120}>
                      Members
                    </Table.Th>
                    <Table.Th scope="col" w={135}>
                      Assigned Projects
                    </Table.Th>
                    <Table.Th scope="col" ta="right" w={130}>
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
                        tabIndex={0}
                        style={{ cursor: 'pointer' }}
                        onClick={() => openTeamDrawer(t.teamName)}
                        onKeyDown={(e) => {
                          if (e.key === 'Enter' || e.key === ' ') {
                            e.preventDefault();
                            openTeamDrawer(t.teamName);
                          }
                        }}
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
                              rightSection={<ChevronRight size={12} aria-hidden="true" />}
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
                                aria-label={`Delete team ${t.teamName}`}
                                onClick={() => setDeleteTarget(t.teamName)}
                              >
                                <Trash2 size={13} aria-hidden="true" />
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

      <TeamInspectorDrawer
        teamName={drawerTeamName}
        onClose={() => setDrawerTeamName(null)}
        tab={drawerTeamTab}
        onTabChange={setDrawerTeamTab}
        detail={drawerTeamDetail}
        loading={drawerTeamLoading}
        busy={drawerTeamBusy}
        userEmailOptions={userEmailOptions}
        newMemberEmail={drawerNewMemberEmail}
        onNewMemberEmailChange={setDrawerNewMemberEmail}
        onAddMember={() => void handleAddMemberToDrawerTeam()}
        onRemoveMember={(email) => void handleRemoveMemberFromDrawerTeam(email)}
        memberQuery={drawerTeamQuery}
        onMemberQueryChange={(val) => {
          setDrawerTeamQuery(val);
          setDrawerTeamPageIdx(0);
        }}
        onMemberPageChange={setDrawerTeamPageIdx}
        onInspectProject={onInspectProject}
      />

      <StudioDrawer
        opened={createTeamOpen}
        onClose={() => setCreateTeamOpen(false)}
        tier="narrow"
        title="Create Internal SDG Team"
        footer={
          <>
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
          </>
        }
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
        </Stack>
      </StudioDrawer>

      <StudioConfirmModal
        opened={deleteTarget !== null}
        onClose={() => setDeleteTarget(null)}
        onConfirm={handleConfirmDeleteTeam}
        title="Delete Team?"
        description={
          <Text size="xs" c="dimmed">
            Delete team <strong>{deleteTarget}</strong> and revoke its group grants across all projects?
          </Text>
        }
        confirmLabel="Delete Team"
        confirmColor="red"
        loading={deleting}
      />
    </>
  );
}
