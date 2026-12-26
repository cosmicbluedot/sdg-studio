import { MantineProvider } from '@mantine/core';
import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '../api';
import { AdminPortalView } from '../components/AdminPortalView';
import type {
  AdminProjectSummaryRow,
  AdminSummaryResponse,
  AdminUserSummaryRow,
  ApiTokenRecord,
  AuditEvent,
  PageResponse,
  TeamSummaryRecord,
} from '../types';

const APP_ADMIN_SUMMARY: AdminSummaryResponse = {
  isAppAdmin: true,
  storageMode: 'database',
  storageEngine: 'PostgreSQL 16',
  migrationMode: 'auto',
  projectCount: 2,
  accessibleProjectCount: 2,
  teamCount: 2,
  userCount: 3,
  auditCount: 12,
  activeTokenCount: 1,
  roleCapabilities: [
    {
      role: 'PROJECT_ADMIN',
      description: 'Full control over project configuration, schema, runs, and access grants.',
      permissions: ['PROJECT_READ', 'PROJECT_EDIT', 'MEMBERSHIP_MANAGE'],
    },
    {
      role: 'RUNNER',
      description: 'Execute synthetic generation runs and view quality reports.',
      permissions: ['PROJECT_READ', 'RUN_EXECUTE'],
    },
  ],
};

const PROJECTS_PAGE: PageResponse<AdminProjectSummaryRow> = {
  items: [
    {
      name: 'ecommerce-postgres',
      dialect: 'POSTGRESQL',
      tableCount: 14,
      dataSourceCount: 1,
      version: 4,
      sample: false,
      myRole: 'PROJECT_ADMIN',
      teamCount: 1,
      userCount: 2,
      memberCount: 3,
    },
    {
      name: 'billing-db2',
      dialect: 'DB2_ZOS',
      tableCount: 9,
      dataSourceCount: 1,
      version: 2,
      sample: true,
      myRole: 'PROJECT_ADMIN',
      teamCount: 0,
      userCount: 0,
      memberCount: 0,
    },
  ],
  page: 0,
  size: 10,
  totalElements: 2,
  totalPages: 1,
};

const TEAMS_PAGE: PageResponse<TeamSummaryRecord> = {
  items: [
    {
      teamName: 'payments-devs',
      description: 'Payments engineering squad',
      createdBy: 'alice@example.com',
      createdAt: '2026-01-15T10:00:00Z',
      memberCount: 4,
      projectCount: 2,
    },
    {
      teamName: 'qa-automation',
      description: 'Nightly QA runners',
      createdBy: 'alice@example.com',
      createdAt: '2026-02-01T08:30:00Z',
      memberCount: 2,
      projectCount: 1,
    },
  ],
  page: 0,
  size: 10,
  totalElements: 2,
  totalPages: 1,
};

const USERS_PAGE: PageResponse<AdminUserSummaryRow> = {
  items: [
    {
      userId: 'usr-alice',
      issuer: 'https://sso.example.com',
      email: 'alice@example.com',
      displayName: 'Alice Admin',
      appAdmin: true,
      lastLoginAt: '2026-03-15T14:30:00Z',
      teamCount: 1,
      projectCount: 2,
    },
    {
      userId: 'usr-bob',
      issuer: 'https://sso.example.com',
      email: 'bob@example.com',
      displayName: 'Bob Builder',
      appAdmin: false,
      lastLoginAt: '2026-03-14T09:15:00Z',
      teamCount: 2,
      projectCount: 1,
    },
  ],
  page: 0,
  size: 15,
  totalElements: 2,
  totalPages: 1,
};

const AUDIT_PAGE: PageResponse<AuditEvent> = {
  items: [
    {
      eventId: 'evt-1',
      occurredAt: '2026-03-15T15:00:00Z',
      actorId: 'usr-auditor',
      actorEmail: 'auditor@example.com',
      action: 'PROJECT_CONFIG_SAVED',
      projectName: 'ledger-oracle',
      targetEnv: 'qa',
      metadata: { revision: 7 },
    },
    {
      eventId: 'evt-2',
      occurredAt: '2026-03-15T14:00:00Z',
      actorId: 'usr-ci',
      actorEmail: 'ci-bot@example.com',
      action: 'ACCESS_DENIED',
      projectName: 'risk-mssql',
      targetEnv: 'staging',
      metadata: { reason: 'missing_role' },
    },
  ],
  page: 0,
  size: 15,
  totalElements: 2,
  totalPages: 1,
};

