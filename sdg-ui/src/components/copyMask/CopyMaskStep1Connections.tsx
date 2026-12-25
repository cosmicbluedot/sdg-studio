import {
  Badge,
  Button,
  Chip,
  Group,
  Paper,
  PasswordInput,
  SegmentedControl,
  Select,
  SimpleGrid,
  Stack,
  Switch,
  Text,
  TextInput,
  ThemeIcon,
} from '@mantine/core';
import { Database, PlugZap } from 'lucide-react';
import {
  type DataSourceConfig,
  type ExportFormat,
  type FkHandlingMode,
  formatDialectLabel,
  type MaskingConfig,
  type ProjectConfig,
  type TableDef,
} from '../../types';
import { CopyMaskScopeSection } from './CopyMaskScopeSection';
import { FORMAT_OPTIONS, type SessionCreds } from './copyMaskConstants';

interface CopyMaskStep1ConnectionsProps {
  workspace: string;
  effectiveSources: DataSourceConfig[];
  scopedTablesForSource: TableDef[];
  config: ProjectConfig;
  masking: MaskingConfig;
  creds: SessionCreds;
  formats: ExportFormat[];
  maskSecret: string;
  allowProdOverride: boolean;
  allowSameDatabase: boolean;
  bulkLoadMode: 'AUTO' | 'NATIVE_ONLY' | 'JDBC_BATCH';
  allowLocalInfile: boolean;
  generateBulkScripts: boolean;
  testingSource: boolean;
  testingTarget: boolean;
  sourceTestMsg: { ok: boolean; msg: string } | null;
  targetTestMsg: { ok: boolean; msg: string } | null;
  projectScope: { hasScope: boolean; coreIds: Set<string>; fkDepIds: Set<string> };
  tableScopeChoice: 'project' | 'all' | 'custom';
  unlimitedRows: boolean;
  onUpdateCreds: (patch: Partial<SessionCreds>) => void;
  onUpdateMasking: (patch: Partial<MaskingConfig>) => void;
  onFormatsChange: (formats: ExportFormat[]) => void;
  onMaskSecretChange: (secret: string) => void;
  onAllowProdOverrideChange: (val: boolean) => void;
  onAllowSameDatabaseChange: (val: boolean) => void;
  onBulkLoadModeChange: (val: 'AUTO' | 'NATIVE_ONLY' | 'JDBC_BATCH') => void;
  onAllowLocalInfileChange: (val: boolean) => void;
  onGenerateBulkScriptsChange: (val: boolean) => void;
  onTableScopeChoiceChange: (choice: 'project' | 'all' | 'custom') => void;
  onTestConnection: (which: 'source' | 'target') => void;
}

