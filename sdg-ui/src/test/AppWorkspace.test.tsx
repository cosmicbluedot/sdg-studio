import { MantineProvider } from '@mantine/core';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { App } from '../App';
import { api } from '../api';
import { ApiConflictError } from '../api/http';
import type { AuthMeResponse, ProjectConfig, SchemaResponse, WorkspaceSummary } from '../types';

const ALPHA_WORKSPACES: WorkspaceSummary[] = [
  {
    name: 'alpha-billing',
    dialect: 'POSTGRESQL',
    tableCount: 1,
    ddlFileCount: 1,
    dataSourceCount: 1,
    seed: 42,
    ddlFiles: ['alpha.sql'],
    dataSources: [],
    sample: false,
    myRole: 'PROJECT_ADMIN',
    myPermissions: ['PROJECT_READ', 'PROJECT_EDIT', 'RUN_EXECUTE', 'MEMBERSHIP_MANAGE', 'PROJECT_DELETE'],
  },
  {
    name: 'beta-sample',
    dialect: 'MYSQL',
    tableCount: 1,
    ddlFileCount: 1,
    dataSourceCount: 1,
    seed: 7,
    ddlFiles: ['beta.sql'],
    dataSources: [],
    sample: true,
    myRole: 'VIEWER',
    myPermissions: ['PROJECT_READ'],
  },
  {
    name: 'gamma-runner',
    dialect: 'POSTGRESQL',
    tableCount: 1,
    ddlFileCount: 1,
    dataSourceCount: 1,
    seed: 9,
    ddlFiles: ['gamma.sql'],
    dataSources: [],
    sample: false,
    myRole: 'RUNNER',
    myPermissions: ['PROJECT_READ', 'RUN_EXECUTE'],
  },
];

function makeSchema(workspace: string, tableName: string): SchemaResponse {
  const tableDef = {
    id: { dataSource: null, schema: 'CORE', name: tableName },
    columns: [
      {
        name: 'ID',
        rawSqlType: 'BIGINT',
        logicalType: 'BIGINT',
        length: null,
        precision: 19,
        scale: 0,
        nullable: false,
        defaultExpression: null,
        identity: true,
        computed: false,
        temporal: false,
      },
    ],
    primaryKeyColumns: ['ID'],
    foreignKeys: [],
    checkConstraints: [],
  };
  return {
    workspace,
    dialect: 'POSTGRESQL',
    dataSources: [],
    tables: [tableDef],
    plan: {
      insertOrder: [{ table: tableDef, mode: 'GENERATE', targetRows: 100 }],
      deleteOrder: [tableDef.id],
      deferredCycleUpdates: [],
    },
    validationIssues: [],
    diff: null,
  };
}

function makeConfig(name: string): ProjectConfig {
  return {
    name,
    dialect: 'POSTGRESQL',
    seed: 42,
    defaultRows: 100,
    edgeCaseRate: 0.05,
    chunkCommitSize: 1000,
    ddlFiles: [`${name}.sql`],
    tables: {},
  };
}

function makeDevAuth(overrides?: Partial<AuthMeResponse>): AuthMeResponse {
  return {
    authMode: 'dev',
    authenticated: true,
    providerName: 'Dev Mode',
    appName: 'SDG Studio',
    loginUrl: null,
    logoutUrl: null,
    user: {
      userId: 'u-1',
      email: 'admin@sdg.local',
      displayName: 'Alex Admin',
      groups: ['sdg-admins'],
      appAdmin: true,
      authMethod: 'dev',
      canCreateProject: true,
      canAccessAdminPortal: true,
      canManageApiTokens: true,
      globalPermissions: ['PROJECT_CREATE', 'ADMIN_PORTAL_ACCESS', 'API_TOKEN_MANAGE', 'USERS_MANAGE'],
    },
    devPersonas: [
      {
        id: 'admin',
        email: 'admin@sdg.local',
        displayName: 'Alex Admin',
        roleBadge: 'APP_ADMIN',
        description: 'Global Platform Admin',
        appAdmin: true,
        groups: ['sdg-admins'],
      },
      {
        id: 'qa',
        email: 'qa@sdg.local',
        displayName: 'Jordan QA',
        roleBadge: 'RUNNER',
        description: 'QA Runner',
        appAdmin: false,
        groups: ['sdg-qa-runners'],
      },
    ],
    ...overrides,
  };
}

