import { useCallback, useMemo, useState } from 'react';
import {
  ActionIcon,
  Alert,
  Badge,
  Button,
  Checkbox,
  Code,
  CopyButton,
  Group,
  Loader,
  Modal,
  MultiSelect,
  NumberInput,
  Paper,
  PasswordInput,
  ScrollArea,
  Select,
  SimpleGrid,
  Stack,
  Switch,
  Table,
  Tabs,
  Text,
  Textarea,
  TextInput,
  Title,
  Tooltip,
} from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { useQueryClient } from '@tanstack/react-query';
import {
  AlertTriangle,
  Check,
  Clock,
  Copy,
  ExternalLink,
  Pencil,
  Play,
  Plus,
  RefreshCw,
  RotateCcw,
  Trash2,
  Zap,
} from 'lucide-react';
import { api } from '../api';
import { useVendingScenariosQuery, useVendLeasesQuery } from '../hooks/useProjectQueries';
import { queryKeys } from '../queryClient';
import {
  formatTableId,
  type SaveVendScenarioRequest,
  type TableDef,
  type VendCheckoutResponse,
  type VendLeaseView,
  type VendOutputFormat,
  type VendResponse,
  type VendScenarioSummary,
  type VendSeedMode,
} from '../types';
import { RuleExamplePopover } from './RuleExamplePopover';

interface DataVendingTabProps {
  workspace: string;
  tables: TableDef[];
  canEdit: boolean;
  canRun: boolean;
}

const EMPTY_FORM: SaveVendScenarioRequest = {
  slug: '',
  displayName: '',
  description: '',
  subsetTables: [],
  includeChildren: true,
  rowsPerTable: 1,
  outputFormat: 'JSON',
  seedMode: 'SEQUENTIAL',
  fixedSeed: null,
  defaultTtlSeconds: 900,
  burnAfterUse: false,
  poolTargetSize: 5,
  autoReplenish: true,
};

function leaseStatusColor(status: string): string {
  switch (status) {
    case 'AVAILABLE':
      return 'teal';
    case 'CHECKED_OUT':
      return 'indigo';
    case 'EXPIRED_PENDING_ROLLBACK':
      return 'orange';
    default:
      return 'gray';
  }
}

