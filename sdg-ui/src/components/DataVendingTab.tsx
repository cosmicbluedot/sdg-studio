import { Alert, Button, Stack, Tabs, Text } from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { useQueryClient } from '@tanstack/react-query';
import { AlertTriangle, ExternalLink, RefreshCw, Zap } from 'lucide-react';
import { useCallback, useMemo, useState } from 'react';
import { api } from '../api';
import { useVendingScenariosQuery, useVendLeasesQuery } from '../hooks/useProjectQueries';
import { queryKeys } from '../queryClient';
import {
  formatTableId,
  type SaveVendScenarioRequest,
  type TableDef,
  type VendCheckoutResponse,
  type VendLeaseView,
  type VendScenarioSummary,
} from '../types';
import { RuleExamplePopover } from './RuleExamplePopover';
import { StudioConfirmModal, StudioPageHeader } from './ui';
import { ScenarioFormModal } from './vending/ScenarioFormModal';
import { VendingLeasesSection } from './vending/VendingLeasesSection';
import { VendingScenariosSection } from './vending/VendingScenariosSection';
import { VendingTryItSection } from './vending/VendingTryItSection';
import { VendCheckoutModal, VendReleaseModal } from './vending/VendLeaseModals';
import { EMPTY_VEND_SCENARIO_FORM } from './vending/vendingHelpers';

interface DataVendingTabProps {
  workspace: string;
  tables: TableDef[];
  canEdit: boolean;
  canRun: boolean;
}