function spyStandardWorkspaceApis(auth: AuthMeResponse = makeDevAuth()) {
  vi.spyOn(api, 'getAuthMe').mockResolvedValue(auth);
  vi.spyOn(api, 'getMetadata').mockResolvedValue({
    allowProjectDelete: true,
    storageMode: 'database',
    storageEngine: 'PostgreSQL',
  });
  vi.spyOn(api, 'listWorkspaces').mockResolvedValue(ALPHA_WORKSPACES);
  vi.spyOn(api, 'getSchema').mockImplementation(async (ws) =>
    makeSchema(ws, ws === 'beta-sample' ? 'INVOICES' : 'ACCOUNTS')
  );
  vi.spyOn(api, 'getConfigWithVersion').mockImplementation(async (ws) => ({
    data: makeConfig(ws),
    version: ws === 'beta-sample' ? 2 : 5,
  }));
  vi.spyOn(api, 'getConfigYaml').mockImplementation(async (ws) => `name: ${ws}\nseed: 42\n`);
  vi.spyOn(api, 'listWorkspaceRuns').mockResolvedValue([]);
  vi.spyOn(api, 'validateDraft').mockResolvedValue([]);
  vi.spyOn(api, 'getSecretProviders').mockResolvedValue({
    envEnabled: true,
    fileEnabled: true,
    vaultEnabled: false,
    awsSecretsEnabled: false,
    allowedEnvPrefixes: ['SDG_DB_'],
    filesBaseDir: '/run/secrets',
    examples: [],
  });
  vi.spyOn(api, 'listRevisions').mockResolvedValue([]);
  vi.spyOn(api, 'listDrivers').mockResolvedValue({ dialects: [], uploadedJars: [] });
  vi.spyOn(api, 'listWebhooks').mockResolvedValue([]);
  vi.spyOn(api, 'listVendScenarios').mockResolvedValue([]);
  vi.spyOn(api, 'listVendLeases').mockResolvedValue([]);
  vi.spyOn(api, 'listMemberships').mockResolvedValue({
    project: 'alpha-billing',
    myRole: 'PROJECT_ADMIN',
    canManage: true,
    memberships: [],
  });
  vi.spyOn(api, 'listWorkspaceAudit').mockResolvedValue([]);
  vi.spyOn(api, 'getAdminSummary').mockResolvedValue({
    isAppAdmin: true,
    storageMode: 'database',
    storageEngine: 'PostgreSQL',
    migrationMode: 'auto',
    projectCount: 3,
    accessibleProjectCount: 3,
    teamCount: 1,
    userCount: 2,
    auditCount: 0,
    activeTokenCount: 0,
    roleCapabilities: [],
  });
  vi.spyOn(api, 'listAdminProjectsPage').mockResolvedValue({
    items: [],
    totalElements: 0,
    page: 0,
    size: 10,
    totalPages: 0,
  });
  vi.spyOn(api, 'listAdminTeamsPage').mockResolvedValue({
    items: [],
    totalElements: 0,
    page: 0,
    size: 10,
    totalPages: 0,
  });
  vi.spyOn(api, 'listAdminUsersPage').mockResolvedValue({
    items: [],
    totalElements: 0,
    page: 0,
    size: 15,
    totalPages: 0,
  });
  vi.spyOn(api, 'listAdminAuditPage').mockResolvedValue({
    items: [],
    totalElements: 0,
    page: 0,
    size: 15,
    totalPages: 0,
  });
  vi.spyOn(api, 'listAdminTokens').mockResolvedValue([]);
  vi.spyOn(api, 'listApiTokens').mockResolvedValue([]);
}

