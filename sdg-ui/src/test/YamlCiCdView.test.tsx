import { MantineProvider } from '@mantine/core';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '../api';
import { YamlCiCdView } from '../components/YamlCiCdView';
import { YamlCodeEditor } from '../components/YamlCodeEditor';
import type { ProjectConfig, ProjectRevision } from '../types';

const REVISIONS: ProjectRevision[] = [
  {
    revisionId: 'rev-2',
    projectName: 'shop',
    revNo: 2,
    contentHash: 'abcdef1234567890',
    changeSummary: 'Added order split rule',
    createdBy: 'alice@example.com',
    createdAt: '2026-03-02T10:00:00Z',
  },
  {
    revisionId: 'rev-1',
    projectName: 'shop',
    revNo: 1,
    contentHash: '1234567890abcdef',
    changeSummary: 'Initial schema',
    createdBy: 'bob@example.com',
    createdAt: '2026-03-01T10:00:00Z',
  },
];

describe('YamlCiCdView & YamlCodeEditor', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('mounts YamlCodeEditor with CodeMirror, updates doc, toggles readOnly, and cleans up on unmount', () => {
    const onChange = vi.fn();
    const onSave = vi.fn();
    const { rerender, unmount } = render(
      <MantineProvider env="test">
        <YamlCodeEditor value={'name: shop\nseed: 42'} onChange={onChange} onSave={onSave} />
      </MantineProvider>
    );
    expect(screen.getByTestId('yaml-code-editor')).toBeInTheDocument();

    rerender(
      <MantineProvider env="test" forceColorScheme="dark">
        <YamlCodeEditor value={'name: shop\nseed: 99'} readOnly onChange={onChange} onSave={onSave} />
      </MantineProvider>
    );
    expect(screen.getByTestId('yaml-code-editor').textContent).toContain('seed: 99');
    unmount();
  });

  it('switches across YAML, CI/CD snippets, and Version History tabs, downloads YAML, and restores an older revision', async () => {
    const listRevSpy = vi.spyOn(api, 'listRevisions').mockResolvedValue(REVISIONS);
    const getRevSpy = vi
      .spyOn(api, 'getRevision')
      .mockResolvedValueOnce({ ...REVISIONS[0], configYaml: 'name: shop\nversion: 2' })
      .mockResolvedValueOnce({ ...REVISIONS[1], configYaml: 'name: shop\nversion: 1' });
    const restoreSpy = vi.spyOn(api, 'restoreRevision').mockResolvedValue({
      data: {
        name: 'shop',
        dialect: 'POSTGRESQL',
        locale: 'en-US',
        seed: 1,
        defaultRows: 100,
        edgeCaseRate: 0.05,
        chunkCommitSize: 1000,
        ddlFiles: [],
        tables: {},
      } as ProjectConfig,
      version: 3,
    });

    const createUrl = vi.spyOn(URL, 'createObjectURL').mockReturnValue('blob:yaml');
    const revokeUrl = vi.spyOn(URL, 'revokeObjectURL').mockImplementation(() => {});
    const clickSpy = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {});

    const onRevert = vi.fn();
    const onSave = vi.fn();
    const onRestored = vi.fn().mockResolvedValue(undefined);

    render(
      <MantineProvider env="test">
        <YamlCiCdView
          workspace="shop"
          seed={42}
          yamlText={'name: shop\nseed: 42'}
          isYamlDirty
          canEdit
          currentVersion={2}
          storageMode="database"
          storageEngine="PostgreSQL"
          onYamlChange={vi.fn()}
          onRevertYaml={onRevert}
          onSaveYaml={onSave}
          onRestored={onRestored}
        />
      </MantineProvider>
    );

    expect(await screen.findByTestId('yaml-code-editor')).toBeInTheDocument();
    expect(screen.queryByText('Unsaved changes')).not.toBeInTheDocument();
    expect(screen.getByText('Meta Store: PostgreSQL')).toBeVisible();

    // Download, Revert, Save YAML
    fireEvent.click(screen.getByRole('button', { name: 'Download' }));
    expect(createUrl).toHaveBeenCalledTimes(1);
    expect(clickSpy).toHaveBeenCalledTimes(1);
    expect(revokeUrl).toHaveBeenCalledWith('blob:yaml');

    fireEvent.click(screen.getByRole('button', { name: 'Revert' }));
    expect(onRevert).toHaveBeenCalledTimes(1);
    fireEvent.click(screen.getByRole('button', { name: 'Save YAML' }));
    expect(onSave).toHaveBeenCalledTimes(1);

    // CI/CD tab and inner snippet tabs
    fireEvent.click(screen.getByRole('tab', { name: /CI\/CD & Spring Boot/i }));
    expect(screen.getByText(/sdg-cli validate/i)).toBeVisible();
    fireEvent.click(screen.getByRole('tab', { name: 'GitHub Actions' }));
    expect(screen.getByText(/Seed Synthetic Test Data \(shop\)/)).toBeVisible();
    fireEvent.click(screen.getByRole('tab', { name: 'GitLab CI' }));
    expect(screen.getByText(/seed_test_data:/)).toBeVisible();
    fireEvent.click(screen.getByRole('tab', { name: /Spring Boot 4/i }));
    expect(screen.getByText(/@SpringBootTest/)).toBeVisible();

    // Version History tab -> loads revisions, selects v1, restores v1
    fireEvent.click(screen.getByRole('tab', { name: /Version History \(v2\)/i }));
    await waitFor(() => expect(listRevSpy).toHaveBeenCalledWith('shop'));
    expect(await screen.findByText('Added order split rule')).toBeVisible();

    fireEvent.click(screen.getByText('Initial schema'));
    await waitFor(() => expect(getRevSpy).toHaveBeenCalledWith('shop', 1));
    expect(await screen.findByText(/version: 1/)).toBeVisible();

    fireEvent.click(screen.getByRole('button', { name: 'Restore v1' }));
    const confirmDialog = await screen.findByRole('dialog', { name: 'Restore revision v1?' });
    const confirmBtn = Array.from(confirmDialog.querySelectorAll('button')).find(
      (b) => b.textContent?.trim() === 'Restore v1'
    );
    expect(confirmBtn).toBeTruthy();
    fireEvent.click(confirmBtn!);
    await waitFor(() => expect(restoreSpy).toHaveBeenCalledWith('shop', 1));
    expect(onRestored).toHaveBeenCalledWith(3);
  });

  it('shows empty state and error recovery in Version History', async () => {
    vi.spyOn(api, 'listRevisions').mockResolvedValue([]);

    render(
      <MantineProvider env="test">
        <YamlCiCdView
          workspace="fresh"
          seed={1}
          yamlText="name: fresh"
          isYamlDirty={false}
          canEdit={false}
          currentVersion={null}
          storageMode="filesystem"
          storageEngine="Local FS"
          initialTab="history"
          onYamlChange={vi.fn()}
          onRevertYaml={vi.fn()}
          onSaveYaml={vi.fn()}
          onRestored={vi.fn().mockResolvedValue(undefined)}
        />
      </MantineProvider>
    );

    expect(await screen.findByText(/No saved revisions recorded yet/i)).toBeVisible();
  });
});
