import { Badge, Button, Group, Paper, Stack, Stepper, Text, ThemeIcon } from '@mantine/core';
import { Lock, RotateCcw, Save, ShieldAlert } from 'lucide-react';
import { lazy, Suspense } from 'react';
import type { DataSourceConfig, MaskStrategy, ProjectConfig, TableDef } from '../types';
import { CopyMaskReadOnlyPolicyCard } from './copyMask/CopyMaskReadOnlyPolicyCard';
import { CopyMaskStep1Connections } from './copyMask/CopyMaskStep1Connections';
import { CopyMaskStep2PiiPolicy } from './copyMask/CopyMaskStep2PiiPolicy';
import { CopyMaskStep3DryRun } from './copyMask/CopyMaskStep3DryRun';
import { CopyMaskStep4Execution } from './copyMask/CopyMaskStep4Execution';
import { useCopyMaskWorkflow } from './copyMask/useCopyMaskWorkflow';
import { isSecretReference } from './runs/runTargetStorage';
import { ProjectPageTitle } from './ui/ProjectNamePill';

const TargetSchemaProvisionModal = lazy(() =>
  import('./modals/TargetSchemaProvisionModal').then((m) => ({ default: m.TargetSchemaProvisionModal }))
);

interface CopyMaskViewProps {
  workspace: string;
  dataSources: DataSourceConfig[];
  tables: TableDef[];
  config: ProjectConfig;
  savedMaskingTables?: Record<string, Record<string, MaskStrategy>>;
  isDirty: boolean;
  canEditPolicy?: boolean;
  hideInlineSaveActions?: boolean;
  canRun?: boolean;
  onConfigChange: (updated: ProjectConfig) => void;
  onSaveConfig: (updated: ProjectConfig) => Promise<void>;
  onRevertConfig: () => void;
  onRunCreated?: () => void;
}

