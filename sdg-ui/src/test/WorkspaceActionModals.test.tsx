import { MantineProvider } from '@mantine/core';
import { fireEvent, render, screen, within } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import { AuthzProvider } from '../auth/AuthzContext';
import { ConfigDiffModal } from '../components/modals/ConfigDiffModal';
import { DriversModal } from '../components/modals/DriversModal';
import { DeleteProjectModal, NewProjectModal, ProjectScopeModal } from '../components/modals/ProjectLifecycleModals';
import { SmartRulesModal } from '../components/modals/SmartRulesModal';
import { UploadDdlModal } from '../components/modals/UploadDdlModal';
import type { TableDef } from '../types';

const TABLES: TableDef[] = [
  {
    id: { dataSource: null, schema: 'CORE', name: 'ACCOUNTS' },
    columns: [],
    primaryKeyColumns: ['ID'],
    foreignKeys: [],
    checkConstraints: [],
  },
  {
    id: { dataSource: null, schema: 'CORE', name: 'ORDERS' },
    columns: [],
    primaryKeyColumns: ['ID'],
    foreignKeys: [
      {
        name: 'FK1',
        sourceTable: { dataSource: null, schema: 'CORE', name: 'ORDERS' },
        sourceColumns: ['ACCOUNT_ID'],
        targetTable: { dataSource: null, schema: 'CORE', name: 'ACCOUNTS' },
        targetColumns: ['ID'],
        logical: false,
      },
    ],
    checkConstraints: [],
  },
];

