import type { Dispatch, SetStateAction } from 'react';
import {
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
import type { DataSourceConfig, PrivacySettings } from '../../../types';
import { ProfilerPrivacyControls } from './ProfilerPrivacyControls';

interface ProfilerSourceTabsProps {
  tab: string;
  onTabChange: (tab: string) => void;
  privacy: PrivacySettings;
  onPrivacyChange: Dispatch<SetStateAction<PrivacySettings>>;
  dataSources: DataSourceConfig[];
  tableOptions: { value: string; label: string }[];
  cliSnippet: string;
  canEdit: boolean;
  busy: boolean;
  // CSV state
  csvFiles: File[];
  onCsvFilesChange: (files: File[]) => void;
  csvTargetTable: string | null;
  onCsvTargetTableChange: (val: string | null) => void;
  onRunCsv: () => void;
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
  onRunJdbc: () => void;
  // Air-gapped JSON import state
  jsonFile: File | null;
  onLoadJsonFile: (file: File | null) => void;
  jsonText: string;
  onJsonTextChange: (val: string) => void;
  onImportJson: () => void;
  onClose: () => void;
}

export function ProfilerSourceTabs({
  tab,
  onTabChange,
  privacy,
  onPrivacyChange,
  dataSources,
  tableOptions,
  cliSnippet,
  canEdit,
  busy,
  csvFiles,
  onCsvFilesChange,
  csvTargetTable,
  onCsvTargetTableChange,
  onRunCsv,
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
  onRunJdbc,
  jsonFile,
  onLoadJsonFile,
  jsonText,
  onJsonTextChange,
  onImportJson,
  onClose,
}: ProfilerSourceTabsProps) {
  return (
    <>
      <Text size="xs" c="dimmed">
        Learn realistic curves, weighted categories, correlations, blank-together groups, parent-child counts, and PII
        columns without storing raw production rows. Everything lands in your draft for review before saving.
      </Text>

      <Tabs value={tab} onChange={(v) => onTabChange(v ?? 'csv')}>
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
                onClick={onRunCsv}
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
                onClick={onRunJdbc}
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
                onClick={onImportJson}
              >
                Inspect &amp; Preview Profile
              </Button>
            </Group>
          </Stack>
        </Tabs.Panel>
      </Tabs>
    </>
  );
}
