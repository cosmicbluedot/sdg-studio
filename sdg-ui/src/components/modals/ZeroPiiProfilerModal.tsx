import { useEffect, useMemo, useRef, useState } from 'react';
import {
  Accordion,
  Alert,
  Badge,
  Button,
  Checkbox,
  Code,
  CopyButton,
  Divider,
  FileInput,
  Group,
  Modal,
  NumberInput,
  Paper,
  PasswordInput,
  ScrollArea,
  Select,
  SimpleGrid,
  Slider,
  Stack,
  Switch,
  Tabs,
  Text,
  Textarea,
  TextInput,
} from '@mantine/core';
import { notifications } from '@mantine/notifications';
import {
  Activity,
  AlertTriangle,
  ArrowLeft,
  Check,
  Copy,
  Database,
  Download,
  FileJson,
  FileSpreadsheet,
  Lock,
  ShieldCheck,
} from 'lucide-react';
import { api } from '../../api';
import { withStableKeys } from '../../utils/listKeys';
import { RuleExamplePopover } from '../RuleExamplePopover';
import {
  formatTableId,
  type DataSourceConfig,
  type DialectType,
  type PrivacySettings,
  type ProfileApplyOptions,
  type ProfileResponse,
  type ProjectConfig,
  type StatisticalProfile,
  type TableDef,
  type ValidationIssue,
} from '../../types';

const DEFAULT_PRIVACY: PrivacySettings = {
  differentialPrivacyEnabled: true,
  epsilon: 2.0,
  kAnonymityThreshold: 5,
  maxEnumCardinality: 25,
  maxSampleRowsPerTable: 5000,
  suppressPiiHistograms: true,
  seed: 42,
};

const DEFAULT_OPTIONS: ProfileApplyOptions = {
  applyCurves: true,
  applyCategories: true,
  applyNullRates: true,
  applySeasonality: true,
  applyCorrelations: true,
  applyNullGroups: true,
  applyCardinalities: true,
  applyCategoricalDeps: true,
  applyTimeSeries: true,
  applyAutoPii: true,
  applyMaskingPolicy: false,
  overwriteExisting: false,
};

interface ZeroPiiProfilerModalProps {
  opened: boolean;
  workspace: string;
  dataSources: DataSourceConfig[];
  tables: TableDef[];
  config: ProjectConfig;
  canEdit: boolean;
  onApplyDraft: (nextConfig: ProjectConfig, issues: ValidationIssue[], summary: string) => void;
  onClose: () => void;
}

function splitCsvList(raw: string): string[] | undefined {
  const items = raw
    .split(',')
    .map((s) => s.trim())
    .filter(Boolean);
  return items.length > 0 ? items : undefined;
}