describe('Workspace Action Modals', () => {
  it('ConfigDiffModal displays added/removed lines, unchanged hunks, no-diff state, and saves', () => {
    const onSave = vi.fn();
    const onClose = vi.fn();
    const before = Array.from({ length: 12 }, (_, i) => `line-${i}`).join('\n');
    const after = `${before.replace('line-1', 'line-1-edited')}\nline-added`;

    const { rerender } = render(
      <MantineProvider env="test">
        <ConfigDiffModal
          opened
          title="Review YAML Changes"
          beforeText={before}
          afterText={after}
          onClose={onClose}
          onSave={onSave}
        />
      </MantineProvider>
    );

    expect(screen.getByText('Review YAML Changes')).toBeVisible();
    expect(screen.getByText('+2')).toBeVisible();
    expect(screen.getByText('-1')).toBeVisible();
    expect(screen.getByText(/unchanged lines/)).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: 'Save Changes' }));
    expect(onSave).toHaveBeenCalledTimes(1);

    rerender(
      <MantineProvider env="test">
        <ConfigDiffModal opened title="Review" beforeText="same" afterText="same" onClose={onClose} onSave={onSave} />
      </MantineProvider>
    );
    expect(screen.getByText(/No differences from the last saved version/i)).toBeVisible();
    expect(screen.getByRole('button', { name: 'Save Changes' })).toBeDisabled();
  });

  it('DriversModal lists bundled/missing drivers, uploaded JARs, and gates upload by DRIVER_UPLOAD', () => {
    const onClose = vi.fn();
    const adminRole = 'PROJECT_ADMIN' as const;
    const viewerRole = 'VIEWER' as const;
    const { rerender } = render(
      <AuthzProvider role={adminRole} openMode={false} projectPermissions={[]} globalPermissions={['DRIVER_UPLOAD']}>
        <MantineProvider env="test">
          <DriversModal
            opened
            uploading={false}
            driversInfo={{
              dialects: [
                {
                  dialect: 'POSTGRESQL',
                  displayName: 'PostgreSQL',
                  available: true,
                  driverClass: 'org.pg.Driver',
                  sampleJarHint: 'pg.jar',
                },
                {
                  dialect: 'ORACLE',
                  displayName: 'Oracle',
                  available: false,
                  driverClass: null,
                  sampleJarHint: 'ojdbc.jar',
                },
              ],
              uploadedJars: ['custom-oracle.jar'],
            }}
            onClose={onClose}
            onUploadJar={vi.fn()}
          />
        </MantineProvider>
      </AuthzProvider>
    );

    expect(screen.getByText('Loaded')).toBeVisible();
    expect(screen.getByText('Not installed')).toBeVisible();
    expect(screen.getByText('custom-oracle.jar')).toBeVisible();
    expect(screen.getByRole('button', { name: /Upload JDBC Driver/i })).toBeVisible();

    rerender(
      <AuthzProvider role={viewerRole} openMode={false} projectPermissions={[]} globalPermissions={[]}>
        <MantineProvider env="test">
          <DriversModal opened uploading={false} driversInfo={null} onClose={onClose} onUploadJar={vi.fn()} />
        </MantineProvider>
      </AuthzProvider>
    );
    expect(screen.getByText(/DRIVER_UPLOAD/)).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: 'Close' }));
    expect(onClose).toHaveBeenCalledTimes(1);
  });

  it('renders ProjectScopeModal, DeleteProjectModal, NewProjectModal, SmartRulesModal, and UploadDdlModal', () => {
    const onChangeScope = vi.fn();
    const onSaveScope = vi.fn();
    const onDeleteConfirm = vi.fn();
    const onCreateProject = vi.fn();
    const onApplySmart = vi.fn();
    const onPasteSubmit = vi.fn();

    render(
      <MantineProvider env="test">
        <ProjectScopeModal
          opened
          tables={TABLES}
          scopeDraft={['CORE.ORDERS']}
          saving={false}
          onClose={vi.fn()}
          onChange={onChangeScope}
          onSave={onSaveScope}
        />
        <DeleteProjectModal
          opened
          projectName="legacy-app"
          deleting={false}
          onClose={vi.fn()}
          onConfirm={onDeleteConfirm}
        />
        <NewProjectModal
          opened
          name="claims"
          dialect="POSTGRESQL"
          onClose={vi.fn()}
          onNameChange={vi.fn()}
          onDialectChange={vi.fn()}
          onCreate={onCreateProject}
        />
        <SmartRulesModal
          opened
          loading={false}
          applying={false}
          suggestions={[
            { category: 'PII', table: 'CORE.USERS', target: 'EMAIL', summary: 'Use internet.emailAddress' },
          ]}
          onClose={vi.fn()}
          onApply={onApplySmart}
        />
        <UploadDdlModal
          opened
          targetDs="pg"
          pasteName="schema.sql"
          pasteSql="CREATE TABLE T (ID INT);"
          onClose={vi.fn()}
          onDropFiles={vi.fn()}
          onPasteNameChange={vi.fn()}
          onPasteSqlChange={vi.fn()}
          onPasteSubmit={onPasteSubmit}
        />
      </MantineProvider>
    );

    // ProjectScopeModal
    expect(screen.getByText('1 Core Project Tables')).toBeVisible();
    expect(screen.getByText('+1 Auto-Resolved FK Parent')).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: /Clear Scope/i }));
    expect(onChangeScope).toHaveBeenCalledWith([]);
    fireEvent.click(screen.getByRole('button', { name: 'Save Project Scope' }));
    expect(onSaveScope).toHaveBeenCalledTimes(1);

    // DeleteProjectModal
    const deleteDialog = screen.getByRole('dialog', { name: 'Delete Project' });
    fireEvent.click(within(deleteDialog).getByRole('button', { name: 'Delete Project' }));
    expect(onDeleteConfirm).toHaveBeenCalledTimes(1);

    // NewProjectModal
    const newDialog = screen.getByRole('dialog', { name: 'Create New Project' });
    fireEvent.click(within(newDialog).getByRole('button', { name: 'Create Project' }));
    expect(onCreateProject).toHaveBeenCalledTimes(1);

    // SmartRulesModal
    expect(screen.getByText('Use internet.emailAddress')).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: 'Apply 1 Smart Rule' }));
    expect(onApplySmart).toHaveBeenCalledTimes(1);

    // UploadDdlModal
    expect(screen.getByText('Upload or Paste SQL DDL (pg)')).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: /Parse & Save DDL/i }));
    expect(onPasteSubmit).toHaveBeenCalledTimes(1);
  });
});
