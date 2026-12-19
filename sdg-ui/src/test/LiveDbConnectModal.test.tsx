import { MantineProvider } from '@mantine/core';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '../api';
import { LiveDbConnectModal } from '../components/modals/LiveDbConnectModal';
import type { SecretProvidersResponse } from '../types';

const MOCK_SECRET_PROVIDERS: SecretProvidersResponse = {
  envEnabled: true,
  fileEnabled: true,
  vaultEnabled: false,
  awsSecretsEnabled: false,
  allowedEnvPrefixes: ['SDG_DB_'],
  filesBaseDir: '/run/secrets',
  examples: ['env:SDG_DB_QA_PASSWORD', 'file:qa_db_password'],
};

function createTestQueryClient() {
  return new QueryClient({
    defaultOptions: {
      queries: {
        retry: false,
      },
    },
  });
}

interface RenderModalOptions {
  opened?: boolean;
  targetDs?: string;
  dbUrl?: string;
  dbUser?: string;
  dbPass?: string;
  dbSchemas?: string;
  dbDiscoveredSchemas?: string[];
  dbDiscoveredTables?: string[];
  dbSelectedTables?: string[];
  dbDiscovering?: boolean;
  dbBusy?: boolean;
  onPassChange?: (val: string) => void;
  onAction?: (action: 'test' | 'introspect' | 'profile') => void;
}

function renderLiveDbConnectModal(options: RenderModalOptions = {}) {
  const queryClient = createTestQueryClient();
  const callbacks = {
    onClose: vi.fn(),
    onUrlChange: vi.fn(),
    onUserChange: vi.fn(),
    onPassChange: options.onPassChange ?? vi.fn(),
    onSchemasChange: vi.fn(),
    onClearDiscoveredTables: vi.fn(),
    onSelectedTablesChange: vi.fn(),
    onDiscoverSchemas: vi.fn(),
    onDiscoverTables: vi.fn<() => Promise<void>>().mockResolvedValue(undefined),
    onAction: options.onAction ?? vi.fn(),
  };

  render(
    <QueryClientProvider client={queryClient}>
      <MantineProvider env="test">
        <LiveDbConnectModal
          opened={options.opened ?? true}
          targetDs={options.targetDs ?? 'qa_pg'}
          dbUrl={options.dbUrl ?? 'jdbc:postgresql://qa-db.internal:5432/app'}
          dbUser={options.dbUser ?? 'sdg_qa'}
          dbPass={options.dbPass ?? ''}
          dbSchemas={options.dbSchemas ?? 'CORE'}
          dbDiscoveredSchemas={options.dbDiscoveredSchemas ?? []}
          dbDiscoveredTables={options.dbDiscoveredTables ?? []}
          dbSelectedTables={options.dbSelectedTables ?? []}
          dbDiscovering={options.dbDiscovering ?? false}
          dbBusy={options.dbBusy ?? false}
          dialect="POSTGRESQL"
          {...callbacks}
        />
      </MantineProvider>
    </QueryClientProvider>
  );

  return callbacks;
}

describe('LiveDbConnectModal', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('renders Password or Secret Ref input, clickable secret-ref badges, and triggers Test Connection', async () => {
    const secretSpy = vi.spyOn(api, 'getSecretProviders').mockResolvedValue(MOCK_SECRET_PROVIDERS);
    const user = userEvent.setup();
    const { onPassChange, onAction } = renderLiveDbConnectModal();

    expect(screen.getByText('Connect Live Database (qa_pg)')).toBeInTheDocument();

    const passwordInput = screen.getByLabelText('Password or Secret Ref');
    expect(passwordInput).toBeInTheDocument();

    const envBadge = await screen.findByText('env:SDG_DB_QA_PASSWORD');
    const fileBadge = await screen.findByText('file:qa_db_password');
    expect(envBadge).toBeVisible();
    expect(fileBadge).toBeVisible();
    expect(secretSpy).toHaveBeenCalledTimes(1);

    await user.click(envBadge);
    expect(onPassChange).toHaveBeenCalledWith('env:SDG_DB_QA_PASSWORD');

    await user.click(fileBadge);
    expect(onPassChange).toHaveBeenCalledWith('file:qa_db_password');

    await user.click(screen.getByRole('button', { name: 'Test Connection' }));
    expect(onAction).toHaveBeenCalledTimes(1);
    expect(onAction).toHaveBeenCalledWith('test');
  });

  it('reflects selected table count on Introspect button and dispatches introspect and profile actions', async () => {
    vi.spyOn(api, 'getSecretProviders').mockResolvedValue(MOCK_SECRET_PROVIDERS);
    const user = userEvent.setup();
    const { onAction } = renderLiveDbConnectModal({
      dbDiscoveredTables: ['CORE.ACCOUNTS', 'CORE.ORDERS'],
      dbSelectedTables: ['CORE.ACCOUNTS', 'CORE.ORDERS'],
    });

    await screen.findByText('env:SDG_DB_QA_PASSWORD');

    await user.click(screen.getByRole('button', { name: 'Introspect 2 Tables' }));
    expect(onAction).toHaveBeenCalledWith('introspect');

    await user.click(screen.getByRole('button', { name: 'Privacy-Safe Auto-Profile' }));
    expect(onAction).toHaveBeenCalledWith('profile');
  });

  it('skips querying secret providers while modal is closed', () => {
    const secretSpy = vi.spyOn(api, 'getSecretProviders').mockResolvedValue(MOCK_SECRET_PROVIDERS);
    renderLiveDbConnectModal({ opened: false });

    expect(secretSpy).not.toHaveBeenCalled();
    expect(screen.queryByLabelText('Password or Secret Ref')).not.toBeInTheDocument();
  });
});