const TOKENS_LIST: ApiTokenRecord[] = [
  {
    tokenId: 'tok-1',
    tokenName: 'nightly-qa-refresh',
    ownerUserId: 'usr-alice',
    projectScope: 'checkout-mysql',
    role: 'RUNNER',
    expiresAt: '2026-09-01T00:00:00Z',
    revokedAt: null,
    createdAt: '2026-03-01T00:00:00Z',
  },
  {
    tokenId: 'tok-2',
    tokenName: 'legacy-ci-token',
    ownerUserId: 'usr-alice',
    projectScope: null,
    role: 'VIEWER',
    expiresAt: null,
    revokedAt: '2026-02-10T00:00:00Z',
    createdAt: '2025-12-01T00:00:00Z',
  },
];

function mockAdminApis(summaryOverride: AdminSummaryResponse = APP_ADMIN_SUMMARY) {
  return {
    getAdminSummary: vi.spyOn(api, 'getAdminSummary').mockResolvedValue(summaryOverride),
    listUsers: vi.spyOn(api, 'listUsers').mockResolvedValue([]),
    listTeams: vi.spyOn(api, 'listTeams').mockResolvedValue([]),
    listAdminProjectsPage: vi.spyOn(api, 'listAdminProjectsPage').mockResolvedValue(PROJECTS_PAGE),
    listAdminTeamsPage: vi.spyOn(api, 'listAdminTeamsPage').mockResolvedValue(TEAMS_PAGE),
    listAdminUsersPage: vi.spyOn(api, 'listAdminUsersPage').mockResolvedValue(USERS_PAGE),
    listAdminAuditPage: vi.spyOn(api, 'listAdminAuditPage').mockResolvedValue(AUDIT_PAGE),
    listAdminTokens: vi.spyOn(api, 'listAdminTokens').mockResolvedValue(TOKENS_LIST),
  };
}

function renderAdminPortal() {
  const callbacks = {
    onBackToWorkspace: vi.fn(),
    onOpenProject: vi.fn<(projectName: string) => Promise<void>>().mockResolvedValue(undefined),
    onWorkspacesChanged: vi.fn<(selectName?: string) => Promise<void>>().mockResolvedValue(undefined),
  };

  render(
    <MantineProvider env="test">
      <AdminPortalView currentUserId="usr-alice" {...callbacks} />
    </MantineProvider>
  );

  return callbacks;
}

