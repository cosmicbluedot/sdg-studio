import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { act, renderHook, waitFor } from '@testing-library/react';
import type { ReactNode } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api, type WebhookRecord } from '../api';
import {
  useAppMetadataQuery,
  useAuthMeQuery,
  useProjectConfigQuery,
  useProjectRunsQuery,
  useProjectSchemaQuery,
  useProjectsQuery,
  useProjectWebhooksQuery,
  useProjectYamlQuery,
  useVendingScenariosQuery,
  useVendLeasesQuery,
} from '../hooks/useProjectQueries';
import { queryKeys } from '../queryClient';
import type {
  AuthMeResponse,
  ProjectConfig,
  RunStatusResponse,
  SchemaResponse,
  VendLeaseView,
  VendScenarioSummary,
  WorkspaceSummary,
} from '../types';

function createWrapper() {
  const queryClient = new QueryClient({
    defaultOptions: {
      queries: {
        retry: false,
        gcTime: 0,
      },
    },
  });
  const wrapper = ({ children }: { children: ReactNode }) => (
    <QueryClientProvider client={queryClient}>{children}</QueryClientProvider>
  );
  return { queryClient, wrapper };
}

const SAMPLE_CONFIG: ProjectConfig = {
  name: 'billing',
  dialect: 'POSTGRESQL',
  seed: 42,
  defaultRows: 100,
  edgeCaseRate: 0.05,
  chunkCommitSize: 1000,
  ddlFiles: ['schema.sql'],
  tables: {},
};

const SAMPLE_SCHEMA: SchemaResponse = {
  workspace: 'billing',
  dialect: 'POSTGRESQL',
  dataSources: [],
  tables: [],
  plan: { insertOrder: [], deleteOrder: [], deferredCycleUpdates: [] },
  validationIssues: [],
  diff: null,
};

const SAMPLE_RUN: RunStatusResponse = {
  runId: 'run-1',
  workspace: 'billing',
  status: 'COMPLETED',
  formats: ['SQL'],
  startedAt: '2026-01-01T00:00:00Z',
  finishedAt: '2026-01-01T00:00:02Z',
  currentTable: null,
  rowsEmitted: 100,
  exportedFiles: ['data.sql'],
  hasManifest: false,
  error: null,
  qualityReport: null,
};

