import { notifications } from '@mantine/notifications';
import { lazy, Suspense } from 'react';
import { useRuleCompileModal } from '../../hooks/useRuleCompileModal';
import {
  type AuthMeResponse,
  type DialectType,
  formatSqlTableName,
  formatTableId,
  type ProjectConfig,
  type RuleSuggestion,
  type SchemaDiff,
  type SchemaResponse,
  type ValidationIssue,
  type WorkspaceSummary,
} from '../../types';
import type { NavSection } from '../../utils/routing';
import { buildWorkspacePaletteActions } from '../modals/paletteActions';
import type { LivePreviewLaunchContext } from '../preview/LivePreviewDrawer';
import type { RulesAndGatesTab } from '../RulesAndGatesView';
import type { ConflictState } from './ConflictResolutionModal';
import { ConflictResolutionModal } from './ConflictResolutionModal';

const AccessControlModal = lazy(() =>
  import('../modals/AccessControlModal').then((m) => ({ default: m.AccessControlModal }))
);
const AutoPiiModal = lazy(() => import('../modals/AutoPiiModal').then((m) => ({ default: m.AutoPiiModal })));
const CommandPaletteModal = lazy(() =>
  import('../modals/CommandPaletteModal').then((m) => ({ default: m.CommandPaletteModal }))
);
const SchemaDriftModal = lazy(() =>
  import('../modals/SchemaDriftModal').then((m) => ({ default: m.SchemaDriftModal }))
);
const SmartRulesModal = lazy(() => import('../modals/SmartRulesModal').then((m) => ({ default: m.SmartRulesModal })));
const ZeroPiiProfilerModal = lazy(() =>
  import('../modals/ZeroPiiProfilerModal').then((m) => ({ default: m.ZeroPiiProfilerModal }))
);
const UploadDdlModal = lazy(() => import('../modals/UploadDdlModal').then((m) => ({ default: m.UploadDdlModal })));
const LiveDbConnectModal = lazy(() =>
  import('../modals/LiveDbConnectModal').then((m) => ({ default: m.LiveDbConnectModal }))
);
const ConfigDiffModal = lazy(() => import('../modals/ConfigDiffModal').then((m) => ({ default: m.ConfigDiffModal })));
const ProjectScopeModal = lazy(() =>
  import('../modals/ProjectScopeModal').then((m) => ({ default: m.ProjectScopeModal }))
);
const DeleteProjectModal = lazy(() =>
  import('../modals/ProjectLifecycleModals').then((m) => ({ default: m.DeleteProjectModal }))
);
const NewProjectModal = lazy(() =>
  import('../modals/ProjectLifecycleModals').then((m) => ({ default: m.NewProjectModal }))
);
const LivePreviewDrawer = lazy(() =>
  import('../preview/LivePreviewDrawer').then((m) => ({ default: m.LivePreviewDrawer }))
);
const ViewSynthesisModal = lazy(() =>
  import('../modals/ViewSynthesisModal').then((m) => ({ default: m.ViewSynthesisModal }))
);
const RuleCompileDiffModal = lazy(() =>
  import('../modals/RuleCompileDiffModal').then((m) => ({ default: m.RuleCompileDiffModal }))
);

interface LiveDbController {
  opened: boolean;
  setOpened: (v: boolean) => void;
  targetDs?: string;
  url: string;
  setUrl: (v: string) => void;
  user: string;
  setUser: (v: string) => void;
  pass: string;
  setPass: (v: string) => void;
  schemas: string;
  setSchemas: (v: string) => void;
  discoveredSchemas: string[];
  discoveredTables: string[];
  setDiscoveredTables: (v: string[]) => void;
  selectedTables: string[];
  setSelectedTables: (v: string[]) => void;
  discovering: boolean;
  busy: boolean;
  discoverSchemasAction: () => void;
  discoverTablesAction: () => Promise<void>;
  runAction: (mode: 'test' | 'introspect' | 'profile') => void;
}