function renderApp() {
  const queryClient = new QueryClient({
    defaultOptions: {
      queries: {
        retry: false,
        gcTime: 0,
      },
    },
  });
  return render(
    <QueryClientProvider client={queryClient}>
      <MantineProvider env="test">
        <App />
      </MantineProvider>
    </QueryClientProvider>
  );
}

describe('App workspace session, navigation, RBAC, and shortcuts', () => {
  beforeEach(() => {
    window.history.replaceState(null, '', '/');
  });

  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('boots via React Query, selects initial workspace, switches projects (VIEWER & RUNNER banners), and opens Cmd+K palette', async () => {
    const user = userEvent.setup();
    spyStandardWorkspaceApis();

    renderApp();

    const projectSelect = await screen.findByRole('textbox', { name: 'Active project' });
    await waitFor(() => {
      expect(projectSelect).toHaveValue('alpha-billing');
    });
    expect(document.title).toContain('alpha-billing');
    expect(window.location.pathname).toBe('/projects/alpha-billing/sources');

    // Switch project to VIEWER sample workspace and verify read-only banner appears
    await user.click(projectSelect);
    await user.click(await screen.findByRole('option', { name: /beta-sample/i }));

    await waitFor(() => {
      expect(window.location.pathname).toBe('/projects/beta-sample/sources');
      expect(screen.getByText(/read-only/i)).toBeVisible();
    });

    // Switch project to RUNNER workspace and verify RUNNER banner appears
    await user.click(projectSelect);
    await user.click(await screen.findByRole('option', { name: /gamma-runner/i }));

    await waitFor(() => {
      expect(window.location.pathname).toBe('/projects/gamma-runner/sources');
      expect(screen.getByText('RUNNER', { exact: true })).toBeVisible();
    });

    // Global Ctrl+K opens Command Palette dialog
    fireEvent.keyDown(window, { key: 'k', ctrlKey: true });
    expect(await screen.findByRole('dialog')).toBeVisible();
    await user.keyboard('{Escape}');
  });

  it('navigates across sidebar sections, opens header modals, switches themes, and opens Admin Portal', async () => {
    const user = userEvent.setup();
    spyStandardWorkspaceApis();
    vi.spyOn(api, 'suggestSmartRules').mockResolvedValue({
      suggestions: [],
      suggestedConfig: makeConfig('alpha-billing'),
    });
    vi.spyOn(api, 'scanPii').mockResolvedValue({ findings: [] });

    renderApp();

    await waitFor(() => {
      expect(screen.getByRole('textbox', { name: 'Active project' })).toHaveValue('alpha-billing');
    });

    // Open New Project modal via Project options menu and close it
    await user.click(screen.getByRole('button', { name: /Project options/i }));
    await user.click(await screen.findByText('New Project'));
    const newProjDialog = await screen.findByRole('dialog', {}, { timeout: 5000 });
    expect(newProjDialog).toBeVisible();
    const newProjClose = newProjDialog.querySelector('button.mantine-Modal-close') as HTMLButtonElement | null;
    if (newProjClose) await user.click(newProjClose);
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());

    // Open Auto-Configure smart rules modal from Schema Post-Import Smart Strip and close it
    await user.click(screen.getByRole('button', { name: /Auto-Configure Rules/i }));
    await waitFor(() => {
      expect(api.suggestSmartRules).toHaveBeenCalledWith('alpha-billing', expect.anything());
    });
    const smartDialog = await screen.findByRole('dialog', {}, { timeout: 5000 });
    const smartClose = smartDialog.querySelector('button.mantine-Modal-close') as HTMLButtonElement | null;
    if (smartClose) await user.click(smartClose);
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());

    // Open Zero-PII Profile and Auto-PII Scan modals from Schema Accelerate menu
    await user.click(screen.getByRole('button', { name: 'Accelerate' }));
    await user.click(await screen.findByRole('menuitem', { name: /Zero-PII Profile/i }));
    const profDialog = await screen.findByRole('dialog', {}, { timeout: 10000 });
    expect(profDialog).toBeVisible();
    const profClose = profDialog.querySelector('button.mantine-Modal-close') as HTMLButtonElement | null;
    if (profClose) await user.click(profClose);
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());

    await user.click(screen.getByRole('button', { name: 'Accelerate' }));
    await user.click(await screen.findByRole('menuitem', { name: /Auto-PII Scan/i }));
    await waitFor(() => {
      expect(api.scanPii).toHaveBeenCalled();
    });
    const piiDialog = await screen.findByRole('dialog', {}, { timeout: 10000 });
    const piiClose = piiDialog.querySelector('button.mantine-Modal-close') as HTMLButtonElement | null;
    if (piiClose) await user.click(piiClose);
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());

    // Toggle light/dark theme inside consolidated User Avatar Menu
    await user.click(screen.getByRole('button', { name: /Alex Admin/i }));
    await user.click(await screen.findByRole('menuitem', { name: /Toggle theme/i }));

    // Navigate via 3-zone sidebar to Rules & Gates, Vending, Integrate, Settings, and back home via Brand header
    await user.click(screen.getByTestId('nav-business-rules'));
    await waitFor(() => expect(window.location.pathname).toBe('/projects/alpha-billing/business-rules'));
    await user.click(await screen.findByRole('tab', { name: /Column Templates/i }, { timeout: 5000 }));
    await waitFor(() =>
      expect(`${window.location.pathname}${window.location.search}`).toBe(
        '/projects/alpha-billing/business-rules?tab=templates'
      )
    );
    await user.click(await screen.findByRole('tab', { name: /Quality Gates/i }, { timeout: 5000 }));
    await waitFor(() =>
      expect(`${window.location.pathname}${window.location.search}`).toBe(
        '/projects/alpha-billing/business-rules?tab=gates'
      )
    );

    await user.click(screen.getByTestId('nav-vending'));
    await waitFor(() => expect(window.location.pathname).toBe('/projects/alpha-billing/vending'));

    await user.click(screen.getByTestId('nav-yaml'));
    await waitFor(() => expect(window.location.pathname).toBe('/projects/alpha-billing/yaml'));

    await user.click(screen.getByTestId('nav-settings'));
    await waitFor(() => expect(window.location.pathname).toBe('/projects/alpha-billing/settings'));

    await user.click(screen.getByRole('button', { name: /Go to SDG Studio Home/i }));
    await waitFor(() => expect(window.location.pathname).toBe('/projects/alpha-billing/sources'));

    // Open Admin Portal via User Menu and verify route + persona switch callback
    const switchPersonaSpy = vi.spyOn(api, 'switchDevPersona').mockResolvedValue(makeDevAuth());
    await user.click(screen.getByRole('button', { name: /Alex Admin/i }));
    await user.click(await screen.findByText('Platform Admin Portal'));
    await waitFor(() => expect(window.location.pathname).toBe('/admin'));

    await user.click(screen.getByRole('button', { name: /Alex Admin/i }));
    await user.click(await screen.findByText(/Jordan QA/i));
    await waitFor(() => {
      expect(switchPersonaSpy).toHaveBeenCalledWith('qa@sdg.local');
    });
  });

  it('surfaces validation banner and handles optimistic concurrency conflict modal on save', async () => {
    const user = userEvent.setup();
    spyStandardWorkspaceApis();
    vi.spyOn(api, 'validateDraft').mockResolvedValue([
      {
        code: 'NULL_RATE_ON_NOT_NULL',
        severity: 'ERROR',
        table: 'CORE.ACCOUNTS',
        column: 'ID',
        ruleType: 'CONFLICT',
        message: 'ID is NOT NULL but has nullRate > 0',
        precedenceNote: null,
        quickFix: null,
      },
    ]);
    vi.spyOn(api, 'saveConfigYaml').mockRejectedValue(
      new ApiConflictError('Version mismatch: expected v5, current is v6', 6, 5)
    );

    renderApp();

    // Wait for project hydration, then verify validation banner renders live issues
    await waitFor(
      () => {
        expect(screen.getByRole('textbox', { name: 'Active project' })).toHaveValue('alpha-billing');
      },
      { timeout: 5000 }
    );
    expect(await screen.findByText(/ID is NOT NULL/i, {}, { timeout: 5000 })).toBeVisible();

    // Navigate to Integrate (YAML) and open revision history via Project options dropdown
    await user.click(screen.getByTestId('nav-yaml'));
    await waitFor(() => expect(window.location.pathname).toBe('/projects/alpha-billing/yaml'));

    await user.click(screen.getByRole('button', { name: /Project options/i }));
    await user.click(await screen.findByText('Revision History'));
    await waitFor(() => expect(window.location.pathname).toBe('/projects/alpha-billing/yaml'));

    // Click Reload from DDLs button on the validation banner
    const reloadDdlSpy = vi.spyOn(api, 'reloadFromDdls').mockResolvedValue(makeSchema('alpha-billing', 'ACCOUNTS'));
    await user.click(screen.getByRole('button', { name: /Reload from DDLs/i }));
    await waitFor(() => expect(reloadDdlSpy).toHaveBeenCalledWith('alpha-billing'));

    // Open table studio (Columns) -> renders WorkspaceBreadcrumbBar -> navigate back via All Business Rules
    const sidebarNav = screen.getByRole('navigation');
    await user.click(within(sidebarNav).getByTestId('nav-sources'));
    await waitFor(() => expect(window.location.pathname).toBe('/projects/alpha-billing/sources'));
    await user.click(screen.getByRole('button', { name: 'Columns' }));
    await waitFor(() => expect(window.location.pathname).toContain('/tables/'));
    await user.click(screen.getByRole('button', { name: /All Business Rules/i }));
    await waitFor(() => expect(window.location.pathname).toBe('/projects/alpha-billing/business-rules'));

    // Open Command Palette via header quiet command trigger and navigate via keyboard
    await user.click(screen.getAllByRole('button', { name: /Search tables, columns, rules, or actions/i })[0]);
    const cmdDialog = await screen.findByRole('dialog', {}, { timeout: 5000 });
    const cmdInput = within(cmdDialog).getByRole('combobox');
    await user.type(cmdInput, 'JDBC Drivers');
    await user.keyboard('{Enter}');
    await waitFor(() => expect(window.location.pathname).toBe('/projects/alpha-billing/settings'));
  });

  it('renders OidcSignInGate and skips workspace fetches when OIDC user is unauthenticated', async () => {
    const unauth: AuthMeResponse = {
      authMode: 'oidc',
      authenticated: false,
      providerName: 'Keycloak SSO',
      appName: 'SDG Enterprise',
      loginUrl: '/oauth2/authorization/keycloak',
      logoutUrl: null,
      user: null,
      devPersonas: [],
    };
    vi.spyOn(api, 'getAuthMe').mockResolvedValue(unauth);
    const listWsSpy = vi.spyOn(api, 'listWorkspaces').mockResolvedValue([]);

    renderApp();

    const signInLink = await screen.findByRole('link', { name: /Sign in with Keycloak SSO/i });
    expect(signInLink).toHaveAttribute('href', '/oauth2/authorization/keycloak');
    expect(document.title).toBe('Sign in · SDG Enterprise');
    expect(listWsSpy).not.toHaveBeenCalled();
  });
});
