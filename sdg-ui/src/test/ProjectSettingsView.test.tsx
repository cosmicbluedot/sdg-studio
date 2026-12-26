import { MantineProvider } from '@mantine/core';
import { render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '../api';
import { AuthzProvider } from '../auth/AuthzContext';
import { ProjectSettingsView, type SettingsViewTab } from '../components/ProjectSettingsView';
import type {
  AdminUserRecord,
  AuditEvent,
  DriversResponse,
  GlobalPermission,
  MembershipRecord,
  ProjectConfig,
  ProjectMembershipsResponse,
  ProjectRole,
  TeamRecord,
} from '../types';

const BASE_CONFIG: ProjectConfig = {
  name: 'billing',
  dialect: 'POSTGRESQL',
  locale: 'en-US',
  seed: 42,
  defaultRows: 100,
  edgeCaseRate: 0.05,
  chunkCommitSize: 1000,
  ddlFiles: ['schema.sql'],
  tables: {},
};

const SAMPLE_MEMBERSHIPS: MembershipRecord[] = [
  {
    membershipId: 'm-1',
    projectName: 'billing',
    principalType: 'USER',
    principalId: 'alice@example.com',
    role: 'EDITOR',
    grantedBy: 'admin@example.com',
    grantedAt: '2026-01-01T00:00:00Z',
  },
];

const SAMPLE_MEMBERSHIPS_RES: ProjectMembershipsResponse = {
  project: 'billing',
  myRole: 'PROJECT_ADMIN',
  canManage: true,
  memberships: SAMPLE_MEMBERSHIPS,
  roleCapabilities: [
    {
      role: 'PROJECT_ADMIN',
      description: 'Full control over project settings and access.',
      permissions: ['PROJECT_READ', 'PROJECT_EDIT', 'MEMBERSHIP_MANAGE'],
    },
    {
      role: 'VIEWER',
      description: 'Read-only access to schemas and runs.',
      permissions: ['PROJECT_READ'],
    },
  ],
};

const SAMPLE_USERS: AdminUserRecord[] = [
  {
    userId: 'u-1',
    issuer: 'local',
    subject: 'bob',
    email: 'bob@example.com',
    displayName: 'Bob',
    appAdmin: false,
    createdAt: '2026-01-01T00:00:00Z',
    lastLoginAt: null,
  },
];

const SAMPLE_TEAMS: TeamRecord[] = [
  {
    teamName: 'qa-squad',
    description: 'QA runners',
    createdBy: 'admin@example.com',
    createdAt: '2026-01-01T00:00:00Z',
    members: ['bob@example.com'],
  },
];

const SAMPLE_AUDIT: AuditEvent[] = [
  {
    eventId: 'ev-1',
    occurredAt: '2026-03-01T12:00:00Z',
    actorId: 'u-1',
    actorEmail: 'alice@example.com',
    action: 'COPY_MASK_RUN',
    projectName: 'billing',
    targetEnv: 'qa',
    metadata: { rows: 500 },
  },
  {
    eventId: 'ev-2',
    occurredAt: '2026-03-02T12:00:00Z',
    actorId: 'u-2',
    actorEmail: 'eve@example.com',
    action: 'ACCESS_DENIED',
    projectName: 'billing',
    targetEnv: null,
    metadata: {},
  },
];

const SAMPLE_DRIVERS: DriversResponse = {
  dialects: [
    {
      dialect: 'POSTGRESQL',
      displayName: 'PostgreSQL',
      available: true,
      driverClass: 'org.postgresql.Driver',
      sampleJarHint: 'postgresql.jar',
      bulkLoaderCapability: 'COPY STDIN',
    },
    {
      dialect: 'ORACLE',
      displayName: 'Oracle Database',
      available: false,
      driverClass: null,
      sampleJarHint: 'ojdbc11.jar',
    },
  ],
  uploadedJars: ['custom-ojdbc.jar'],
};

function renderSettings(
  options: {
    isDirty?: boolean;
    canEdit?: boolean;
    canManage?: boolean;
    canCreateProject?: boolean;
    allowProjectDelete?: boolean;
    initialTab?: SettingsViewTab;
    globalPermissions?: GlobalPermission[];
  } = {}
) {
  const callbacks = {
    onConfigChange: vi.fn(),
    onSaveConfig: vi.fn<(updated: ProjectConfig) => Promise<void>>().mockResolvedValue(undefined),
    onRevertConfig: vi.fn(),
    onRenamed: vi.fn<(newName: string) => Promise<void>>().mockResolvedValue(undefined),
    onCloned: vi.fn<(clonedName: string) => Promise<void>>().mockResolvedValue(undefined),
    onImportZip: vi.fn(),
    onRequestDelete: vi.fn(),
  };

  const adminRole: ProjectRole = 'PROJECT_ADMIN';
  render(
    <AuthzProvider
      role={adminRole}
      openMode={false}
      projectPermissions={['PROJECT_READ', 'PROJECT_EDIT', 'MEMBERSHIP_MANAGE', 'AUDIT_READ', 'PROJECT_DELETE']}
      globalPermissions={options.globalPermissions ?? ['DRIVER_UPLOAD', 'PROJECT_CREATE']}
    >
      <MantineProvider env="test">
        <ProjectSettingsView
          workspace="billing"
          config={BASE_CONFIG}
          isDirty={options.isDirty ?? false}
          canEdit={options.canEdit ?? true}
          myRole="PROJECT_ADMIN"
          canManage={options.canManage ?? true}
          canCreateProject={options.canCreateProject ?? true}
          allowProjectDelete={options.allowProjectDelete ?? true}
          initialTab={options.initialTab ?? 'general'}
          {...callbacks}
        />
      </MantineProvider>
    </AuthzProvider>
  );

  return callbacks;
}

describe('ProjectSettingsView', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  function mockDefaultApi() {
    vi.spyOn(api, 'listMemberships').mockResolvedValue(SAMPLE_MEMBERSHIPS_RES);
    vi.spyOn(api, 'listUsers').mockResolvedValue(SAMPLE_USERS);
    vi.spyOn(api, 'listTeams').mockResolvedValue(SAMPLE_TEAMS);
    vi.spyOn(api, 'listWorkspaceAudit').mockResolvedValue(SAMPLE_AUDIT);
  }

  it('saves and reverts defaults, updates reference date, and triggers danger zone delete', async () => {
    const user = userEvent.setup();
    mockDefaultApi();
    const cbs = renderSettings({ isDirty: true });

    expect(await screen.findByRole('heading', { name: /Settings & Access\s+billing/i })).toBeVisible();
    expect(screen.getByText('Unsaved changes')).toBeVisible();

    await user.type(screen.getByLabelText(/Reference Date/i), '2026-06-01');
    expect(cbs.onConfigChange).toHaveBeenCalled();

    await user.click(screen.getByRole('button', { name: 'Save Defaults' }));
    await waitFor(() => expect(cbs.onSaveConfig).toHaveBeenCalledWith(BASE_CONFIG));

    await user.click(screen.getByRole('button', { name: 'Revert' }));
    expect(cbs.onRevertConfig).toHaveBeenCalledTimes(1);

    await user.click(screen.getByRole('button', { name: 'Delete Project' }));
    expect(cbs.onRequestDelete).toHaveBeenCalledTimes(1);
  });

  it('renames and duplicates the workspace via header modals', async () => {
    const user = userEvent.setup();
    mockDefaultApi();
    const baseSummary = {
      dialect: 'POSTGRESQL' as const,
      seed: 42,
      ddlFileCount: 1,
      tableCount: 2,
      dataSourceCount: 1,
      ddlFiles: ['schema.sql'],
      dataSources: [],
      sample: false,
    };
    const renameSpy = vi.spyOn(api, 'renameWorkspace').mockResolvedValue({ ...baseSummary, name: 'billing-v2' });
    const cloneSpy = vi.spyOn(api, 'cloneWorkspace').mockResolvedValue({ ...baseSummary, name: 'billing-copy' });
    const cbs = renderSettings();

    await user.click(screen.getByRole('button', { name: 'Rename' }));
    const renameInput = await screen.findByLabelText('New Project Name');
    await user.clear(renameInput);
    await user.type(renameInput, 'billing-v2');
    await user.click(screen.getByRole('button', { name: 'Rename Project' }));

    await waitFor(() => expect(renameSpy).toHaveBeenCalledWith('billing', 'billing-v2'));
    expect(cbs.onRenamed).toHaveBeenCalledWith('billing-v2');

    await user.click(screen.getByRole('button', { name: 'Duplicate' }));
    await screen.findByLabelText('New Copy Name');
    await user.click(screen.getByRole('button', { name: 'Duplicate Project' }));

    await waitFor(() => expect(cloneSpy).toHaveBeenCalledWith('billing', 'billing-copy'));
    expect(cbs.onCloned).toHaveBeenCalledWith('billing-copy');
  });

  it('manages memberships (grant, revoke, role reference matrix) in the Access tab', async () => {
    const user = userEvent.setup();
    mockDefaultApi();
    const grantSpy = vi.spyOn(api, 'grantMembership').mockResolvedValue(SAMPLE_MEMBERSHIPS[0]);
    const revokeSpy = vi.spyOn(api, 'revokeMembership').mockResolvedValue(undefined);

    renderSettings({ initialTab: 'access' });

    const accessPanel = screen.getByRole('tabpanel', { name: /Members & Access/i });
    expect(await within(accessPanel).findByText('alice@example.com')).toBeVisible();

    await user.type(within(accessPanel).getByRole('textbox', { name: /User Email/i }), 'bob@example.com');
    await user.click(within(accessPanel).getByRole('button', { name: 'Grant Access' }));

    await waitFor(() =>
      expect(grantSpy).toHaveBeenCalledWith('billing', {
        principalType: 'USER',
        principalId: 'bob@example.com',
        role: 'EDITOR',
      })
    );

    await user.click(screen.getByText('Team / Group'));
    expect(within(accessPanel).getByRole('textbox', { name: /SDG Team or Entra\/OIDC Group/i })).toBeVisible();

    await user.click(screen.getByRole('button', { name: 'Remove access for alice@example.com' }));
    const revokeDialog = await screen.findByRole('dialog', { name: 'Revoke Project Access?' });
    await user.click(within(revokeDialog).getByRole('button', { name: 'Revoke Access' }));
    await waitFor(() => expect(revokeSpy).toHaveBeenCalledWith('billing', 'm-1'));

    await user.click(screen.getByRole('button', { name: /Role Permissions Reference/i }));
    expect(await screen.findByText('Full control over project settings and access.')).toBeVisible();
  });

  it('lazily loads JDBC drivers on tab switch and displays audit log events', async () => {
    const user = userEvent.setup();
    mockDefaultApi();
    const driversSpy = vi.spyOn(api, 'listDrivers').mockResolvedValue(SAMPLE_DRIVERS);

    renderSettings({ globalPermissions: [] });

    await screen.findByRole('heading', { name: /Settings & Access\s+billing/i });
    expect(driversSpy).not.toHaveBeenCalled();

    await user.click(screen.getByRole('tab', { name: /JDBC Drivers/i }));
    expect(await screen.findByText('PostgreSQL')).toBeVisible();
    expect(screen.getByText('COPY STDIN')).toBeVisible();
    expect(screen.getByText('custom-ojdbc.jar')).toBeVisible();
    expect(screen.getByText(/DRIVER_UPLOAD/i)).toBeVisible();
    expect(driversSpy).toHaveBeenCalledTimes(1);

    await user.click(screen.getByRole('tab', { name: /Audit Log/i }));
    expect(await screen.findByText('COPY_MASK_RUN')).toBeVisible();
    expect(screen.getByText('ACCESS_DENIED')).toBeVisible();
    expect(screen.getByRole('region', { name: 'Project audit log entries' })).toHaveAttribute('tabindex', '0');
    expect(screen.getByText('rows: 500')).toBeVisible();
    expect(screen.getByText(/Showing/i)).toHaveTextContent('Showing 1–2 of 2');

    // Click row to inspect full JSON metadata modal
    await user.click(screen.getByText('rows: 500'));
    expect(await screen.findByText('Audit Event Details')).toBeVisible();
    expect(screen.getByText(/"rows": 500/)).toBeVisible();
    await user.click(screen.getByRole('button', { name: 'Close' }));
  });

  it('hides Audit Log and Danger Zone when user lacks manage permission', async () => {
    vi.spyOn(api, 'listMemberships').mockResolvedValue({
      ...SAMPLE_MEMBERSHIPS_RES,
      canManage: false,
    });
    renderSettings({ canManage: false, canEdit: false, canCreateProject: false });

    await screen.findByRole('heading', { name: /Settings & Access\s+billing/i });
    expect(screen.queryByRole('tab', { name: /Audit Log/i })).not.toBeInTheDocument();
    expect(screen.queryByText('Danger Zone')).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Rename' })).not.toBeInTheDocument();
  });
});
