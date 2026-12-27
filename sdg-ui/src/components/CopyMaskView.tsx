import { Alert, Badge, Button, Group, Stack, Tabs, Text } from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { AlertTriangle, Database, Lock, RotateCcw, Save, ShieldAlert, ShieldCheck } from 'lucide-react';
import { lazy, Suspense, useState } from 'react';
import type { DataSourceConfig, MaskStrategy, ProjectConfig, TableDef } from '../types';
import { CopyMaskActiveRunStrip } from './copyMask/CopyMaskActiveRunStrip';
import type { ConnectionDrawerKind } from './copyMask/CopyMaskConnectionDrawer';
import { CopyMaskDryRunDrawer } from './copyMask/CopyMaskDryRunDrawer';
import { CopyMaskPreFlightBar } from './copyMask/CopyMaskPreFlightBar';
import { CopyMaskReadOnlyPolicyCard } from './copyMask/CopyMaskReadOnlyPolicyCard';
import { CopyMaskStep1Connections } from './copyMask/CopyMaskStep1Connections';
import { CopyMaskStep2PiiPolicy } from './copyMask/CopyMaskStep2PiiPolicy';
import { CopyMaskStep4Execution } from './copyMask/CopyMaskStep4Execution';
import { useCopyMaskRunHistory } from './copyMask/useCopyMaskRunHistory';
import { type CopyMaskTab, useCopyMaskWorkflow } from './copyMask/useCopyMaskWorkflow';
import { isSecretReference } from './runs/runTargetStorage';
import { StudioConfirmModal, StudioPageHeader } from './ui';

const AutoPiiModal = lazy(() => import('./modals/AutoPiiModal').then((m) => ({ default: m.AutoPiiModal })));
const TargetSchemaProvisionModal = lazy(() =>
  import('./modals/TargetSchemaProvisionModal').then((m) => ({ default: m.TargetSchemaProvisionModal }))
);

