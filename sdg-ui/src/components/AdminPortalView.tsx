import { useEffect, useState } from 'react';
import {
  ActionIcon,
  Alert,
  Autocomplete,
  Badge,
  Button,
  Card,
  Code,
  CopyButton,
  Divider,
  Drawer,
  Group,
  Loader,
  Menu,
  Modal,
  NumberInput,
  Pagination,
  Paper,
  SegmentedControl,
  Select,
  Stack,
  Switch,
  Table,
  Tabs,
  Text,
  TextInput,
  Title,
  Tooltip,
} from '@mantine/core';
import { notifications } from '@mantine/notifications';
import {
  ArrowLeft,
  Check,
  ChevronRight,
  Copy,
  Database,
  Download,
  Edit3,
  FolderKanban,
  HelpCircle,
  KeyRound,
  Plus,
  RefreshCw,
  Search,
  ShieldCheck,
  Trash2,
  UserPlus,
  Users,
  X,
} from 'lucide-react';
import { api } from '../api';
import type {
  AdminProjectSummaryRow,
  AdminSummaryResponse,
  AdminUserRecord,
  AdminUserSummaryRow,
  ApiTokenRecord,
  AuditEvent,
  CreatedApiToken,
  MembershipRecord,
  PageResponse,
  ProjectRole,
  TeamDetailPageResponse,
  TeamSummaryRecord,
} from '../types';
import { roleBadgeColor } from '../utils/projectHelpers';

interface AdminPortalViewProps {
  currentUserId: string | null;
  onBackToWorkspace: () => void;
  onOpenProject: (projectName: string) => Promise<void>;
  onWorkspacesChanged: (selectName?: string) => Promise<void>;
}

const KNOWN_GROUPS = ['sdg-project-leads', 'sdg-editors', 'sdg-qa-runners', 'sdg-auditors'];

function formatAuditSummary(ev: AuditEvent): string {
  const m = ev.metadata ?? {};
  const entries = Object.entries(m);
  if (entries.length === 0) return '—';
  return entries
    .slice(0, 3)
    .map(([k, v]) => `${k}: ${typeof v === 'string' ? v : JSON.stringify(v)}`)
    .join(' · ');
}

function PaginationBar({
  page,
  totalPages,
  totalElements,
  size,
  onChange,
}: {
  page: number;
  totalPages: number;
  totalElements: number;
  size: number;
  onChange: (nextZeroBased: number) => void;
}) {
  const start = totalElements === 0 ? 0 : page * size + 1;
  const end = Math.min(totalElements, (page + 1) * size);
  return (
    <Group justify="space-between" align="center" wrap="wrap" gap="xs" mt="xs">
      <Text size="xs" c="dimmed">
        Showing <strong>{start.toLocaleString()}–{end.toLocaleString()}</strong> of{' '}
        <strong>{totalElements.toLocaleString()}</strong>
      </Text>
      {totalPages > 1 && (
        <Pagination
          size="xs"
          value={page + 1}
          total={totalPages}
          onChange={(p) => onChange(p - 1)}
        />
      )}
    </Group>
  );
}

