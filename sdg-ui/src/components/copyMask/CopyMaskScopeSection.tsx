import {
  ActionIcon,
  Alert,
  Badge,
  Button,
  Checkbox,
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
} from '@mantine/core';
import { Filter, Pencil, Plus, ShieldAlert, SlidersHorizontal, Trash2 } from 'lucide-react';
import { useMemo, useState } from 'react';
import {
  type DataSourceConfig,
  type ExportFormat,
  formatTableId,
  type MaskingConfig,
  type ProjectConfig,
  type TableDef,
} from '../../types';
import { RuleExamplePopover } from '../RuleExamplePopover';
import { StudioDisclosureBand } from '../ui';
import { CopyMaskTableOverrideDrawer } from './CopyMaskTableOverrideDrawer';
import type { SessionCreds } from './copyMaskConstants';
import { SmartSubsetPanel } from './SmartSubsetPanel';

interface CopyMaskScopeSectionProps {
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
  projectScope: { hasScope: boolean; coreIds: Set<string>; fkDepIds: Set<string> };
  tableScopeChoice: 'project' | 'all' | 'custom';
  unlimitedRows: boolean;
  onUpdateMasking: (patch: Partial<MaskingConfig>) => void;
  onMaskSecretChange: (secret: string) => void;
  onAllowProdOverrideChange: (val: boolean) => void;
  onAllowSameDatabaseChange: (val: boolean) => void;
  onBulkLoadModeChange: (val: 'AUTO' | 'NATIVE_ONLY' | 'JDBC_BATCH') => void;
  onAllowLocalInfileChange: (val: boolean) => void;
  onGenerateBulkScriptsChange: (val: boolean) => void;
  onTableScopeChoiceChange: (choice: 'project' | 'all' | 'custom') => void;
}

