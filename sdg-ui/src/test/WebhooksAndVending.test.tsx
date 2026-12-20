import { MantineProvider } from '@mantine/core';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api, type WebhookRecord } from '../api';
import { DataVendingTab } from '../components/DataVendingTab';
import { WebhooksTab } from '../components/WebhooksTab';
import type { TableDef, VendLeaseView, VendScenarioSummary } from '../types';

function wrapWithProviders(ui: React.ReactElement) {
  const queryClient = new QueryClient({
    defaultOptions: {
      queries: {
        retry: false,
        gcTime: 0,
      },
    },
  });
  return {
    queryClient,
    ...render(
      <QueryClientProvider client={queryClient}>
        <MantineProvider env="test">{ui}</MantineProvider>
      </QueryClientProvider>
    ),
  };
}

const SAMPLE_TABLES: TableDef[] = [
  {
    id: { dataSource: null, schema: 'CORE', name: 'CUSTOMERS' },
    columns: [],
    primaryKeyColumns: ['ID'],
    foreignKeys: [],
    checkConstraints: [],
  },
];

describe('WebhooksTab and DataVendingTab (React Query wired)', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('WebhooksTab lists, registers (revealing signing secret), tests, and deletes webhooks', async () => {
    const user = userEvent.setup();
    const createdWebhook: WebhookRecord = {
      webhookId: 'wh-1',
      projectName: 'billing',
      targetUrl: 'https://ci.example.com/hooks/sdg',
      signingSecret: 'whsec_plain_once_123',
      events: ['run.completed', 'run.failed'],
      enabled: true,
      createdBy: 'admin',
      createdAt: '2026-01-01T00:00:00Z',
      updatedAt: '2026-01-01T00:00:00Z',
    };
    const maskedWebhook: WebhookRecord = { ...createdWebhook, signingSecret: 'whsec_***123' };

    const listSpy = vi
      .spyOn(api, 'listWebhooks')
      .mockResolvedValueOnce([])
      .mockResolvedValueOnce([maskedWebhook])
      .mockResolvedValueOnce([]);
    const createSpy = vi.spyOn(api, 'createWebhook').mockResolvedValue(createdWebhook);
    const testSpy = vi.spyOn(api, 'testWebhook').mockResolvedValue({
      webhookId: 'wh-1',
      deliveryId: 'del-99',
      delivered: true,
      statusCode: 200,
      durationMs: 34,
      error: null,
    });
    const deleteSpy = vi.spyOn(api, 'deleteWebhook').mockResolvedValue(undefined);

    wrapWithProviders(<WebhooksTab workspace="billing" canEdit />);

    expect(await screen.findByText(/No webhooks configured for billing/i)).toBeVisible();

    await user.type(screen.getByLabelText('Endpoint URL'), 'https://ci.example.com/hooks/sdg');
    await user.click(screen.getByRole('button', { name: 'Add Webhook' }));

    expect(createSpy).toHaveBeenCalledWith('billing', {
      targetUrl: 'https://ci.example.com/hooks/sdg',
      events: ['run.completed', 'run.failed'],
    });
    expect(await screen.findByText('whsec_plain_once_123')).toBeVisible();
    expect(await screen.findByText('https://ci.example.com/hooks/sdg')).toBeVisible();

    await user.click(screen.getByRole('button', { name: 'Send test webhook' }));
    expect(testSpy).toHaveBeenCalledWith('billing', 'wh-1');

    await user.click(screen.getByRole('button', { name: 'Delete webhook' }));
    expect(deleteSpy).toHaveBeenCalledWith('billing', 'wh-1');

    await waitFor(() => {
      expect(listSpy).toHaveBeenCalledTimes(3);
    });
  });

  it('DataVendingTab displays scenarios, leases, and runs stateless Vend Now with Idempotency-Key', async () => {
    const user = userEvent.setup();
    const scenarios: VendScenarioSummary[] = [
      {
        scenario: {
          scenarioId: 'sc-1',
          projectName: 'billing',
          slug: 'enterprise-cust',
          displayName: 'Enterprise Customer',
          description: 'Pre-warmed enterprise account graph',
          subsetTables: ['CORE.CUSTOMERS'],
          includeChildren: true,
          rowsPerTable: 2,
          outputFormat: 'JSON',
          seedMode: 'SEQUENTIAL',
          fixedSeed: null,
          nextSeedSeq: 1,
          defaultTtlSeconds: 900,
          burnAfterUse: false,
          poolTargetSize: 5,
          autoReplenish: true,
          createdAt: '2026-01-01T00:00:00Z',
          updatedAt: '2026-01-01T00:00:00Z',
        },
        counts: { available: 4, checkedOut: 1, consumed: 0, expiredPendingRollback: 0 },
      },
    ];
    const leases: VendLeaseView[] = [
      {
        leaseId: 'lease-abc',
        scenarioId: 'sc-1',
        scenarioSlug: 'enterprise-cust',
        projectName: 'billing',
        status: 'CHECKED_OUT',
        holder: 'pw-worker-0',
        seed: 77,
        rowCounts: { 'CORE.CUSTOMERS': 2 },
        manifestRunId: null,
        checkedOutAt: '2026-01-01T00:00:00Z',
        expiresAt: '2026-01-01T00:15:00Z',
        createdAt: '2026-01-01T00:00:00Z',
      },
    ];

    vi.spyOn(api, 'listVendScenarios').mockResolvedValue(scenarios);
    vi.spyOn(api, 'listVendLeases').mockResolvedValue(leases);
    const vendSpy = vi.spyOn(api, 'vendStateless').mockResolvedValue({
      vendId: 'vend-88',
      workspace: 'billing',
      seed: 123,
      format: 'JSON',
      qualityPassed: true,
      rowCounts: { 'CORE.CUSTOMERS': 1 },
      columns: { 'CORE.CUSTOMERS': ['ID'] },
      tables: { 'CORE.CUSTOMERS': [{ ID: 1 }] },
      formattedFiles: {},
      durationMs: 18,
      replayedFromIdempotencyKey: true,
      truncated: false,
    });

    wrapWithProviders(<DataVendingTab workspace="billing" tables={SAMPLE_TABLES} canEdit canRun />);

    expect(await screen.findByText('Enterprise Customer')).toBeVisible();
    expect(screen.getByText('4 avail')).toBeVisible();
    expect(screen.getByText('1 out')).toBeVisible();

    await user.click(screen.getByRole('tab', { name: /Try It & Snippets/i }));
    await user.type(screen.getByLabelText('Idempotency-Key (opt)'), 'ci-job-42');
    await user.click(screen.getByRole('button', { name: 'Vend Now' }));

    expect(vendSpy).toHaveBeenCalledWith(
      'billing',
      expect.objectContaining({ rowsPerTable: 1, format: 'JSON', includeChildTables: true }),
      'ci-job-42'
    );
    expect(await screen.findByText('vend-88')).toBeVisible();
    expect(screen.getByText('Idempotent Replay')).toBeVisible();
  });
});