export interface WorkspaceDialogsProps {
  activeWs: string | null;
  section: NavSection;
  schema: SchemaResponse | null;
  config: ProjectConfig | null;
  savedConfig: ProjectConfig | null;
  yamlText: string;
  savedYamlText: string;
  isConfigDirty: boolean;
  isYamlDirty: boolean;
  selectedTable: string | null;
  globalSaving: boolean;
  canEditActive: boolean;
  workspaces: WorkspaceSummary[];
  authMe: AuthMeResponse | null;
  scopeModalOpen: boolean;
  scopeDraft: string[];
  savingScope: boolean;
  onCloseScope: () => void;
  onScopeDraftChange: (v: string[]) => void;
  onSaveScope: () => void;
  deleteWsOpen: boolean;
  deletingWs: boolean;
  onCloseDeleteWs: () => void;
  onConfirmDeleteWs: () => void;
  newWsOpen: boolean;
  newWsName: string;
  newWsDialect: DialectType;
  onCloseNewWs: () => void;
  onNewWsNameChange: (v: string) => void;
  onNewWsDialectChange: (v: DialectType) => void;
  onCreateWs: () => void;
  ddlOpen: boolean;
  ddlTargetDs?: string;
  ddlPasteName: string;
  ddlPasteSql: string;
  onCloseDdl: () => void;
  onDropDdlFiles: (files: File[]) => void;
  onDdlPasteNameChange: (v: string) => void;
  onDdlPasteSqlChange: (v: string) => void;
  onPasteDdlSubmit: () => void;
  liveDb: LiveDbController;
  diffOpen: boolean;
  onCloseDiff: () => void;
  onGlobalSave: () => Promise<void>;
  smartModalOpen: boolean;
  smartLoading: boolean;
  smartApplying: boolean;
  smartSuggestions: RuleSuggestion[];
  onCloseSmart: () => void;
  onApplySmart: () => void;
  cmdOpen: boolean;
  cmdQuery: string;
  onCmdQueryChange: (v: string) => void;
  onCloseCmd: () => void;
  onNavigate: (
    sec: NavSection,
    opts?: { table?: string | null; focusColumn?: string | null; rulesTab?: RulesAndGatesTab; pushHistory?: boolean }
  ) => void;
  onOpenYamlTab: (tab: 'yaml' | 'history') => void;
  onOpenSettingsTab: (tab: 'general' | 'drivers') => void;
  onOpenAccess: () => void;
  onOpenScope: () => void;
  onOpenSmart: () => void;
  onOpenProfiler: () => void;
  onOpenPii: () => void;
  onOpenLivePreview: () => void;
  onOpenViewSynthesis: () => void;
  onOpenNewWs: () => void;
  onToggleColorScheme: () => void;
  onSwitchProject: (name: string) => void;
  driftDiff: SchemaDiff | null;
  onCloseDrift: () => void;
  profilerModalOpen: boolean;
  onCloseProfiler: () => void;
  piiModalOpen: boolean;
  onClosePii: () => void;
  livePreviewOpen: boolean;
  livePreviewContext?: LivePreviewLaunchContext | null;
  livePreviewLayout?: 'tabs' | 'flow';
  onLivePreviewLayoutChange?: (layout: 'tabs' | 'flow') => void;
  onCloseLivePreview: () => void;
  viewSynthesisOpen: boolean;
  onCloseViewSynthesis: () => void;
  accessOpen: boolean;
  onCloseAccess: () => void;
  onConfigDraftChange: (next: ProjectConfig) => void;
  onValidationIssuesChange: (issues: ValidationIssue[]) => void;
  conflictState: ConflictState | null;
  onCloseConflict: () => void;
  onReloadLatest: () => Promise<void>;
  onForceSaveConflict: (pending: ConflictState) => Promise<void>;
}