export function AdminPortalView({
  currentUserId,
  onBackToWorkspace,
  onOpenProject,
  onWorkspacesChanged,
}: AdminPortalViewProps) {
  const [summary, setSummary] = useState<AdminSummaryResponse | null>(null);
  const [loadingSummary, setLoadingSummary] = useState(true);
  const [tab, setTab] = useState<string>('projects');

  // Server-paginated tab states
  const [projQuery, setProjQuery] = useState('');
  const [projDialect, setProjDialect] = useState('ALL');
  const [projPageIdx, setProjPageIdx] = useState(0);
  const [projPage, setProjPage] = useState<PageResponse<AdminProjectSummaryRow> | null>(null);
  const [loadingProjects, setLoadingProjects] = useState(false);

  const [teamQuery, setTeamQuery] = useState('');
  const [teamPageIdx, setTeamPageIdx] = useState(0);
  const [teamPage, setTeamPage] = useState<PageResponse<TeamSummaryRecord> | null>(null);
  const [loadingTeams, setLoadingTeams] = useState(false);

  const [userQuery, setUserQuery] = useState('');
  const [userFilter, setUserFilter] = useState('ALL');
  const [userPageIdx, setUserPageIdx] = useState(0);
  const [userPage, setUserPage] = useState<PageResponse<AdminUserSummaryRow> | null>(null);
  const [loadingUsers, setLoadingUsers] = useState(false);

  const [auditQuery, setAuditQuery] = useState('');
  const [auditCat, setAuditCat] = useState('ALL');
  const [auditPageIdx, setAuditPageIdx] = useState(0);
  const [auditPage, setAuditPage] = useState<PageResponse<AuditEvent> | null>(null);
  const [loadingAudit, setLoadingAudit] = useState(false);

  const [tokens, setTokens] = useState<ApiTokenRecord[]>([]);
  const [loadingTokens, setLoadingTokens] = useState(false);

  // Autocomplete suggestion pools (lightweight)
  const [userEmailOptions, setUserEmailOptions] = useState<string[]>([]);
  const [teamNameOptions, setTeamNameOptions] = useState<string[]>(KNOWN_GROUPS);

  // ---- Slide-Over Drawers ----
  // 1) Project Access Drawer
  const [drawerProject, setDrawerProject] = useState<string | null>(null);
  const [drawerProjectMembers, setDrawerProjectMembers] = useState<MembershipRecord[]>([]);
  const [drawerProjectLoading, setDrawerProjectLoading] = useState(false);
  const [drawerProjectSearch, setDrawerProjectSearch] = useState('');
  const [grantType, setGrantType] = useState<'USER' | 'GROUP'>('GROUP');
  const [grantPrincipal, setGrantPrincipal] = useState('');
  const [grantRole, setGrantRole] = useState<ProjectRole>('EDITOR');
  const [grantSaving, setGrantSaving] = useState(false);

  // 2) Team Inspector Drawer (with server-paginated members!)
  const [drawerTeamName, setDrawerTeamName] = useState<string | null>(null);
  const [drawerTeamTab, setDrawerTeamTab] = useState<'members' | 'projects'>('members');
  const [drawerTeamQuery, setDrawerTeamQuery] = useState('');
  const [drawerTeamPageIdx, setDrawerTeamPageIdx] = useState(0);
  const [drawerTeamDetail, setDrawerTeamDetail] = useState<TeamDetailPageResponse | null>(null);
  const [drawerTeamLoading, setDrawerTeamLoading] = useState(false);
  const [drawerNewMemberEmail, setDrawerNewMemberEmail] = useState('');
  const [drawerTeamBusy, setDrawerTeamBusy] = useState(false);

  // 3) User Inspector Drawer (loaded on demand via GET /api/admin/users/{id})
  const [drawerUserId, setDrawerUserId] = useState<string | null>(null);
  const [drawerUserDetail, setDrawerUserDetail] = useState<AdminUserRecord | null>(null);
  const [drawerUserLoading, setDrawerUserLoading] = useState(false);
  const [drawerUserProjSearch, setDrawerUserProjSearch] = useState('');
  const [drawerUserAddTeam, setDrawerUserAddTeam] = useState<string | null>(null);
  const [drawerUserBusy, setDrawerUserBusy] = useState(false);

  // 4) Role Guide Drawer
  const [roleGuideOpen, setRoleGuideOpen] = useState(false);

  // Create Team Modal & Rename Project Modal
  const [createTeamOpen, setCreateTeamOpen] = useState(false);
  const [newTeamName, setNewTeamName] = useState('');
  const [newTeamDesc, setNewTeamDesc] = useState('');
  const [creatingTeam, setCreatingTeam] = useState(false);

  const [renameTarget, setRenameTarget] = useState<string | null>(null);
  const [renameNewName, setRenameNewName] = useState('');
  const [renaming, setRenaming] = useState(false);

  // Token Builder
  const [tokenName, setTokenName] = useState('');
  const [tokenScope, setTokenScope] = useState('');
  const [tokenRole, setTokenRole] = useState<ProjectRole>('RUNNER');
  const [tokenDays, setTokenDays] = useState<number>(90);
  const [creatingToken, setCreatingToken] = useState(false);
  const [justCreatedToken, setJustCreatedToken] = useState<CreatedApiToken | null>(null);

  async function loadSummary() {
    setLoadingSummary(true);
    try {
      const s = await api.getAdminSummary();
      setSummary(s);
      // Preload autocomplete pools silently
      const [uList, tList] = await Promise.all([
        api.listUsers().catch(() => []),
        api.listTeams().catch(() => []),
      ]);
      setUserEmailOptions(Array.from(new Set(uList.map((u) => u.email))));
      setTeamNameOptions(Array.from(new Set([...tList.map((t) => t.teamName), ...KNOWN_GROUPS])));
    } catch (e) {
      notifications.show({ title: 'Admin Portal error', message: String(e), color: 'red' });
    } finally {
      setLoadingSummary(false);
    }
  }

  async function loadProjectsPage(p = projPageIdx) {
    setLoadingProjects(true);
    try {
      const res = await api.listAdminProjectsPage({ q: projQuery, dialect: projDialect, page: p, size: 10 });
      setProjPage(res);
      if (summary && !summary.isAppAdmin && !tokenScope && res.items.length > 0) {
        setTokenScope(res.items[0].name);
      }
    } catch (e) {
      notifications.show({ title: 'Failed loading projects', message: String(e), color: 'red' });
    } finally {
      setLoadingProjects(false);
    }
  }

  async function loadTeamsPage(p = teamPageIdx) {
    if (!summary?.isAppAdmin) return;
    setLoadingTeams(true);
    try {
      const res = await api.listAdminTeamsPage({ q: teamQuery, page: p, size: 10 });
      setTeamPage(res);
    } catch (e) {
      notifications.show({ title: 'Failed loading teams', message: String(e), color: 'red' });
    } finally {
      setLoadingTeams(false);
    }
  }

  async function loadUsersPage(p = userPageIdx) {
    if (!summary?.isAppAdmin) return;
    setLoadingUsers(true);
    try {
      const res = await api.listAdminUsersPage({ q: userQuery, filter: userFilter, page: p, size: 15 });
      setUserPage(res);
    } catch (e) {
      notifications.show({ title: 'Failed loading users', message: String(e), color: 'red' });
    } finally {
      setLoadingUsers(false);
    }
  }

  async function loadAuditPage(p = auditPageIdx) {
    setLoadingAudit(true);
    try {
      const res = await api.listAdminAuditPage({ q: auditQuery, category: auditCat, page: p, size: 15 });
      setAuditPage(res);
    } catch (e) {
      notifications.show({ title: 'Failed loading audit log', message: String(e), color: 'red' });
    } finally {
      setLoadingAudit(false);
    }
  }

  async function loadTokens() {
    setLoadingTokens(true);
    try {
      setTokens(await api.listAdminTokens());
    } catch (e) {
      notifications.show({ title: 'Failed loading tokens', message: String(e), color: 'red' });
    } finally {
      setLoadingTokens(false);
    }
  }

  async function refreshCurrentTabAndSummary() {
    await loadSummary();
    if (tab === 'projects') await loadProjectsPage(projPageIdx);
    if (tab === 'teams') await loadTeamsPage(teamPageIdx);
    if (tab === 'users') await loadUsersPage(userPageIdx);
    if (tab === 'audit') await loadAuditPage(auditPageIdx);
    if (tab === 'tokens') await loadTokens();
  }

  useEffect(() => {
    void loadSummary();
  }, []);

  useEffect(() => {
    if (!summary) return;
    if (tab === 'projects') void loadProjectsPage(projPageIdx);
  }, [summary, tab, projQuery, projDialect, projPageIdx]);

  useEffect(() => {
    if (!summary?.isAppAdmin) return;
    if (tab === 'teams') void loadTeamsPage(teamPageIdx);
  }, [summary, tab, teamQuery, teamPageIdx]);

  useEffect(() => {
    if (!summary?.isAppAdmin) return;
    if (tab === 'users') void loadUsersPage(userPageIdx);
  }, [summary, tab, userQuery, userFilter, userPageIdx]);

  useEffect(() => {
    if (!summary) return;
    if (tab === 'audit') void loadAuditPage(auditPageIdx);
  }, [summary, tab, auditQuery, auditCat, auditPageIdx]);

  useEffect(() => {
    if (!summary) return;
    if (tab === 'tokens') void loadTokens();
  }, [summary, tab]);

  // ---- Project Access Drawer loaders & handlers ----
  async function openProjectDrawer(projectName: string) {
    setDrawerProject(projectName);
    setDrawerProjectSearch('');
    setGrantPrincipal('');
    setDrawerProjectLoading(true);
    try {
      const res = await api.listMemberships(projectName);
      setDrawerProjectMembers(res.memberships);
    } catch (e) {
      notifications.show({ title: 'Load failed', message: String(e), color: 'red' });
    } finally {
      setDrawerProjectLoading(false);
    }
  }

  async function handleGrantProjectMember() {
    if (!drawerProject || !grantPrincipal.trim()) return;
    setGrantSaving(true);
    try {
      await api.grantMembership(drawerProject, {
        principalType: grantType,
        principalId: grantPrincipal.trim(),
        role: grantRole,
      });
      setGrantPrincipal('');
      notifications.show({
        title: 'Access granted',
        message: `${grantPrincipal.trim()} → ${grantRole} on ${drawerProject}`,
        color: 'teal',
      });
      await openProjectDrawer(drawerProject);
      await loadProjectsPage(projPageIdx);
    } catch (e) {
      notifications.show({ title: 'Grant failed', message: String(e), color: 'red' });
    } finally {
      setGrantSaving(false);
    }
  }

  async function handleChangeProjectRole(m: MembershipRecord, nextRole: ProjectRole) {
    if (!drawerProject || nextRole === m.role) return;
    try {
      await api.grantMembership(drawerProject, {
        principalType: m.principalType,
        principalId: m.principalId,
        role: nextRole,
      });
      notifications.show({ title: 'Role updated', message: `${m.principalId} is now ${nextRole}`, color: 'teal' });
      await openProjectDrawer(drawerProject);
      await loadProjectsPage(projPageIdx);
    } catch (e) {
      notifications.show({ title: 'Update failed', message: String(e), color: 'red' });
    }
  }

  async function handleRevokeProjectMember(membershipId: string) {
    if (!drawerProject) return;
    try {
      await api.revokeMembership(drawerProject, membershipId);
      notifications.show({ title: 'Access removed', message: 'Membership revoked.', color: 'gray' });
      await openProjectDrawer(drawerProject);
      await loadProjectsPage(projPageIdx);
    } catch (e) {
      notifications.show({ title: 'Revoke failed', message: String(e), color: 'red' });
    }
  }

  // ---- Team Inspector Drawer loaders & handlers ----
  async function loadTeamDrawer(teamName: string, q = drawerTeamQuery, p = drawerTeamPageIdx) {
    setDrawerTeamLoading(true);
    try {
      const res = await api.getAdminTeamMembersPage(teamName, { q, page: p, size: 15 });
      setDrawerTeamDetail(res);
    } catch (e) {
      notifications.show({ title: 'Load team failed', message: String(e), color: 'red' });
    } finally {
      setDrawerTeamLoading(false);
    }
  }

  function openTeamDrawer(teamName: string) {
    setDrawerTeamName(teamName);
    setDrawerTeamTab('members');
    setDrawerTeamQuery('');
    setDrawerTeamPageIdx(0);
    setDrawerNewMemberEmail('');
    void loadTeamDrawer(teamName, '', 0);
  }

  useEffect(() => {
    if (drawerTeamName) {
      void loadTeamDrawer(drawerTeamName, drawerTeamQuery, drawerTeamPageIdx);
    }
  }, [drawerTeamQuery, drawerTeamPageIdx]);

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
      notifications.show({ title: 'Member removed', message: `${email} removed from ${drawerTeamName}`, color: 'gray' });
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
      await loadSummary();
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
      await loadSummary();
      await loadTeamsPage(teamPageIdx);
    } catch (e) {
      notifications.show({ title: 'Delete team failed', message: String(e), color: 'red' });
    }
  }

  // ---- User Inspector Drawer loaders & handlers ----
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

  // ---- Rename / Delete Project & API Tokens ----
  async function handleRenameSubmit() {
    if (!renameTarget || !renameNewName.trim()) return;
    setRenaming(true);
    try {
      const renamed = await api.renameWorkspace(renameTarget, renameNewName.trim());
      notifications.show({ title: 'Project renamed', message: `"${renameTarget}" → "${renamed.name}"`, color: 'teal' });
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
      if (drawerProject === name) setDrawerProject(null);
      notifications.show({ title: 'Project deleted', message: name, color: 'gray' });
      await loadSummary();
      await loadProjectsPage(projPageIdx);
      await onWorkspacesChanged();
    } catch (e) {
      notifications.show({ title: 'Delete failed', message: String(e), color: 'red' });
    }
  }

  async function handleCreateToken() {
    if (!tokenName.trim()) return;
    setCreatingToken(true);
    try {
      const created = await api.createApiToken({
        tokenName: tokenName.trim(),
        projectScope: tokenScope.trim() || null,
        role: tokenRole,
        expiresInDays: tokenDays,
      });
      setJustCreatedToken(created);
      setTokenName('');
      await loadSummary();
      await loadTokens();
    } catch (e) {
      notifications.show({ title: 'Token creation failed', message: String(e), color: 'red' });
    } finally {
      setCreatingToken(false);
    }
  }

  async function handleRevokeToken(tokenId: string) {
    try {
      await api.revokeApiToken(tokenId);
      notifications.show({ title: 'Token revoked', message: 'API token invalidated.', color: 'gray' });
      await loadSummary();
      await loadTokens();
    } catch (e) {
      notifications.show({ title: 'Revoke failed', message: String(e), color: 'red' });
    }
  }

  const filteredDrawerProjectMembers = drawerProjectMembers.filter((m) => {
    const q = drawerProjectSearch.trim().toLowerCase();
    return !q || m.principalId.toLowerCase().includes(q) || m.role.toLowerCase().includes(q);
  });

  return (
    <Stack gap="md">
      {/* Header Banner + Compact KPI Strip */}
      <Card withBorder shadow="xs" padding="md">
        <Group justify="space-between" align="flex-start" wrap="wrap" gap="md">
          <div style={{ minWidth: 0, flex: 1 }}>
            <Group gap="xs" wrap="wrap">
              <Title order={4}>
                {summary?.isAppAdmin ? 'Platform Admin Portal' : 'Project Admin Portal'}
              </Title>
              {summary && (
                <Badge size="xs" variant="light" color={summary.isAppAdmin ? 'gray' : 'indigo'}>
                  {summary.isAppAdmin
                    ? 'APP_ADMIN · Full Platform'
                    : `PROJECT_ADMIN · ${summary.projectCount} administered (${summary.accessibleProjectCount} accessible in top menu)`}
                </Badge>
              )}
              {summary?.storageEngine && (
                <Badge size="xs" variant="light" color="teal" leftSection={<Database size={10} />}>
                  {summary.storageEngine}
                  {summary.storageMode === 'database' && summary.migrationMode !== 'auto'
                    ? ` · ${summary.migrationMode} (DBA)`
                    : ''}
                </Badge>
              )}
            </Group>
            <Text size="xs" c="dimmed" mt={4}>
              {summary?.isAppAdmin
                ? 'Server-paginated governance for projects, DB-managed teams, SSO users, CI/CD tokens, and compliance audit logs.'
                : 'Manage projects where you hold PROJECT_ADMIN. Projects where you hold EDITOR/RUNNER remain accessible from the top selector.'}
            </Text>
          </div>

          <Group gap="xs" wrap="wrap">
            {summary && (
              <Group gap="md" mr="xs" visibleFrom="md">
                <div style={{ textAlign: 'right' }}>
                  <Text size="sm" fw={700} lh={1.1}>
                    {summary.projectCount.toLocaleString()}
                  </Text>
                  <Text size="10px" c="dimmed">
                    Projects
                  </Text>
                </div>
                {summary.isAppAdmin && (
                  <>
                    <Divider orientation="vertical" />
                    <div style={{ textAlign: 'right' }}>
                      <Text size="sm" fw={700} lh={1.1}>
                        {summary.teamCount.toLocaleString()}
                      </Text>
                      <Text size="10px" c="dimmed">
                        DB Teams
                      </Text>
                    </div>
                    <Divider orientation="vertical" />
                    <div style={{ textAlign: 'right' }}>
                      <Text size="sm" fw={700} lh={1.1}>
                        {summary.userCount.toLocaleString()}
                      </Text>
                      <Text size="10px" c="dimmed">
                        Users
                      </Text>
                    </div>
                  </>
                )}
              </Group>
            )}

            {summary?.isAppAdmin && (
              <Menu position="bottom-end" shadow="md" width={220}>
                <Menu.Target>
                  <Button size="xs" variant="default" leftSection={<Download size={13} />}>
                    DBA DDL
                  </Button>
                </Menu.Target>
                <Menu.Dropdown>
                  <Menu.Label>Offline Metadata SQL for DBAs</Menu.Label>
                  {[
                    ['postgresql', 'PostgreSQL (.sql)'],
                    ['mssql', 'SQL Server (.sql)'],
                    ['db2', 'IBM DB2 LUW (.sql)'],
                    ['db2_zos', 'IBM DB2 z/OS (.sql)'],
                    ['oracle', 'Oracle (.sql)'],
                    ['mysql', 'MySQL 8.4 (.sql)'],
                  ].map(([dialect, label]) => (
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
            )}

            <Button
              size="xs"
              variant="default"
              leftSection={<HelpCircle size={13} />}
              onClick={() => setRoleGuideOpen(true)}
            >
              Role Guide
            </Button>
            <Button
              size="xs"
              variant="default"
              leftSection={<RefreshCw size={13} />}
              loading={loadingSummary}
              onClick={refreshCurrentTabAndSummary}
            >
              Refresh
            </Button>
            <Button size="xs" variant="light" leftSection={<ArrowLeft size={13} />} onClick={onBackToWorkspace}>
              Back to Project
            </Button>
          </Group>
        </Group>
      </Card>

      {loadingSummary && !summary ? (
        <Group justify="center" py="xl">
          <Loader size="md" />
        </Group>
      ) : summary ? (
        <Card withBorder shadow="xs" padding="md">
          <Tabs value={tab} onChange={(v) => setTab(v ?? 'projects')}>
            <Tabs.List mb="md">
              <Tabs.Tab value="projects" leftSection={<FolderKanban size={14} />}>
                {summary.isAppAdmin
                  ? `All Projects (${summary.projectCount})`
                  : `My Administered Projects (${summary.projectCount})`}
              </Tabs.Tab>
              {summary.isAppAdmin && (
                <Tabs.Tab value="teams" leftSection={<UserPlus size={14} />}>
                  Teams &amp; Groups ({summary.teamCount})
                </Tabs.Tab>
              )}
              {summary.isAppAdmin && (
                <Tabs.Tab value="users" leftSection={<Users size={14} />}>
                  Users &amp; App Admins ({summary.userCount.toLocaleString()})
                </Tabs.Tab>
              )}
              <Tabs.Tab value="audit" leftSection={<ShieldCheck size={14} />}>
                {summary.isAppAdmin
                  ? `Global Audit Log (${summary.auditCount.toLocaleString()})`
                  : `Project Audit Log (${summary.auditCount.toLocaleString()})`}
              </Tabs.Tab>
              <Tabs.Tab value="tokens" leftSection={<KeyRound size={14} />}>
                CI/CD API Tokens ({summary.activeTokenCount})
              </Tabs.Tab>
            </Tabs.List>

            {/* TAB 1: PROJECTS (Dense searchable/paginated table + slide-over Access Drawer) */}
            <Tabs.Panel value="projects">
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
                              <Table.Tr
                                key={p.name}
                                style={{ cursor: 'pointer' }}
                                onClick={() => openProjectDrawer(p.name)}
                              >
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
                                      onClick={() => openProjectDrawer(p.name)}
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
                                      <ActionIcon className="sdg-danger-hover"
                                        size="sm"
                                        variant="subtle"
                                        color="gray"
                                        onClick={() => handleDeleteProject(p.name)}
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
            </Tabs.Panel>

            {/* TAB 2: TEAMS & GROUPS (Dense server-paginated table + Team Inspector Drawer) */}
            {summary.isAppAdmin && (
              <Tabs.Panel value="teams">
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
                    <Button
                      size="xs"
                      color="indigo"
                      leftSection={<Plus size={13} />}
                      onClick={() => setCreateTeamOpen(true)}
                    >
                      New Team
                    </Button>
                  </Group>

                  {loadingTeams && !teamPage ? (
                    <Group justify="center" py="lg">
                      <Loader size="sm" />
                    </Group>
                  ) : (
                    <>
                      <Table fz="xs" highlightOnHover withTableBorder>
                        <Table.Thead>
                          <Table.Tr>
                            <Table.Th w={210}>Team Name</Table.Th>
                            <Table.Th>Description</Table.Th>
                            <Table.Th w={130}>Members</Table.Th>
                            <Table.Th w={140}>Assigned Projects</Table.Th>
                            <Table.Th ta="right" w={140}>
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
                                  {t.teamName}
                                </Table.Td>
                                <Table.Td c="dimmed">{t.description || '—'}</Table.Td>
                                <Table.Td>
                                  <Badge size="xs" variant="light" color="indigo" tt="none">
                                    {t.memberCount.toLocaleString()}{' '}
                                    {t.memberCount === 1 ? 'member' : 'members'}
                                  </Badge>
                                </Table.Td>
                                <Table.Td>
                                  <Badge size="xs" variant="outline" color="gray" tt="none">
                                    {t.projectCount.toLocaleString()}{' '}
                                    {t.projectCount === 1 ? 'project' : 'projects'}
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
                                      <ActionIcon className="sdg-danger-hover"
                                        size="sm"
                                        variant="subtle"
                                        color="gray"
                                        onClick={() => handleDeleteTeam(t.teamName)}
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
                      {teamPage && (
                        <PaginationBar
                          page={teamPage.page}
                          totalPages={teamPage.totalPages}
                          totalElements={teamPage.totalElements}
                          size={teamPage.size}
                          onChange={setTeamPageIdx}
                        />
                      )}
                    </>
                  )}
                </Stack>
              </Tabs.Panel>
            )}

            {/* TAB 3: USERS & APP ADMINS (Built for 1,000+ users — server-paginated + User Inspector Drawer) */}
            {summary.isAppAdmin && (
              <Tabs.Panel value="users">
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
                    <>
                      <Table fz="xs" highlightOnHover withTableBorder>
                        <Table.Thead>
                          <Table.Tr>
                            <Table.Th>User</Table.Th>
                            <Table.Th w={110}>Teams</Table.Th>
                            <Table.Th w={140}>Project Access</Table.Th>
                            <Table.Th w={120}>Platform Role</Table.Th>
                            <Table.Th w={175}>Last Login</Table.Th>
                            <Table.Th ta="right" w={110}>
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
                                  onClick={() => openUserDrawer(u.userId)}
                                >
                                  <Table.Td>
                                    <Text size="xs" fw={600}>
                                      {u.displayName}{' '}
                                      {isSelf && (
                                        <Badge size="xs" variant="dot" color="teal">
                                          You
                                        </Badge>
                                      )}
                                    </Text>
                                    <Text size="11px" ff="monospace" c="dimmed">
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
                                      onClick={() => openUserDrawer(u.userId)}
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
                      {userPage && (
                        <PaginationBar
                          page={userPage.page}
                          totalPages={userPage.totalPages}
                          totalElements={userPage.totalElements}
                          size={userPage.size}
                          onChange={setUserPageIdx}
                        />
                      )}
                    </>
                  )}
                </Stack>
              </Tabs.Panel>
            )}

            {/* TAB 4: AUDIT LOG (Server-side search, category filter, and pagination) */}
            <Tabs.Panel value="audit">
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
            </Tabs.Panel>

            {/* TAB 5: CI/CD API TOKENS */}
            <Tabs.Panel value="tokens">
              <Stack gap="sm">
                <Alert color="teal" variant="light" p="xs">
                  <Text size="xs">
                    <strong>Headless CI/CD API Tokens:</strong> GitHub Actions, Jenkins, or scheduled jobs cannot complete browser SSO/MFA. Mint a least-privilege token (<Code fz="11px">sdg_pat_...</Code>) scoped to one project with <Code fz="11px">RUNNER</Code> access — stored exclusively as a SHA-256 hash.
                  </Text>
                </Alert>

                {justCreatedToken && (
                  <Alert color="teal" variant="light" title="Copy your API token now — shown only once!">
                    <Group justify="space-between" wrap="nowrap" gap="xs">
                      <Code block style={{ flex: 1 }}>
                        {justCreatedToken.plaintextSecret}
                      </Code>
                      <CopyButton value={justCreatedToken.plaintextSecret}>
                        {({ copied, copy }) => (
                          <Button
                            size="xs"
                            color={copied ? 'teal' : 'indigo'}
                            leftSection={copied ? <Check size={13} /> : <Copy size={13} />}
                            onClick={copy}
                          >
                            {copied ? 'Copied' : 'Copy'}
                          </Button>
                        )}
                      </CopyButton>
                    </Group>
                  </Alert>
                )}

                <Paper withBorder p="sm" radius="md" style={{ background: 'var(--sdg-surface-subtle)' }}>
                  <Group align="flex-end" gap="xs" wrap="wrap">
                    <TextInput
                      size="xs"
                      label="Token Name"
                      placeholder="e.g. nightly-qa-refresh"
                      style={{ flex: 1, minWidth: 180 }}
                      value={tokenName}
                      onChange={(e) => setTokenName(e.currentTarget.value)}
                    />
                    <TextInput
                      size="xs"
                      label={summary.isAppAdmin ? 'Project Scope (blank = all)' : 'Project Scope'}
                      placeholder="e.g. ecommerce-postgres"
                      w={190}
                      value={tokenScope}
                      onChange={(e) => setTokenScope(e.currentTarget.value)}
                    />
                    <Select
                      size="xs"
                      label="Role Cap"
                      w={145}
                      data={['RUNNER', 'EDITOR', 'VIEWER', 'PROJECT_ADMIN']}
                      value={tokenRole}
                      onChange={(v) => setTokenRole((v as ProjectRole) ?? 'RUNNER')}
                    />
                    <NumberInput
                      size="xs"
                      label="Days"
                      w={80}
                      min={1}
                      max={365}
                      value={tokenDays}
                      onChange={(v) => setTokenDays(Number(v) || 90)}
                    />
                    <Button
                      size="xs"
                      color="indigo"
                      leftSection={<Plus size={13} />}
                      loading={creatingToken}
                      disabled={!tokenName.trim()}
                      onClick={handleCreateToken}
                    >
                      Create Token
                    </Button>
                  </Group>
                </Paper>

                {loadingTokens ? (
                  <Group justify="center" py="md">
                    <Loader size="sm" />
                  </Group>
                ) : (
                  <Table fz="xs" withTableBorder>
                    <Table.Thead>
                      <Table.Tr>
                        <Table.Th>Name</Table.Th>
                        <Table.Th>Project Scope</Table.Th>
                        <Table.Th>Role</Table.Th>
                        <Table.Th>Expires</Table.Th>
                        <Table.Th>Status</Table.Th>
                        <Table.Th w={70} />
                      </Table.Tr>
                    </Table.Thead>
                    <Table.Tbody>
                      {tokens.length === 0 ? (
                        <Table.Tr>
                          <Table.Td colSpan={6} ta="center" c="dimmed" py="md">
                            No CI/CD API tokens created yet.
                          </Table.Td>
                        </Table.Tr>
                      ) : (
                        tokens.map((t) => (
                          <Table.Tr key={t.tokenId}>
                            <Table.Td fw={600}>{t.tokenName}</Table.Td>
                            <Table.Td ff="monospace">{t.projectScope || 'All accessible'}</Table.Td>
                            <Table.Td>
                              <Badge size="xs" variant="light" color={roleBadgeColor(t.role)}>
                                {t.role}
                              </Badge>
                            </Table.Td>
                            <Table.Td c="dimmed">
                              {t.expiresAt ? new Date(t.expiresAt).toLocaleDateString() : 'Never'}
                            </Table.Td>
                            <Table.Td>
                              <Badge size="xs" color={t.revokedAt ? 'red' : 'teal'} variant="light">
                                {t.revokedAt ? 'Revoked' : 'Active'}
                              </Badge>
                            </Table.Td>
                            <Table.Td ta="right">
                              {!t.revokedAt && (
                                <Button
                                  size="compact-xs"
                                  variant="subtle"
                                  color="red"
                                  onClick={() => handleRevokeToken(t.tokenId)}
                                >
                                  Revoke
                                </Button>
                              )}
                            </Table.Td>
                          </Table.Tr>
                        ))
                      )}
                    </Table.Tbody>
                  </Table>
                )}
              </Stack>
            </Tabs.Panel>
          </Tabs>
        </Card>
      ) : null}

      {/* ========================================================================
          RIGHT SLIDE-OVER DRAWER 1: PROJECT ACCESS INSPECTOR
      ======================================================================== */}
      <Drawer
        opened={drawerProject !== null}
        onClose={() => setDrawerProject(null)}
        position="right"
        size="lg"
        title={
          <div>
            <Text size="10px" fw={700} tt="uppercase" c="dimmed">
              Project Access Inspector
            </Text>
            <Text size="sm" fw={700} ff="monospace">
              {drawerProject}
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
                  onClick={handleGrantProjectMember}
                >
                  Grant
                </Button>
              </Group>
            </Stack>
          </Paper>

          {drawerProjectMembers.length > 5 && (
            <TextInput
              size="xs"
              leftSection={<Search size={13} />}
              placeholder="Filter project grants..."
              value={drawerProjectSearch}
              onChange={(e) => setDrawerProjectSearch(e.currentTarget.value)}
            />
          )}

          {drawerProjectLoading ? (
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
                {filteredDrawerProjectMembers.length === 0 ? (
                  <Table.Tr>
                    <Table.Td colSpan={4} ta="center" c="dimmed" py="md">
                      No members assigned yet (APP_ADMIN only).
                    </Table.Td>
                  </Table.Tr>
                ) : (
                  filteredDrawerProjectMembers.map((m) => (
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
                        <ActionIcon className="sdg-danger-hover"
                          size="sm"
                          variant="subtle"
                          color="gray"
                          onClick={() => handleRevokeProjectMember(m.membershipId)}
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

      {/* ========================================================================
          RIGHT SLIDE-OVER DRAWER 2: TEAM INSPECTOR (Server-Paginated Members!)
      ======================================================================== */}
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

            <Tabs
              value={drawerTeamTab}
              onChange={(v) => setDrawerTeamTab((v as 'members' | 'projects') ?? 'members')}
            >
              <Tabs.List mb="sm">
                <Tabs.Tab value="members">
                  Members ({drawerTeamDetail.members.totalElements.toLocaleString()})
                </Tabs.Tab>
                <Tabs.Tab value="projects">
                  Assigned Projects ({drawerTeamDetail.assignedProjects.length})
                </Tabs.Tab>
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
                      onClick={handleAddMemberToDrawerTeam}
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
                                onClick={() => handleRemoveMemberFromDrawerTeam(email)}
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
                            void openProjectDrawer(ap.projectName);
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

      {/* ========================================================================
          RIGHT SLIDE-OVER DRAWER 3: USER ACCESS INSPECTOR (On-Demand Detail!)
      ======================================================================== */}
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
                  onChange={(e) => handleToggleUserAppAdmin(e.currentTarget.checked)}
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
                          onClick={() => handleRemoveDrawerUserFromTeam(tn)}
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
                  onClick={handleAddDrawerUserToTeam}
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

      {/* ========================================================================
          RIGHT SLIDE-OVER DRAWER 4: ROLE PERMISSIONS GUIDE
      ======================================================================== */}
      <Drawer
        opened={roleGuideOpen}
        onClose={() => setRoleGuideOpen(false)}
        position="right"
        size="md"
        title="RBAC Role Permissions Guide"
      >
        <Stack gap="sm">
          <Text size="xs" c="dimmed">
            Permissions are enforced server-side via <Code fz="11px">AuthorizationService</Code> (PBAC) and projected to the UI via <Code fz="11px">myPermissions[]</Code>.
          </Text>
          {(summary?.roleCapabilities ?? []).map((rc) => (
            <Paper key={rc.role} withBorder p="sm" radius="md">
              <Badge size="xs" variant="light" color={roleBadgeColor(rc.role)} mb={6}>
                {rc.role}
              </Badge>
              <Text size="xs" c="dimmed">
                {rc.description}
              </Text>
            </Paper>
          ))}
        </Stack>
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
            Stored in <Code fz="11px">sdg_teams</Code>. Add any SSO/corporate user email — works even when Entra ID emits zero group/role claims.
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
              onClick={handleCreateTeam}
            >
              Create Team
            </Button>
          </Group>
        </Stack>
      </Modal>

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
              onClick={handleRenameSubmit}
            >
              Rename Project
            </Button>
          </Group>
        </Stack>
      </Modal>
    </Stack>
  );
}