export function CopyMaskStep1Connections({
  workspace,
  effectiveSources,
  scopedTablesForSource,
  config,
  masking,
  creds,
  formats,
  maskSecret,
  allowProdOverride,
  allowSameDatabase,
  bulkLoadMode,
  allowLocalInfile,
  generateBulkScripts,
  testingSource,
  testingTarget,
  sourceTestMsg,
  targetTestMsg,
  projectScope,
  tableScopeChoice,
  unlimitedRows,
  onUpdateCreds,
  onUpdateMasking,
  onFormatsChange,
  onMaskSecretChange,
  onAllowProdOverrideChange,
  onAllowSameDatabaseChange,
  onBulkLoadModeChange,
  onAllowLocalInfileChange,
  onGenerateBulkScriptsChange,
  onTableScopeChoiceChange,
  onTestConnection,
}: CopyMaskStep1ConnectionsProps) {
  const isCleanAndLoad = formats.includes('JDBC') && creds.targetLoadMode === 'CLEAN_AND_LOAD';

  return (
    <Stack gap="md">
      <SimpleGrid cols={{ base: 1, xl: 2 }} spacing="md" style={{ alignItems: 'start' }}>
        {/* Read-Only Source Card (Teal accent) */}
        <Paper withBorder p="md" radius="md" style={{ borderLeft: '3px solid var(--mantine-color-teal-6)' }}>
          <Stack gap="xs">
            <Group justify="space-between" wrap="wrap" gap="xs">
              <Group gap="xs">
                <ThemeIcon size="sm" color="teal" variant="light">
                  <Database size={14} aria-hidden="true" />
                </ThemeIcon>
                <Text size="sm" fw={700}>
                  Source Database
                </Text>
                <Badge size="xs" color="teal" variant="light">
                  READ-ONLY
                </Badge>
              </Group>
              <Button
                size="compact-xs"
                variant="default"
                leftSection={<PlugZap size={12} aria-hidden="true" />}
                loading={testingSource}
                onClick={() => onTestConnection('source')}
              >
                Test Source
              </Button>
            </Group>

            {sourceTestMsg && (
              <Text size="xs" c={sourceTestMsg.ok ? 'teal' : 'red'}>
                {sourceTestMsg.msg}
              </Text>
            )}

            {effectiveSources.length > 1 && (
              <Select
                size="xs"
                label="Project Data Source"
                data={effectiveSources.map((ds) => ({
                  value: ds.id,
                  label: `${ds.name} (${formatDialectLabel(ds.dialect)})`,
                }))}
                value={creds.sourceDsId}
                onChange={(v) => {
                  if (!v) return;
                  const found = effectiveSources.find((d) => d.id === v);
                  onUpdateCreds({ sourceDsId: v, sourceUrl: found?.jdbcUrl ?? '' });
                }}
              />
            )}

            <TextInput
              size="xs"
              label="Source JDBC URL"
              placeholder="jdbc:postgresql://host:5432/source_db"
              value={creds.sourceUrl}
              onChange={(e) => onUpdateCreds({ sourceUrl: e.currentTarget.value })}
            />

            <Group grow>
              <TextInput
                size="xs"
                label="Read-Only Username"
                autoComplete="off"
                value={creds.sourceUser}
                onChange={(e) => onUpdateCreds({ sourceUser: e.currentTarget.value })}
              />
              <PasswordInput
                size="xs"
                label="Password or Secret Ref"
                placeholder="Memory only or env: / file: / vault:"
                autoComplete="new-password"
                value={creds.sourcePass}
                onChange={(e) => onUpdateCreds({ sourcePass: e.currentTarget.value })}
              />
            </Group>
          </Stack>
        </Paper>

        {/* Write Target Card (Indigo accent, switches to Red on CLEAN_AND_LOAD) */}
        <Paper
          withBorder
          p="md"
          radius="md"
          style={{ borderLeft: `3px solid var(--mantine-color-${isCleanAndLoad ? 'red' : 'indigo'}-6)` }}
        >
          <Stack gap="xs">
            <Group justify="space-between" wrap="wrap" gap="xs">
              <Group gap="xs">
                <ThemeIcon size="sm" color={isCleanAndLoad ? 'red' : 'indigo'} variant="light">
                  <Database size={14} aria-hidden="true" />
                </ThemeIcon>
                <Text size="sm" fw={700}>
                  Target Destination
                </Text>
                <Badge size="xs" color={isCleanAndLoad ? 'red' : 'indigo'} variant="light">
                  {isCleanAndLoad ? 'DESTRUCTIVE WRITE' : 'WRITE'}
                </Badge>
              </Group>
              {formats.includes('JDBC') && (
                <Button
                  size="compact-xs"
                  variant="default"
                  leftSection={<PlugZap size={12} aria-hidden="true" />}
                  loading={testingTarget}
                  onClick={() => onTestConnection('target')}
                >
                  Test Target
                </Button>
              )}
            </Group>

            {targetTestMsg && (
              <Text size="xs" c={targetTestMsg.ok ? 'teal' : 'red'}>
                {targetTestMsg.msg}
              </Text>
            )}

            <Chip.Group multiple value={formats} onChange={(v) => onFormatsChange(v as ExportFormat[])}>
              <Group gap={6}>
                {FORMAT_OPTIONS.map((opt) => (
                  <Chip key={opt.value} value={opt.value} size="xs" variant="light">
                    {opt.label}
                  </Chip>
                ))}
              </Group>
            </Chip.Group>

            {formats.includes('JDBC') && (
              <>
                <TextInput
                  size="xs"
                  label="Target Dev/QA JDBC URL"
                  placeholder="jdbc:postgresql://qa-host:5432/target_db"
                  value={creds.targetUrl}
                  onChange={(e) => onUpdateCreds({ targetUrl: e.currentTarget.value })}
                />
                <Group grow>
                  <TextInput
                    size="xs"
                    label="Target Username"
                    autoComplete="off"
                    value={creds.targetUser}
                    onChange={(e) => onUpdateCreds({ targetUser: e.currentTarget.value })}
                  />
                  <PasswordInput
                    size="xs"
                    label="Target Password or Secret Ref"
                    placeholder="Memory only or env: / file: / vault:"
                    autoComplete="new-password"
                    value={creds.targetPass}
                    onChange={(e) => onUpdateCreds({ targetPass: e.currentTarget.value })}
                  />
                </Group>
                <Select
                  size="xs"
                  label="Target Write Mode"
                  data={[
                    { value: 'APPEND', label: 'Append safely (keep existing)' },
                    { value: 'CLEAN_AND_LOAD', label: 'Clean & reload scoped tables (truncates target)' },
                  ]}
                  value={creds.targetLoadMode}
                  onChange={(v) => onUpdateCreds({ targetLoadMode: (v as 'APPEND' | 'CLEAN_AND_LOAD') ?? 'APPEND' })}
                />
              </>
            )}
          </Stack>
        </Paper>
      </SimpleGrid>

      {/* Foreign Key Handling Strategy — Calm inline control + 1-line summary */}
      <Paper withBorder p="md" radius="md">
        <Stack gap="xs">
          <Group justify="space-between" align="center" wrap="wrap" gap="sm">
            <div style={{ flex: 1, minWidth: 220 }}>
              <Text size="sm" fw={700}>
                Foreign Key Handling Strategy
              </Text>
              <Text size="xs" c="dimmed">
                {masking.fkMode === 'DISABLE_TARGET_FKS'
                  ? 'Copies only selected tables and temporarily disables Target DB FK constraints (restored in a finally block).'
                  : masking.fkMode === 'IGNORE_FKS'
                    ? 'Copies only selected tables without pulling parent tables and without altering target constraints.'
                    : 'Orders tables parent → child, auto-includes required parents, and guarantees 100% FK coherence.'}
              </Text>
            </div>
            <SegmentedControl
              size="xs"
              color="indigo"
              style={{ flexShrink: 0 }}
              value={masking.fkMode ?? 'FK_COHERENT'}
              onChange={(v) => onUpdateMasking({ fkMode: v as FkHandlingMode })}
              data={[
                { value: 'FK_COHERENT', label: 'FK-Coherent Subset' },
                { value: 'DISABLE_TARGET_FKS', label: 'Suspend Target FKs' },
                { value: 'IGNORE_FKS', label: 'Ignore FKs' },
              ]}
            />
          </Group>

          <Group gap="xl" wrap="wrap">
            <Switch
              size="xs"
              label="Preserve original source PK / Identity IDs"
              checked={masking.preserveSourceIds ?? true}
              onChange={(e) => onUpdateMasking({ preserveSourceIds: e.currentTarget.checked })}
            />
            {masking.fkMode === 'DISABLE_TARGET_FKS' && (
              <Switch
                size="xs"
                label="Re-validate constraints on restore (unchecked = WITH NOCHECK / NOVALIDATE)"
                checked={Boolean(masking.revalidateConstraints)}
                onChange={(e) => onUpdateMasking({ revalidateConstraints: e.currentTarget.checked })}
              />
            )}
          </Group>
        </Stack>
      </Paper>

      <CopyMaskScopeSection
        workspace={workspace}
        effectiveSources={effectiveSources}
        scopedTablesForSource={scopedTablesForSource}
        config={config}
        masking={masking}
        creds={creds}
        formats={formats}
        maskSecret={maskSecret}
        allowProdOverride={allowProdOverride}
        allowSameDatabase={allowSameDatabase}
        bulkLoadMode={bulkLoadMode}
        allowLocalInfile={allowLocalInfile}
        generateBulkScripts={generateBulkScripts}
        projectScope={projectScope}
        tableScopeChoice={tableScopeChoice}
        unlimitedRows={unlimitedRows}
        onUpdateMasking={onUpdateMasking}
        onMaskSecretChange={onMaskSecretChange}
        onAllowProdOverrideChange={onAllowProdOverrideChange}
        onAllowSameDatabaseChange={onAllowSameDatabaseChange}
        onBulkLoadModeChange={onBulkLoadModeChange}
        onAllowLocalInfileChange={onAllowLocalInfileChange}
        onGenerateBulkScriptsChange={onGenerateBulkScriptsChange}
        onTableScopeChoiceChange={onTableScopeChoiceChange}
      />
    </Stack>
  );
}