describe('AdminPortalView', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('renders all 5 admin tabs with mocked metrics and switches across every tab cleanly', async () => {
    const spies = mockAdminApis();
    const user = userEvent.setup();
    const { onBackToWorkspace } = renderAdminPortal();

    expect(await screen.findByText('Platform Admin Portal')).toBeInTheDocument();
    expect(screen.getByText('APP_ADMIN · Full Platform')).toBeInTheDocument();
    expect(screen.getByText('Meta Store: PostgreSQL 16')).toBeInTheDocument();

    const projectsTab = screen.getByRole('tab', { name: 'All Projects (2)' });
    const teamsTab = screen.getByRole('tab', { name: 'Teams & Groups (2)' });
    const usersTab = screen.getByRole('tab', { name: 'Users & App Admins (3)' });
    const auditTab = screen.getByRole('tab', { name: 'Global Audit Log (12)' });
    const tokensTab = screen.getByRole('tab', { name: 'CI/CD API Tokens (1)' });

    expect(projectsTab).toBeInTheDocument();
    expect(teamsTab).toBeInTheDocument();
    expect(usersTab).toBeInTheDocument();
    expect(auditTab).toBeInTheDocument();
    expect(tokensTab).toBeInTheDocument();

    // Tab 1: All Projects (active by default)
    expect(await screen.findByText('ecommerce-postgres')).toBeVisible();
    expect(screen.getByText('billing-db2')).toBeVisible();
    expect(screen.getByText('1 team · 2 users')).toBeVisible();
    expect(screen.getByText('Private (APP_ADMIN only)')).toBeVisible();
    expect(spies.listAdminProjectsPage).toHaveBeenCalledTimes(1);
    expect(spies.listAdminTeamsPage).not.toHaveBeenCalled();
    expect(spies.listAdminUsersPage).not.toHaveBeenCalled();
    expect(spies.listAdminAuditPage).not.toHaveBeenCalled();
    expect(spies.listAdminTokens).not.toHaveBeenCalled();

    // Tab 2: Teams & Groups
    await user.click(teamsTab);
    expect(await screen.findByText('payments-devs')).toBeVisible();
    expect(screen.getByText('Payments engineering squad')).toBeVisible();
    expect(screen.getByText('4 members')).toBeVisible();
    expect(screen.getByText('qa-automation')).toBeVisible();
    expect(spies.listAdminTeamsPage).toHaveBeenCalledTimes(1);

    // Tab 3: Users & App Admins
    await user.click(usersTab);
    expect(await screen.findByText(/Alice Admin/)).toBeVisible();
    expect(screen.getByText('alice@example.com')).toBeVisible();
    expect(screen.getByText('You')).toBeVisible();
    expect(screen.getByText('Bob Builder')).toBeVisible();
    expect(screen.getByText('bob@example.com')).toBeVisible();
    expect(spies.listAdminUsersPage).toHaveBeenCalledTimes(1);

    // Tab 4: Audit Log (fixed-layout table region + click row for metadata detail modal)
    await user.click(auditTab);
    expect(await screen.findByText('PROJECT_CONFIG_SAVED')).toBeVisible();
    expect(screen.getByRole('region', { name: 'Audit log entries' })).toHaveAttribute('tabindex', '0');
    expect(screen.getByText('ledger-oracle')).toBeVisible();
    expect(screen.getByText('auditor@example.com')).toBeVisible();
    expect(screen.getByText('ACCESS_DENIED')).toBeVisible();
    expect(screen.getByText('reason: missing_role')).toBeVisible();
    expect(spies.listAdminAuditPage).toHaveBeenCalledTimes(1);

    await user.click(screen.getByText('ledger-oracle'));
    expect(await screen.findByText('Audit Event Details')).toBeVisible();
    expect(screen.getByText(/"revision": 7/)).toBeVisible();
    await user.click(screen.getByRole('button', { name: 'Close' }));

    // Tab 5: API Tokens
    await user.click(tokensTab);
    expect(await screen.findByText('nightly-qa-refresh')).toBeVisible();
    expect(screen.getByText('checkout-mysql')).toBeVisible();
    expect(screen.getByText('Active')).toBeVisible();
    expect(screen.getByText('legacy-ci-token')).toBeVisible();
    expect(screen.getByText('All accessible')).toBeVisible();
    expect(screen.getByText('Revoked')).toBeVisible();
    expect(spies.listAdminTokens).toHaveBeenCalledTimes(1);

    await user.click(screen.getByRole('button', { name: 'Back to Project' }));
    expect(onBackToWorkspace).toHaveBeenCalledTimes(1);
  });

  it('opens the Role Permissions Guide drawer and hides global tabs for non-app-admins', async () => {
    mockAdminApis({
      ...APP_ADMIN_SUMMARY,
      isAppAdmin: false,
      projectCount: 1,
      accessibleProjectCount: 3,
      auditCount: 4,
      activeTokenCount: 1,
    });
    const user = userEvent.setup();
    renderAdminPortal();

    expect(await screen.findByText('Project Admin Portal')).toBeInTheDocument();
    expect(await screen.findByText('ecommerce-postgres')).toBeVisible();
    expect(screen.getByRole('tab', { name: 'My Administered Projects (1)' })).toBeInTheDocument();
    expect(screen.getByRole('tab', { name: 'Project Audit Log (4)' })).toBeInTheDocument();
    expect(screen.getByRole('tab', { name: 'CI/CD API Tokens (1)' })).toBeInTheDocument();
    expect(screen.queryByRole('tab', { name: /Teams & Groups/i })).not.toBeInTheDocument();
    expect(screen.queryByRole('tab', { name: /Users & App Admins/i })).not.toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'Role Guide' }));
    await waitFor(() => {
      expect(screen.getByText('RBAC Role Permissions Guide')).toBeVisible();
    });
    const adminDesc = screen.getByText('Full control over project configuration, schema, runs, and access grants.');
    expect(adminDesc).toBeVisible();
  });
});
