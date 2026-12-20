import { useCallback, useEffect, useState } from 'react';
import {
  Badge,
  Button,
  Card,
  Code,
  Divider,
  Drawer,
  Group,
  Loader,
  Paper,
  Stack,
  Tabs,
  Text,
  Title,
} from '@mantine/core';
import { notifications } from '@mantine/notifications';
import {
  ArrowLeft,
  Database,
  FolderKanban,
  HelpCircle,
  KeyRound,
  RefreshCw,
  ShieldCheck,
  UserPlus,
  Users,
} from 'lucide-react';
import { api } from '../api';
import type { AdminSummaryResponse } from '../types';
import { roleBadgeColor } from '../utils/projectHelpers';
import { AdminAuditAndDdlTab, MetadataDdlExportMenu } from './admin/AdminAuditAndDdlTab';
import { AdminProjectsTab, ProjectAccessDrawer } from './admin/AdminProjectsTab';
import { AdminTeamsTab } from './admin/AdminTeamsTab';
import { AdminTokensTab } from './admin/AdminTokensTab';
import { AdminUsersTab } from './admin/AdminUsersTab';

interface AdminPortalViewProps {
  currentUserId: string | null;
  onBackToWorkspace: () => void;
  onOpenProject: (projectName: string) => Promise<void>;
  onWorkspacesChanged: (selectName?: string) => Promise<void>;
}

const KNOWN_GROUPS = ['sdg-project-leads', 'sdg-editors', 'sdg-qa-runners', 'sdg-auditors'];

export function AdminPortalView({
  currentUserId,
  onBackToWorkspace,
  onOpenProject,
  onWorkspacesChanged,
}: AdminPortalViewProps) {
  const [summary, setSummary] = useState<AdminSummaryResponse | null>(null);
  const [loadingSummary, setLoadingSummary] = useState(true);
  const [tab, setTab] = useState<string>('projects');
  const [refreshKey, setRefreshKey] = useState(0);
  const [projectsRefreshKey, setProjectsRefreshKey] = useState(0);

  // Autocomplete suggestion pools (lightweight)
  const [userEmailOptions, setUserEmailOptions] = useState<string[]>([]);
  const [teamNameOptions, setTeamNameOptions] = useState<string[]>(KNOWN_GROUPS);

  // Cross-tab Project Access Drawer & Role Guide Drawer
  const [drawerProject, setDrawerProject] = useState<string | null>(null);
  const [roleGuideOpen, setRoleGuideOpen] = useState(false);
  const [defaultTokenScope, setDefaultTokenScope] = useState('');

  const loadSummary = useCallback(async () => {
    setLoadingSummary(true);
    try {
      const s = await api.getAdminSummary();
      setSummary(s);
      // Preload autocomplete pools silently
      const [uList, tList] = await Promise.all([api.listUsers().catch(() => []), api.listTeams().catch(() => [])]);
      setUserEmailOptions(Array.from(new Set(uList.map((u) => u.email))));
      setTeamNameOptions(Array.from(new Set([...tList.map((t) => t.teamName), ...KNOWN_GROUPS])));
    } catch (e) {
      notifications.show({ title: 'Admin Portal error', message: String(e), color: 'red' });
    } finally {
      setLoadingSummary(false);
    }
  }, []);

  async function refreshCurrentTabAndSummary() {
    await loadSummary();
    setRefreshKey((k) => k + 1);
  }

  useEffect(() => {
    void loadSummary();
  }, [loadSummary]);

  return (
    <Stack gap="md">
      {/* Header Banner + Compact KPI Strip */}
      <Card withBorder shadow="xs" padding="md">
        <Group justify="space-between" align="flex-start" wrap="wrap" gap="md">
          <div style={{ minWidth: 0, flex: 1 }}>
            <Group gap="xs" wrap="wrap">
              <Title order={4}>{summary?.isAppAdmin ? 'Platform Admin Portal' : 'Project Admin Portal'}</Title>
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

            {summary?.isAppAdmin && <MetadataDdlExportMenu />}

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
              onClick={() => void refreshCurrentTabAndSummary()}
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

            {/* TAB 1: PROJECTS */}
            <Tabs.Panel value="projects">
              <AdminProjectsTab
                active={tab === 'projects'}
                refreshKey={refreshKey + projectsRefreshKey}
                onOpenProjectAccess={setDrawerProject}
                onProjectDeleted={(name) => {
                  if (drawerProject === name) setDrawerProject(null);
                }}
                onOpenProject={onOpenProject}
                onBackToWorkspace={onBackToWorkspace}
                onWorkspacesChanged={onWorkspacesChanged}
                onSummaryChanged={loadSummary}
                onProjectsLoaded={(items) => {
                  if (!summary.isAppAdmin && !defaultTokenScope && items.length > 0) {
                    setDefaultTokenScope(items[0].name);
                  }
                }}
              />
            </Tabs.Panel>

            {/* TAB 2: TEAMS & GROUPS */}
            {summary.isAppAdmin && (
              <Tabs.Panel value="teams">
                <AdminTeamsTab
                  active={tab === 'teams'}
                  refreshKey={refreshKey}
                  userEmailOptions={userEmailOptions}
                  onSummaryChanged={loadSummary}
                  onInspectProject={setDrawerProject}
                />
              </Tabs.Panel>
            )}

            {/* TAB 3: USERS & APP ADMINS */}
            {summary.isAppAdmin && (
              <Tabs.Panel value="users">
                <AdminUsersTab
                  active={tab === 'users'}
                  refreshKey={refreshKey}
                  currentUserId={currentUserId}
                  teamNameOptions={teamNameOptions}
                />
              </Tabs.Panel>
            )}

            {/* TAB 4: AUDIT LOG */}
            <Tabs.Panel value="audit">
              <AdminAuditAndDdlTab active={tab === 'audit'} refreshKey={refreshKey} />
            </Tabs.Panel>

            {/* TAB 5: CI/CD API TOKENS */}
            <Tabs.Panel value="tokens">
              <AdminTokensTab
                active={tab === 'tokens'}
                refreshKey={refreshKey}
                isAppAdmin={summary.isAppAdmin}
                defaultProjectScope={defaultTokenScope}
                onSummaryChanged={loadSummary}
              />
            </Tabs.Panel>
          </Tabs>
        </Card>
      ) : null}

      {/* Right Slide-Over Drawer: Project Access Inspector */}
      <ProjectAccessDrawer
        projectName={drawerProject}
        onClose={() => setDrawerProject(null)}
        teamNameOptions={teamNameOptions}
        userEmailOptions={userEmailOptions}
        onMembershipChanged={() => setProjectsRefreshKey((k) => k + 1)}
      />

      {/* Right Slide-Over Drawer: Role Permissions Guide */}
      <Drawer
        opened={roleGuideOpen}
        onClose={() => setRoleGuideOpen(false)}
        position="right"
        size="md"
        title="RBAC Role Permissions Guide"
      >
        <Stack gap="sm">
          <Text size="xs" c="dimmed">
            Permissions are enforced server-side via <Code fz="11px">AuthorizationService</Code> (PBAC) and projected to
            the UI via <Code fz="11px">myPermissions[]</Code>.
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
    </Stack>
  );
}