function summarizeRowCounts(counts: Record<string, number>): string {
  const entries = Object.entries(counts ?? {});
  if (entries.length === 0) return '0 rows';
  const total = entries.reduce((sum, [, n]) => sum + n, 0);
  return `${total} rows (${entries.length} tbl)`;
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
  const [form, setForm] = useState<SaveVendScenarioRequest>(EMPTY_FORM);
  const [saving, setSaving] = useState(false);

  // Checked-out result preview modal
  const [checkoutResult, setCheckoutResult] = useState<VendCheckoutResponse | null>(null);
  const [busySlug, setBusySlug] = useState<string | null>(null);

  // DB-seeded lease release modal
  const [releaseTarget, setReleaseTarget] = useState<VendLeaseView | null>(null);
  const [relJdbcUrl, setRelJdbcUrl] = useState('');
  const [relUser, setRelUser] = useState('');
  const [relPass, setRelPass] = useState('');
  const [relSkipRollback, setRelSkipRollback] = useState(false);
  const [releasing, setReleasing] = useState(false);

  // Stateless "Vend Now" tester
  const [vendRows, setVendRows] = useState<number>(1);
  const [vendFormat, setVendFormat] = useState<VendOutputFormat>('JSON');
  const [vendSeed, setVendSeed] = useState<number | ''>('');
  const [vendTables, setVendTables] = useState<string[]>([]);
  const [vendIdemKey, setVendIdemKey] = useState('');
  const [vending, setVending] = useState(false);
  const [vendResult, setVendResult] = useState<VendResponse | null>(null);

  const tableOptions = useMemo(() => tables.map((t) => formatTableId(t.id)), [tables]);

  const loadAll = useCallback(async () => {
    await Promise.all([
      queryClient.invalidateQueries({ queryKey: queryKeys.vendingScenarios(workspace) }),
      queryClient.invalidateQueries({ queryKey: queryKeys.vendingLeasesAll(workspace) }),
    ]);
  }, [queryClient, workspace]);

  function openCreate() {
    setEditingSlug(null);
    setForm(EMPTY_FORM);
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

  async function handleVendNow() {
    setVending(true);
    try {
      const res = await api.vendStateless(
        workspace,
        {
          rowsPerTable: vendRows,
          seed: vendSeed === '' ? undefined : Number(vendSeed),
          subsetTables: vendTables.length > 0 ? vendTables : undefined,
          includeChildTables: true,
          format: vendFormat,
        },
        vendIdemKey || undefined
      );
      setVendResult(res);
    } catch (e) {
      notifications.show({ title: 'Vend failed', message: String(e), color: 'red' });
    } finally {
      setVending(false);
    }
  }

  const origin = typeof window !== 'undefined' ? window.location.origin : 'http://localhost:8080';
  const sampleSlug = scenarios[0]?.scenario.slug ?? 'my-scenario';

  const curlSnippet = `# 1. Stateless on-demand vend (unique seed per call, optional Idempotency-Key):
curl -sS -X POST "${origin}/api/v1/projects/${workspace}/vend" \\
  -H "X-SDG-API-Key: sdg_pat_YOUR_TOKEN" \\
  -H "Content-Type: application/json" \\
  -H "Idempotency-Key: run-001" \\
  -d '{"rowsPerTable": 1, "format": "JSON", "includeChildTables": true}'

# 2. Atomic exclusive checkout from a saved pool:
curl -sS -X POST "${origin}/api/v1/projects/${workspace}/scenarios/${sampleSlug}/checkout" \\
  -H "X-SDG-API-Key: sdg_pat_YOUR_TOKEN" \\
  -H "Content-Type: application/json" \\
  -d '{"holder": "ci-worker-1", "ttlSeconds": 900}'

# 3. Release (or pass ephemeral targetJdbc to trigger surgical rollback):
curl -sS -X POST "${origin}/api/v1/projects/${workspace}/leases/<LEASE_ID>/release" \\
  -H "X-SDG-API-Key: sdg_pat_YOUR_TOKEN" \\
  -H "Content-Type: application/json" -d '{}'`;

  const playwrightSnippet = `import { test, expect } from '@playwright/test';

const API = '${origin}/api/v1/projects/${workspace}';
const HEADERS = { 'X-SDG-API-Key': process.env.SDG_API_KEY!, 'Content-Type': 'application/json' };

test('uses an exclusive vended dataset', async ({ request }, info) => {
  const co = await request.post(\`\${API}/scenarios/${sampleSlug}/checkout\`, {
    headers: HEADERS,
    data: { holder: \`pw-worker-\${info.parallelIndex}\`, ttlSeconds: 600 },
  });
  expect(co.ok()).toBeTruthy();
  const { lease, tables } = await co.json();
  try {
    console.log('Vended tables:', Object.keys(tables));
  } finally {
    await request.post(\`\${API}/leases/\${lease.leaseId}/release\`, { headers: HEADERS, data: {} });
  }
});`;

  const junitSnippet = `var client = HttpClient.newHttpClient();
var req = HttpRequest.newBuilder(URI.create("${origin}/api/v1/projects/${workspace}/vend"))
    .header("X-SDG-API-Key", System.getenv("SDG_API_KEY"))
    .header("Content-Type", "application/json")
    .header("Idempotency-Key", "junit-order-test-1")
    .POST(HttpRequest.BodyPublishers.ofString("{\\"rowsPerTable\\":1,\\"format\\":\\"JSON\\"}"))
    .build();
String json = client.send(req, HttpResponse.BodyHandlers.ofString()).body();`;

  const formatOutputPreview = (
    fmt: VendOutputFormat,
    tablesObj: Record<string, Record<string, unknown>[]>,
    formattedText?: string | null,
    formattedFiles?: Record<string, string>
  ) => {
    if (fmt === 'SQL') return formattedText ?? '';
    if (fmt === 'CSV') {
      return Object.entries(formattedFiles ?? {})
        .map(([k, v]) => `--- ${k} ---\n${v}`)
        .join('\n\n');
    }
    return JSON.stringify(tablesObj, null, 2);
  };

  return (
    <Stack gap="sm">
      <Group justify="space-between" align="flex-start" wrap="wrap" gap="sm">
        <div style={{ flex: 1, minWidth: 240 }}>
          <Group gap={6}>
            <Zap size={15} color="var(--mantine-color-teal-6)" />
            <Title order={5}>Test Data Vending API</Title>
            <RuleExamplePopover ruleId="data-vending" size="sm" />
          </Group>
          <Text size="xs" c="dimmed">
            Serve referentially intact synthetic mini-graphs on demand (JSON / SQL / CSV) or via atomic TTL-leased pools
            for parallel CI and QA suites. Authenticate with scoped API tokens (Admin Portal → CI/CD API Tokens).
          </Text>
        </div>
        <Group gap="xs">
          <Button
            component="a"
            href="/api/v1/openapi.json"
            target="_blank"
            rel="noreferrer"
            size="xs"
            variant="default"
            leftSection={<ExternalLink size={12} />}
          >
            OpenAPI 3.1 JSON
          </Button>
          <Button
            size="xs"
            variant="default"
            leftSection={<RefreshCw size={12} />}
            loading={loading}
            onClick={() => void loadAll()}
          >
            Refresh
          </Button>
        </Group>
      </Group>

      {error && (
        <Alert color="red" icon={<AlertTriangle size={15} />} role="alert">
          <Text size="xs">{error}</Text>
        </Alert>
      )}

      <Tabs value={subTab} onChange={(v) => setSubTab(v ?? 'scenarios')} variant="pills">
        <Tabs.List mb="sm">
          <Tabs.Tab value="scenarios">Scenarios &amp; Pools ({scenarios.length})</Tabs.Tab>
          <Tabs.Tab value="leases">
            Leases &amp; Pool Items (
            {leases.filter((l) => l.status === 'CHECKED_OUT' || l.status === 'EXPIRED_PENDING_ROLLBACK').length} active)
          </Tabs.Tab>
          <Tabs.Tab value="tryit">Try It &amp; Snippets</Tabs.Tab>
        </Tabs.List>

        <Tabs.Panel value="scenarios">
          <Stack gap="sm">
            <Group justify="space-between" align="center">
              <Group gap={6}>
                <Text size="xs" fw={600}>
                  Saved Reusable Scenarios
                </Text>
                <RuleExamplePopover ruleId="vending-pools" />
              </Group>
              {canEdit && (
                <Button size="xs" color="indigo" leftSection={<Plus size={13} />} onClick={openCreate}>
                  New Scenario
                </Button>
              )}
            </Group>

            {loading && scenarios.length === 0 ? (
              <Group justify="center" py="lg">
                <Loader size="sm" />
              </Group>
            ) : scenarios.length === 0 ? (
              <Paper withBorder p="lg" radius="md" ta="center">
                <Text size="sm" fw={500}>
                  No vending scenarios saved yet
                </Text>
                <Text size="xs" c="dimmed" mt={4}>
                  Create a scenario to pre-warm exclusive slices for parallel test workers, or use Try It &amp; Snippets
                  for stateless vending.
                </Text>
              </Paper>
            ) : (
              <ScrollArea>
                <Table striped withTableBorder fz="xs">
                  <Table.Thead>
                    <Table.Tr>
                      <Table.Th>Scenario / Slug</Table.Th>
                      <Table.Th>Config</Table.Th>
                      <Table.Th>Pool Status</Table.Th>
                      <Table.Th ta="right">Actions</Table.Th>
                    </Table.Tr>
                  </Table.Thead>
                  <Table.Tbody>
                    {scenarios.map((sum) => {
                      const s = sum.scenario;
                      const c = sum.counts;
                      const isBusy = busySlug === s.slug;
                      return (
                        <Table.Tr key={s.scenarioId}>
                          <Table.Td>
                            <Text size="xs" fw={600}>
                              {s.displayName}
                            </Text>
                            <Code fz="10px">{s.slug}</Code>
                            {s.description && (
                              <Text size="10px" c="dimmed" mt={2}>
                                {s.description}
                              </Text>
                            )}
                          </Table.Td>
                          <Table.Td>
                            <Text size="11px">
                              {s.rowsPerTable} row(s)/tbl · {s.outputFormat} · {s.seedMode}
                            </Text>
                            <Text size="10px" c="dimmed">
                              TTL {s.defaultTtlSeconds}s · target {s.poolTargetSize}
                              {s.burnAfterUse ? ' · burn-after-use' : ''}
                              {s.autoReplenish ? ' · auto-refill' : ''}
                            </Text>
                          </Table.Td>
                          <Table.Td>
                            <Group gap={4} wrap="wrap">
                              <Badge size="xs" color="teal" variant="light">
                                {c.available} avail
                              </Badge>
                              <Badge size="xs" color="indigo" variant="light">
                                {c.checkedOut} out
                              </Badge>
                              {c.consumed > 0 && (
                                <Badge size="xs" color="gray" variant="light">
                                  {c.consumed} used
                                </Badge>
                              )}
                              {c.expiredPendingRollback > 0 && (
                                <Badge size="xs" color="orange" variant="filled">
                                  {c.expiredPendingRollback} rollback
                                </Badge>
                              )}
                            </Group>
                          </Table.Td>
                          <Table.Td ta="right">
                            <Group gap={4} justify="flex-end" wrap="nowrap">
                              {canRun && (
                                <>
                                  <Button
                                    size="compact-xs"
                                    variant="default"
                                    loading={isBusy}
                                    onClick={() => void handleRefill(s.slug, s.poolTargetSize > 0 ? undefined : 1)}
                                  >
                                    Refill
                                  </Button>
                                  <Button
                                    size="compact-xs"
                                    variant="filled"
                                    color="indigo"
                                    loading={isBusy}
                                    onClick={() => void handleCheckout(s.slug)}
                                  >
                                    Checkout
                                  </Button>
                                </>
                              )}
                              {canEdit && (
                                <>
                                  <Tooltip label="Edit scenario">
                                    <ActionIcon
                                      size="sm"
                                      variant="subtle"
                                      aria-label={`Edit ${s.slug}`}
                                      onClick={() => openEdit(sum)}
                                    >
                                      <Pencil size={13} />
                                    </ActionIcon>
                                  </Tooltip>
                                  <Tooltip label="Delete scenario">
                                    <ActionIcon
                                      className="sdg-danger-hover"
                                      size="sm"
                                      variant="subtle"
                                      color="gray"
                                      aria-label={`Delete ${s.slug}`}
                                      onClick={() => void handleDeleteScenario(s.slug)}
                                    >
                                      <Trash2 size={13} />
                                    </ActionIcon>
                                  </Tooltip>
                                </>
                              )}
                            </Group>
                          </Table.Td>
                        </Table.Tr>
                      );
                    })}
                  </Table.Tbody>
                </Table>
              </ScrollArea>
            )}
          </Stack>
        </Tabs.Panel>

        <Tabs.Panel value="leases">
          <Stack gap="sm">
            <Group justify="space-between" wrap="wrap">
              <Select
                size="xs"
                w={240}
                clearable
                placeholder="Filter by scenario..."
                data={scenarios.map((s) => ({
                  value: s.scenario.slug,
                  label: `${s.scenario.displayName} (${s.scenario.slug})`,
                }))}
                value={leaseFilter}
                onChange={setLeaseFilter}
              />
              <Text size="11px" c="dimmed">
                Overdue leases are automatically reaped every 30 seconds.
              </Text>
            </Group>

            {leases.length === 0 ? (
              <Paper withBorder p="lg" radius="md" ta="center">
                <Text size="xs" c="dimmed">
                  No pool items or leases yet. Refill or check out a scenario to populate this table.
                </Text>
              </Paper>
            ) : (
              <ScrollArea>
                <Table striped withTableBorder fz="xs">
                  <Table.Thead>
                    <Table.Tr>
                      <Table.Th>Lease ID</Table.Th>
                      <Table.Th>Scenario</Table.Th>
                      <Table.Th>Status</Table.Th>
                      <Table.Th>Holder / Seed</Table.Th>
                      <Table.Th>Expires</Table.Th>
                      <Table.Th ta="right">Actions</Table.Th>
                    </Table.Tr>
                  </Table.Thead>
                  <Table.Tbody>
                    {leases.map((l) => (
                      <Table.Tr key={l.leaseId}>
                        <Table.Td>
                          <Code fz="10px">{l.leaseId}</Code>
                          {l.manifestRunId && (
                            <Badge size="xs" color="orange" variant="outline" ml={4}>
                              DB: {l.manifestRunId}
                            </Badge>
                          )}
                        </Table.Td>
                        <Table.Td>{l.scenarioSlug}</Table.Td>
                        <Table.Td>
                          <Badge
                            size="xs"
                            color={leaseStatusColor(l.status)}
                            variant={l.status === 'EXPIRED_PENDING_ROLLBACK' ? 'filled' : 'light'}
                          >
                            {l.status}
                          </Badge>
                        </Table.Td>
                        <Table.Td>
                          <Text size="11px">{l.holder || '—'}</Text>
                          <Text size="10px" c="dimmed">
                            seed {l.seed} · {summarizeRowCounts(l.rowCounts)}
                          </Text>
                        </Table.Td>
                        <Table.Td>
                          <Text size="11px" c="dimmed">
                            {l.expiresAt ? new Date(l.expiresAt).toLocaleTimeString() : '—'}
                          </Text>
                        </Table.Td>
                        <Table.Td ta="right">
                          {canRun && (l.status === 'CHECKED_OUT' || l.status === 'EXPIRED_PENDING_ROLLBACK') && (
                            <Group gap={4} justify="flex-end" wrap="nowrap">
                              {l.status === 'CHECKED_OUT' && (
                                <Button
                                  size="compact-xs"
                                  variant="subtle"
                                  leftSection={<Clock size={11} />}
                                  onClick={() => void handleRenew(l.leaseId)}
                                >
                                  Renew
                                </Button>
                              )}
                              <Button
                                size="compact-xs"
                                variant="light"
                                color={l.manifestRunId ? 'orange' : 'gray'}
                                leftSection={<RotateCcw size={11} />}
                                onClick={() => requestRelease(l)}
                              >
                                {l.manifestRunId ? 'Release / Rollback' : 'Release'}
                              </Button>
                            </Group>
                          )}
                        </Table.Td>
                      </Table.Tr>
                    ))}
                  </Table.Tbody>
                </Table>
              </ScrollArea>
            )}
          </Stack>
        </Tabs.Panel>

        <Tabs.Panel value="tryit">
          <Stack gap="md">
            <Paper withBorder p="sm" radius="md">
              <Stack gap="xs">
                <Text size="xs" fw={700}>
                  Interactive Stateless Vend (POST /api/v1/projects/{workspace}/vend)
                </Text>
                <SimpleGrid cols={{ base: 1, sm: 4 }} spacing="xs">
                  <NumberInput
                    size="xs"
                    label="Rows / Table"
                    min={1}
                    max={1000}
                    value={vendRows}
                    onChange={(v) => setVendRows(typeof v === 'number' ? v : 1)}
                  />
                  <Select
                    size="xs"
                    label="Format"
                    data={['JSON', 'SQL', 'CSV']}
                    value={vendFormat}
                    onChange={(v) => setVendFormat((v as VendOutputFormat) ?? 'JSON')}
                  />
                  <NumberInput
                    size="xs"
                    label="Seed (optional)"
                    placeholder="Auto-unique"
                    value={vendSeed}
                    onChange={(v) => setVendSeed(typeof v === 'number' ? v : '')}
                  />
                  <TextInput
                    size="xs"
                    label="Idempotency-Key (opt)"
                    placeholder="e.g. test-1"
                    value={vendIdemKey}
                    onChange={(e) => setVendIdemKey(e.currentTarget.value)}
                  />
                </SimpleGrid>
                <MultiSelect
                  size="xs"
                  searchable
                  clearable
                  label="Subset Tables (optional — defaults to all tables)"
                  data={tableOptions}
                  value={vendTables}
                  onChange={setVendTables}
                />
                <Group justify="flex-end">
                  <Button
                    size="xs"
                    color="indigo"
                    leftSection={<Play size={12} />}
                    loading={vending}
                    disabled={!canRun}
                    onClick={() => void handleVendNow()}
                  >
                    Vend Now
                  </Button>
                </Group>

                {vendResult && (
                  <Stack gap={6}>
                    <Group gap={6} wrap="wrap">
                      <Badge size="xs" color="teal" variant="light">
                        {vendResult.vendId}
                      </Badge>
                      <Badge size="xs" variant="outline">
                        seed {vendResult.seed}
                      </Badge>
                      <Badge size="xs" variant="light">
                        {vendResult.durationMs} ms
                      </Badge>
                      <Badge size="xs" variant="light">
                        {summarizeRowCounts(vendResult.rowCounts)}
                      </Badge>
                      {vendResult.replayedFromIdempotencyKey && (
                        <Badge size="xs" color="gray">
                          Idempotent Replay
                        </Badge>
                      )}
                      {vendResult.truncated && (
                        <Badge size="xs" color="orange">
                          Truncated at 10k rows
                        </Badge>
                      )}
                    </Group>
                    <ScrollArea.Autosize mah={280} offsetScrollbars>
                      <Code block fz="11px">
                        {formatOutputPreview(
                          vendResult.format,
                          vendResult.tables,
                          vendResult.formattedText,
                          vendResult.formattedFiles
                        )}
                      </Code>
                    </ScrollArea.Autosize>
                  </Stack>
                )}
              </Stack>
            </Paper>

            <Tabs defaultValue="curl" variant="default">
              <Tabs.List mb="xs">
                <Tabs.Tab value="curl">curl</Tabs.Tab>
                <Tabs.Tab value="playwright">Playwright (TS)</Tabs.Tab>
                <Tabs.Tab value="junit">JUnit 5 (Java)</Tabs.Tab>
              </Tabs.List>
              {[
                { key: 'curl', text: curlSnippet },
                { key: 'playwright', text: playwrightSnippet },
                { key: 'junit', text: junitSnippet },
              ].map((item) => (
                <Tabs.Panel key={item.key} value={item.key}>
                  <Stack gap={4}>
                    <Group justify="flex-end">
                      <CopyButton value={item.text}>
                        {({ copied, copy }) => (
                          <Button
                            size="compact-xs"
                            variant="light"
                            color={copied ? 'teal' : 'indigo'}
                            leftSection={copied ? <Check size={11} /> : <Copy size={11} />}
                            onClick={copy}
                          >
                            {copied ? 'Copied' : 'Copy'}
                          </Button>
                        )}
                      </CopyButton>
                    </Group>
                    <Code block fz="11px">
                      {item.text}
                    </Code>
                  </Stack>
                </Tabs.Panel>
              ))}
            </Tabs>
          </Stack>
        </Tabs.Panel>
      </Tabs>

      {/* Create / Edit Scenario Modal */}
      <Modal
        opened={modalOpen}
        onClose={() => setModalOpen(false)}
        size="lg"
        title={
          <Group gap="xs">
            <Text fw={700} size="sm">
              {editingSlug ? `Edit Scenario · ${editingSlug}` : 'New Vending Scenario'}
            </Text>
            <RuleExamplePopover ruleId="vending-pools" size="sm" />
          </Group>
        }
      >
        <Stack gap="xs">
          <SimpleGrid cols={2} spacing="xs">
            <TextInput
              size="xs"
              required
              label="Display Name"
              placeholder="Enterprise Customer"
              value={form.displayName}
              onChange={(e) => setForm((f) => ({ ...f, displayName: e.currentTarget.value }))}
            />
            <TextInput
              size="xs"
              label="Slug (optional)"
              placeholder="enterprise-customer"
              value={form.slug ?? ''}
              onChange={(e) => setForm((f) => ({ ...f, slug: e.currentTarget.value }))}
            />
          </SimpleGrid>
          <Textarea
            size="xs"
            autosize
            minRows={1}
            maxRows={3}
            label="Description"
            value={form.description ?? ''}
            onChange={(e) => setForm((f) => ({ ...f, description: e.currentTarget.value }))}
          />
          <MultiSelect
            size="xs"
            searchable
            clearable
            label="Subset Tables (optional)"
            data={tableOptions}
            value={form.subsetTables ?? []}
            onChange={(v) => setForm((f) => ({ ...f, subsetTables: v }))}
          />
          <SimpleGrid cols={3} spacing="xs">
            <NumberInput
              size="xs"
              label="Rows / Table"
              min={1}
              max={1000}
              value={form.rowsPerTable ?? 1}
              onChange={(v) => setForm((f) => ({ ...f, rowsPerTable: typeof v === 'number' ? v : 1 }))}
            />
            <Select
              size="xs"
              label="Output Format"
              data={['JSON', 'SQL', 'CSV']}
              value={form.outputFormat ?? 'JSON'}
              onChange={(v) => setForm((f) => ({ ...f, outputFormat: (v as VendOutputFormat) ?? 'JSON' }))}
            />
            <Select
              size="xs"
              label="Seed Mode"
              data={['SEQUENTIAL', 'RANDOM', 'FIXED']}
              value={form.seedMode ?? 'SEQUENTIAL'}
              onChange={(v) => setForm((f) => ({ ...f, seedMode: (v as VendSeedMode) ?? 'SEQUENTIAL' }))}
            />
          </SimpleGrid>
          <SimpleGrid cols={3} spacing="xs">
            <NumberInput
              size="xs"
              label="Default TTL (sec)"
              min={30}
              max={86400}
              value={form.defaultTtlSeconds ?? 900}
              onChange={(v) => setForm((f) => ({ ...f, defaultTtlSeconds: typeof v === 'number' ? v : 900 }))}
            />
            <NumberInput
              size="xs"
              label="Pool Target Size"
              min={0}
              max={200}
              value={form.poolTargetSize ?? 0}
              onChange={(v) => setForm((f) => ({ ...f, poolTargetSize: typeof v === 'number' ? v : 0 }))}
            />
            {form.seedMode === 'FIXED' && (
              <NumberInput
                size="xs"
                label="Fixed Seed"
                value={form.fixedSeed ?? ''}
                onChange={(v) => setForm((f) => ({ ...f, fixedSeed: typeof v === 'number' ? v : null }))}
              />
            )}
          </SimpleGrid>
          <Group gap="md" mt={4}>
            <Switch
              size="xs"
              label="Include child tables"
              checked={form.includeChildren ?? true}
              onChange={(e) => setForm((f) => ({ ...f, includeChildren: e.currentTarget.checked }))}
            />
            <Switch
              size="xs"
              label="Burn after use"
              checked={Boolean(form.burnAfterUse)}
              onChange={(e) => setForm((f) => ({ ...f, burnAfterUse: e.currentTarget.checked }))}
            />
            <Switch
              size="xs"
              label="Auto-replenish"
              checked={form.autoReplenish ?? true}
              onChange={(e) => setForm((f) => ({ ...f, autoReplenish: e.currentTarget.checked }))}
            />
          </Group>
          <Group justify="flex-end" mt="sm">
            <Button size="xs" variant="default" onClick={() => setModalOpen(false)}>
              Cancel
            </Button>
            <Button size="xs" color="indigo" loading={saving} onClick={() => void handleSaveScenario()}>
              {editingSlug ? 'Save Changes' : 'Create Scenario'}
            </Button>
          </Group>
        </Stack>
      </Modal>

      {/* Checkout Result Modal */}
      <Modal
        opened={checkoutResult != null}
        onClose={() => setCheckoutResult(null)}
        size="lg"
        title={checkoutResult ? `Checked Out · ${checkoutResult.lease.leaseId}` : 'Checked Out'}
      >
        {checkoutResult && (
          <Stack gap="xs">
            <Group gap={6} wrap="wrap">
              <Badge size="xs" color={checkoutResult.servedFromPool ? 'teal' : 'indigo'}>
                {checkoutResult.servedFromPool ? 'Served from pool' : 'Generated on demand'}
              </Badge>
              <Badge size="xs" variant="outline">
                seed {checkoutResult.lease.seed}
              </Badge>
              <Badge size="xs" variant="light">
                {summarizeRowCounts(checkoutResult.lease.rowCounts)}
              </Badge>
            </Group>
            <ScrollArea.Autosize mah={360} offsetScrollbars>
              <Code block fz="11px">
                {formatOutputPreview(
                  checkoutResult.format,
                  checkoutResult.tables,
                  checkoutResult.formattedText,
                  checkoutResult.formattedFiles
                )}
              </Code>
            </ScrollArea.Autosize>
          </Stack>
        )}
      </Modal>

      {/* DB-Seeded Lease Release / Rollback Modal */}
      <Modal
        opened={releaseTarget != null}
        onClose={() => setReleaseTarget(null)}
        size="md"
        title="Release DB-Seeded Lease"
      >
        {releaseTarget && (
          <Stack gap="xs">
            <Text size="xs" c="dimmed">
              This lease seeded rows under manifest <Code fz="11px">{releaseTarget.manifestRunId}</Code>. Because SDG
              Studio never stores DB passwords, supply the target DB credentials once to run surgical rollback — or mark
              it consumed and roll back later from <strong>Generate &amp; Runs</strong>.
            </Text>
            <Checkbox
              size="xs"
              label="Skip DB rollback (just mark lease CONSUMED)"
              checked={relSkipRollback}
              onChange={(e) => setRelSkipRollback(e.currentTarget.checked)}
            />
            {!relSkipRollback && (
              <>
                <TextInput
                  size="xs"
                  label="Target JDBC URL"
                  value={relJdbcUrl}
                  onChange={(e) => setRelJdbcUrl(e.currentTarget.value)}
                />
                <Group grow>
                  <TextInput
                    size="xs"
                    label="Username"
                    value={relUser}
                    onChange={(e) => setRelUser(e.currentTarget.value)}
                  />
                  <PasswordInput
                    size="xs"
                    label="Password"
                    value={relPass}
                    onChange={(e) => setRelPass(e.currentTarget.value)}
                  />
                </Group>
              </>
            )}
            <Group justify="flex-end" mt="xs">
              <Button size="xs" variant="default" onClick={() => setReleaseTarget(null)}>
                Cancel
              </Button>
              <Button
                size="xs"
                color="orange"
                loading={releasing}
                onClick={() => void executeRelease(releaseTarget.leaseId)}
              >
                {relSkipRollback ? 'Mark Consumed' : relJdbcUrl.trim() ? 'Rollback & Release' : 'Flag Pending Rollback'}
              </Button>
            </Group>
          </Stack>
        )}
      </Modal>
    </Stack>
  );
}