export function DataVendingTab({ workspace, tables, canEdit, canRun }: DataVendingTabProps) {
  const queryClient = useQueryClient();
  const [subTab, setSubTab] = useState<string>('scenarios');
  const [leaseFilter, setLeaseFilter] = useState<string | null>(null);

  const scenariosQuery = useVendingScenariosQuery(workspace);
  const leasesQuery = useVendLeasesQuery(workspace, leaseFilter);
  const scenarios = scenariosQuery.data ?? [];
  const leases = leasesQuery.data ?? [];
  const loading = scenariosQuery.isFetching || leasesQuery.isFetching;
  const error = scenariosQuery.isError
    ? String(scenariosQuery.error)
    : leasesQuery.isError
      ? String(leasesQuery.error)
      : null;

  // Scenario editor modal
  const [modalOpen, setModalOpen] = useState(false);
  const [editingSlug, setEditingSlug] = useState<string | null>(null);
  const [form, setForm] = useState<SaveVendScenarioRequest>(EMPTY_VEND_SCENARIO_FORM);
  const [saving, setSaving] = useState(false);

  // Checked-out result preview modal
  const [checkoutResult, setCheckoutResult] = useState<VendCheckoutResponse | null>(null);
  const [busySlug, setBusySlug] = useState<string | null>(null);
  const [pendingDeleteSlug, setPendingDeleteSlug] = useState<string | null>(null);

  // DB-seeded lease release modal
  const [releaseTarget, setReleaseTarget] = useState<VendLeaseView | null>(null);
  const [relJdbcUrl, setRelJdbcUrl] = useState('');
  const [relUser, setRelUser] = useState('');
  const [relPass, setRelPass] = useState('');
  const [relSkipRollback, setRelSkipRollback] = useState(false);
  const [releasing, setReleasing] = useState(false);

  const tableOptions = useMemo(() => tables.map((t) => formatTableId(t.id)), [tables]);

  const loadAll = useCallback(async () => {
    await Promise.all([
      queryClient.invalidateQueries({ queryKey: queryKeys.vendingScenarios(workspace) }),
      queryClient.invalidateQueries({ queryKey: queryKeys.vendingLeasesAll(workspace) }),
    ]);
  }, [queryClient, workspace]);

  function openCreate() {
    setEditingSlug(null);
    setForm(EMPTY_VEND_SCENARIO_FORM);
    setModalOpen(true);
  }

  function openEdit(summary: VendScenarioSummary) {
    const s = summary.scenario;
    setEditingSlug(s.slug);
    setForm({
      slug: s.slug,
      displayName: s.displayName,
      description: s.description ?? '',
      subsetTables: s.subsetTables,
      includeChildren: s.includeChildren,
      rowsPerTable: s.rowsPerTable,
      outputFormat: s.outputFormat,
      seedMode: s.seedMode,
      fixedSeed: s.fixedSeed ?? null,
      defaultTtlSeconds: s.defaultTtlSeconds,
      burnAfterUse: s.burnAfterUse,
      poolTargetSize: s.poolTargetSize,
      autoReplenish: s.autoReplenish,
    });
    setModalOpen(true);
  }

  async function handleSaveScenario() {
    if (!form.displayName.trim()) {
      notifications.show({
        title: 'Name required',
        message: 'Enter a display name for the scenario.',
        color: 'orange',
      });
      return;
    }
    setSaving(true);
    try {
      if (editingSlug) {
        await api.updateVendScenario(workspace, editingSlug, form);
        notifications.show({ title: 'Scenario updated', message: `Saved ${form.slug || editingSlug}.`, color: 'teal' });
      } else {
        const created = await api.createVendScenario(workspace, form);
        notifications.show({
          title: 'Scenario created',
          message: `Created '${created.scenario.slug}'.`,
          color: 'teal',
        });
      }
      setModalOpen(false);
      await loadAll();
    } catch (e) {
      notifications.show({ title: 'Save failed', message: String(e), color: 'red' });
    } finally {
      setSaving(false);
    }
  }

  async function handleDeleteScenario(slug: string) {
    setBusySlug(slug);
    try {
      await api.deleteVendScenario(workspace, slug);
      notifications.show({
        title: 'Scenario deleted',
        message: `Removed '${slug}' and its pool items.`,
        color: 'teal',
      });
      await loadAll();
    } catch (e) {
      notifications.show({ title: 'Delete failed', message: String(e), color: 'red' });
    } finally {
      setBusySlug(null);
    }
  }

  async function handleRefill(slug: string, count?: number) {
    setBusySlug(slug);
    try {
      const res = await api.refillVendPool(workspace, slug, count);
      notifications.show({
        title: `Pool refilled (+${res.added})`,
        message: `${slug}: ${res.counts.available} available, ${res.counts.checkedOut} checked out.`,
        color: 'teal',
      });
      await loadAll();
    } catch (e) {
      notifications.show({ title: 'Refill failed', message: String(e), color: 'red' });
    } finally {
      setBusySlug(null);
    }
  }

  async function handleCheckout(slug: string) {
    setBusySlug(slug);
    try {
      const res = await api.checkoutVendScenario(workspace, slug, { holder: 'studio-ui' });
      setCheckoutResult(res);
      await loadAll();
    } catch (e) {
      notifications.show({ title: 'Checkout failed', message: String(e), color: 'red' });
    } finally {
      setBusySlug(null);
    }
  }

  async function handleRenew(leaseId: string) {
    try {
      await api.renewVendLease(workspace, leaseId);
      notifications.show({ title: 'Lease renewed', message: `Extended TTL for ${leaseId}.`, color: 'teal' });
      await loadAll();
    } catch (e) {
      notifications.show({ title: 'Renew failed', message: String(e), color: 'red' });
    }
  }

  function requestRelease(lease: VendLeaseView) {
    if (lease.manifestRunId) {
      setReleaseTarget(lease);
      setRelJdbcUrl('');
      setRelUser('');
      setRelPass('');
      setRelSkipRollback(false);
    } else {
      void executeRelease(lease.leaseId);
    }
  }

  async function executeRelease(leaseId: string) {
    setReleasing(true);
    try {
      const payload =
        releaseTarget && releaseTarget.leaseId === leaseId
          ? {
              skipRollback: relSkipRollback,
              targetJdbc:
                !relSkipRollback && relJdbcUrl.trim()
                  ? { jdbcUrl: relJdbcUrl.trim(), username: relUser, password: relPass }
                  : undefined,
            }
          : undefined;
      const res = await api.releaseVendLease(workspace, leaseId, payload);
      notifications.show({ title: 'Lease released', message: res.message, color: 'teal' });
      setReleaseTarget(null);
      await loadAll();
    } catch (e) {
      notifications.show({ title: 'Release failed', message: String(e), color: 'red' });
    } finally {
      setReleasing(false);
    }
  }

  const sampleSlug = scenarios[0]?.scenario.slug ?? 'my-scenario';

  return (
    <Stack gap="md">
      <StudioPageHeader
        title="Test Data Vending API"
        workspace={workspace}
        icon={<Zap size={16} color="var(--mantine-color-teal-6)" aria-hidden="true" />}
        badges={<RuleExamplePopover ruleId="data-vending" size="sm" />}
        subtitle="Serve referentially intact synthetic mini-graphs on demand (JSON / SQL / CSV) or via atomic TTL-leased pools for parallel CI and QA suites. Authenticate with scoped API tokens (Admin Portal → CI/CD API Tokens)."
        actions={
          <>
            <Button
              component="a"
              href="/api/v1/openapi.json"
              target="_blank"
              rel="noreferrer"
              size="xs"
              variant="default"
              leftSection={<ExternalLink size={12} aria-hidden="true" />}
            >
              OpenAPI 3.1 JSON
            </Button>
            <Button
              size="xs"
              variant="default"
              leftSection={<RefreshCw size={12} aria-hidden="true" />}
              loading={loading}
              onClick={() => void loadAll()}
            >
              Refresh
            </Button>
          </>
        }
      />

      {error && (
        <Alert color="red" icon={<AlertTriangle size={15} />} role="alert">
          <Text size="xs">{error}</Text>
        </Alert>
      )}

      <Tabs value={subTab} onChange={(v) => setSubTab(v ?? 'scenarios')}>
        <Tabs.List mb="sm" className="sdg-tabs-strip">
          <Tabs.Tab value="scenarios">Scenarios &amp; Pools ({scenarios.length})</Tabs.Tab>
          <Tabs.Tab value="leases">
            Leases &amp; Pool Items (
            {leases.filter((l) => l.status === 'CHECKED_OUT' || l.status === 'EXPIRED_PENDING_ROLLBACK').length} active)
          </Tabs.Tab>
          <Tabs.Tab value="tryit">Try It &amp; Snippets</Tabs.Tab>
        </Tabs.List>

        <Tabs.Panel value="scenarios">
          <VendingScenariosSection
            scenarios={scenarios}
            loading={loading}
            canEdit={canEdit}
            canRun={canRun}
            busySlug={busySlug}
            onCreate={openCreate}
            onEdit={openEdit}
            onDelete={(slug) => setPendingDeleteSlug(slug)}
            onRefill={(slug, count) => void handleRefill(slug, count)}
            onCheckout={(slug) => void handleCheckout(slug)}
          />
        </Tabs.Panel>

        <Tabs.Panel value="leases">
          <VendingLeasesSection
            scenarios={scenarios}
            leases={leases}
            leaseFilter={leaseFilter}
            canRun={canRun}
            onLeaseFilterChange={setLeaseFilter}
            onRenew={(leaseId) => void handleRenew(leaseId)}
            onRequestRelease={requestRelease}
          />
        </Tabs.Panel>

        <Tabs.Panel value="tryit">
          <VendingTryItSection
            workspace={workspace}
            tableOptions={tableOptions}
            canRun={canRun}
            sampleSlug={sampleSlug}
          />
        </Tabs.Panel>
      </Tabs>

      <ScenarioFormModal
        opened={modalOpen}
        editingSlug={editingSlug}
        form={form}
        tableOptions={tableOptions}
        saving={saving}
        onChangeForm={setForm}
        onSave={() => void handleSaveScenario()}
        onClose={() => setModalOpen(false)}
      />

      <VendCheckoutModal checkoutResult={checkoutResult} onClose={() => setCheckoutResult(null)} />

      <VendReleaseModal
        releaseTarget={releaseTarget}
        jdbcUrl={relJdbcUrl}
        username={relUser}
        password={relPass}
        skipRollback={relSkipRollback}
        releasing={releasing}
        onJdbcUrlChange={setRelJdbcUrl}
        onUsernameChange={setRelUser}
        onPasswordChange={setRelPass}
        onSkipRollbackChange={setRelSkipRollback}
        onExecuteRelease={(leaseId) => void executeRelease(leaseId)}
        onClose={() => setReleaseTarget(null)}
      />

      <StudioConfirmModal
        opened={pendingDeleteSlug !== null}
        onClose={() => setPendingDeleteSlug(null)}
        title="Delete Vending Scenario"
        description={`Delete scenario '${pendingDeleteSlug ?? ''}' and remove all of its pooled items?`}
        confirmLabel="Delete Scenario"
        confirmColor="red"
        loading={pendingDeleteSlug !== null && busySlug === pendingDeleteSlug}
        onConfirm={async () => {
          const slug = pendingDeleteSlug;
          setPendingDeleteSlug(null);
          if (slug) await handleDeleteScenario(slug);
        }}
      />
    </Stack>
  );
}
