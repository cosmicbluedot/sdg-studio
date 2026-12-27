import { Badge, Box, Button, Group, Paper, SegmentedControl, Stack, Switch, Text } from '@mantine/core';
import { Database, PlugZap, Settings2 } from 'lucide-react';
import type {
  CopyMaskResumeFields,
  DataSourceConfig,
  ExportFormat,
  FkHandlingMode,
  MaskingConfig,
  ProjectConfig,
  TableDef,
} from '../../types';
import { type ConnectionDrawerKind, CopyMaskConnectionDrawer } from './CopyMaskConnectionDrawer';
import { CopyMaskResumeOptions } from './CopyMaskResumeOptions';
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
  pluginFormats?: string[];
  maskSecret: string;
  allowProdOverride: boolean;
  allowSameDatabase: boolean;
  bulkLoadMode: 'AUTO' | 'NATIVE_ONLY' | 'JDBC_BATCH';
  allowLocalInfile: boolean;
  generateBulkScripts: boolean;
  resumeOptions?: CopyMaskResumeFields;
  testingSource: boolean;
  testingTarget: boolean;
  sourceTestMsg: { ok: boolean; msg: string } | null;
  targetTestMsg: { ok: boolean; msg: string } | null;
  projectScope: { hasScope: boolean; coreIds: Set<string>; fkDepIds: Set<string> };
  tableScopeChoice: 'project' | 'all' | 'custom';
  unlimitedRows: boolean;
  activeConnectionDrawer: ConnectionDrawerKind | null;
  onOpenConnectionDrawer: (kind: ConnectionDrawerKind | null) => void;
  onUpdateCreds: (patch: Partial<SessionCreds>) => void;
  onUpdateMasking: (patch: Partial<MaskingConfig>) => void;
  onFormatsChange: (formats: ExportFormat[]) => void;
  onPluginFormatsChange?: (formats: string[]) => void;
  onMaskSecretChange: (secret: string) => void;
  onAllowProdOverrideChange: (val: boolean) => void;
  onAllowSameDatabaseChange: (val: boolean) => void;
  onBulkLoadModeChange: (val: 'AUTO' | 'NATIVE_ONLY' | 'JDBC_BATCH') => void;
  onAllowLocalInfileChange: (val: boolean) => void;
  onGenerateBulkScriptsChange: (val: boolean) => void;
  onResumeOptionsChange?: (next: CopyMaskResumeFields) => void;
  onTableScopeChoiceChange: (choice: 'project' | 'all' | 'custom') => void;
  onTestConnection: (which: 'source' | 'target') => void;
  onOpenProvisionModal?: () => void;
}

