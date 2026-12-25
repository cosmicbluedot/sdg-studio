import {
  Alert,
  Group,
  MultiSelect,
  NumberInput,
  Paper,
  PasswordInput,
  SegmentedControl,
  SimpleGrid,
  Stack,
  Switch,
  Text,
  TextInput,
} from '@mantine/core';
import {
  type DataSourceConfig,
  formatTableId,
  type MaskingConfig,
  type ProjectConfig,
  type TableDef,
} from '../../types';
import type { SessionCreds } from './copyMaskConstants';
import { SmartSubsetPanel } from './SmartSubsetPanel';

interface CopyMaskScopeSectionProps {
  workspace: string;
  effectiveSources: DataSourceConfig[];
  scopedTablesForSource: TableDef[];
  config: ProjectConfig;
  masking: MaskingConfig;
  creds: SessionCreds;
  maskSecret: string;
  projectScope: { hasScope: boolean; coreIds: Set<string>; fkDepIds: Set<string> };
  tableScopeChoice: 'project' | 'all' | 'custom';
  effectiveIncludedTables: string[];
  unlimitedRows: boolean;
  onUpdateMasking: (patch: Partial<MaskingConfig>) => void;
  onMaskSecretChange: (secret: string) => void;
  onTableScopeChoiceChange: (choice: 'project' | 'all' | 'custom') => void;
}

export function CopyMaskScopeSection({
  workspace,
  effectiveSources,
  scopedTablesForSource,
  config,
  masking,
  creds,
  maskSecret,
  projectScope,
  tableScopeChoice,
  effectiveIncludedTables,
  unlimitedRows,
  onUpdateMasking,
  onMaskSecretChange,
  onTableScopeChoiceChange,
}: CopyMaskScopeSectionProps) {
  return (
    <>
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
    </>
  );
}