export function ZeroPiiProfilerModal({
  opened,
  workspace,
  dataSources,
  tables,
  config,
  canEdit,
  onApplyDraft,
  onClose,
}: ZeroPiiProfilerModalProps) {
  const [tab, setTab] = useState<string>('csv');
  const [privacy, setPrivacy] = useState<PrivacySettings>(DEFAULT_PRIVACY);
  const [options, setOptions] = useState<ProfileApplyOptions>(DEFAULT_OPTIONS);
  const [optionsDirty, setOptionsDirty] = useState(false);

  // Live JDBC inputs
  const [dsId, setDsId] = useState<string | null>(dataSources[0]?.id ?? null);
  const [jdbcUrl, setJdbcUrl] = useState('');
  const [username, setUsername] = useState('');
  const [password, setPassword] = useState('');
  const [schemasRaw, setSchemasRaw] = useState('');
  const [tablesRaw, setTablesRaw] = useState('');

  // CSV inputs
  const [csvFiles, setCsvFiles] = useState<File[]>([]);
  const [csvTargetTable, setCsvTargetTable] = useState<string | null>(null);

  // Air-gapped profile.json inputs
  const [jsonFile, setJsonFile] = useState<File | null>(null);
  const [jsonText, setJsonText] = useState('');

  const [busy, setBusy] = useState(false);
  const [applying, setApplying] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [result, setResult] = useState<ProfileResponse | null>(null);
  const abortRef = useRef<AbortController | null>(null);

  useEffect(() => {
    if (!opened) {
      abortRef.current?.abort();
      setError(null);
      setPassword('');
    }
  }, [opened]);

  useEffect(() => {
    if (!workspace) return;
    abortRef.current?.abort();
    setResult(null);
    setError(null);
    setCsvFiles([]);
    setCsvTargetTable(null);
    setJsonFile(null);
    setJsonText('');
    setDsId(dataSources[0]?.id ?? null);
    setOptionsDirty(false);
  }, [workspace, dataSources]);

  const tableOptions = useMemo(
    () =>
      tables.map((t) => {
        const fq = formatTableId(t.id);
        return { value: fq, label: fq };
      }),
    [tables]
  );

  const selectedDs = dataSources.find((d) => d.id === dsId) ?? dataSources[0];
  const cliSnippet = `java -jar sdg-cli.jar profile \\\n  --jdbc-url "jdbc:postgresql://prod-replica:5432/app" \\\n  --user readonly_user --password "$DB_PASS" \\\n  --schema public --epsilon ${privacy.differentialPrivacyEnabled ? (privacy.epsilon ?? 2.0) : 2.0} \\\n  --k-anonymity ${privacy.kAnonymityThreshold} --max-rows ${privacy.maxSampleRowsPerTable} \\\n  --out-profile ${workspace}-profile.json`;

  function updateOption<K extends keyof ProfileApplyOptions>(key: K, value: ProfileApplyOptions[K]) {
    setOptions((prev) => ({ ...prev, [key]: value }));
    if (result) setOptionsDirty(true);
  }

  function startController(): AbortSignal {
    abortRef.current?.abort();
    const ctrl = new AbortController();
    abortRef.current = ctrl;
    return ctrl.signal;
  }

  async function handleRunJdbc() {
    if (!jdbcUrl.trim()) {
      setError('Enter a JDBC URL for the read-only source database.');
      return;
    }
    setBusy(true);
    setError(null);
    try {
      const signal = startController();
      const dialect: DialectType | undefined = selectedDs?.dialect;
      const res = await api.profileJdbcZeroPii(
        workspace,
        {
          connection: {
            jdbcUrl: jdbcUrl.trim(),
            username: username.trim(),
            password,
            dialect,
            schemas: splitCsvList(schemasRaw),
            dataSourceId: dataSources.length > 1 ? (dsId ?? undefined) : undefined,
            includeTables: splitCsvList(tablesRaw),
          },
          privacy,
          options,
          configOverride: config,
          save: false,
        },
        signal
      );
      setResult(res);
      setOptionsDirty(false);
    } catch (e) {
      if ((e as Error)?.name !== 'AbortError') setError(String(e));
    } finally {
      setBusy(false);
    }
  }

  async function handleRunCsv() {
    if (csvFiles.length === 0) {
      setError('Select one or more CSV files to profile.');
      return;
    }
    setBusy(true);
    setError(null);
    try {
      const signal = startController();
      const res = await api.profileCsvZeroPii(
        workspace,
        csvFiles,
        privacy,
        options,
        csvFiles.length === 1 ? csvTargetTable : null,
        config,
        signal
      );
      setResult(res);
      setOptionsDirty(false);
    } catch (e) {
      if ((e as Error)?.name !== 'AbortError') setError(String(e));
    } finally {
      setBusy(false);
    }
  }

  async function handleLoadJsonFile(file: File | null) {
    setJsonFile(file);
    if (!file) return;
    try {
      const text = await file.text();
      setJsonText(text);
      setError(null);
    } catch (e) {
      setError(`Could not read file: ${String(e)}`);
    }
  }

  async function handleImportJson() {
    if (!jsonText.trim()) {
      setError('Choose a profile.json file or paste its JSON contents.');
      return;
    }
    let parsed: StatisticalProfile;
    try {
      parsed = JSON.parse(jsonText) as StatisticalProfile;
      if (!parsed || !Array.isArray(parsed.tables)) {
        throw new Error('JSON must contain a "tables" array.');
      }
    } catch (e) {
      setError(`Invalid profile.json: ${(e as Error).message}`);
      return;
    }
    setBusy(true);
    setError(null);
    try {
      const signal = startController();
      const res = await api.importStatisticalProfile(
        workspace,
        { profile: parsed, options, configOverride: config },
        signal
      );
      setResult(res);
      setOptionsDirty(false);
    } catch (e) {
      if ((e as Error)?.name !== 'AbortError') setError(String(e));
    } finally {
      setBusy(false);
    }
  }

  async function handleApplyToDraft() {
    if (!result) return;
    setApplying(true);
    setError(null);
    try {
      let applyRes = result.applyResult;
      if (optionsDirty) {
        const refreshed = await api.importStatisticalProfile(workspace, {
          profile: result.profile,
          options,
          configOverride: config,
        });
        applyRes = refreshed.applyResult;
        setResult(refreshed);
        setOptionsDirty(false);
      }
      const totalChanges = Object.values(applyRes.countsByKind).reduce((a, b) => a + b, 0);
      onApplyDraft(
        applyRes.updatedConfig,
        applyRes.remainingIssues,
        `Applied ${totalChanges} profiled rule(s) to draft — click Save to persist.`
      );
      onClose();
    } catch (e) {
      setError(String(e));
    } finally {
      setApplying(false);
    }
  }

  function handleDownloadProfileJson() {
    if (!result) return;
    const blob = new Blob([JSON.stringify(result.profile, null, 2)], { type: 'application/json' });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = `${workspace}-profile.json`;
    a.click();
    URL.revokeObjectURL(url);
    notifications.show({
      title: 'Downloaded zero-PII profile.json',
      message: 'Contains aggregate statistics only — safe to inspect and share across environments.',
      color: 'teal',
    });
  }

  const profileStats = useMemo(() => {
    if (!result) return null;
    const p = result.profile;
    let curves = 0;
    let categories = 0;
    let relationships = 0;
    let piiSuppressed = 0;
    for (const t of p.tables) {
      for (const c of t.columns) {
        if (c.recommendedDistribution && c.quantiles && c.quantiles.length > 0) curves++;
        if (c.categoryCounts && Object.keys(c.categoryCounts).length > 0) categories++;
        if (c.histogramSuppressed && c.detectedPiiStrategy) piiSuppressed++;
      }
      relationships +=
        t.correlations.length +
        t.nullGroups.length +
        t.cardinalities.length +
        t.categoricalDeps.length +
        t.timeSeries.length;
    }
    return {
      tables: p.tables.length,
      curves,
      categories,
      relationships,
      piiFindings: p.piiFindings.length,
      piiSuppressed,
    };
  }, [result]);

  const privacyPanel = (
    <Paper withBorder p="sm" radius="md">
      <Group gap="xs" mb="xs">
        <Lock size={14} color="var(--mantine-color-teal-6)" />
        <Text size="xs" fw={700}>
          Privacy &amp; Sampling Guardrails
        </Text>
        <RuleExamplePopover ruleId="differential-privacy" />
      </Group>
      <SimpleGrid cols={{ base: 1, sm: 2 }} spacing="sm">
        <Stack gap={6}>
          <Switch
            size="xs"
            label="Enable Differential Privacy (ε)"
            description="Adds Laplace noise to counts/histograms and PAVA-monotonic perturbation to quantiles."
            checked={privacy.differentialPrivacyEnabled}
            onChange={(e) =>
              setPrivacy((p) => ({
                ...p,
                differentialPrivacyEnabled: e.currentTarget.checked,
                epsilon: e.currentTarget.checked ? (p.epsilon ?? 2.0) : p.epsilon,
              }))
            }
          />
          {privacy.differentialPrivacyEnabled && (
            <div>
              <Group justify="space-between" mb={2}>
                <Text size="11px" c="dimmed">
                  Privacy budget (ε) — lower is stricter
                </Text>
                <Badge size="xs" variant="light" color="teal">
                  ε = {(privacy.epsilon ?? 2.0).toFixed(1)}
                </Badge>
              </Group>
              <Slider
                size="xs"
                min={0.5}
                max={10}
                step={0.5}
                aria-label="Differential privacy epsilon"
                value={privacy.epsilon ?? 2.0}
                onChange={(v) => setPrivacy((p) => ({ ...p, epsilon: v }))}
                marks={[
                  { value: 0.5, label: '0.5' },
                  { value: 2, label: '2.0' },
                  { value: 5, label: '5.0' },
                  { value: 10, label: '10' },
                ]}
              />
            </div>
          )}
        </Stack>
        <SimpleGrid cols={2} spacing="xs">
          <NumberInput
            size="xs"
            label="k-anonymity min"
            description="Hide values below k"
            min={1}
            max={1000}
            value={privacy.kAnonymityThreshold}
            onChange={(v) => setPrivacy((p) => ({ ...p, kAnonymityThreshold: Math.max(1, Number(v) || 5) }))}
          />
          <NumberInput
            size="xs"
            label="Max rows / table"
            description="Bounded reservoir"
            min={100}
            max={25000}
            step={500}
            value={privacy.maxSampleRowsPerTable}
            onChange={(v) =>
              setPrivacy((p) => ({
                ...p,
                maxSampleRowsPerTable: Math.min(25000, Math.max(100, Number(v) || 5000)),
              }))
            }
          />
          <Switch
            size="xs"
            label="Suppress PII histograms"
            checked={privacy.suppressPiiHistograms}
            onChange={(e) => setPrivacy((p) => ({ ...p, suppressPiiHistograms: e.currentTarget.checked }))}
            style={{ gridColumn: '1 / -1' }}
          />
        </SimpleGrid>
      </SimpleGrid>
    </Paper>
  );

  const errorCount = result?.applyResult.remainingIssues.filter((i) => i.severity === 'ERROR').length ?? 0;
  const warnCount = result?.applyResult.remainingIssues.filter((i) => i.severity === 'WARNING').length ?? 0;

  return (
    <Modal
      opened={opened}
      onClose={onClose}
      size="xl"
      title={
        <Group gap="xs">
          <Activity size={17} color="var(--mantine-color-teal-6)" />
          <Text fw={700} size="sm">
            Zero-PII Statistical Profiler
          </Text>
          <Badge size="xs" variant="light" color="teal">
            No Raw Rows Stored
          </Badge>
          <RuleExamplePopover ruleId="zero-pii-profiler" size="sm" />
        </Group>
      }
    >
      <Stack gap="sm">
        {error && (
          <Alert color="red" icon={<AlertTriangle size={15} />} role="alert" aria-live="polite">
            {error}
          </Alert>
        )}

        {!result ? (
          <>
            <Text size="xs" c="dimmed">
              Learn realistic curves, weighted categories, correlations, blank-together groups, parent-child counts, and
              PII columns without storing raw production rows. Everything lands in your draft for review before saving.
            </Text>

            <Tabs
              value={tab}
              onChange={(v) => {
                setTab(v ?? 'csv');
                setError(null);
              }}
            >
              <Tabs.List mb="sm">
                <Tabs.Tab value="csv" leftSection={<FileSpreadsheet size={14} />}>
                  Upload CSV(s)
                </Tabs.Tab>
                <Tabs.Tab value="jdbc" leftSection={<Database size={14} />}>
                  Live Database
                </Tabs.Tab>
                <Tabs.Tab value="import" leftSection={<FileJson size={14} />}>
                  Import profile.json (Air-Gapped)
                </Tabs.Tab>
              </Tabs.List>

              <Tabs.Panel value="csv">
                <Stack gap="sm">
                  <FileInput
                    size="xs"
                    label="CSV file(s)"
                    description="Streamed in memory only — raw CSV files and rows are never written to disk. Filename stems match table names automatically."
                    placeholder="Select one or more .csv files"
                    accept=".csv,text/csv"
                    multiple
                    clearable
                    value={csvFiles}
                    onChange={setCsvFiles}
                  />
                  {csvFiles.length === 1 && tableOptions.length > 0 && (
                    <Select
                      size="xs"
                      label="Target table (optional)"
                      description="Defaults to matching the CSV filename to a table in this project."
                      placeholder="Auto-match from filename"
                      data={tableOptions}
                      searchable
                      clearable
                      value={csvTargetTable}
                      onChange={setCsvTargetTable}
                    />
                  )}
                  {privacyPanel}
                  <Group justify="flex-end">
                    <Button variant="default" size="xs" onClick={onClose}>
                      Cancel
                    </Button>
                    <Button
                      size="xs"
                      color="indigo"
                      loading={busy}
                      disabled={!canEdit || csvFiles.length === 0}
                      leftSection={<ShieldCheck size={14} />}
                      onClick={handleRunCsv}
                    >
                      Profile CSV (Zero Raw Storage)
                    </Button>
                  </Group>
                </Stack>
              </Tabs.Panel>

              <Tabs.Panel value="jdbc">
                <Stack gap="sm">
                  {dataSources.length > 1 && (
                    <Select
                      size="xs"
                      label="Target data source"
                      data={dataSources.map((d) => ({ value: d.id, label: `${d.name || d.id} (${d.dialect})` }))}
                      value={dsId}
                      onChange={setDsId}
                    />
                  )}
                  <TextInput
                    size="xs"
                    required
                    label="JDBC URL (read-only recommended)"
                    placeholder="jdbc:postgresql://localhost:5432/mydb"
                    value={jdbcUrl}
                    onChange={(e) => setJdbcUrl(e.currentTarget.value)}
                  />
                  <SimpleGrid cols={2} spacing="xs">
                    <TextInput
                      size="xs"
                      label="Username"
                      value={username}
                      onChange={(e) => setUsername(e.currentTarget.value)}
                    />
                    <PasswordInput
                      size="xs"
                      label="Password"
                      description="Never stored on the server"
                      value={password}
                      onChange={(e) => setPassword(e.currentTarget.value)}
                    />
                  </SimpleGrid>
                  <SimpleGrid cols={2} spacing="xs">
                    <TextInput
                      size="xs"
                      label="Schemas (optional, comma-separated)"
                      placeholder="public"
                      value={schemasRaw}
                      onChange={(e) => setSchemasRaw(e.currentTarget.value)}
                    />
                    <TextInput
                      size="xs"
                      label="Include tables (optional, comma-separated)"
                      placeholder="orders, order_items"
                      value={tablesRaw}
                      onChange={(e) => setTablesRaw(e.currentTarget.value)}
                    />
                  </SimpleGrid>
                  {privacyPanel}
                  <Group justify="flex-end">
                    <Button variant="default" size="xs" onClick={onClose}>
                      Cancel
                    </Button>
                    <Button
                      size="xs"
                      color="indigo"
                      loading={busy}
                      disabled={!canEdit || !jdbcUrl.trim()}
                      leftSection={<ShieldCheck size={14} />}
                      onClick={handleRunJdbc}
                    >
                      Run Zero-PII Profile
                    </Button>
                  </Group>
                </Stack>
              </Tabs.Panel>

              <Tabs.Panel value="import">
                <Stack gap="sm">
                  <Paper withBorder p="xs" radius="md">
                    <Group justify="space-between" mb={4}>
                      <Text size="xs" fw={600}>
                        Air-gapped production CLI command
                      </Text>
                      <CopyButton value={cliSnippet}>
                        {({ copied, copy }) => (
                          <Button
                            size="compact-xs"
                            variant="subtle"
                            leftSection={copied ? <Check size={12} /> : <Copy size={12} />}
                            onClick={copy}
                          >
                            {copied ? 'Copied' : 'Copy'}
                          </Button>
                        )}
                      </CopyButton>
                    </Group>
                    <Code block fz="11px">
                      {cliSnippet}
                    </Code>
                  </Paper>
                  <FileInput
                    size="xs"
                    label="Upload profile.json"
                    placeholder="Choose exported profile.json"
                    accept=".json,application/json"
                    clearable
                    value={jsonFile}
                    onChange={handleLoadJsonFile}
                  />
                  <Textarea
                    size="xs"
                    label="Or paste profile.json"
                    minRows={5}
                    maxRows={10}
                    autosize
                    styles={{ input: { fontFamily: 'monospace', fontSize: 11 } }}
                    placeholder='{ "schemaVersion": 1, "tables": [ ... ] }'
                    value={jsonText}
                    onChange={(e) => setJsonText(e.currentTarget.value)}
                  />
                  <Group justify="flex-end">
                    <Button variant="default" size="xs" onClick={onClose}>
                      Cancel
                    </Button>
                    <Button
                      size="xs"
                      color="indigo"
                      loading={busy}
                      disabled={!canEdit || !jsonText.trim()}
                      leftSection={<FileJson size={14} />}
                      onClick={handleImportJson}
                    >
                      Inspect &amp; Preview Profile
                    </Button>
                  </Group>
                </Stack>
              </Tabs.Panel>
            </Tabs>
          </>
        ) : (
          <Stack gap="sm">
            <Group justify="space-between" wrap="wrap" gap="xs">
              <Group gap={6} wrap="wrap">
                <Badge size="sm" color="teal" variant="light" leftSection={<ShieldCheck size={12} />}>
                  Zero raw rows stored
                </Badge>
                <Badge size="sm" color="indigo" variant="light">
                  Source: {result.profile.sourceKind}
                </Badge>
                <Badge size="sm" color="gray" variant="light">
                  k ≥ {result.profile.privacy.kAnonymityThreshold}
                </Badge>
                {result.profile.privacy.differentialPrivacyEnabled && (
                  <Badge size="sm" color="teal" variant="outline">
                    DP ε = {(result.profile.privacy.epsilon ?? 2.0).toFixed(1)}
                  </Badge>
                )}
                {(profileStats?.piiSuppressed ?? 0) > 0 && (
                  <Badge size="sm" color="orange" variant="light">
                    {profileStats!.piiSuppressed} PII histogram(s) suppressed
                  </Badge>
                )}
              </Group>
              <Button
                size="compact-xs"
                variant="subtle"
                leftSection={<ArrowLeft size={12} />}
                onClick={() => {
                  setResult(null);
                  setError(null);
                }}
              >
                Profile another source
              </Button>
            </Group>

            {profileStats && (
              <SimpleGrid cols={{ base: 2, sm: 4 }} spacing="xs">
                <Paper withBorder p="xs" radius="md">
                  <Text size="10px" c="dimmed" tt="uppercase" fw={700}>
                    Tables Profiled
                  </Text>
                  <Text size="lg" fw={700}>
                    {profileStats.tables}
                  </Text>
                </Paper>
                <Paper withBorder p="xs" radius="md">
                  <Text size="10px" c="dimmed" tt="uppercase" fw={700}>
                    Curves &amp; Categories
                  </Text>
                  <Text size="lg" fw={700}>
                    {profileStats.curves} / {profileStats.categories}
                  </Text>
                </Paper>
                <Paper withBorder p="xs" radius="md">
                  <Text size="10px" c="dimmed" tt="uppercase" fw={700}>
                    Relationships Found
                  </Text>
                  <Text size="lg" fw={700}>
                    {profileStats.relationships}
                  </Text>
                </Paper>
                <Paper withBorder p="xs" radius="md">
                  <Text size="10px" c="dimmed" tt="uppercase" fw={700}>
                    PII Columns Detected
                  </Text>
                  <Text size="lg" fw={700} c={profileStats.piiFindings > 0 ? 'orange' : undefined}>
                    {profileStats.piiFindings}
                  </Text>
                </Paper>
              </SimpleGrid>
            )}

            <Paper withBorder p="sm" radius="md">
              <Group justify="space-between" mb="xs">
                <Text size="xs" fw={700}>
                  Select what to apply to your project draft
                </Text>
                <Switch
                  size="xs"
                  color="orange"
                  label="Overwrite existing custom rules"
                  checked={options.overwriteExisting}
                  onChange={(e) => updateOption('overwriteExisting', e.currentTarget.checked)}
                />
              </Group>
              <SimpleGrid cols={{ base: 2, sm: 3 }} spacing={6}>
                <Checkbox
                  size="xs"
                  label="Numeric curves"
                  checked={options.applyCurves}
                  onChange={(e) => updateOption('applyCurves', e.currentTarget.checked)}
                />
                <Checkbox
                  size="xs"
                  label="Weighted categories"
                  checked={options.applyCategories}
                  onChange={(e) => updateOption('applyCategories', e.currentTarget.checked)}
                />
                <Checkbox
                  size="xs"
                  label="Null rates"
                  checked={options.applyNullRates}
                  onChange={(e) => updateOption('applyNullRates', e.currentTarget.checked)}
                />
                <Checkbox
                  size="xs"
                  label="Date seasonality"
                  checked={options.applySeasonality}
                  onChange={(e) => updateOption('applySeasonality', e.currentTarget.checked)}
                />
                <Checkbox
                  size="xs"
                  label="Linked correlations"
                  checked={options.applyCorrelations}
                  onChange={(e) => updateOption('applyCorrelations', e.currentTarget.checked)}
                />
                <Checkbox
                  size="xs"
                  label="Blank-together groups"
                  checked={options.applyNullGroups}
                  onChange={(e) => updateOption('applyNullGroups', e.currentTarget.checked)}
                />
                <Checkbox
                  size="xs"
                  label="Parent-child count curves"
                  checked={options.applyCardinalities}
                  onChange={(e) => updateOption('applyCardinalities', e.currentTarget.checked)}
                />
                <Checkbox
                  size="xs"
                  label="Category CPT rules"
                  checked={options.applyCategoricalDeps}
                  onChange={(e) => updateOption('applyCategoricalDeps', e.currentTarget.checked)}
                />
                <Checkbox
                  size="xs"
                  label="Time-series drift"
                  checked={options.applyTimeSeries}
                  onChange={(e) => updateOption('applyTimeSeries', e.currentTarget.checked)}
                />
                <Checkbox
                  size="xs"
                  label="Auto-PII Faker rules"
                  checked={options.applyAutoPii}
                  onChange={(e) => updateOption('applyAutoPii', e.currentTarget.checked)}
                />
                <Checkbox
                  size="xs"
                  label="Copy & Mask policy"
                  checked={options.applyMaskingPolicy}
                  onChange={(e) => updateOption('applyMaskingPolicy', e.currentTarget.checked)}
                />
              </SimpleGrid>
              {!optionsDirty && Object.keys(result.applyResult.countsByKind).length > 0 && (
                <Group gap={6} mt="xs" wrap="wrap">
                  <Text size="11px" c="dimmed">
                    Ready to add:
                  </Text>
                  {Object.entries(result.applyResult.countsByKind).map(([k, v]) => (
                    <Badge key={k} size="xs" variant="dot" color="indigo">
                      {v} {k}
                    </Badge>
                  ))}
                </Group>
              )}
              {optionsDirty && (
                <Text size="11px" c="dimmed" mt="xs">
                  Options updated — counts will recompute cleanly when you click Apply to Project Draft.
                </Text>
              )}
            </Paper>

            {(errorCount > 0 || warnCount > 0) && (
              <Alert
                color={errorCount > 0 ? 'red' : 'orange'}
                icon={<AlertTriangle size={15} />}
                title={`Validation preview: ${errorCount} error(s), ${warnCount} warning(s)`}
              >
                <Text size="xs">
                  {result.applyResult.remainingIssues
                    .slice(0, 3)
                    .map((i) => i.message)
                    .join(' · ')}
                  {result.applyResult.remainingIssues.length > 3
                    ? ` (+${result.applyResult.remainingIssues.length - 3} more)`
                    : ''}
                </Text>
              </Alert>
            )}

            <ScrollArea.Autosize mah={230} offsetScrollbars>
              <Accordion variant="separated" chevronPosition="left">
                {result.profile.tables.map((t) => (
                  <Accordion.Item key={t.table} value={t.table}>
                    <Accordion.Control py={6}>
                      <Group justify="space-between" pr="xs">
                        <Text size="xs" fw={600} ff="monospace">
                          {t.table}
                        </Text>
                        <Group gap={4}>
                          <Badge size="xs" variant="light" color="gray">
                            {t.rowCount.toLocaleString()} rows ({t.profiledRows.toLocaleString()} sampled)
                          </Badge>
                          {t.correlations.length > 0 && (
                            <Badge size="xs" variant="light" color="indigo">
                              {t.correlations.length} corr
                            </Badge>
                          )}
                          {t.nullGroups.length > 0 && (
                            <Badge size="xs" variant="light" color="gray">
                              {t.nullGroups.length} null grp
                            </Badge>
                          )}
                          {t.categoricalDeps.length > 0 && (
                            <Badge size="xs" variant="light" color="gray">
                              {t.categoricalDeps.length} CPT
                            </Badge>
                          )}
                          {t.cardinalities.length > 0 && (
                            <Badge size="xs" variant="light" color="teal">
                              {t.cardinalities[0].recommendedDistribution}
                            </Badge>
                          )}
                        </Group>
                      </Group>
                    </Accordion.Control>
                    <Accordion.Panel>
                      <Stack gap={4}>
                        {t.columns.map((c) => (
                          <Group key={c.column} justify="space-between" gap="xs" wrap="nowrap">
                            <Group gap={6} wrap="nowrap" style={{ minWidth: 0 }}>
                              <Text size="11px" ff="monospace" truncate>
                                {c.column}
                              </Text>
                              <Text size="10px" c="dimmed">
                                {c.logicalType}
                              </Text>
                              {c.detectedPiiStrategy && (
                                <Badge size="xs" color="orange" variant="light">
                                  PII · {c.detectedPiiStrategy}
                                </Badge>
                              )}
                            </Group>
                            <Group gap={4} wrap="nowrap">
                              {c.recommendedDistribution && (
                                <Badge size="xs" variant="outline" color="indigo">
                                  {c.recommendedDistribution}
                                  {c.fitScorePct != null ? ` (${Math.round(c.fitScorePct)}%)` : ''}
                                </Badge>
                              )}
                              {c.categoryCounts && (
                                <Badge size="xs" variant="outline" color="teal">
                                  {Object.keys(c.categoryCounts).length} cats
                                </Badge>
                              )}
                              {c.histogramSuppressed && !c.detectedPiiStrategy && (
                                <Text size="10px" c="dimmed">
                                  high-card (omitted)
                                </Text>
                              )}
                              {c.nullRate > 0.005 && (
                                <Text size="10px" c="dimmed">
                                  {Math.round(c.nullRate * 100)}% null
                                </Text>
                              )}
                            </Group>
                          </Group>
                        ))}
                      </Stack>
                    </Accordion.Panel>
                  </Accordion.Item>
                ))}
              </Accordion>
            </ScrollArea.Autosize>

            {result.profile.notes.length > 0 && (
              <>
                <Divider />
                <Stack gap={2}>
                  {withStableKeys(result.profile.notes, (n) => n).map(({ item: n, key }) => (
                    <Text key={key} size="11px" c="dimmed">
                      • {n}
                    </Text>
                  ))}
                </Stack>
              </>
            )}

            <Group justify="space-between" wrap="wrap" gap="xs">
              <Button
                size="xs"
                variant="default"
                leftSection={<Download size={14} />}
                onClick={handleDownloadProfileJson}
              >
                Download profile.json
              </Button>
              <Group gap="xs">
                <Button size="xs" variant="default" onClick={onClose}>
                  Close
                </Button>
                <Button
                  size="xs"
                  color="indigo"
                  disabled={!canEdit}
                  loading={applying}
                  leftSection={<ShieldCheck size={14} />}
                  onClick={handleApplyToDraft}
                >
                  Apply to Project Draft
                </Button>
              </Group>
            </Group>
          </Stack>
        )}
      </Stack>
    </Modal>
  );
}