export function WorkspaceDialogs({
  activeWs,
  section,
  schema,
  config,
  savedConfig,
  yamlText,
  savedYamlText,
  isConfigDirty,
  isYamlDirty,
  selectedTable,
  globalSaving,
  canEditActive,
  workspaces,
  authMe,
  scopeModalOpen,
  scopeDraft,
  savingScope,
  onCloseScope,
  onScopeDraftChange,
  onSaveScope,
  deleteWsOpen,
  deletingWs,
  onCloseDeleteWs,
  onConfirmDeleteWs,
  newWsOpen,
  newWsName,
  newWsDialect,
  onCloseNewWs,
  onNewWsNameChange,
  onNewWsDialectChange,
  onCreateWs,
  ddlOpen,
  ddlTargetDs,
  ddlPasteName,
  ddlPasteSql,
  onCloseDdl,
  onDropDdlFiles,
  onDdlPasteNameChange,
  onDdlPasteSqlChange,
  onPasteDdlSubmit,
  liveDb,
  diffOpen,
  onCloseDiff,
  onGlobalSave,
  smartModalOpen,
  smartLoading,
  smartApplying,
  smartSuggestions,
  onCloseSmart,
  onApplySmart,
  cmdOpen,
  cmdQuery,
  onCmdQueryChange,
  onCloseCmd,
  onNavigate,
  onOpenYamlTab,
  onOpenSettingsTab,
  onOpenAccess,
  onOpenScope,
  onOpenSmart,
  onOpenProfiler,
  onOpenPii,
  onOpenLivePreview,
  onOpenViewSynthesis,
  onOpenNewWs,
  onToggleColorScheme,
  onSwitchProject,
  driftDiff,
  onCloseDrift,
  profilerModalOpen,
  onCloseProfiler,
  piiModalOpen,
  onClosePii,
  livePreviewOpen,
  livePreviewContext,
  livePreviewLayout,
  onLivePreviewLayoutChange,
  onCloseLivePreview,
  viewSynthesisOpen,
  onCloseViewSynthesis,
  accessOpen,
  onCloseAccess,
  onConfigDraftChange,
  onValidationIssuesChange,
  conflictState,
  onCloseConflict,
  onReloadLatest,
  onForceSaveConflict,
}: WorkspaceDialogsProps) {
  const ruleCompile = useRuleCompileModal();

  return (
    <>
      <Suspense fallback={null}>
        {scopeModalOpen && (
          <ProjectScopeModal
            opened={scopeModalOpen}
            tables={schema?.tables ?? []}
            scopeDraft={scopeDraft}
            saving={savingScope}
            onClose={onCloseScope}
            onChange={onScopeDraftChange}
            onSave={onSaveScope}
          />
        )}

        {deleteWsOpen && (
          <DeleteProjectModal
            opened={deleteWsOpen}
            projectName={activeWs}
            deleting={deletingWs}
            onClose={onCloseDeleteWs}
            onConfirm={onConfirmDeleteWs}
          />
        )}

        {newWsOpen && (
          <NewProjectModal
            opened={newWsOpen}
            name={newWsName}
            dialect={newWsDialect}
            onClose={onCloseNewWs}
            onNameChange={onNewWsNameChange}
            onDialectChange={onNewWsDialectChange}
            onCreate={onCreateWs}
          />
        )}

        {ddlOpen && (
          <UploadDdlModal
            opened={ddlOpen}
            targetDs={ddlTargetDs}
            pasteName={ddlPasteName}
            pasteSql={ddlPasteSql}
            onClose={onCloseDdl}
            onDropFiles={onDropDdlFiles}
            onPasteNameChange={onDdlPasteNameChange}
            onPasteSqlChange={onDdlPasteSqlChange}
            onPasteSubmit={onPasteDdlSubmit}
          />
        )}

        {liveDb.opened && (
          <LiveDbConnectModal
            opened={liveDb.opened}
            targetDs={liveDb.targetDs}
            dbUrl={liveDb.url}
            dbUser={liveDb.user}
            dbPass={liveDb.pass}
            dbSchemas={liveDb.schemas}
            dbDiscoveredSchemas={liveDb.discoveredSchemas}
            dbDiscoveredTables={liveDb.discoveredTables}
            dbSelectedTables={liveDb.selectedTables}
            dbDiscovering={liveDb.discovering}
            dbBusy={liveDb.busy}
            dialect={schema?.dataSources.find((d) => d.id === liveDb.targetDs)?.dialect ?? config?.dialect}
            onClose={() => liveDb.setOpened(false)}
            onUrlChange={liveDb.setUrl}
            onUserChange={liveDb.setUser}
            onPassChange={liveDb.setPass}
            onSchemasChange={liveDb.setSchemas}
            onClearDiscoveredTables={() => liveDb.setDiscoveredTables([])}
            onSelectedTablesChange={liveDb.setSelectedTables}
            onDiscoverSchemas={liveDb.discoverSchemasAction}
            onDiscoverTables={liveDb.discoverTablesAction}
            onAction={liveDb.runAction}
          />
        )}

        {diffOpen && (
          <ConfigDiffModal
            opened={diffOpen}
            title={
              section === 'yaml' && isYamlDirty
                ? 'Review diff · sdg-project.yaml'
                : `Review diff · ${activeWs ?? 'project'} config`
            }
            beforeText={section === 'yaml' && isYamlDirty ? savedYamlText : JSON.stringify(savedConfig ?? {}, null, 2)}
            afterText={section === 'yaml' && isYamlDirty ? yamlText : JSON.stringify(config ?? {}, null, 2)}
            saving={globalSaving}
            onClose={onCloseDiff}
            onSave={async () => {
              await onGlobalSave();
              onCloseDiff();
            }}
          />
        )}

        {smartModalOpen && (
          <SmartRulesModal
            opened={smartModalOpen}
            loading={smartLoading}
            applying={smartApplying}
            suggestions={smartSuggestions}
            onClose={onCloseSmart}
            onApply={onApplySmart}
          />
        )}

        {cmdOpen && (
          <CommandPaletteModal
            opened={cmdOpen}
            query={cmdQuery}
            activeWs={activeWs}
            tables={schema?.tables ?? []}
            workspaces={workspaces}
            actions={buildWorkspacePaletteActions({
              onNavigate,
              onOpenYamlTab,
              onOpenSettingsTab,
              onOpenAccess,
              onOpenScope,
              onOpenSmart,
              onOpenProfiler,
              onOpenPii,
              onOpenLivePreview,
              onOpenViewSynthesis,
              onOpenNewWs,
              onToggleColorScheme,
            })}
            onQueryChange={onCmdQueryChange}
            onClose={onCloseCmd}
            onSelectTable={(fq) => onNavigate('rules', { table: fq, pushHistory: true })}
            onSelectColumn={(fq, col) => onNavigate('rules', { table: fq, focusColumn: col, pushHistory: true })}
            onSwitchProject={onSwitchProject}
            onCompileRule={(prompt) => void ruleCompile.compile(prompt, activeWs, selectedTable, config)}
          />
        )}

        {ruleCompile.state.opened && (
          <RuleCompileDiffModal
            opened={ruleCompile.state.opened}
            prompt={ruleCompile.state.prompt}
            beforeYaml={yamlText}
            loading={ruleCompile.state.loading}
            error={ruleCompile.state.error}
            result={ruleCompile.state.result}
            canEdit={canEditActive}
            onClose={ruleCompile.close}
            onApplyToDraft={(compiled) => {
              onConfigDraftChange(compiled.candidateConfig);
              onValidationIssuesChange(compiled.issues ?? []);
              ruleCompile.close();
              notifications.show({
                color: 'teal',
                title: 'Rule applied to draft',
                message: `${compiled.summary} — click Save to persist.`,
              });
            }}
          />
        )}

        {driftDiff !== null && (
          <SchemaDriftModal
            workspace={activeWs}
            config={config}
            canEdit={canEditActive}
            driftDiff={driftDiff}
            onApplyHealed={(nextCfg, issues, actions) => {
              onConfigDraftChange(nextCfg);
              onValidationIssuesChange(issues);
              notifications.show({
                color: 'teal',
                title: 'Schema drift healed',
                message:
                  actions.length > 0
                    ? `Updated ${actions.length} draft item(s) — click Save to persist.`
                    : 'No orphaned rules needed changes.',
              });
            }}
            onClose={onCloseDrift}
          />
        )}

        {activeWs && config && schema && profilerModalOpen && (
          <ZeroPiiProfilerModal
            opened={profilerModalOpen}
            workspace={activeWs}
            dataSources={schema.dataSources}
            tables={schema.tables}
            config={config}
            canEdit={canEditActive}
            onApplyDraft={(nextCfg, issues, summary) => {
              onConfigDraftChange(nextCfg);
              onValidationIssuesChange(issues);
              notifications.show({ color: 'teal', title: 'Profile applied to draft', message: summary });
            }}
            onClose={onCloseProfiler}
          />
        )}

        {activeWs && config && schema && piiModalOpen && (
          <AutoPiiModal
            opened={piiModalOpen}
            workspace={activeWs}
            config={config}
            canEdit={canEditActive}
            onApplyDraft={(nextCfg, issues, summary) => {
              onConfigDraftChange(nextCfg);
              onValidationIssuesChange(issues);
              notifications.show({ color: 'teal', title: 'PII rules applied to draft', message: summary });
            }}
            onClose={onClosePii}
          />
        )}

        {activeWs && livePreviewOpen && (
          <LivePreviewDrawer
            opened={livePreviewOpen}
            workspace={activeWs}
            config={config}
            isConfigDirty={isConfigDirty}
            focusTable={section === 'rules' ? selectedTable : null}
            launchContext={livePreviewContext}
            layout={livePreviewLayout}
            onLayoutChange={onLivePreviewLayoutChange}
            onJumpToRule={(violation) => {
              const targetUpper = violation.table.trim().toUpperCase();
              const matched = schema?.tables.find(
                (t) =>
                  formatTableId(t.id).toUpperCase() === targetUpper ||
                  formatSqlTableName(t.id).toUpperCase() === targetUpper ||
                  t.id.name.toUpperCase() === targetUpper
              );
              const tableKey = matched ? formatTableId(matched.id) : violation.table;
              const matchedCol = violation.column
                ? (matched?.columns.find((c) => c.name.toUpperCase() === violation.column?.toUpperCase())?.name ??
                  violation.column)
                : null;
              onCloseLivePreview();
              onNavigate('rules', { table: tableKey, focusColumn: matchedCol, pushHistory: true });
            }}
            onClose={onCloseLivePreview}
          />
        )}

        {activeWs && config && schema && viewSynthesisOpen && (
          <ViewSynthesisModal
            opened={viewSynthesisOpen}
            workspace={activeWs}
            tables={schema.tables}
            dataSources={schema.dataSources}
            config={config}
            canEdit={canEditActive}
            onApplyDraft={(nextCfg, summary) => {
              onConfigDraftChange(nextCfg);
              notifications.show({ color: 'teal', title: 'SQL view rules applied to draft', message: summary });
            }}
            onClose={onCloseViewSynthesis}
          />
        )}

        {accessOpen && (
          <AccessControlModal opened={accessOpen} workspace={activeWs} authMe={authMe} onClose={onCloseAccess} />
        )}
      </Suspense>

      <ConflictResolutionModal
        conflict={conflictState}
        onClose={onCloseConflict}
        onReloadLatest={onReloadLatest}
        onForceSave={onForceSaveConflict}
      />
    </>
  );
}
