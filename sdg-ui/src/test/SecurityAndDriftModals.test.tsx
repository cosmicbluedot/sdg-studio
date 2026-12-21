import { MantineProvider } from '@mantine/core';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '../api';
import { AccessControlModal } from '../components/modals/AccessControlModal';
import { AutoPiiModal } from '../components/modals/AutoPiiModal';
import { RevisionHistoryModal } from '../components/modals/RevisionHistoryModal';
import { SchemaDriftModal } from '../components/modals/SchemaDriftModal';
import type { ProjectConfig, SchemaDiff } from '../types';

const CONFIG: ProjectConfig = {
  name: 'billing',
  dialect: 'POSTGRESQL',
  locale: 'en-US',
  seed: 42,
  defaultRows: 100,
  edgeCaseRate: 0.05,
  chunkCommitSize: 1000,
  ddlFiles: [],
  tables: {},
};

describe('Security & Drift Modals', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('AccessControlModal grants/revokes memberships and creates/revokes API tokens', async () => {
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
    vi.spyOn(api, 'listApiTokens').mockResolvedValue([
      {
        tokenId: 't-1',
        ownerUserId: 'u1',
        tokenName: 'ci-runner',
        projectScope: 'billing',
        role: 'RUNNER',
        createdAt: '2026-01-01T00:00:00Z',
        expiresAt: '2026-06-01T00:00:00Z',
        revokedAt: null,
      },
      {
        tokenId: 't-2',
        ownerUserId: 'u1',
        tokenName: 'old-tok',
        projectScope: null,
        role: 'VIEWER',
        createdAt: '2026-01-01T00:00:00Z',
        expiresAt: null,
        revokedAt: '2026-02-01T00:00:00Z',
      },
    ]);
    const grantSpy = vi.spyOn(api, 'grantMembership').mockResolvedValue({
      membershipId: 'm-2',
      projectName: 'billing',
      principalType: 'USER',
      principalId: 'alice@co.com',
      role: 'EDITOR',
      grantedBy: 'admin',
      grantedAt: '2026-01-02T00:00:00Z',
    });
    const revokeMemSpy = vi.spyOn(api, 'revokeMembership').mockResolvedValue(undefined);
    const createTokSpy = vi.spyOn(api, 'createApiToken').mockResolvedValue({
      token: {
        tokenId: 't-3',
        ownerUserId: 'u1',
        tokenName: 'gha-bot',
        projectScope: 'billing',
        role: 'RUNNER',
        createdAt: '2026-01-01T00:00:00Z',
        expiresAt: '2026-07-01T00:00:00Z',
        revokedAt: null,
      },
      plaintextSecret: 'sdg_pat_secret_xyz',
    });
    const revokeTokSpy = vi.spyOn(api, 'revokeApiToken').mockResolvedValue(undefined);

    render(
      <MantineProvider env="test">
        <AccessControlModal
          opened
          workspace="billing"
          authMe={{
            authMode: 'oidc',
            authenticated: true,
            providerName: 'OIDC',
            loginUrl: null,
            logoutUrl: null,
            user: {
              userId: 'u1',
              email: 'admin@co.com',
              displayName: 'Admin',
              authMethod: 'oidc',
              appAdmin: true,
              groups: [],
              canCreateProject: true,
              canAccessAdminPortal: true,
              canManageApiTokens: true,
            },
            devPersonas: [],
          }}
          onClose={vi.fn()}
        />
      </MantineProvider>
    );

    const dialog = await screen.findByRole('dialog');
    expect(await within(dialog).findByText('qa-team')).toBeVisible();

    // Grant membership to a User Email
    fireEvent.click(within(dialog).getByText('User Email'));
    fireEvent.change(within(dialog).getByRole('textbox', { name: 'User Email' }), {
      target: { value: 'alice@co.com' },
    });
    fireEvent.click(within(dialog).getByRole('button', { name: 'Grant Access' }));
    await waitFor(() => expect(grantSpy).toHaveBeenCalledTimes(1));

    // Revoke membership
    fireEvent.click(dialog.querySelector('.sdg-danger-hover')!);
    await waitFor(() => expect(revokeMemSpy).toHaveBeenCalledWith('billing', 'm-1'));

    // Switch to Scoped API Tokens tab, create token, reveal secret, revoke existing
    fireEvent.click(within(dialog).getByRole('tab', { name: /Scoped API Tokens/i }));
    fireEvent.change(within(dialog).getByLabelText('Token Name'), { target: { value: 'gha-bot' } });
    fireEvent.click(within(dialog).getByRole('button', { name: 'Create Token' }));
    await waitFor(() => expect(createTokSpy).toHaveBeenCalledTimes(1));
    expect(await within(dialog).findByText('sdg_pat_secret_xyz')).toBeVisible();

    fireEvent.click(within(dialog).getByRole('button', { name: 'Revoke' }));
    await waitFor(() => expect(revokeTokSpy).toHaveBeenCalledWith('t-1'));
  });

  it('AutoPiiModal scans, filters by tier/search, toggles selection, and applies rules to draft', async () => {
    const scanSpy = vi
      .spyOn(api, 'scanPii')
      .mockResolvedValueOnce({
        findings: [
          {
            table: 'CORE.USERS',
            column: 'SSN',
            category: 'GOV_ID',
            sensitivity: 'HIGH',
            confidence: 0.98,
            source: 'NAME_AND_CONTENT',
            strategy: 'FPE_SSN',
            suggestedGeneratorType: 'FAKER',
            suggestedProvider: 'id.testSsn',
            reason: 'Matched SSN pattern',
          },
          {
            table: 'CORE.USERS',
            column: 'EMAIL',
            category: 'CONTACT',
            sensitivity: 'MEDIUM',
            confidence: 0.9,
            source: 'CONTENT',
            strategy: 'EMAIL',
            suggestedGeneratorType: 'RANGE',
            reason: 'Email format',
          },
          {
            table: 'CORE.USERS',
            column: 'CITY',
            category: 'LOCATION',
            sensitivity: 'LOW',
            confidence: 0.6,
            source: 'NAME',
            strategy: 'CITY',
            reason: 'Column name',
          },
        ],
      })
      .mockRejectedValueOnce(new Error('Scan timeout'));
    const applySpy = vi.spyOn(api, 'applyPii').mockResolvedValue({
      config: CONFIG,
      issues: [],
      generationRulesAdded: 2,
      maskingRulesAdded: 2,
      details: [],
    });
    const onApply = vi.fn();
    const onClose = vi.fn();

    render(
      <MantineProvider env="test">
        <AutoPiiModal opened workspace="billing" config={CONFIG} canEdit onApplyDraft={onApply} onClose={onClose} />
      </MantineProvider>
    );

    const dialog = await screen.findByRole('dialog');
    expect(await within(dialog).findByText('SSN')).toBeVisible();
    expect(within(dialog).getByText(/Apply Selected \(2\)/)).toBeVisible();

    // Filter by search & tier
    fireEvent.change(within(dialog).getByPlaceholderText(/Filter by table/i), { target: { value: 'SSN' } });
    expect(within(dialog).queryByText('CITY')).not.toBeInTheDocument();
    fireEvent.change(within(dialog).getByPlaceholderText(/Filter by table/i), { target: { value: '' } });
    fireEvent.click(within(dialog).getByText('Low (1)'));
    fireEvent.click(within(dialog).getByLabelText('Select CORE.USERS.CITY'));
    fireEvent.click(within(dialog).getByText('All (3)'));
    fireEvent.click(within(dialog).getByLabelText('Select all visible PII findings'));
    fireEvent.click(within(dialog).getByLabelText('Select all visible PII findings'));

    // Toggle switches and Apply
    fireEvent.click(within(dialog).getByLabelText('Overwrite existing rules'));
    fireEvent.click(within(dialog).getByRole('button', { name: /Apply Selected \(3\)/i }));
    await waitFor(() => expect(applySpy).toHaveBeenCalledTimes(1));
    expect(onApply).toHaveBeenCalledTimes(1);
    expect(onClose).toHaveBeenCalledTimes(1);

    // Re-scan failure branch
    fireEvent.click(within(dialog).getByRole('button', { name: 'Re-scan' }));
    await waitFor(() => expect(scanSpy).toHaveBeenCalledTimes(2));
    expect(await within(dialog).findByRole('alert')).toHaveTextContent(/Scan timeout/);
  });

  it('RevisionHistoryModal lists revisions, previews YAML, restores a revision, and shows audit trail', async () => {
    vi.spyOn(api, 'listRevisions').mockResolvedValue([
      {
        revisionId: 'r2',
        projectName: 'billing',
        revNo: 2,
        contentHash: 'aaaa1111bbbb2222',
        changeSummary: 'Second save',
        createdBy: 'alice',
        createdAt: '2026-03-02T00:00:00Z',
      },
      {
        revisionId: 'r1',
        projectName: 'billing',
        revNo: 1,
        contentHash: 'cccc3333dddd4444',
        changeSummary: 'First save',
        createdBy: 'bob',
        createdAt: '2026-03-01T00:00:00Z',
      },
    ]);
    vi.spyOn(api, 'listWorkspaceAudit').mockResolvedValue([
      {
        eventId: 'e1',
        occurredAt: '2026-03-02T00:00:00Z',
        actorId: 'u1',
        actorEmail: 'alice@co.com',
        action: 'COPY_MASK_RUN',
        projectName: 'billing',
        targetEnv: 'qa',
        metadata: { rows: 10 },
      },
      {
        eventId: 'e2',
        occurredAt: '2026-03-01T00:00:00Z',
        actorId: 'u2',
        actorEmail: null,
        action: 'PROJECT_DELETE_FAILED',
        projectName: 'billing',
        targetEnv: null,
        metadata: {},
      },
    ]);
    vi.spyOn(api, 'getRevision')
      .mockResolvedValueOnce({
        revisionId: 'r2',
        projectName: 'billing',
        revNo: 2,
        contentHash: 'aaaa1111bbbb2222',
        changeSummary: 'Second save',
        createdBy: 'alice',
        createdAt: '2026-03-02T00:00:00Z',
        configYaml: 'version: 2',
      })
      .mockResolvedValueOnce({
        revisionId: 'r1',
        projectName: 'billing',
        revNo: 1,
        contentHash: 'cccc3333dddd4444',
        changeSummary: 'First save',
        createdBy: 'bob',
        createdAt: '2026-03-01T00:00:00Z',
        configYaml: 'version: 1',
      });
    const restoreSpy = vi.spyOn(api, 'restoreRevision').mockResolvedValue({ data: CONFIG, version: 3 });
    const onRestored = vi.fn().mockResolvedValue(undefined);
    const onClose = vi.fn();

    render(
      <MantineProvider env="test">
        <RevisionHistoryModal
          opened
          workspace="billing"
          currentVersion={2}
          storageMode="database"
          storageEngine="PostgreSQL"
          canRestore
          canViewAudit
          onClose={onClose}
          onRestored={onRestored}
        />
      </MantineProvider>
    );

    const dialog = await screen.findByRole('dialog');
    expect(await within(dialog).findByText('Second save')).toBeVisible();

    // Switch to Audit Trail tab
    fireEvent.click(within(dialog).getByRole('tab', { name: /Audit Trail \(2\)/i }));
    expect(within(dialog).getByText('COPY_MASK_RUN')).toBeVisible();
    expect(within(dialog).getByText('PROJECT_DELETE_FAILED')).toBeVisible();

    // Back to Revisions, click v1, and restore
    fireEvent.click(within(dialog).getByRole('tab', { name: /Revisions \(2\)/i }));
    fireEvent.click(within(dialog).getByText('First save'));
    expect(await within(dialog).findByText('version: 1')).toBeVisible();
    fireEvent.click(within(dialog).getByRole('button', { name: 'Restore v1' }));
    await waitFor(() => expect(restoreSpy).toHaveBeenCalledWith('billing', 1));
    expect(onRestored).toHaveBeenCalledWith(3);
    expect(onClose).toHaveBeenCalledTimes(1);
  });

  it('SchemaDriftModal analyzes drift impact and runs Auto-Heal Draft Rules', async () => {
    const diff: SchemaDiff = {
      addedTables: [{ dataSource: null, schema: 'CORE', name: 'NEW_TBL' }],
      removedTables: [{ dataSource: null, schema: 'CORE', name: 'OLD_TBL' }],
      columnChanges: [
        {
          tableId: { dataSource: null, schema: 'CORE', name: 'ORDERS' },
          columnName: 'LEGACY_CODE',
          kind: 'REMOVED',
          details: 'Column dropped',
          breaking: true,
        },
      ],
      constraintChanges: [
        {
          tableId: { dataSource: null, schema: 'CORE', name: 'ORDERS' },
          name: 'CK_STATUS',
          kind: 'MODIFIED',
          details: 'Added PENDING',
          breaking: false,
        },
      ],
      warnings: [],
      hasChanges: true,
      hasBreakingChanges: true,
    };
    vi.spyOn(api, 'analyzeDriftImpact').mockResolvedValue([
      {
        table: 'CORE.ORDERS',
        ruleKind: 'COLUMN_RULE',
        ruleName: 'LEGACY_CODE',
        column: 'LEGACY_CODE',
        severity: 'ERROR',
        reason: 'References removed column',
      },
    ]);
    const healSpy = vi.spyOn(api, 'autoHealDrift').mockResolvedValue({
      healedConfig: CONFIG,
      remainingIssues: [],
      actionsTaken: ['Removed orphaned rule on CORE.ORDERS.LEGACY_CODE'],
    });
    const onApplyHealed = vi.fn();
    const onClose = vi.fn();

    render(
      <MantineProvider env="test">
        <SchemaDriftModal
          workspace="billing"
          config={CONFIG}
          canEdit
          driftDiff={diff}
          onApplyHealed={onApplyHealed}
          onClose={onClose}
        />
      </MantineProvider>
    );

    const dialog = await screen.findByRole('dialog');
    expect(within(dialog).getByText('Breaking Schema Drift')).toBeVisible();
    expect(await within(dialog).findByText(/References removed column/)).toBeVisible();

    fireEvent.click(within(dialog).getByRole('button', { name: /Auto-Heal Draft Rules/i }));
    await waitFor(() => expect(healSpy).toHaveBeenCalledWith('billing', CONFIG));
    expect(await within(dialog).findByText(/Auto-healed 1 draft item/)).toBeVisible();
    expect(onApplyHealed).toHaveBeenCalledTimes(1);

    fireEvent.click(within(dialog).getByRole('button', { name: 'Acknowledge' }));
    expect(onClose).toHaveBeenCalledTimes(1);
  });
});
