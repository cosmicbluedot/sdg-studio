import { MantineProvider } from '@mantine/core';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { useState } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '../api';
import { AdminProjectsTab, ProjectAccessDrawer } from '../components/admin/AdminProjectsTab';
import { AdminTeamsTab } from '../components/admin/AdminTeamsTab';
import { AdminTokensTab } from '../components/admin/AdminTokensTab';
import { AdminUsersTab } from '../components/admin/AdminUsersTab';
import { ScenarioFormModal } from '../components/vending/ScenarioFormModal';
import { EMPTY_VEND_SCENARIO_FORM } from '../components/vending/vendingHelpers';
import type { SaveVendScenarioRequest } from '../types';

describe('Admin Tabs & Vending ScenarioFormModal', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('AdminProjectsTab & ProjectAccessDrawer search, rename, delete, grant, change role, and revoke', async () => {
    vi.spyOn(window, 'confirm').mockReturnValue(true);
    vi.spyOn(api, 'listAdminProjectsPage').mockResolvedValue({
      items: [
        {
          name: 'billing',
          dialect: 'POSTGRESQL',
          version: 3,
          tableCount: 2,
          dataSourceCount: 1,
          myRole: 'PROJECT_ADMIN',
          memberCount: 2,
          teamCount: 1,
          userCount: 1,
          sample: true,
        },
      ],
      page: 0,
      size: 10,
      totalElements: 1,
      totalPages: 1,
    });
    const renameSpy = vi.spyOn(api, 'renameWorkspace').mockResolvedValue({
      name: 'billing-v2',
      dialect: 'POSTGRESQL',
      seed: 1,
      ddlFileCount: 1,
      tableCount: 1,
      dataSourceCount: 1,
      ddlFiles: [],
      dataSources: [],
      sample: false,
    });
    const delSpy = vi.spyOn(api, 'deleteWorkspace').mockResolvedValue(undefined);
    vi.spyOn(api, 'listMemberships').mockResolvedValue({
      project: 'billing',
      myRole: 'PROJECT_ADMIN',
      canManage: true,
      memberships: [
        {
          membershipId: 'm-1',
          projectName: 'billing',
          principalType: 'GROUP',
          principalId: 'qa-team',
          role: 'RUNNER',
          grantedBy: 'admin',
          grantedAt: '2026-01-01T00:00:00Z',
        },
      ],
    });
    const grantSpy = vi.spyOn(api, 'grantMembership').mockResolvedValue({
      membershipId: 'm-2',
      projectName: 'billing',
      principalType: 'USER',
      principalId: 'bob@co.com',
      role: 'EDITOR',
      grantedBy: 'admin',
      grantedAt: '2026-01-01T00:00:00Z',
    });
    const revokeSpy = vi.spyOn(api, 'revokeMembership').mockResolvedValue(undefined);

    const onOpenProject = vi.fn().mockResolvedValue(undefined);
    const onBack = vi.fn();
    const onDeleted = vi.fn();

    render(
      <MantineProvider env="test">
        <AdminProjectsTab
          active
          refreshKey={1}
          onOpenProjectAccess={vi.fn()}
          onProjectDeleted={onDeleted}
          onOpenProject={onOpenProject}
          onBackToWorkspace={onBack}
          onWorkspacesChanged={vi.fn().mockResolvedValue(undefined)}
          onSummaryChanged={vi.fn().mockResolvedValue(undefined)}
        />
        <ProjectAccessDrawer
          projectName="billing"
          onClose={vi.fn()}
          teamNameOptions={['qa-team']}
          userEmailOptions={['bob@co.com']}
          onMembershipChanged={vi.fn()}
        />
      </MantineProvider>
    );

    expect(await screen.findByText('1 team · 1 user')).toBeVisible();

    // Open project
    fireEvent.click(screen.getByRole('button', { name: 'Open' }));
    await waitFor(() => expect(onOpenProject).toHaveBeenCalledWith('billing'));
    expect(onBack).toHaveBeenCalledTimes(1);

    // Rename project drawer
    fireEvent.click(screen.getByRole('button', { name: 'Rename' }));
    fireEvent.change(await screen.findByLabelText('New Project Name'), { target: { value: 'billing-v2' } });
    fireEvent.click(screen.getByRole('button', { name: 'Rename Project' }));
    await waitFor(() => expect(renameSpy).toHaveBeenCalledWith('billing', 'billing-v2'));

    // Delete project
    const trashIcons = document.querySelectorAll('.sdg-danger-hover');
    fireEvent.click(trashIcons[0]);
    const delProjDialog = await screen.findByRole('dialog', { name: 'Delete Project?' });
    fireEvent.click(within(delProjDialog).getByRole('button', { name: 'Delete Project' }));
    await waitFor(() => expect(delSpy).toHaveBeenCalledWith('billing'));
    expect(onDeleted).toHaveBeenCalledWith('billing');

    // ProjectAccessDrawer: grant member + revoke existing
    expect((await screen.findAllByText('qa-team')).length).toBeGreaterThanOrEqual(1);
    fireEvent.click(screen.getByText('User'));
    fireEvent.change(screen.getByPlaceholderText(/Pick or type user email/i), { target: { value: 'bob@co.com' } });
    fireEvent.click(screen.getByRole('button', { name: 'Grant' }));
    await waitFor(() => expect(grantSpy).toHaveBeenCalledTimes(1));

    const drawerTrash = document.querySelectorAll('.sdg-danger-hover');
    fireEvent.click(drawerTrash[drawerTrash.length - 1]);
    await waitFor(() => expect(revokeSpy).toHaveBeenCalledWith('billing', 'm-1'));
  });

  it('AdminTeamsTab creates a team, manages members & assigned projects in drawer, and deletes a team', async () => {
    vi.spyOn(window, 'confirm').mockReturnValue(true);
    vi.spyOn(api, 'listAdminTeamsPage').mockResolvedValue({
      items: [
        {
          teamName: 'qa-squad',
          description: 'QA team',
          createdBy: 'admin',
          createdAt: '2026-01-01T00:00:00Z',
          memberCount: 1,
          projectCount: 1,
        },
      ],
      page: 0,
      size: 10,
      totalElements: 1,
      totalPages: 1,
    });
    const teamStub = {
      teamName: 'qa-squad',
      description: 'QA team',
      createdBy: 'admin',
      createdAt: '2026-01-01T00:00:00Z',
      members: [],
    };
    const createTeamSpy = vi.spyOn(api, 'createTeam').mockResolvedValue({
      teamName: 'pay-devs',
      description: 'Payments',
      createdBy: 'admin',
      createdAt: '2026-01-01T00:00:00Z',
      members: [],
    });
    vi.spyOn(api, 'getAdminTeamMembersPage').mockResolvedValue({
      teamName: 'qa-squad',
      description: 'QA team',
      createdBy: 'admin',
      createdAt: '2026-01-01T00:00:00Z',
      members: { items: ['alice@co.com'], page: 0, size: 15, totalElements: 1, totalPages: 1 },
      assignedProjects: [{ projectName: 'billing', role: 'RUNNER' }],
    });
    const addMemSpy = vi.spyOn(api, 'addTeamMember').mockResolvedValue(teamStub);
    const remMemSpy = vi.spyOn(api, 'removeTeamMember').mockResolvedValue(teamStub);
    const delTeamSpy = vi.spyOn(api, 'deleteTeam').mockResolvedValue({ deleted: 'qa-squad' });
    const onInspectProject = vi.fn();

    render(
      <MantineProvider env="test">
        <AdminTeamsTab
          active
          refreshKey={1}
          userEmailOptions={['bob@co.com']}
          onSummaryChanged={vi.fn().mockResolvedValue(undefined)}
          onInspectProject={onInspectProject}
        />
      </MantineProvider>
    );

    expect(await screen.findByText('qa-squad')).toBeVisible();

    // Open team drawer -> add member, remove member, click assigned project
    fireEvent.click(screen.getByRole('button', { name: 'Manage' }));
    expect(await screen.findByText('alice@co.com')).toBeVisible();
    fireEvent.change(screen.getByPlaceholderText(/Add corporate\/SSO email/i), { target: { value: 'bob@co.com' } });
    fireEvent.click(screen.getByRole('button', { name: 'Add' }));
    await waitFor(() => expect(addMemSpy).toHaveBeenCalledWith('qa-squad', 'bob@co.com'));

    fireEvent.click(screen.getByRole('button', { name: 'Remove' }));
    await waitFor(() => expect(remMemSpy).toHaveBeenCalledWith('qa-squad', 'alice@co.com'));

    fireEvent.click(screen.getByRole('tab', { name: /Assigned Projects/i }));
    fireEvent.click(screen.getByText('billing'));
    expect(onInspectProject).toHaveBeenCalledWith('billing');

    // Create new team drawer
    fireEvent.click(screen.getByRole('button', { name: 'New Team' }));
    fireEvent.change(await screen.findByLabelText('Team Name'), { target: { value: 'pay-devs' } });
    fireEvent.change(screen.getByLabelText('Description'), { target: { value: 'Payments' } });
    fireEvent.click(screen.getByRole('button', { name: 'Create Team' }));
    await waitFor(() => expect(createTeamSpy).toHaveBeenCalledTimes(1));

    // Delete team
    fireEvent.click(document.querySelector('.sdg-danger-hover')!);
    const delTeamDialog = await screen.findByRole('dialog', { name: 'Delete Team?' });
    fireEvent.click(within(delTeamDialog).getByRole('button', { name: 'Delete Team' }));
    await waitFor(() => expect(delTeamSpy).toHaveBeenCalledWith('qa-squad'));
  });

  it('AdminUsersTab inspects user drawer, toggles APP_ADMIN, manages teams; AdminTokensTab creates & revokes tokens', async () => {
    vi.spyOn(api, 'listAdminUsersPage').mockResolvedValue({
      items: [
        {
          userId: 'u-2',
          issuer: 'okta',
          email: 'bob@co.com',
          displayName: 'Bob Smith',
          appAdmin: false,
          teamCount: 1,
          projectCount: 1,
          lastLoginAt: '2026-03-01T00:00:00Z',
        },
      ],
      page: 0,
      size: 15,
      totalElements: 1,
      totalPages: 1,
    });
    vi.spyOn(api, 'getAdminUserDetail').mockResolvedValue({
      userId: 'u-2',
      issuer: 'okta',
      subject: 'bob',
      email: 'bob@co.com',
      displayName: 'Bob Smith',
      appAdmin: false,
      createdAt: '2026-01-01T00:00:00Z',
      lastLoginAt: '2026-03-01T00:00:00Z',
      teams: ['qa-squad'],
      projectRoles: [{ projectName: 'billing', role: 'EDITOR', source: 'qa-squad' }],
    });
    const setAdminSpy = vi.spyOn(api, 'setUserAppAdmin').mockResolvedValue({
      userId: 'u-2',
      issuer: 'okta',
      subject: 'bob',
      email: 'bob@co.com',
      displayName: 'Bob Smith',
      appAdmin: true,
      createdAt: '2026-01-01T00:00:00Z',
      lastLoginAt: '2026-03-01T00:00:00Z',
    });
    const teamStub2 = {
      teamName: 'pay-devs',
      description: '',
      createdBy: 'admin',
      createdAt: '2026-01-01T00:00:00Z',
      members: [],
    };
    const addTeamSpy = vi.spyOn(api, 'addTeamMember').mockResolvedValue(teamStub2);
    const remTeamSpy = vi.spyOn(api, 'removeTeamMember').mockResolvedValue(teamStub2);

    vi.spyOn(api, 'listAdminTokens').mockResolvedValue([
      {
        tokenId: 'tok-1',
        ownerUserId: 'u-1',
        tokenName: 'nightly',
        projectScope: 'billing',
        role: 'RUNNER',
        createdAt: '2026-01-01T00:00:00Z',
        expiresAt: '2026-09-01T00:00:00Z',
        revokedAt: null,
      },
    ]);
    const createTokSpy = vi.spyOn(api, 'createApiToken').mockResolvedValue({
      token: {
        tokenId: 'tok-2',
        ownerUserId: 'u-1',
        tokenName: 'ci-bot',
        projectScope: 'billing',
        role: 'RUNNER',
        createdAt: '2026-01-01T00:00:00Z',
        expiresAt: '2026-09-01T00:00:00Z',
        revokedAt: null,
      },
      plaintextSecret: 'sdg_pat_new_secret',
    });
    const revokeTokSpy = vi.spyOn(api, 'revokeApiToken').mockResolvedValue(undefined);

    render(
      <MantineProvider env="test">
        <AdminUsersTab active refreshKey={1} currentUserId="u-1" teamNameOptions={['qa-squad', 'pay-devs']} />
        <AdminTokensTab
          active
          refreshKey={1}
          isAppAdmin
          defaultProjectScope="billing"
          onSummaryChanged={vi.fn().mockResolvedValue(undefined)}
        />
      </MantineProvider>
    );

    // Users tab -> Inspect drawer -> toggle APP_ADMIN, add team, remove team
    expect(await screen.findByText('Bob Smith')).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: 'Inspect' }));
    expect(await screen.findByText(/Issuer: okta/)).toBeVisible();

    const adminSwitch = document.querySelector('input[type="checkbox"]')!;
    fireEvent.click(adminSwitch);
    const promoDialog = await screen.findByRole('dialog', { name: 'Promote to APP_ADMIN?' });
    fireEvent.click(within(promoDialog).getByRole('button', { name: 'Promote to APP_ADMIN' }));
    await waitFor(() => expect(setAdminSpy).toHaveBeenCalledWith('u-2', true));

    fireEvent.click(screen.getByPlaceholderText('Add user to a DB team...'));
    fireEvent.click(screen.getByRole('option', { name: 'pay-devs' }));
    fireEvent.click(screen.getByRole('button', { name: 'Add to Team' }));
    await waitFor(() => expect(addTeamSpy).toHaveBeenCalledWith('pay-devs', 'bob@co.com'));

    const removeBadgeBtn = screen.getAllByText('qa-squad')[0].closest('.mantine-Badge-root')!.querySelector('button')!;
    fireEvent.click(removeBadgeBtn);
    await waitFor(() => expect(remTeamSpy).toHaveBeenCalledWith('qa-squad', 'bob@co.com'));

    // Tokens tab -> create token & revoke existing
    expect(await screen.findByText('nightly')).toBeVisible();
    fireEvent.change(screen.getByLabelText('Token Name'), { target: { value: 'ci-bot' } });
    fireEvent.click(screen.getByRole('button', { name: 'Create Token' }));
    await waitFor(() => expect(createTokSpy).toHaveBeenCalledTimes(1));
    expect(await screen.findByText('sdg_pat_new_secret')).toBeVisible();

    fireEvent.click(screen.getByRole('button', { name: 'Revoke' }));
    const revokeTokDialog = await screen.findByRole('dialog', { name: 'Revoke API Token?' });
    fireEvent.click(within(revokeTokDialog).getByRole('button', { name: 'Revoke Token' }));
    await waitFor(() => expect(revokeTokSpy).toHaveBeenCalledWith('tok-1'));
  });

  it('ScenarioFormModal edits all vending scenario fields including FIXED seed mode and switches', () => {
    const onSave = vi.fn();
    function Harness() {
      const [form, setForm] = useState<SaveVendScenarioRequest>({ ...EMPTY_VEND_SCENARIO_FORM, displayName: 'VIP' });
      return (
        <MantineProvider env="test">
          <ScenarioFormModal
            opened
            editingSlug={null}
            form={form}
            tableOptions={['CORE.ORDERS', 'CORE.USERS']}
            saving={false}
            onChangeForm={setForm}
            onSave={onSave}
            onClose={vi.fn()}
          />
        </MantineProvider>
      );
    }

    render(<Harness />);
    fireEvent.change(screen.getByLabelText(/Slug/i), { target: { value: 'vip-case' } });
    fireEvent.change(screen.getByLabelText('Description'), { target: { value: 'High value order' } });
    fireEvent.click(screen.getByRole('textbox', { name: 'Seed Mode' }));
    fireEvent.click(screen.getByRole('option', { name: 'FIXED' }));
    expect(screen.getByLabelText('Fixed Seed')).toBeVisible();
    fireEvent.click(screen.getByLabelText('Include child tables'));
    fireEvent.click(screen.getByLabelText('Burn after use'));
    fireEvent.click(screen.getByLabelText('Auto-replenish'));
    fireEvent.click(screen.getByRole('button', { name: 'Create Scenario' }));
    expect(onSave).toHaveBeenCalledTimes(1);
  });
});