export function CopyMaskScopeSection({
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
  projectScope,
  tableScopeChoice,
  unlimitedRows,
  onUpdateMasking,
  onMaskSecretChange,
  onAllowProdOverrideChange,
  onAllowSameDatabaseChange,
  onBulkLoadModeChange,
  onAllowLocalInfileChange,
  onGenerateBulkScriptsChange,
  onTableScopeChoiceChange,
}: CopyMaskScopeSectionProps) {
  const [overrideDrawer, setOverrideDrawer] = useState<{
    opened: boolean;
    table: string | null;
    where: string;
    rowLimit: number | '';
  }>({ opened: false, table: null, where: '', rowLimit: '' });

  const allTableNames = useMemo(() => scopedTablesForSource.map((t) => formatTableId(t.id)), [scopedTablesForSource]);

  // Sparse overrides: ONLY tables with an active WHERE clause or custom Row limit
  const sparseOverrides = useMemo(() => {
    const keys = new Set<string>([
      ...Object.keys(masking.tableWhereClauses ?? {}),
      ...Object.keys(masking.tableRowLimits ?? {}),
    ]);
    return Array.from(keys)
      .sort((a, b) => a.localeCompare(b))
      .map((tbl) => ({
        table: tbl,
        where: masking.tableWhereClauses?.[tbl] ?? '',
        rowLimit: masking.tableRowLimits?.[tbl],
      }))
      .filter((o) => o.where.trim().length > 0 || o.rowLimit != null);
  }, [masking.tableWhereClauses, masking.tableRowLimits]);

  function handleSaveOverride(table: string, whereClause: string, rowLimit: number | null) {
    const nextWhere = { ...(masking.tableWhereClauses ?? {}) };
    if (whereClause) nextWhere[table] = whereClause;
    else delete nextWhere[table];
    const nextLimits = { ...(masking.tableRowLimits ?? {}) };
    if (rowLimit !== null) nextLimits[table] = rowLimit;
    else delete nextLimits[table];
    onUpdateMasking({ tableWhereClauses: nextWhere, tableRowLimits: nextLimits });
  }

  function handleDeleteOverride(table: string) {
    const nextWhere = { ...(masking.tableWhereClauses ?? {}) };
    delete nextWhere[table];
    const nextLimits = { ...(masking.tableRowLimits ?? {}) };
    delete nextLimits[table];
    onUpdateMasking({ tableWhereClauses: nextWhere, tableRowLimits: nextLimits });
  }

  const safetyOverridesCount = (allowProdOverride ? 1 : 0) + (allowSameDatabase ? 1 : 0) + (allowLocalInfile ? 1 : 0);
  const engineSummary = [
    `Batch ${(masking.batchCommitSize ?? config.chunkCommitSize ?? 2000).toLocaleString()}`,
    `${masking.parallelism ?? 4}x workers`,
    bulkLoadMode,
    `Seed ${masking.seed ?? config.seed}`,
  ].join(' · ');

  return (
    <>
      {/* Table Scope & Sparse Overrides */}
      <Paper withBorder p="md" radius="md">
        <Stack gap="sm">
          <Group justify="space-between" align="flex-start" wrap="wrap" gap="sm">
            <div style={{ flex: 1, minWidth: 220 }}>
              <Text size="sm" fw={700}>
                Table Scope &amp; Row Caps
              </Text>
              <Text size="xs" c="dimmed">
                Choose which tables to copy, set the default row cap, and attach sparse SQL WHERE or row-limit overrides
                only where needed.
              </Text>
            </div>
            <SegmentedControl
              size="xs"
              color="indigo"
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
            <Text size="xs" c="dimmed">
              Migrating <b>{projectScope.coreIds.size} project table(s)</b>
              {masking.fkMode === 'FK_COHERENT' && projectScope.fkDepIds.size > 0
                ? ` (+ ${projectScope.fkDepIds.size} required FK parent lookup table(s) automatically in FK-Coherent mode).`
                : ' only.'}
            </Text>
          )}

          {tableScopeChoice === 'custom' && (
            <MultiSelect
              size="xs"
              label="Select Specific Tables to Migrate"
              placeholder="Pick tables..."
              searchable
              clearable
              data={allTableNames}
              value={masking.includedTables ?? []}
              onChange={(v) => onUpdateMasking({ includedTables: v })}
            />
          )}

          <Group align="flex-end" justify="space-between" wrap="wrap" gap="md">
            <Group
              align="flex-end"
              gap="sm"
              wrap="wrap"
              style={masking.subset?.enabled ? { opacity: 0.65 } : undefined}
            >
              <NumberInput
                size="xs"
                w={210}
                label="Max Rows to Migrate / Table"
                description={masking.subset?.enabled ? 'Overridden by Smart Subsetting Anchor Slice' : undefined}
                disabled={unlimitedRows}
                placeholder={unlimitedRows ? 'Unlimited (streaming all rows)' : '5000'}
                min={1}
                max={10000000}
                value={unlimitedRows ? '' : (masking.defaultMaxRowsPerTable ?? 5000)}
                onChange={(v) => onUpdateMasking({ defaultMaxRowsPerTable: typeof v === 'number' ? v : 5000 })}
              />
              <Switch
                size="xs"
                color="indigo"
                mb={6}
                label="All rows"
                checked={unlimitedRows}
                onChange={(e) => onUpdateMasking({ defaultMaxRowsPerTable: e.currentTarget.checked ? 0 : 5000 })}
              />
            </Group>

            <Button
              size="xs"
              variant="default"
              leftSection={<Plus size={13} aria-hidden="true" />}
              disabled={allTableNames.length === 0}
              onClick={() => setOverrideDrawer({ opened: true, table: null, where: '', rowLimit: '' })}
            >
              Add Table Override
            </Button>
          </Group>

          {/* Sparse Active Table Overrides (replaces 15-row empty input wall & scales to 3,000+ tables) */}
          {sparseOverrides.length > 0 && (
            <Stack gap={6} pt={4} style={{ borderTop: '1px solid var(--sdg-border)' }}>
              <Group gap={6}>
                <Filter size={12} opacity={0.7} aria-hidden="true" />
                <Text size="xs" fw={600}>
                  Table Filters &amp; Row Caps ({sparseOverrides.length})
                </Text>
              </Group>
              {sparseOverrides.map((ov) => (
                <Paper
                  key={ov.table}
                  px="xs"
                  py={6}
                  radius="sm"
                  style={{ background: 'var(--sdg-surface-subtle)', border: '1px solid var(--sdg-border)' }}
                >
                  <Group justify="space-between" wrap="nowrap" gap="xs">
                    <Group gap="xs" wrap="wrap" style={{ minWidth: 0 }}>
                      <Text size="xs" fw={600} ff="monospace">
                        {ov.table}
                      </Text>
                      {ov.where && (
                        <Badge
                          size="xs"
                          variant="light"
                          color="indigo"
                          style={{ textTransform: 'none', fontFamily: 'var(--mantine-font-family-monospace)' }}
                        >
                          WHERE {ov.where}
                        </Badge>
                      )}
                      {ov.rowLimit != null && (
                        <Badge size="xs" variant="light" color="teal">
                          Limit {ov.rowLimit === 0 ? 'Unlimited' : ov.rowLimit.toLocaleString()}
                        </Badge>
                      )}
                    </Group>
                    <Group gap={4} wrap="nowrap" style={{ flexShrink: 0 }}>
                      <ActionIcon
                        size="sm"
                        variant="subtle"
                        color="gray"
                        aria-label={`Edit override for ${ov.table}`}
                        onClick={() =>
                          setOverrideDrawer({
                            opened: true,
                            table: ov.table,
                            where: ov.where,
                            rowLimit: ov.rowLimit ?? '',
                          })
                        }
                      >
                        <Pencil size={12} />
                      </ActionIcon>
                      <ActionIcon
                        className="sdg-danger-hover"
                        size="sm"
                        variant="subtle"
                        color="gray"
                        aria-label={`Remove override for ${ov.table}`}
                        onClick={() => handleDeleteOverride(ov.table)}
                      >
                        <Trash2 size={12} />
                      </ActionIcon>
                    </Group>
                  </Group>
                </Paper>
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

      {/* Engine, Crypto & Safety Overrides Disclosure Band */}
      <StudioDisclosureBand
        title="Engine, Crypto & Safety Overrides"
        icon={<SlidersHorizontal size={14} opacity={0.75} aria-hidden="true" />}
        badge={
          safetyOverridesCount > 0 ? (
            <Badge size="xs" color="red" variant="light" leftSection={<ShieldAlert size={10} />}>
              {safetyOverridesCount} override{safetyOverridesCount === 1 ? '' : 's'} armed
            </Badge>
          ) : null
        }
        summary={engineSummary}
      >
        <Stack gap="sm">
          <SimpleGrid cols={{ base: 1, sm: 2, lg: 4 }} spacing="sm">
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
              <Text size="11px" c="dimmed" mt={-4}>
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
            <NumberInput
              size="xs"
              label="Deterministic Mask Seed"
              description="Reproducible HMAC & FPE seed"
              value={masking.seed ?? config.seed}
              onChange={(v) => onUpdateMasking({ seed: typeof v === 'number' ? v : config.seed })}
            />
            <PasswordInput
              size="xs"
              label="Optional HMAC Salt"
              description="Session-only, never saved"
              placeholder="Optional HMAC salt"
              autoComplete="new-password"
              value={maskSecret}
              onChange={(e) => onMaskSecretChange(e.currentTarget.value)}
            />
          </SimpleGrid>

          <SimpleGrid cols={{ base: 1, sm: 2 }} spacing="sm">
            {formats.includes('JDBC') && (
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
            )}
            {formats.includes('CSV') && (
              <Group gap={6} align="flex-end" pb={4}>
                <Checkbox
                  size="xs"
                  label="Include offline native bulk loader scripts"
                  checked={generateBulkScripts}
                  onChange={(e) => onGenerateBulkScriptsChange(e.currentTarget.checked)}
                />
                <RuleExamplePopover ruleId="bulk-loader" />
              </Group>
            )}
          </SimpleGrid>

          {formats.includes('JDBC') && (
            <Alert color={safetyOverridesCount > 0 ? 'red' : 'gray'} variant="light" py={8}>
              <Stack gap={6}>
                <Text size="xs" fw={700}>
                  Safety Guard Overrides
                </Text>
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
                      label="Allow MySQL LOCAL INFILE (in-memory stream, requires server local_infile=ON)"
                      checked={allowLocalInfile}
                      onChange={(e) => onAllowLocalInfileChange(e.currentTarget.checked)}
                    />
                  )}
                </Group>
              </Stack>
            </Alert>
          )}
        </Stack>
      </StudioDisclosureBand>

      <CopyMaskTableOverrideDrawer
        opened={overrideDrawer.opened}
        allTableNames={allTableNames}
        initialTable={overrideDrawer.table}
        initialWhere={overrideDrawer.where}
        initialRowLimit={overrideDrawer.rowLimit}
        onSave={handleSaveOverride}
        onClose={() => setOverrideDrawer((prev) => ({ ...prev, opened: false }))}
      />
    </>
  );
}
