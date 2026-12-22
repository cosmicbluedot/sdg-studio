import { AppShell, MantineProvider } from '@mantine/core';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import { AppHeader } from '../components/layout/AppHeader';
import { AppSidebar } from '../components/layout/AppSidebar';
import { ConflictResolutionModal } from '../components/layout/ConflictResolutionModal';
import { OidcSignInGate } from '../components/layout/OidcSignInGate';
import { UnsavedChangesBar } from '../components/layout/UnsavedChangesBar';
import { WorkspaceBreadcrumbBar } from '../components/layout/WorkspaceBreadcrumbBar';
import type { ProjectConfig, TableDef } from '../types';

const TABLES: TableDef[] = [
  {
    id: { dataSource: null, schema: 'CORE', name: 'USERS' },
    columns: [],
    primaryKeyColumns: ['ID'],
    foreignKeys: [],
    checkConstraints: [],
  },
  {
    id: { dataSource: null, schema: 'CORE', name: 'ORDERS' },
    columns: [],
    primaryKeyColumns: ['ID'],
    foreignKeys: [],
    checkConstraints: [],
  },
];

const CONFIG: ProjectConfig = {
  name: 'shop',
  dialect: 'POSTGRESQL',
  locale: 'en-US',
  seed: 42,
  defaultRows: 100,
  edgeCaseRate: 0.05,
  chunkCommitSize: 1000,
  ddlFiles: [],
  templates: { card: { type: 'PATTERN', mask: '####' } },
  tables: { 'CORE.ORDERS': { mode: 'GENERATE', columns: {}, rowInvariants: [{ expression: 'true' }] } },
  masking: { tables: { 'CORE.USERS': { EMAIL: 'EMAIL' } } },
};

