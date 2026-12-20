import {
  Alert,
  Button,
  Checkbox,
  Chip,
  Code,
  Group,
  MultiSelect,
  NumberInput,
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
import { ArrowRight, Database, PlugZap } from 'lucide-react';
import {
  formatDialectLabel,
  formatTableId,
  type DataSourceConfig,
  type ExportFormat,
  type FkHandlingMode,
  type MaskingConfig,
  type ProjectConfig,
  type TableDef,
} from '../../types';
import { RuleExamplePopover } from '../RuleExamplePopover';
import { FORMAT_OPTIONS, type SessionCreds } from './copyMaskConstants';
import { SmartSubsetPanel } from './SmartSubsetPanel';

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
  effectiveIncludedTables: string[];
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
  onNext: () => void;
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
  effectiveIncludedTables,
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
  onNext,
}: CopyMaskStep1ConnectionsProps) {
  return (
    <Stack gap="md">
      <SimpleGrid cols={{ base: 1, lg: 2 }} spacing="md" style={{ alignItems: 'start' }}>
        {/* Source Card */}
        <Paper withBorder p="md" radius="md">
          <Stack gap="xs">
            <Group justify="space-between">
              <Group gap="xs">
                <ThemeIcon size="sm" color="indigo" variant="light">
                  <Database size={14} />
                </ThemeIcon>
                <Text size="sm" fw={700}>
                  Source Database (Read-Only)
                </Text>
              </Group>
              <Button
                size="compact-xs"
                variant="default"
                leftSection={<PlugZap size={12} />}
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

        {/* Target Card */}
        <Paper withBorder p="md" radius="md">
          <Stack gap="xs">
            <Group justify="space-between">
              <Group gap="xs">
                <ThemeIcon size="sm" color="indigo" variant="light">
                  <Database size={14} />
                </ThemeIcon>
                <Text size="sm" fw={700}>
                  Target Destination &amp; Outputs
                </Text>
              </Group>
              {formats.includes('JDBC') && (
                <Button
                  size="compact-xs"
                  variant="default"
                  leftSection={<PlugZap size={12} />}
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
                <SimpleGrid cols={2} spacing="xs">
                  <Select
                    size="xs"
                    label="Target Write Mode"
                    data={[
                      { value: 'APPEND', label: 'Append safely (keep existing)' },
                      { value: 'CLEAN_AND_LOAD', label: 'Clean & reload scoped tables' },
                    ]}
                    value={creds.targetLoadMode}
                    onChange={(v) => onUpdateCreds({ targetLoadMode: (v as 'APPEND' | 'CLEAN_AND_LOAD') ?? 'APPEND' })}
                  />
                  <Select
                    size="xs"
                    label={
                      <Group gap={4} display="inline-flex" wrap="nowrap">
                        <span>Load Engine</span>
                        <RuleExamplePopover ruleId="bulk-loader" />
                      </Group>
                    }
                    data={[
                      { value: 'AUTO', label: 'Auto (native if eligible)' },
                      { value: 'NATIVE_ONLY', label: 'Native Bulk Only (strict)' },
                      { value: 'JDBC_BATCH', label: 'JDBC Batch (standard)' },
                    ]}
                    value={bulkLoadMode}
                    onChange={(v) => onBulkLoadModeChange((v as 'AUTO' | 'NATIVE_ONLY' | 'JDBC_BATCH') ?? 'AUTO')}
                  />
                </SimpleGrid>
                <Group gap="md" wrap="wrap">
                  <Checkbox
                    size="xs"
                    label="Allow protected prod host"
                    checked={allowProdOverride}
                    onChange={(e) => onAllowProdOverrideChange(e.currentTarget.checked)}
                  />
                  <Checkbox
                    size="xs"
                    label="Allow same Source & Target DB"
                    checked={allowSameDatabase}
                    onChange={(e) => onAllowSameDatabaseChange(e.currentTarget.checked)}
                  />
                  {creds.targetUrl.toLowerCase().startsWith('jdbc:mysql:') && bulkLoadMode !== 'JDBC_BATCH' && (
                    <Checkbox
                      size="xs"
                      label="Allow MySQL LOCAL INFILE (in-memory)"
                      checked={allowLocalInfile}
                      onChange={(e) => onAllowLocalInfileChange(e.currentTarget.checked)}
                    />
                  )}
                </Group>
              </>
            )}
            {formats.includes('CSV') && (
              <Group gap={6}>
                <Checkbox
                  size="xs"
                  label="Include offline native bulk loader scripts"
                  checked={generateBulkScripts}
                  onChange={(e) => onGenerateBulkScriptsChange(e.currentTarget.checked)}
                />
                <RuleExamplePopover ruleId="bulk-loader" />
              </Group>
            )}
          </Stack>
        </Paper>
      </SimpleGrid>

      {/* Foreign Key Handling Strategy */}
      <Paper withBorder p="md" radius="md">
        <Stack gap="sm">
          <Group justify="space-between" align="flex-start" wrap="nowrap" gap="md">
            <div style={{ flex: 1, minWidth: 0 }}>
              <Text size="sm" fw={700}>
                Foreign Key Handling Strategy
              </Text>
              <Text size="xs" c="dimmed">
                Choose whether to maintain full relational parent→child consistency or migrate selected tables without
                worrying about foreign keys.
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

          {masking.fkMode === 'DISABLE_TARGET_FKS' ? (
            <Alert color="orange" variant="light" py={8}>
              <Text size="xs">
                <b>Suspend Target FKs:</b> Copies <b>only</b> the exact tables you select (no forced parent pull-in).
                Temporarily disables Target DB FK constraints before loading (MySQL <Code>FOREIGN_KEY_CHECKS=0</Code>,
                SQL Server <Code>NOCHECK CONSTRAINT ALL</Code>, DB2 <Code>NOT ENFORCED</Code>, Postgres{' '}
                <Code>session_replication_role=&apos;replica&apos;</Code>, Oracle <Code>DISABLE CONSTRAINT</Code>) and
                restores them automatically in a <Code>finally</Code> block.
              </Text>
            </Alert>
          ) : masking.fkMode === 'IGNORE_FKS' ? (
            <Alert color="indigo" variant="light" py={8}>
              <Text size="xs">
                <b>Ignore FKs:</b> Copies <b>only</b> the exact tables you select without pulling parent tables and
                without altering target constraints. Best for tables without enforced FKs or standalone SQL/CSV/Parquet
                dumps.
              </Text>
            </Alert>
          ) : (
            <Alert color="indigo" variant="light" py={8}>
              <Text size="xs">
                <b>FK-Coherent Subset (Recommended):</b> Orders tables parent → child, automatically includes required
                parent tables, and filters child rows so 100% of copied FKs match copied parent primary keys.
              </Text>
            </Alert>
          )}

          <Group gap="xl" wrap="wrap">
            <Switch
              size="xs"
              label="Preserve original source PK / Identity IDs (IDENTITY_INSERT / OVERRIDING SYSTEM VALUE)"
              checked={masking.preserveSourceIds ?? true}
              onChange={(e) => onUpdateMasking({ preserveSourceIds: e.currentTarget.checked })}
            />
            {masking.fkMode === 'DISABLE_TARGET_FKS' && (
              <Switch
                size="xs"
                label="Re-validate constraints on restore (unchecked = WITH NOCHECK / NOVALIDATE for partial subsets)"
                checked={Boolean(masking.revalidateConstraints)}
                onChange={(e) => onUpdateMasking({ revalidateConstraints: e.currentTarget.checked })}
              />
            )}
          </Group>
        </Stack>
      </Paper>

      {/* Table Scope, Row Limits, Batch Size & Parallel Workers */}
      <Paper withBorder p="md" radius="md">
        <Stack gap="sm">
          <Group justify="space-between" align="flex-start" wrap="nowrap" gap="md">
            <div style={{ flex: 1, minWidth: 0 }}>
              <Text size="sm" fw={700}>
                Table Scope, Row Limits &amp; High-Speed Parallel Engine
              </Text>
              <Text size="xs" c="dimmed">
                Choose which tables to migrate, whether to copy all rows or cap per table, JDBC commit batch size, and
                concurrent table workers.
              </Text>
            </div>
            <SegmentedControl
              size="xs"
              color="indigo"
              style={{ flexShrink: 0 }}
              value={tableScopeChoice}
              onChange={(v) => {
                const next = v as 'project' | 'all' | 'custom';
                onTableScopeChoiceChange(next);
                if (next !== 'custom' && (masking.includedTables?.length ?? 0) > 0) {
                  onUpdateMasking({ includedTables: [] });
                }
              }}
              data={[
                ...(projectScope.hasScope
                  ? [{ value: 'project', label: `Project Tables (${projectScope.coreIds.size})` }]
                  : []),
                { value: 'all', label: `All Tables (${scopedTablesForSource.length})` },
                { value: 'custom', label: 'Custom Selection' },
              ]}
            />
          </Group>

          {tableScopeChoice === 'project' && projectScope.hasScope && (
            <Alert color="indigo" variant="light" py={6}>
              <Text size="xs">
                Migrating your <b>{projectScope.coreIds.size} project table(s)</b>
                {masking.fkMode === 'FK_COHERENT' && projectScope.fkDepIds.size > 0
                  ? ` (+ ${projectScope.fkDepIds.size} required FK parent lookup table(s) automatically in FK-Coherent mode)`
                  : ' only (excluding unrelated tables from the schema)'}
                .
              </Text>
            </Alert>
          )}

          {tableScopeChoice === 'custom' && (
            <MultiSelect
              size="xs"
              label="Select Specific Tables to Migrate"
              placeholder="Pick tables..."
              searchable
              clearable
              data={scopedTablesForSource.map((t) => formatTableId(t.id))}
              value={masking.includedTables ?? []}
              onChange={(v) => onUpdateMasking({ includedTables: v })}
            />
          )}

          <SimpleGrid cols={{ base: 1, sm: 2, lg: 4 }} spacing="sm">
            <Stack gap={4}>
              <Group justify="space-between">
                <Text size="xs" fw={500}>
                  Max Rows to Migrate / Table
                </Text>
                <Switch
                  size="xs"
                  color="indigo"
                  label="All rows"
                  checked={unlimitedRows}
                  onChange={(e) => onUpdateMasking({ defaultMaxRowsPerTable: e.currentTarget.checked ? 0 : 5000 })}
                />
              </Group>
              <NumberInput
                size="xs"
                disabled={unlimitedRows}
                placeholder={unlimitedRows ? 'Unlimited (streaming all rows)' : '5000'}
                min={1}
                max={10000000}
                value={unlimitedRows ? '' : (masking.defaultMaxRowsPerTable ?? 5000)}
                onChange={(v) => onUpdateMasking({ defaultMaxRowsPerTable: typeof v === 'number' ? v : 5000 })}
              />
            </Stack>

            <NumberInput
              size="xs"
              label="Batch Commit Size (rows/commit)"
              description="Chunked JDBC batch commit interval"
              min={100}
              max={50000}
              step={500}
              value={masking.batchCommitSize ?? config.chunkCommitSize ?? 2000}
              onChange={(v) => onUpdateMasking({ batchCommitSize: typeof v === 'number' ? v : 2000 })}
            />

            <Stack gap={4}>
              <Text size="xs" fw={500}>
                Parallel Table Workers
              </Text>
              <Text size="xs" c="dimmed" mt={-4}>
                Concurrent Virtual Threads / wave
              </Text>
              <SegmentedControl
                size="xs"
                color="indigo"
                value={String(masking.parallelism ?? 4)}
                onChange={(v) => onUpdateMasking({ parallelism: Number(v) })}
                data={[
                  { value: '1', label: '1x' },
                  { value: '2', label: '2x' },
                  { value: '4', label: '4x' },
                  { value: '8', label: '8x' },
                ]}
              />
            </Stack>

            <Stack gap={4}>
              <NumberInput
                size="xs"
                label="Deterministic Mask Seed"
                value={masking.seed ?? config.seed}
                onChange={(v) => onUpdateMasking({ seed: typeof v === 'number' ? v : config.seed })}
              />
              <PasswordInput
                size="xs"
                placeholder="Optional HMAC salt"
                autoComplete="new-password"
                value={maskSecret}
                onChange={(e) => onMaskSecretChange(e.currentTarget.value)}
              />
            </Stack>
          </SimpleGrid>

          {/* Optional Per-Table WHERE Filter */}
          {effectiveIncludedTables.length > 0 && effectiveIncludedTables.length <= 25 && (
            <Stack gap={6} mt="xs">
              <Text size="xs" fw={600} c="dimmed">
                Optional Read-Only SQL WHERE Filter &amp; Row Limit per Table (sanitized against SQL injection)
              </Text>
              {effectiveIncludedTables.map((tbl) => (
                <Group key={tbl} gap="xs" wrap="nowrap">
                  <Text size="xs" ff="monospace" w={240} truncate>
                    {tbl}
                  </Text>
                  <TextInput
                    size="xs"
                    style={{ flex: 1 }}
                    placeholder="e.g. STATUS = 'ACTIVE' AND CREATED_AT >= '2026-01-01'"
                    value={masking.tableWhereClauses?.[tbl] ?? ''}
                    onChange={(e) => {
                      const val = e.currentTarget.value;
                      const next = { ...(masking.tableWhereClauses ?? {}) };
                      if (val.trim()) next[tbl] = val;
                      else delete next[tbl];
                      onUpdateMasking({ tableWhereClauses: next });
                    }}
                  />
                  <NumberInput
                    size="xs"
                    w={120}
                    placeholder="Row limit"
                    min={0}
                    value={masking.tableRowLimits?.[tbl] ?? ''}
                    onChange={(v) => {
                      const next = { ...(masking.tableRowLimits ?? {}) };
                      if (typeof v === 'number' && v >= 0) next[tbl] = v;
                      else delete next[tbl];
                      onUpdateMasking({ tableRowLimits: next });
                    }}
                  />
                </Group>
              ))}
            </Stack>
          )}
        </Stack>
      </Paper>

      {/* Smart Relational Subsetting (Anchor-Driven Two-Phase Slice) */}
      <SmartSubsetPanel
        workspace={workspace}
        scopedTables={scopedTablesForSource}
        config={config}
        subset={masking.subset}
        sourceUrl={creds.sourceUrl}
        sourceUser={creds.sourceUser}
        sourcePass={creds.sourcePass}
        sourceDialect={effectiveSources.find((d) => d.id === creds.sourceDsId)?.dialect}
        sourceDataSourceId={effectiveSources.length > 1 ? creds.sourceDsId : undefined}
        seed={masking.seed ?? config.seed}
        onChange={(next) => onUpdateMasking({ subset: next })}
      />

      <Group justify="flex-end">
        <Button rightSection={<ArrowRight size={14} />} color="indigo" onClick={onNext}>
          Next: Configure PII Policy
        </Button>
      </Group>
    </Stack>
  );
}
