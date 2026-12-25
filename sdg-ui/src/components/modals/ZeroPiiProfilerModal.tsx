import { Alert, Badge, Group, Stack, Text } from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { Activity, AlertTriangle } from 'lucide-react';
import { useEffect, useMemo, useRef, useState } from 'react';
import { api } from '../../api';
import {
  type DataSourceConfig,
  type DialectType,
  formatTableId,
  type PrivacySettings,
  type ProfileApplyOptions,
  type ProfileResponse,
  type ProjectConfig,
  type StatisticalProfile,
  type TableDef,
  type ValidationIssue,
} from '../../types';
import { RuleExamplePopover } from '../RuleExamplePopover';
import { StudioDrawer } from '../ui';
import { ProfilerResultsPreview } from './profiler/ProfilerResultsPreview';
import { ProfilerSourceTabs } from './profiler/ProfilerSourceTabs';
import { buildProfilerCliSnippet, DEFAULT_OPTIONS, DEFAULT_PRIVACY, splitCsvList } from './profiler/profilerDefaults';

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
  const cliSnippet = buildProfilerCliSnippet(workspace, privacy);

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

  return (
    <StudioDrawer
      opened={opened}
      onClose={onClose}
      tier="wide"
      title={
        <Group gap="xs" wrap="nowrap">
          <Text fw={700} size="sm">
            Zero-PII Statistical Profiler
          </Text>
          <RuleExamplePopover ruleId="zero-pii-profiler" size="sm" />
        </Group>
      }
      icon={<Activity size={17} color="var(--mantine-color-teal-6)" aria-hidden="true" />}
      badge={
        <Badge size="xs" variant="light" color="teal">
          No Raw Rows Stored
        </Badge>
      }
    >
      <Stack gap="sm">
        {error && (
          <Alert color="red" icon={<AlertTriangle size={15} />} role="alert" aria-live="polite">
            {error}
          </Alert>
        )}

        {!result ? (
          <ProfilerSourceTabs
            tab={tab}
            onTabChange={(v) => {
              setTab(v);
              setError(null);
            }}
            privacy={privacy}
            onPrivacyChange={setPrivacy}
            dataSources={dataSources}
            tableOptions={tableOptions}
            cliSnippet={cliSnippet}
            canEdit={canEdit}
            busy={busy}
            csvFiles={csvFiles}
            onCsvFilesChange={setCsvFiles}
            csvTargetTable={csvTargetTable}
            onCsvTargetTableChange={setCsvTargetTable}
            onRunCsv={handleRunCsv}
            dsId={dsId}
            onDsIdChange={setDsId}
            jdbcUrl={jdbcUrl}
            onJdbcUrlChange={setJdbcUrl}
            username={username}
            onUsernameChange={setUsername}
            password={password}
            onPasswordChange={setPassword}
            schemasRaw={schemasRaw}
            onSchemasRawChange={setSchemasRaw}
            tablesRaw={tablesRaw}
            onTablesRawChange={setTablesRaw}
            onRunJdbc={handleRunJdbc}
            jsonFile={jsonFile}
            onLoadJsonFile={handleLoadJsonFile}
            jsonText={jsonText}
            onJsonTextChange={setJsonText}
            onImportJson={handleImportJson}
            onClose={onClose}
          />
        ) : (
          <ProfilerResultsPreview
            result={result}
            options={options}
            optionsDirty={optionsDirty}
            canEdit={canEdit}
            applying={applying}
            onUpdateOption={updateOption}
            onResetResult={() => {
              setResult(null);
              setError(null);
            }}
            onDownloadProfileJson={handleDownloadProfileJson}
            onApplyToDraft={handleApplyToDraft}
            onClose={onClose}
          />
        )}
      </Stack>
    </StudioDrawer>
  );
}