export function CopyMaskStep1Connections({
  workspace,
  effectiveSources,
  scopedTablesForSource,
  config,
  masking,
  creds,
  formats,
  pluginFormats,
  maskSecret,
  allowProdOverride,
  allowSameDatabase,
  bulkLoadMode,
  allowLocalInfile,
  generateBulkScripts,
  resumeOptions,
  testingSource,
  testingTarget,
  sourceTestMsg,
  targetTestMsg,
  projectScope,
  tableScopeChoice,
  unlimitedRows,
  activeConnectionDrawer,
  onOpenConnectionDrawer,
  onUpdateCreds,
  onUpdateMasking,
  onFormatsChange,
  onPluginFormatsChange,
  onMaskSecretChange,
  onAllowProdOverrideChange,
  onAllowSameDatabaseChange,
  onBulkLoadModeChange,
  onAllowLocalInfileChange,
  onGenerateBulkScriptsChange,
  onResumeOptionsChange,
  onTableScopeChoiceChange,
  onTestConnection,
  onOpenProvisionModal,
}: CopyMaskStep1ConnectionsProps) {
  const needsJdbc = formats.includes('JDBC');
  const hasSourceUrl = creds.sourceUrl.trim().length > 0;
  const hasTargetUrl = creds.targetUrl.trim().length > 0;
  const isCleanAndLoad = needsJdbc && creds.targetLoadMode === 'CLEAN_AND_LOAD';

  const formatLabels = formats.map((f) => FORMAT_OPTIONS.find((o) => o.value === f)?.label ?? f).join(' + ');
  const targetAccent = needsJdbc && !hasTargetUrl ? 'orange' : isCleanAndLoad ? 'red' : needsJdbc ? 'indigo' : 'teal';
  const targetBadgeLabel =
    needsJdbc && !hasTargetUrl
      ? 'MISSING URL'
      : !needsJdbc
        ? 'FILES ONLY'
        : isCleanAndLoad
          ? 'DESTRUCTIVE WRITE · CLEAN & LOAD'
          : 'WRITE · APPEND';

  const sourceSummary = hasSourceUrl
    ? `${creds.sourceUrl.trim()}${creds.sourceUser.trim() ? ` · ${creds.sourceUser.trim()}` : ''}`
    : 'Not configured — click Configure to enter Read-Only JDBC URL';

  const targetSummary = needsJdbc
    ? hasTargetUrl
      ? `${formatLabels} · ${creds.targetUrl.trim()}`
      : `${formatLabels} · Not configured — click Configure to enter Target JDBC URL`
    : formatLabels || 'No output formats selected';

  return (
    <Stack gap="md">
      {/* Option A: Compact 2-Row Connection Strip (mirrors Schema's Data Source strip) */}
      <Paper withBorder radius="md" style={{ overflow: 'hidden' }}>
        {/* Row 1: Read-Only Source */}
        <Box
          px="sm"
          py={10}
          style={{
            borderLeft: `3px solid var(--mantine-color-${hasSourceUrl ? 'teal' : 'orange'}-6)`,
            borderBottom: '1px solid var(--sdg-border)',
          }}
        >
          <Group justify="space-between" wrap="wrap" gap="xs">
            <Group gap="xs" wrap="nowrap" style={{ flex: 1, minWidth: 220 }}>
              <span
                aria-hidden="true"
                style={{
                  width: 8,
                  height: 8,
                  borderRadius: '50%',
                  flexShrink: 0,
                  background: `var(--mantine-color-${hasSourceUrl ? 'teal' : 'orange'}-6)`,
                }}
              />
              <Text size="xs" fw={700} style={{ flexShrink: 0 }}>
                Source
              </Text>
              <Badge size="xs" color="teal" variant="light" style={{ flexShrink: 0 }}>
                READ-ONLY
              </Badge>
              <Text
                size="xs"
                ff={hasSourceUrl ? 'monospace' : undefined}
                c={hasSourceUrl ? undefined : 'dimmed'}
                truncate
              >
                {sourceSummary}
              </Text>
            </Group>

            <Group gap={6} wrap="nowrap" style={{ flexShrink: 0 }}>
              <Button
                size="xs"
                variant="default"
                leftSection={<PlugZap size={12} aria-hidden="true" />}
                loading={testingSource}
                onClick={() => onTestConnection('source')}
              >
                Test Source
              </Button>
              <Button
                size="xs"
                variant={hasSourceUrl ? 'default' : 'light'}
                color={hasSourceUrl ? undefined : 'indigo'}
                aria-label="Configure Source Database"
                leftSection={<Settings2 size={12} aria-hidden="true" />}
                onClick={() => onOpenConnectionDrawer('source')}
              >
                Configure
              </Button>
            </Group>
          </Group>
          {sourceTestMsg && (
            <Text size="xs" c={sourceTestMsg.ok ? 'teal' : 'red'} mt={4}>
              {sourceTestMsg.msg}
            </Text>
          )}
        </Box>

        {/* Row 2: Write Target */}
        <Box
          px="sm"
          py={10}
          style={{
            borderLeft: `3px solid var(--mantine-color-${targetAccent}-6)`,
          }}
        >
          <Group justify="space-between" wrap="wrap" gap="xs">
            <Group gap="xs" wrap="nowrap" style={{ flex: 1, minWidth: 220 }}>
              <span
                aria-hidden="true"
                style={{
                  width: 8,
                  height: 8,
                  borderRadius: '50%',
                  flexShrink: 0,
                  background: `var(--mantine-color-${targetAccent}-6)`,
                }}
              />
              <Text size="xs" fw={700} style={{ flexShrink: 0 }}>
                Target
              </Text>
              <Badge size="xs" color={targetAccent} variant="light" style={{ flexShrink: 0 }}>
                {targetBadgeLabel}
              </Badge>
              <Text
                size="xs"
                ff={needsJdbc && hasTargetUrl ? 'monospace' : undefined}
                c={!needsJdbc || hasTargetUrl ? undefined : 'dimmed'}
                truncate
              >
                {targetSummary}
              </Text>
            </Group>

            <Group gap={6} wrap="nowrap" style={{ flexShrink: 0 }}>
              {needsJdbc && hasTargetUrl && onOpenProvisionModal && (
                <Button
                  size="xs"
                  variant="subtle"
                  color="indigo"
                  leftSection={<Database size={12} aria-hidden="true" />}
                  onClick={onOpenProvisionModal}
                >
                  Provision Schema
                </Button>
              )}
              {needsJdbc && (
                <Button
                  size="xs"
                  variant="default"
                  leftSection={<PlugZap size={12} aria-hidden="true" />}
                  loading={testingTarget}
                  onClick={() => onTestConnection('target')}
                >
                  Test Target
                </Button>
              )}
              <Button
                size="xs"
                variant={!needsJdbc || hasTargetUrl ? 'default' : 'light'}
                color={!needsJdbc || hasTargetUrl ? undefined : 'indigo'}
                aria-label="Configure Target Destination"
                leftSection={<Settings2 size={12} aria-hidden="true" />}
                onClick={() => onOpenConnectionDrawer('target')}
              >
                Configure
              </Button>
            </Group>
          </Group>
          {targetTestMsg && (
            <Text size="xs" c={targetTestMsg.ok ? 'teal' : 'red'} mt={4}>
              {targetTestMsg.msg}
            </Text>
          )}
        </Box>
      </Paper>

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

      {resumeOptions && onResumeOptionsChange && (
        <CopyMaskResumeOptions value={resumeOptions} onChange={onResumeOptionsChange} />
      )}

      <CopyMaskConnectionDrawer
        kind={activeConnectionDrawer}
        effectiveSources={effectiveSources}
        creds={creds}
        formats={formats}
        pluginFormats={pluginFormats}
        testingSource={testingSource}
        testingTarget={testingTarget}
        sourceTestMsg={sourceTestMsg}
        targetTestMsg={targetTestMsg}
        onUpdateCreds={onUpdateCreds}
        onFormatsChange={onFormatsChange}
        onPluginFormatsChange={onPluginFormatsChange}
        onTestConnection={onTestConnection}
        onOpenProvisionModal={onOpenProvisionModal}
        onClose={() => onOpenConnectionDrawer(null)}
      />
    </Stack>
  );
}
