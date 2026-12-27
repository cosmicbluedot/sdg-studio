import {
  Badge,
  Button,
  Code,
  CopyButton,
  FileInput,
  Group,
  Paper,
  PasswordInput,
  Select,
  SimpleGrid,
  Stack,
  Tabs,
  Text,
  Textarea,
  TextInput,
} from '@mantine/core';
import { Check, Copy, Database, FileJson, FileSpreadsheet, ShieldCheck } from 'lucide-react';
import type { Dispatch, SetStateAction } from 'react';
import type { DataSourceConfig, PrivacySettings } from '../../../types';
import { ProfilerPrivacyControls } from './ProfilerPrivacyControls';

interface ProfilerSourceTabsProps {
  tab: string;
  onTabChange: (tab: string) => void;
  wasmSupported?: boolean;
  privacy: PrivacySettings;
  onPrivacyChange: Dispatch<SetStateAction<PrivacySettings>>;
  dataSources: DataSourceConfig[];
  tableOptions: { value: string; label: string }[];
  cliSnippet: string;
  canEdit: boolean;
  // CSV state
  csvFiles: File[];
  onCsvFilesChange: (files: File[]) => void;
  csvTargetTable: string | null;
  onCsvTargetTableChange: (val: string | null) => void;
  // JDBC state
  dsId: string | null;
  onDsIdChange: (val: string | null) => void;
  jdbcUrl: string;
  onJdbcUrlChange: (val: string) => void;
  username: string;
  onUsernameChange: (val: string) => void;
  password: string;
  onPasswordChange: (val: string) => void;
  schemasRaw: string;
  onSchemasRawChange: (val: string) => void;
  tablesRaw: string;
  onTablesRawChange: (val: string) => void;
  // Air-gapped JSON import state
  jsonFile: File | null;
  onLoadJsonFile: (file: File | null) => void;
  jsonText: string;
  onJsonTextChange: (val: string) => void;
}

export function ProfilerSourceTabs({
  tab,
  onTabChange,
  wasmSupported = typeof WebAssembly !== 'undefined',
  privacy,
  onPrivacyChange,
  dataSources,
  tableOptions,
  cliSnippet,
  csvFiles,
  onCsvFilesChange,
  csvTargetTable,
  onCsvTargetTableChange,
  dsId,
  onDsIdChange,
  jdbcUrl,
  onJdbcUrlChange,
  username,
  onUsernameChange,
  password,
  onPasswordChange,
  schemasRaw,
  onSchemasRawChange,
  tablesRaw,
  onTablesRawChange,
  jsonFile,
  onLoadJsonFile,
  jsonText,
  onJsonTextChange,
}: ProfilerSourceTabsProps) {
  return (
    <>
      <Text size="xs" c="dimmed">
        Learn realistic curves, weighted categories, correlations, blank-together groups, parent-child counts, and PII
        columns without storing raw production rows. Everything lands in your draft for review before saving.
      </Text>

      <Tabs value={tab} onChange={(v) => onTabChange(v ?? 'csv')}>
        <Tabs.List className="sdg-tabs-strip" mb="sm">
          <Tabs.Tab value="csv" leftSection={<FileSpreadsheet size={14} />}>
            {wasmSupported ? 'Local CSV / Parquet' : 'Upload CSV(s)'}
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
            {wasmSupported && (
              <Group gap="xs" wrap="wrap">
                <Badge
                  size="sm"
                  variant="light"
                  color="teal"
                  leftSection={<ShieldCheck size={12} aria-hidden="true" />}
                >
                  100% In-Browser · 0 Bytes Uploaded
                </Badge>
                <Text size="11px" c="dimmed">
                  Runs DuckDB-WASM + WebCrypto CKS20 locally in browser memory. Files &gt; 250 MB use reservoir
                  sampling.
                </Text>
              </Group>
            )}
            <FileInput
              size="xs"
              label={wasmSupported ? 'CSV or Parquet file(s)' : 'CSV file(s)'}
              description={
                wasmSupported
                  ? 'Registered directly via browser FileHandle — 0 raw bytes leave your machine. Filename stems match table names automatically.'
                  : 'Streamed in memory only — raw CSV files and rows are never written to disk. Filename stems match table names automatically.'
              }
              placeholder={
                wasmSupported ? 'Select one or more .csv or .parquet files' : 'Select one or more .csv files'
              }
              accept={wasmSupported ? '.csv,.parquet,.pq,text/csv' : '.csv,text/csv'}
              multiple
              clearable
              value={csvFiles}
              onChange={onCsvFilesChange}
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
                onChange={onCsvTargetTableChange}
              />
            )}
            <ProfilerPrivacyControls privacy={privacy} onChange={onPrivacyChange} />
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
                onChange={onDsIdChange}
              />
            )}
            <TextInput
              size="xs"
              required
              label="JDBC URL (read-only recommended)"
              placeholder="jdbc:postgresql://localhost:5432/mydb"
              value={jdbcUrl}
              onChange={(e) => onJdbcUrlChange(e.currentTarget.value)}
            />
            <SimpleGrid cols={2} spacing="xs">
              <TextInput
                size="xs"
                label="Username"
                value={username}
                onChange={(e) => onUsernameChange(e.currentTarget.value)}
              />
              <PasswordInput
                size="xs"
                label="Password"
                description="Never stored on the server"
                value={password}
                onChange={(e) => onPasswordChange(e.currentTarget.value)}
              />
            </SimpleGrid>
            <SimpleGrid cols={2} spacing="xs">
              <TextInput
                size="xs"
                label="Schemas (optional, comma-separated)"
                placeholder="public"
                value={schemasRaw}
                onChange={(e) => onSchemasRawChange(e.currentTarget.value)}
              />
              <TextInput
                size="xs"
                label="Include tables (optional, comma-separated)"
                placeholder="orders, order_items"
                value={tablesRaw}
                onChange={(e) => onTablesRawChange(e.currentTarget.value)}
              />
            </SimpleGrid>
            <ProfilerPrivacyControls privacy={privacy} onChange={onPrivacyChange} />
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
              onChange={onLoadJsonFile}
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
              onChange={(e) => onJsonTextChange(e.currentTarget.value)}
            />
          </Stack>
        </Tabs.Panel>
      </Tabs>
    </>
  );
}