interface CopyMaskViewProps {
  workspace: string;
  dataSources: DataSourceConfig[];
  tables: TableDef[];
  config: ProjectConfig;
  savedMaskingTables?: Record<string, Record<string, MaskStrategy>>;
  initialTab?: CopyMaskTab;
  isDirty: boolean;
  canEditPolicy?: boolean;
  hideInlineSaveActions?: boolean;
  canRun?: boolean;
  currentUserId?: string | null;
  currentUserEmail?: string | null;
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
  initialTab = 'scope',
  isDirty,
  canEditPolicy = true,
  hideInlineSaveActions = false,
  canRun = true,
  currentUserId = null,
  currentUserEmail = null,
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
    initialTab,
    canRun,
    onConfigChange,
    onSaveConfig,
    onRunCreated,
  });

  const [confirmMigrationOpen, setConfirmMigrationOpen] = useState(false);
  const [confirmRollbackOpen, setConfirmRollbackOpen] = useState(false);
  const [connectionDrawer, setConnectionDrawer] = useState<ConnectionDrawerKind | null>(null);
  const [piiReviewOpen, setPiiReviewOpen] = useState(false);

  const { recentRuns } = useCopyMaskRunHistory(workspace, canRun, wf.activeRun, wf.setActiveRun);

  const needsJdbc = wf.formats.includes('JDBC');
  const armedDangerReasons: string[] = [];
  if (needsJdbc && wf.creds.targetLoadMode === 'CLEAN_AND_LOAD') {
    armedDangerReasons.push('Clean & Load mode will truncate/delete rows on Target DB');
  }
  if (needsJdbc && wf.allowProdOverride) {
    armedDangerReasons.push('Protected production host safety guard is overridden');
  }
  if (needsJdbc && wf.allowSameDatabase) {
    armedDangerReasons.push('Same Source & Target DB guard is overridden');
  }
  const hasDangerOverride = armedDangerReasons.length > 0;
  const unmaskedBlockers = wf.policyReport?.unmaskedBlockers ?? 0;

  async function executeStartMigration() {
    setConfirmMigrationOpen(false);
    if (isDirty && canEditPolicy) {
      await wf.handleSavePolicy();
    }
    await wf.handleStartMigration();
  }

  function handleRequestStartMigration() {
    if (hasDangerOverride) {
      setConfirmMigrationOpen(true);
      return;
    }
    void executeStartMigration();
  }

  function handleOpenDryRun() {
    wf.setDryRunOpen(true);
    if (!wf.previewData && wf.creds.sourceUrl.trim()) {
      void wf.handleDryRunPreview();
    }
  }

  return (
    <Stack gap="md">
      <StudioPageHeader
        title="Copy & Mask Migration"
        workspace={workspace}
        icon={<ShieldAlert size={17} color="var(--mantine-color-indigo-6)" aria-hidden="true" />}
        subtitle="Copy live data from a Read-Only Source database to a Target Dev/QA database (or SQL/CSV/Parquet) with deterministic HMAC-SHA256 & FPE masking."
        badges={
          <Group gap={6} wrap="wrap">
            <Badge size="xs" color="teal" variant="light" leftSection={<Lock size={10} aria-hidden="true" />}>
              HMAC-SHA256 &amp; FPE · Read-Only Source · Zero Saved Passwords
            </Badge>
            {isDirty && !hideInlineSaveActions && (
              <Badge size="xs" color="orange" variant="light">
                Unsaved policy
              </Badge>
            )}
          </Group>
        }
        actions={
          canEditPolicy && !hideInlineSaveActions ? (
            <>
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
            </>
          ) : null
        }
      />

      {!canRun ? (
        <CopyMaskReadOnlyPolicyCard
          workspace={workspace}
          masking={wf.masking}
          totalConfiguredPiiCols={wf.totalConfiguredPiiCols}
        />
      ) : (
        <Stack gap="md">
          {/* Persistent Top Danger Banner across both tabs whenever destructive overrides are armed */}
          {hasDangerOverride && (
            <Alert
              color="red"
              variant="light"
              radius="md"
              py="xs"
              role="alert"
              icon={<AlertTriangle size={16} aria-hidden="true" />}
              title="Destructive Write or Safety Guard Override Armed"
            >
              <Text size="xs">
                {armedDangerReasons.join(' · ')}. Target: <code>{wf.creds.targetUrl || '(not set)'}</code>. Explicit
                confirmation will be required before launch.
              </Text>
            </Alert>
          )}

          {/* Full-Width Horizontal Pre-Flight & Launch Bar */}
          <CopyMaskPreFlightBar
            sourceUrl={wf.creds.sourceUrl}
            targetUrl={wf.creds.targetUrl}
            targetLoadMode={wf.creds.targetLoadMode}
            needsTargetJdbc={needsJdbc}
            hasDangerOverride={hasDangerOverride}
            scopedTableCount={wf.migrationScopeResolved.ids.size}
            maskedColumnCount={wf.totalConfiguredPiiCols}
            policyReport={wf.policyReport}
            previewData={wf.previewData}
            previewLoading={wf.previewLoading}
            isDirty={isDirty}
            canEditPolicy={canEditPolicy}
            canRun={canRun}
            launching={wf.launching}
            activeRun={wf.activeRun}
            recentRuns={recentRuns}
            cliSnippet={wf.cliSnippet}
            onJumpToTab={wf.setActiveTab}
            onFocusBlockers={() => wf.setPiiTableFilter('blockers')}
            onConfigureConnection={(kind) => {
              wf.setActiveTab('scope');
              setConnectionDrawer(kind);
            }}
            onSelectRecentRun={(run) => wf.setActiveRun(run)}
            onOpenDryRun={handleOpenDryRun}
            onRequestStartMigration={handleRequestStartMigration}
          />

          {/* Hoisted Live Run Progress, Attestation & Rollback Banner */}
          {wf.activeRun && (
            <CopyMaskActiveRunStrip
              activeRun={wf.activeRun}
              rollingBack={wf.rollingBack}
              currentUserId={currentUserId}
              currentUserEmail={currentUserEmail}
              onRunUpdated={(updated) => {
                wf.setActiveRun(updated);
                onRunCreated?.();
              }}
              onCancelRun={() => void wf.handleCancelMigration()}
              onRequestRollback={() => setConfirmRollbackOpen(true)}
              onResetRun={() => wf.setActiveRun(null)}
            />
          )}

          {/* 100% Full-Width 2-Tab Workbench */}
          <Tabs
            keepMounted={false}
            value={wf.activeTab}
            onChange={(v) => wf.setActiveTab((v === 'policy' ? 'policy' : 'scope') as CopyMaskTab)}
          >
            <Tabs.List mb="md" className="sdg-tabs-strip">
              <Tabs.Tab value="scope" leftSection={<Database size={14} aria-hidden="true" />}>
                <Group gap={6} wrap="nowrap">
                  <span>Connections &amp; Scope</span>
                  <Badge size="xs" variant="light" color="gray">
                    {wf.migrationScopeResolved.ids.size}
                  </Badge>
                </Group>
              </Tabs.Tab>
              <Tabs.Tab value="policy" leftSection={<ShieldCheck size={14} aria-hidden="true" />}>
                <Group gap={6} wrap="nowrap">
                  <span>PII Policy</span>
                  <Badge
                    size="xs"
                    variant="light"
                    color={unmaskedBlockers > 0 ? 'red' : wf.totalConfiguredPiiCols > 0 ? 'teal' : 'gray'}
                  >
                    {unmaskedBlockers > 0 ? `${unmaskedBlockers} blockers` : `${wf.totalConfiguredPiiCols} masked`}
                  </Badge>
                </Group>
              </Tabs.Tab>
            </Tabs.List>

            <Tabs.Panel value="scope">
              <CopyMaskStep1Connections
                workspace={workspace}
                effectiveSources={wf.effectiveSources}
                scopedTablesForSource={wf.scopedTablesForSource}
                config={config}
                masking={wf.masking}
                creds={wf.creds}
                formats={wf.formats}
                pluginFormats={wf.pluginFormats}
                maskSecret={wf.maskSecret}
                allowProdOverride={wf.allowProdOverride}
                allowSameDatabase={wf.allowSameDatabase}
                bulkLoadMode={wf.bulkLoadMode}
                allowLocalInfile={wf.allowLocalInfile}
                generateBulkScripts={wf.generateBulkScripts}
                resumeOptions={wf.resumeOptions}
                testingSource={wf.testingSource}
                testingTarget={wf.testingTarget}
                sourceTestMsg={wf.sourceTestMsg}
                targetTestMsg={wf.targetTestMsg}
                projectScope={wf.projectScope}
                tableScopeChoice={wf.tableScopeChoice}
                unlimitedRows={wf.unlimitedRows}
                activeConnectionDrawer={connectionDrawer}
                onOpenConnectionDrawer={setConnectionDrawer}
                onUpdateCreds={wf.updateCreds}
                onUpdateMasking={wf.updateMasking}
                onFormatsChange={wf.setFormats}
                onPluginFormatsChange={wf.setPluginFormats}
                onMaskSecretChange={wf.setMaskSecret}
                onAllowProdOverrideChange={wf.setAllowProdOverride}
                onAllowSameDatabaseChange={wf.setAllowSameDatabase}
                onBulkLoadModeChange={wf.setBulkLoadMode}
                onAllowLocalInfileChange={wf.setAllowLocalInfile}
                onGenerateBulkScriptsChange={wf.setGenerateBulkScripts}
                onResumeOptionsChange={wf.setResumeOptions}
                onTableScopeChoiceChange={wf.setTableScopeChoice}
                onTestConnection={wf.handleTestConnection}
                onOpenProvisionModal={() => wf.setProvisionOpen(true)}
              />
            </Tabs.Panel>

            <Tabs.Panel value="policy">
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
                blockerCount={wf.blockerTableKeys.size}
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
                onAutoDetectPii={() => setPiiReviewOpen(true)}
              />
            </Tabs.Panel>
          </Tabs>

          {/* Live Run Audit & Artifacts Card */}
          <CopyMaskStep4Execution
            activeRun={wf.activeRun}
            rollingBack={wf.rollingBack}
            inspectArtifact={wf.inspectArtifact}
            inspectLoading={wf.inspectLoading}
            onRequestRollback={() => setConfirmRollbackOpen(true)}
            onInspectFile={wf.handleInspectRunFile}
            onCloseInspect={() => wf.setInspectArtifact(null)}
          />
        </Stack>
      )}

      {/* PII Auto-Detect Review & Apply Drawer (consistent Scan -> Review -> Apply UX) */}
      {piiReviewOpen && (
        <Suspense fallback={null}>
          <AutoPiiModal
            opened={piiReviewOpen}
            mode="masking"
            workspace={workspace}
            config={config}
            canEdit={canEditPolicy}
            onApplyDraft={(nextConfig, _issues, summary) => {
              onConfigChange(nextConfig);
              notifications.show({
                title: 'PII Masking Policy Updated',
                message: summary,
                color: 'teal',
              });
            }}
            onClose={() => setPiiReviewOpen(false)}
          />
        </Suspense>
      )}

      {/* Wide Slide-Over Dry-Run Preview Drawer (860px) */}
      <CopyMaskDryRunDrawer
        opened={wf.dryRunOpen}
        sourceUrl={wf.creds.sourceUrl}
        targetUrl={wf.creds.targetUrl}
        previewLoading={wf.previewLoading}
        previewData={wf.previewData}
        onRunPreview={() => void wf.handleDryRunPreview()}
        onOpenProvisionModal={() => wf.setProvisionOpen(true)}
        onClose={() => wf.setDryRunOpen(false)}
      />

      {/* Destructive Migration Safety Confirmation Modal */}
      <StudioConfirmModal
        opened={confirmMigrationOpen}
        onClose={() => setConfirmMigrationOpen(false)}
        title="Confirm Destructive Copy & Mask Migration"
        description={
          <Stack gap={6}>
            <Text size="xs">You are about to launch a migration with elevated destructive or safety overrides:</Text>
            {armedDangerReasons.map((reason) => (
              <Text key={reason} size="xs" fw={600} c="red">
                • {reason}
              </Text>
            ))}
            <Text size="xs" c="dimmed">
              Target: <code>{wf.creds.targetUrl}</code> ({wf.migrationScopeResolved.ids.size} scoped tables).
            </Text>
          </Stack>
        }
        confirmLabel="Confirm & Launch Migration"
        confirmColor="red"
        loading={wf.launching}
        onConfirm={() => void executeStartMigration()}
      />

      {/* Target DB Rollback Safety Confirmation Modal */}
      <StudioConfirmModal
        opened={confirmRollbackOpen}
        onClose={() => setConfirmRollbackOpen(false)}
        title="Confirm Target DB Rollback"
        description={`Surgically delete all rows inserted by run ${wf.activeRun?.runId ?? ''} from Target DB (${wf.creds.targetUrl || 'configured target'})?`}
        confirmLabel="Rollback Target DB"
        confirmColor="orange"
        loading={wf.rollingBack}
        onConfirm={async () => {
          setConfirmRollbackOpen(false);
          await wf.handleRollbackMigration();
        }}
      />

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
