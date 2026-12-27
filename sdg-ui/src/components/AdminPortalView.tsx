import { Badge, Button, Code, Divider, Group, Loader, Paper, Stack, Tabs, Text } from '@mantine/core';
import { notifications } from '@mantine/notifications';
import {
  Activity,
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
import { lazy, Suspense, useCallback, useEffect, useState } from 'react';
import { api } from '../api';
import type { AdminSummaryResponse } from '../types';
import { roleBadgeColor } from '../utils/projectHelpers';
import { AdminAuditAndDdlTab, MetadataDdlExportMenu } from './admin/AdminAuditAndDdlTab';
import { AdminProjectsTab, ProjectAccessDrawer } from './admin/AdminProjectsTab';
import { AdminTeamsTab } from './admin/AdminTeamsTab';
import { AdminTokensTab } from './admin/AdminTokensTab';
import { AdminUsersTab } from './admin/AdminUsersTab';
import { StudioDrawer, StudioPageHeader } from './ui';

const AdminOpsTab = lazy(() => import('./admin/AdminOpsTab'));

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
      <StudioPageHeader
        title={summary?.isAppAdmin ? 'Platform Admin Portal' : 'Project Admin Portal'}
        subtitle={
          summary?.isAppAdmin
            ? 'Manage projects, teams, users, service tokens, and platform-wide audit trails.'
            : 'Manage projects where you hold PROJECT_ADMIN. Projects where you hold EDITOR/RUNNER remain accessible from the top selector.'
        }
        badges={
          <>
            {summary && (
              <Badge size="xs" variant="light" color={summary.isAppAdmin ? 'gray' : 'indigo'}>
                {summary.isAppAdmin
                  ? 'APP_ADMIN · Full Platform'
                  : `PROJECT_ADMIN · ${summary.projectCount} administered (${summary.accessibleProjectCount} accessible in top menu)`}
              </Badge>
            )}
            {summary?.storageEngine && (
              <Badge size="xs" variant="light" color="teal" leftSection={<Database size={10} aria-hidden="true" />}>
                Meta Store: {summary.storageEngine}
                {summary.storageMode === 'database' && summary.migrationMode !== 'auto'
                  ? ` · ${summary.migrationMode} (DBA)`
                  : ''}
              </Badge>
            )}
          </>
        }
        actions={
          <Group gap="xs" wrap="wrap">
            {summary && (
              <Group gap="md" mr="xs" visibleFrom="md">
                <div style={{ textAlign: 'right' }}>
                  <Text size="sm" fw={700} lh={1.1} className="sdg-num">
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
                      <Text size="sm" fw={700} lh={1.1} className="sdg-num">
                        {summary.teamCount.toLocaleString()}
                      </Text>
                      <Text size="10px" c="dimmed">
                        DB Teams
                      </Text>
                    </div>
                    <Divider orientation="vertical" />
                    <div style={{ textAlign: 'right' }}>
                      <Text size="sm" fw={700} lh={1.1} className="sdg-num">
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
              leftSection={<HelpCircle size={13} aria-hidden="true" />}
              onClick={() => setRoleGuideOpen(true)}
            >
              Role Guide
            </Button>
            <Button
              size="xs"
              variant="default"
              leftSection={<RefreshCw size={13} aria-hidden="true" />}
              loading={loadingSummary}
              onClick={() => void refreshCurrentTabAndSummary()}
            >
              Refresh
            </Button>
            <Button
              size="xs"
              variant="light"
              leftSection={<ArrowLeft size={13} aria-hidden="true" />}
              onClick={onBackToWorkspace}
            >
              Back to Project
            </Button>
          </Group>
        }
      />

      {loadingSummary && !summary ? (
        <Group justify="center" py="xl">
          <Loader size="md" />
        </Group>
      ) : summary ? (
        <Tabs value={tab} onChange={(v) => setTab(v ?? 'projects')}>
          <Tabs.List className="sdg-tabs-strip" mb="md">
            <Tabs.Tab value="projects" leftSection={<FolderKanban size={14} aria-hidden="true" />}>
              {summary.isAppAdmin
                ? `All Projects (${summary.projectCount})`
                : `My Administered Projects (${summary.projectCount})`}
            </Tabs.Tab>
            {summary.isAppAdmin && (
              <Tabs.Tab value="teams" leftSection={<UserPlus size={14} aria-hidden="true" />}>
                Teams &amp; Groups ({summary.teamCount})
              </Tabs.Tab>
            )}
            {summary.isAppAdmin && (
              <Tabs.Tab value="users" leftSection={<Users size={14} aria-hidden="true" />}>
                Users &amp; App Admins ({summary.userCount.toLocaleString()})
              </Tabs.Tab>
            )}
            <Tabs.Tab value="audit" leftSection={<ShieldCheck size={14} aria-hidden="true" />}>
              {summary.isAppAdmin
                ? `Global Audit Log (${summary.auditCount.toLocaleString()})`
                : `Project Audit Log (${summary.auditCount.toLocaleString()})`}
            </Tabs.Tab>
            <Tabs.Tab value="tokens" leftSection={<KeyRound size={14} aria-hidden="true" />}>
              CI/CD API Tokens ({summary.activeTokenCount})
            </Tabs.Tab>
            {summary.isAppAdmin && (
              <Tabs.Tab value="ops" leftSection={<Activity size={14} aria-hidden="true" />}>
                Day-2 Ops &amp; KMS
              </Tabs.Tab>
            )}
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

          {/* TAB 6: DAY-2 OPS & KMS (LAZY CHUNK) */}
          {summary.isAppAdmin && (
            <Tabs.Panel value="ops">
              <Suspense
                fallback={
                  <Group justify="center" py="lg">
                    <Loader size="sm" />
                  </Group>
                }
              >
                <AdminOpsTab active={tab === 'ops'} refreshKey={refreshKey} />
              </Suspense>
            </Tabs.Panel>
          )}
        </Tabs>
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
      <StudioDrawer
        opened={roleGuideOpen}
        onClose={() => setRoleGuideOpen(false)}
        tier="narrow"
        title="RBAC Role Permissions Guide"
        footer={
          <Button size="xs" variant="default" onClick={() => setRoleGuideOpen(false)}>
            Close
          </Button>
        }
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
      </StudioDrawer>
    </Stack>
  );
}