describe('useProjectQueries hooks & React Query cache invalidation', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('fetches authMe, metadata, projects, schema, config, and yaml when enabled', async () => {
    const mockAuth: AuthMeResponse = {
      authMode: 'none',
      authenticated: true,
      providerName: 'Open Mode',
      appName: 'SDG Studio',
      loginUrl: null,
      logoutUrl: null,
      user: null,
      devPersonas: [],
    };
    const mockProjects: WorkspaceSummary[] = [
      {
        name: 'billing',
        dialect: 'POSTGRESQL',
        tableCount: 3,
        ddlFileCount: 1,
        dataSourceCount: 1,
        seed: 42,
        ddlFiles: ['schema.sql'],
        dataSources: [],
        sample: false,
      },
    ];

    vi.spyOn(api, 'getAuthMe').mockResolvedValue(mockAuth);
    vi.spyOn(api, 'getMetadata').mockResolvedValue({
      allowProjectDelete: true,
      storageMode: 'database',
      storageEngine: 'PostgreSQL',
    });
    vi.spyOn(api, 'listWorkspaces').mockResolvedValue(mockProjects);
    vi.spyOn(api, 'getSchema').mockResolvedValue(SAMPLE_SCHEMA);
    vi.spyOn(api, 'getConfigWithVersion').mockResolvedValue({ data: SAMPLE_CONFIG, version: 3 });
    vi.spyOn(api, 'getConfigYaml').mockResolvedValue('name: billing\nseed: 42\n');

    const { wrapper } = createWrapper();
    const { result } = renderHook(
      () => ({
        auth: useAuthMeQuery(),
        meta: useAppMetadataQuery(true),
        projects: useProjectsQuery(true),
        schema: useProjectSchemaQuery('billing'),
        config: useProjectConfigQuery('billing'),
        yaml: useProjectYamlQuery('billing'),
      }),
      { wrapper }
    );

    await waitFor(() => {
      expect(result.current.auth.isSuccess).toBe(true);
      expect(result.current.meta.isSuccess).toBe(true);
      expect(result.current.projects.isSuccess).toBe(true);
      expect(result.current.schema.isSuccess).toBe(true);
      expect(result.current.config.isSuccess).toBe(true);
      expect(result.current.yaml.isSuccess).toBe(true);
    });

    expect(result.current.meta.data?.storageEngine).toBe('PostgreSQL');
    expect(result.current.projects.data?.[0].name).toBe('billing');
    expect(result.current.config.data?.version).toBe(3);
    expect(result.current.yaml.data).toContain('name: billing');
  });

  it('skips project-scoped queries when project is null or enabled is false', () => {
    const schemaSpy = vi.spyOn(api, 'getSchema').mockResolvedValue(SAMPLE_SCHEMA);
    const runsSpy = vi.spyOn(api, 'listWorkspaceRuns').mockResolvedValue([]);
    const webhooksSpy = vi.spyOn(api, 'listWebhooks').mockResolvedValue([]);
    const scenariosSpy = vi.spyOn(api, 'listVendScenarios').mockResolvedValue([]);
    const leasesSpy = vi.spyOn(api, 'listVendLeases').mockResolvedValue([]);

    const { wrapper } = createWrapper();
    renderHook(
      () => ({
        schema: useProjectSchemaQuery(null),
        runs: useProjectRunsQuery('billing', false),
        webhooks: useProjectWebhooksQuery(null),
        scenarios: useVendingScenariosQuery('billing', false),
        leases: useVendLeasesQuery(null),
      }),
      { wrapper }
    );

    expect(schemaSpy).not.toHaveBeenCalled();
    expect(runsSpy).not.toHaveBeenCalled();
    expect(webhooksSpy).not.toHaveBeenCalled();
    expect(scenariosSpy).not.toHaveBeenCalled();
    expect(leasesSpy).not.toHaveBeenCalled();
  });

  it('refetches runs and webhooks cleanly when invalidated via queryKeys', async () => {
    const runsSpy = vi
      .spyOn(api, 'listWorkspaceRuns')
      .mockResolvedValueOnce([SAMPLE_RUN])
      .mockResolvedValueOnce([{ ...SAMPLE_RUN, runId: 'run-2' }, SAMPLE_RUN]);

    const webhook1: WebhookRecord = {
      webhookId: 'wh-1',
      projectName: 'billing',
      targetUrl: 'https://ci.example.com/hook',
      signingSecret: 'whsec_***',
      events: ['run.completed'],
      enabled: true,
      createdBy: 'admin',
      createdAt: '2026-01-01T00:00:00Z',
      updatedAt: '2026-01-01T00:00:00Z',
    };
    const webhooksSpy = vi.spyOn(api, 'listWebhooks').mockResolvedValueOnce([]).mockResolvedValueOnce([webhook1]);

    const { queryClient, wrapper } = createWrapper();
    const { result } = renderHook(
      () => ({
        runs: useProjectRunsQuery('billing'),
        webhooks: useProjectWebhooksQuery('billing'),
      }),
      { wrapper }
    );

    await waitFor(() => {
      expect(result.current.runs.data).toHaveLength(1);
      expect(result.current.webhooks.data).toHaveLength(0);
    });

    await act(async () => {
      await queryClient.invalidateQueries({ queryKey: queryKeys.projectRuns('billing') });
      await queryClient.invalidateQueries({ queryKey: queryKeys.projectWebhooks('billing') });
    });

    await waitFor(() => {
      expect(result.current.runs.data).toHaveLength(2);
      expect(result.current.webhooks.data).toHaveLength(1);
    });
    expect(runsSpy).toHaveBeenCalledTimes(2);
    expect(webhooksSpy).toHaveBeenCalledTimes(2);
  });

  it('keys vending leases by scenario filter and invalidates all filters via vendingLeasesAll', async () => {
    const scenarioSummary: VendScenarioSummary = {
      scenario: {
        scenarioId: 'sc-1',
        projectName: 'billing',
        slug: 'vip-customer',
        displayName: 'VIP Customer',
        description: null,
        subsetTables: [],
        includeChildren: true,
        rowsPerTable: 2,
        outputFormat: 'JSON',
        seedMode: 'SEQUENTIAL',
        fixedSeed: null,
        nextSeedSeq: 1,
        defaultTtlSeconds: 600,
        burnAfterUse: false,
        poolTargetSize: 3,
        autoReplenish: true,
        createdAt: '2026-01-01T00:00:00Z',
        updatedAt: '2026-01-01T00:00:00Z',
      },
      counts: { available: 2, checkedOut: 1, consumed: 0, expiredPendingRollback: 0 },
    };
    const lease: VendLeaseView = {
      leaseId: 'lease-1',
      scenarioId: 'sc-1',
      scenarioSlug: 'vip-customer',
      projectName: 'billing',
      status: 'CHECKED_OUT',
      holder: 'ci-1',
      seed: 101,
      rowCounts: { ACCOUNTS: 2 },
      manifestRunId: null,
      checkedOutAt: '2026-01-01T00:00:00Z',
      expiresAt: '2026-01-01T00:10:00Z',
      createdAt: '2026-01-01T00:00:00Z',
    };

    vi.spyOn(api, 'listVendScenarios').mockResolvedValue([scenarioSummary]);
    const leasesSpy = vi
      .spyOn(api, 'listVendLeases')
      .mockResolvedValueOnce([lease])
      .mockResolvedValueOnce([{ ...lease, status: 'AVAILABLE', holder: null }]);

    const { queryClient, wrapper } = createWrapper();
    const { result } = renderHook(
      () => ({
        scenarios: useVendingScenariosQuery('billing'),
        leases: useVendLeasesQuery('billing', 'vip-customer'),
      }),
      { wrapper }
    );

    await waitFor(() => {
      expect(result.current.scenarios.data).toHaveLength(1);
      expect(result.current.leases.data?.[0].status).toBe('CHECKED_OUT');
    });
    expect(leasesSpy).toHaveBeenCalledWith('billing', 'vip-customer', 100);

    await act(async () => {
      await queryClient.invalidateQueries({ queryKey: queryKeys.vendingLeasesAll('billing') });
    });

    await waitFor(() => {
      expect(result.current.leases.data?.[0].status).toBe('AVAILABLE');
    });
  });

  it('always refetches project runs on mount even when QueryClient default staleTime is 15s', async () => {
    const queryClient = new QueryClient({
      defaultOptions: {
        queries: {
          staleTime: 15_000,
          retry: false,
          gcTime: 60_000,
        },
      },
    });
    const wrapper = ({ children }: { children: ReactNode }) => (
      <QueryClientProvider client={queryClient}>{children}</QueryClientProvider>
    );

    const pendingRun: RunStatusResponse = {
      ...SAMPLE_RUN,
      runId: 'run-pending-oob',
      status: 'APPROVAL_PENDING',
      finishedAt: null,
    };
    const runsSpy = vi.spyOn(api, 'listWorkspaceRuns').mockResolvedValueOnce([]).mockResolvedValueOnce([pendingRun]);

    // First mount (simulates useWorkspaceSession pre-fetch returning [])
    const first = renderHook(() => useProjectRunsQuery('billing'), { wrapper });
    await waitFor(() => expect(first.result.current.isSuccess).toBe(true));
    expect(first.result.current.data).toEqual([]);

    // Second mount immediately after out-of-band run creation (simulates navigating to Runs)
    const second = renderHook(() => useProjectRunsQuery('billing'), { wrapper });
    await waitFor(() => expect(second.result.current.data).toEqual([pendingRun]));
    expect(runsSpy).toHaveBeenCalledTimes(2);
  });
});
