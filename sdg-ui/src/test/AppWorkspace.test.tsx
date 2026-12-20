import { MantineProvider } from '@mantine/core';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { App } from '../App';
import { api } from '../api';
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
    myRole: 'EDITOR',
    myPermissions: ['PROJECT_READ', 'PROJECT_EDIT', 'RUN_EXECUTE'],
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

  it('boots via React Query, selects initial workspace, switches projects, and opens Cmd+K palette', async () => {
    const user = userEvent.setup();
    const auth: AuthMeResponse = {
      authMode: 'dev',
      authenticated: true,
      providerName: 'Dev Mode',
      appName: 'SDG Studio',
      loginUrl: null,
      logoutUrl: null,
      user: {
        userId: 'u-1',
        email: 'editor@sdg.local',
        displayName: 'Casey Editor',
        groups: ['sdg-editors'],
        appAdmin: false,
        authMethod: 'dev',
        canCreateProject: true,
        canAccessAdminPortal: false,
        canManageApiTokens: true,
        globalPermissions: ['PROJECT_CREATE'],
      },
      devPersonas: [],
    };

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

    // Global Ctrl+K opens Command Palette dialog
    fireEvent.keyDown(window, { key: 'k', ctrlKey: true });
    expect(await screen.findByRole('dialog')).toBeVisible();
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