export function CopyMaskView({
  workspace,
  dataSources,
  tables,
  config,
  savedMaskingTables = {},
  isDirty,
  canEditPolicy = true,
  hideInlineSaveActions = false,
  canRun = true,
  onConfigChange,
  onSaveConfig,
  onRevertConfig,
  onRunCreated,
}: CopyMaskViewProps) {
  const wf = useCopyMaskWorkflow({
    workspace,
    dataSources,
    tables,
    config,
    onConfigChange,
    onSaveConfig,
    onRunCreated,
  });

  return (
    <Stack gap="md">
      <Group justify="space-between" align="flex-start" wrap="nowrap" gap="md">
        <div style={{ flex: 1, minWidth: 0 }}>
          <Group gap="xs" wrap="wrap">
            <ThemeIcon size="md" variant="light" color="indigo">
              <ShieldAlert size={16} aria-hidden="true" />
            </ThemeIcon>
            <ProjectPageTitle title="Copy & Mask Migration" workspace={workspace} />
            <Badge size="xs" color="teal" variant="light" leftSection={<Lock size={10} aria-hidden="true" />}>
              HMAC-SHA256 &amp; FPE · Read-Only Source · Zero Saved Passwords
            </Badge>
            {isDirty && (
              <Badge size="xs" color="orange" variant="light">
                Unsaved policy
              </Badge>
            )}
          </Group>
          <Text size="xs" c="dimmed" mt={4}>
            Copy live data from a Source database to a Target Dev/QA database (or SQL/CSV/Parquet) while
            deterministically masking PII columns — with FK-coherent subsetting or target FK suspension.
          </Text>
        </div>
        {canEditPolicy && !hideInlineSaveActions && (
          <Group gap="xs" wrap="nowrap" style={{ flexShrink: 0 }}>
            <Button
              size="xs"
              variant="default"
              leftSection={<RotateCcw size={13} aria-hidden="true" />}
              disabled={!isDirty}
              onClick={onRevertConfig}
            >
              Revert
            </Button>
            <Button
              size="xs"
              color="indigo"
              leftSection={<Save size={13} aria-hidden="true" />}
              disabled={!isDirty}
              loading={wf.saving}
              onClick={wf.handleSavePolicy}
            >
              Save Policy
            </Button>
          </Group>
        )}
      </Group>

      {!canRun ? (
        <CopyMaskReadOnlyPolicyCard
          workspace={workspace}
          masking={wf.masking}
          totalConfiguredPiiCols={wf.totalConfiguredPiiCols}
        />
      ) : (
        <Stack gap="md">
          <Paper withBorder px="md" py="sm" radius="md">
            <Stepper
              active={wf.step === 3 && wf.activeRun?.status === 'COMPLETED' ? 4 : wf.step}
              onStepClick={wf.setStep}
              size="sm"
              color="indigo"
            >
              <Stepper.Step
                label="1. Connections & Scope"
                description={
                  wf.masking.subset?.enabled && wf.masking.subset.anchorTable
                    ? `Subset: ${wf.masking.subset.anchorTable}`
                    : 'Source → Target & FK mode'
                }
              />
              <Stepper.Step
                label="2. Per-Table PII Policy"
                description={`${wf.totalConfiguredPiiCols} column${wf.totalConfiguredPiiCols === 1 ? '' : 's'} masked`}
              />
              <Stepper.Step label="3. Dry-Run Preview" description="Zero-PII leak & pre-flight" />
              <Stepper.Step label="4. Run & Audit" description="Live stream & rollback" />
            </Stepper>
          </Paper>

          {wf.step === 0 && (
            <CopyMaskStep1Connections
              workspace={workspace}
              effectiveSources={wf.effectiveSources}
              scopedTablesForSource={wf.scopedTablesForSource}
              config={config}
              masking={wf.masking}
              creds={wf.creds}
              formats={wf.formats}
              maskSecret={wf.maskSecret}
              allowProdOverride={wf.allowProdOverride}
              allowSameDatabase={wf.allowSameDatabase}
              bulkLoadMode={wf.bulkLoadMode}
              allowLocalInfile={wf.allowLocalInfile}
              generateBulkScripts={wf.generateBulkScripts}
              testingSource={wf.testingSource}
              testingTarget={wf.testingTarget}
              sourceTestMsg={wf.sourceTestMsg}
              targetTestMsg={wf.targetTestMsg}
              projectScope={wf.projectScope}
              tableScopeChoice={wf.tableScopeChoice}
              effectiveIncludedTables={wf.effectiveIncludedTables}
              unlimitedRows={wf.unlimitedRows}
              onUpdateCreds={wf.updateCreds}
              onUpdateMasking={wf.updateMasking}
              onFormatsChange={wf.setFormats}
              onMaskSecretChange={wf.setMaskSecret}
              onAllowProdOverrideChange={wf.setAllowProdOverride}
              onAllowSameDatabaseChange={wf.setAllowSameDatabase}
              onBulkLoadModeChange={wf.setBulkLoadMode}
              onAllowLocalInfileChange={wf.setAllowLocalInfile}
              onGenerateBulkScriptsChange={wf.setGenerateBulkScripts}
              onTableScopeChoiceChange={wf.setTableScopeChoice}
              onTestConnection={wf.handleTestConnection}
              onNext={() => wf.setStep(1)}
            />
          )}

          {wf.step === 1 && (
            <CopyMaskStep2PiiPolicy
              workspace={workspace}
              seed={wf.masking.seed ?? config.seed}
              maskSecret={wf.maskSecret}
              scopedTablesForSource={wf.scopedTablesForSource}
              filteredPiiTables={wf.filteredPiiTables}
              selectedTableDef={wf.selectedTableDef}
              activePiiTable={wf.activePiiTable}
              masking={wf.masking}
              piiTableSearch={wf.piiTableSearch}
              piiTableFilter={wf.piiTableFilter}
              scanningPii={wf.scanningPii}
              canEditPolicy={canEditPolicy}
              savedMaskingTables={savedMaskingTables}
              migrationScopeResolved={wf.migrationScopeResolved}
              policyReport={wf.policyReport}
              policyReportLoading={wf.policyReportLoading}
              onSearchChange={wf.setPiiTableSearch}
              onFilterChange={wf.setPiiTableFilter}
              onSelectTable={wf.setActivePiiTable}
              onSelectTableFromMatrix={wf.selectPiiTableFromMatrix}
              onAutoMaskUnmasked={wf.handleAutoMaskUnmasked}
              onSetColumnMask={wf.setColumnMask}
              onSetColumnFpe={wf.setColumnFpe}
              onClearTableMasks={wf.clearTableMasks}
              onAutoDetectPii={wf.handleAutoDetectPii}
              onBack={() => wf.setStep(0)}
              onNext={() => wf.setStep(2)}
            />
          )}

          {wf.step === 2 && (
            <CopyMaskStep3DryRun
              sourceUrl={wf.creds.sourceUrl}
              targetUrl={wf.creds.targetUrl}
              previewLoading={wf.previewLoading}
              previewData={wf.previewData}
              onRunPreview={wf.handleDryRunPreview}
              onOpenProvisionModal={() => wf.setProvisionOpen(true)}
              onBack={() => wf.setStep(1)}
              onNext={() => wf.setStep(3)}
            />
          )}

          {wf.step === 3 && (
            <CopyMaskStep4Execution
              sourceUrl={wf.creds.sourceUrl}
              targetUrl={wf.creds.targetUrl}
              needsTargetJdbc={wf.formats.includes('JDBC')}
              maskedColumnCount={wf.totalConfiguredPiiCols}
              dryRunVerified={wf.previewData ? wf.previewData.zeroPiiLeakVerified : null}
              launching={wf.launching}
              rollingBack={wf.rollingBack}
              canRun={canRun}
              activeRun={wf.activeRun}
              cliSnippet={wf.cliSnippet}
              inspectArtifact={wf.inspectArtifact}
              inspectLoading={wf.inspectLoading}
              onJumpToStep={wf.setStep}
              onStartMigration={wf.handleStartMigration}
              onResetRun={() => wf.setActiveRun(null)}
              onRollback={wf.handleRollbackMigration}
              onInspectFile={wf.handleInspectRunFile}
              onCloseInspect={() => wf.setInspectArtifact(null)}
              onBack={() => wf.setStep(2)}
            />
          )}
        </Stack>
      )}

      {wf.provisionOpen && (
        <Suspense fallback={null}>
          <TargetSchemaProvisionModal
            opened={wf.provisionOpen}
            onClose={() => wf.setProvisionOpen(false)}
            workspace={workspace}
            jdbcUrl={wf.creds.targetUrl}
            username={wf.creds.targetUser}
            password={isSecretReference(wf.creds.targetPass) ? undefined : wf.creds.targetPass}
            passwordRef={isSecretReference(wf.creds.targetPass) ? wf.creds.targetPass.trim() : undefined}
            dialect={wf.effectiveSources.find((d) => d.id === wf.creds.sourceDsId)?.dialect ?? config.dialect}
            dataSourceId={dataSources.length > 1 ? wf.creds.sourceDsId : undefined}
            subsetTables={wf.effectiveIncludedTables.length > 0 ? wf.effectiveIncludedTables : undefined}
            allowProtectedHost={wf.allowProdOverride}
            canEdit={canEditPolicy}
            onProvisioned={() => void wf.handleDryRunPreview()}
          />
        </Suspense>
      )}
    </Stack>
  );
}