describe('Layout Components', () => {
  it('ConflictResolutionModal handles Reload Latest and Overwrite Anyway', async () => {
    const onClose = vi.fn();
    const onReload = vi.fn().mockResolvedValue(undefined);
    const onForce = vi.fn().mockResolvedValue(undefined);
    const conflict = { message: 'Version mismatch', currentVersion: 5, pendingKind: 'config' as const };

    render(
      <MantineProvider env="test">
        <ConflictResolutionModal
          conflict={conflict}
          onClose={onClose}
          onReloadLatest={onReload}
          onForceSave={onForce}
        />
      </MantineProvider>
    );

    expect(screen.getByText('Version mismatch')).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: 'Reload Latest' }));
    await waitFor(() => expect(onReload).toHaveBeenCalledTimes(1));

    fireEvent.click(screen.getByRole('button', { name: 'Overwrite Anyway' }));
    await waitFor(() => expect(onForce).toHaveBeenCalledWith(conflict));
  });

  it('OidcSignInGate renders provider sign-in link', () => {
    render(
      <MantineProvider env="test">
        <OidcSignInGate
          appBrandName="SDG Studio"
          authMe={{
            authMode: 'oidc',
            authenticated: false,
            providerName: 'Keycloak',
            loginUrl: '/oauth2/keycloak',
            logoutUrl: null,
            user: null,
            devPersonas: [],
          }}
        />
      </MantineProvider>
    );
    expect(screen.getByRole('link', { name: /Sign in with Keycloak/i })).toHaveAttribute('href', '/oauth2/keycloak');
  });

  it('UnsavedChangesBar invokes undo, review diff, discard, and save', () => {
    const onUndo = vi.fn();
    const onDiff = vi.fn();
    const onDiscard = vi.fn();
    const onSave = vi.fn();

    render(
      <MantineProvider env="test">
        <UnsavedChangesBar
          activeWs="shop"
          isYamlContext={false}
          undoCount={3}
          saving={false}
          onUndo={onUndo}
          onReviewDiff={onDiff}
          onDiscard={onDiscard}
          onSave={onSave}
        />
      </MantineProvider>
    );

    fireEvent.click(screen.getByRole('button', { name: 'Undo' }));
    fireEvent.click(screen.getByRole('button', { name: 'Review diff' }));
    fireEvent.click(screen.getByRole('button', { name: 'Discard Changes' }));
    fireEvent.click(screen.getByRole('button', { name: /Save Changes/i }));
    expect(onUndo).toHaveBeenCalledTimes(1);
    expect(onDiff).toHaveBeenCalledTimes(1);
    expect(onDiscard).toHaveBeenCalledTimes(1);
    expect(onSave).toHaveBeenCalledTimes(1);
  });

  it('WorkspaceBreadcrumbBar switches tables and triggers back / sources / business rules', () => {
    const onBack = vi.fn();
    const onSources = vi.fn();
    const onSwitch = vi.fn();
    const onRules = vi.fn();
    const onPreview = vi.fn();

    render(
      <MantineProvider env="test">
        <WorkspaceBreadcrumbBar
          activeWs="shop"
          section="rules"
          selectedTable="CORE.ORDERS"
          tables={TABLES}
          backLabel="Schema"
          currentLabel="CORE.ORDERS"
          onGoBack={onBack}
          onGoSources={onSources}
          onSwitchTable={onSwitch}
          onOpenBusinessRules={onRules}
          onOpenLivePreview={onPreview}
        />
      </MantineProvider>
    );

    fireEvent.click(screen.getByRole('button', { name: /Back to Schema/i }));
    fireEvent.click(screen.getByText('Tables'));
    fireEvent.click(screen.getByRole('button', { name: 'Preview Rows' }));
    fireEvent.click(screen.getByRole('button', { name: 'All Business Rules' }));
    fireEvent.click(screen.getByRole('textbox', { name: 'Switch active table' }));
    fireEvent.click(screen.getByRole('option', { name: 'CORE.USERS' }));
    expect(onBack).toHaveBeenCalledTimes(1);
    expect(onSources).toHaveBeenCalledTimes(1);
    expect(onPreview).toHaveBeenCalledTimes(1);
    expect(onRules).toHaveBeenCalledTimes(1);
    expect(onSwitch).toHaveBeenCalledWith('CORE.USERS');
  });

  it('AppSidebar and AppHeader navigate sections, switch dev personas, and open header actions', async () => {
    const onNav = vi.fn();
    const onOpenYaml = vi.fn();
    const onOpenSettings = vi.fn();
    const onSwitchPersona = vi.fn();
    const onOpenAdmin = vi.fn();
    const onOpenAccess = vi.fn();
    const onOpenSmart = vi.fn();
    const onOpenPreview = vi.fn();
    const onOpenNew = vi.fn();

    render(
      <MantineProvider env="test">
        <AppShell header={{ height: 52 }} navbar={{ width: 220, breakpoint: 'sm' }}>
          <AppHeader
            appBrandName="SDG Studio"
            colorScheme="dark"
            onToggleColorScheme={vi.fn()}
            workspaces={[
              {
                name: 'shop',
                dialect: 'POSTGRESQL',
                seed: 1,
                ddlFileCount: 1,
                tableCount: 2,
                dataSourceCount: 2,
                ddlFiles: [],
                dataSources: [],
                sample: true,
                myRole: 'PROJECT_ADMIN',
              },
            ]}
            activeWs="shop"
            activeSummary={{
              name: 'shop',
              dialect: 'POSTGRESQL',
              seed: 1,
              ddlFileCount: 1,
              tableCount: 2,
              dataSourceCount: 2,
              ddlFiles: [],
              dataSources: [],
              sample: true,
            }}
            projectSelectData={[{ group: 'Projects', items: [{ value: 'shop', label: 'shop' }] }]}
            isMultiDs
            dataSourceCount={2}
            projectVersion={4}
            storageEngine="PostgreSQL"
            tableCount={2}
            section="rules"
            authMe={{
              authMode: 'dev',
              authenticated: true,
              providerName: 'Dev',
              loginUrl: null,
              logoutUrl: null,
              user: {
                userId: 'u1',
                email: 'admin@local',
                displayName: 'Admin Dev',
                authMethod: 'dev',
                appAdmin: true,
                groups: [],
                canCreateProject: true,
                canAccessAdminPortal: true,
                canManageApiTokens: true,
              },
              devPersonas: [
                {
                  id: 'p1',
                  email: 'admin@local',
                  displayName: 'Admin Dev',
                  roleBadge: 'APP_ADMIN',
                  description: 'Admin',
                  appAdmin: true,
                  groups: [],
                },
                {
                  id: 'p2',
                  email: 'qa@local',
                  displayName: 'QA Runner',
                  roleBadge: 'RUNNER',
                  description: 'QA',
                  appAdmin: false,
                  groups: ['qa'],
                },
              ],
            }}
            openAuthMode={false}
            activeUserRole="APP_ADMIN"
            canEditActive
            canCreateProjects
            onGoHome={vi.fn()}
            onSwitchProject={vi.fn()}
            onOpenVersionHistory={vi.fn()}
            onOpenCommandPalette={vi.fn()}
            onOpenLivePreview={onOpenPreview}
            onOpenSmartRules={onOpenSmart}
            onOpenNewProject={onOpenNew}
            onSwitchDevPersona={onSwitchPersona}
            onOpenAdminPortal={onOpenAdmin}
            onOpenAccessControl={onOpenAccess}
            onLogout={vi.fn()}
          />
          <AppSidebar
            section="rules"
            tableCount={2}
            activeTableDef={TABLES[1]}
            config={CONFIG}
            projectRunCount={3}
            resizingSidebar={false}
            onStartSidebarResize={vi.fn()}
            onNavigate={onNav}
            onOpenYaml={onOpenYaml}
            onOpenSettings={onOpenSettings}
          />
        </AppShell>
      </MantineProvider>
    );

    // Sidebar navigation links
    fireEvent.click(screen.getByText('Graph'));
    fireEvent.click(screen.getByText('Rules'));
    fireEvent.click(screen.getByText('Templates'));
    fireEvent.click(screen.getByText('Integrate'));
    fireEvent.click(screen.getByText('Runs'));
    fireEvent.click(screen.getByText('Migrate'));
    fireEvent.click(screen.getByText('Settings'));
    expect(onNav).toHaveBeenCalledWith('diagram');
    expect(onNav).toHaveBeenCalledWith('copy-mask');
    expect(onOpenYaml).toHaveBeenCalledTimes(1);
    expect(onOpenSettings).toHaveBeenCalledTimes(1);
    expect(screen.getByText('1 PII')).toBeVisible();

    // Header actions & user persona menu
    fireEvent.click(screen.getByRole('button', { name: 'Live Preview' }));
    fireEvent.click(screen.getByRole('button', { name: 'Auto-Configure' }));
    fireEvent.click(screen.getByRole('button', { name: 'New Project' }));
    expect(onOpenPreview).toHaveBeenCalledTimes(1);
    expect(onOpenSmart).toHaveBeenCalledTimes(1);
    expect(onOpenNew).toHaveBeenCalledTimes(1);

    fireEvent.click(screen.getByRole('button', { name: /Admin Dev/i }));
    fireEvent.click(await screen.findByText('QA Runner'));
    expect(onSwitchPersona).toHaveBeenCalledWith('qa@local');

    fireEvent.click(screen.getByRole('button', { name: /Admin Dev/i }));
    fireEvent.click(await screen.findByText('Platform Admin Portal'));
    expect(onOpenAdmin).toHaveBeenCalledTimes(1);
  });
});
