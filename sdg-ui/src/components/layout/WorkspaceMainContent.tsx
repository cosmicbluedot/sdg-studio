import { Button, Center, Loader, Stack, Text } from '@mantine/core';
import { Plus } from 'lucide-react';
import { lazy, Suspense } from 'react';
import {
  type AuthMeResponse,
  type DialectType,
  formatTableId,
  type ProjectConfig,
  type SchemaResponse,
  type TableDef,
  type ValidationIssue,
  type ValidationQuickFix,
  type WorkspaceSummary,
} from '../../types';
import type { NavSection } from '../../utils/routing';
import type { BusinessRuleSectionId } from '../BusinessRulesPanel';
import type { SettingsViewTab } from '../ProjectSettingsView';
import type { LivePreviewLaunchContext } from '../preview/LivePreviewDrawer';
import type { RulesAndGatesTab } from '../RulesAndGatesView';
import type { YamlViewTab } from '../YamlCiCdView';

const AdminPortalView = lazy(() => import('../AdminPortalView').then((m) => ({ default: m.AdminPortalView })));
const ColumnRulesEditor = lazy(() => import('../ColumnRulesEditor').then((m) => ({ default: m.ColumnRulesEditor })));
const CopyMaskView = lazy(() => import('../CopyMaskView').then((m) => ({ default: m.CopyMaskView })));
const DataSourcesView = lazy(() => import('../DataSourcesView').then((m) => ({ default: m.DataSourcesView })));
const DataVendingTab = lazy(() => import('../DataVendingTab').then((m) => ({ default: m.DataVendingTab })));
const ErDiagram = lazy(() => import('../ErDiagram').then((m) => ({ default: m.ErDiagram })));
const ProjectSettingsView = lazy(() =>
  import('../ProjectSettingsView').then((m) => ({ default: m.ProjectSettingsView }))
);
const RulesAndGatesView = lazy(() => import('../RulesAndGatesView').then((m) => ({ default: m.RulesAndGatesView })));
const RunPanel = lazy(() => import('../RunPanel').then((m) => ({ default: m.RunPanel })));
const YamlCiCdView = lazy(() => import('../YamlCiCdView').then((m) => ({ default: m.YamlCiCdView })));

interface WorkspaceMainContentProps {
  section: NavSection;
  rulesTab: RulesAndGatesTab;
  activeWs: string | null;
  workspaces: WorkspaceSummary[];
  workspacesLoading?: boolean;
  schema: SchemaResponse | null;
  config: ProjectConfig | null;
  savedConfig: ProjectConfig | null;
  activeTableDef: TableDef | null;
  selectedTable: string | null;
  focusRuleSection: BusinessRuleSectionId | null;
  focusColumn: string | null;
  yamlText: string;
  isConfigDirty: boolean;
  isYamlDirty: boolean;
  projectVersion: number | null;
  storageMode: string;
  storageEngine: string;
  yamlInitialTab: YamlViewTab;
  settingsInitialTab: SettingsViewTab;
  copyMaskInitialTab?: 'scope' | 'policy';
  liveValidationIssues: ValidationIssue[];
  authMe: AuthMeResponse | null;
  activeUserRole: string;
  canEditActive: boolean;
  canRunActive: boolean;
  canManageActive: boolean;
  canCreateProjects: boolean;
  canDeleteActive: boolean;
  onSetSection: (sec: NavSection) => void;
  onRulesTabChange: (tab: RulesAndGatesTab) => void;
  onNavigateTo: (
    nextSection: NavSection,
    opts?: {
      table?: string | null;
      focusSection?: BusinessRuleSectionId | null;
      focusColumn?: string | null;
      rulesTab?: RulesAndGatesTab;
      pushHistory?: boolean;
    }
  ) => void;
  onSwitchProject: (name: string) => Promise<void>;
  onLoadWorkspaces: (selectName?: string) => Promise<void>;
  onRefreshActiveProject: () => Promise<void>;
  onOpenUploadDdl: (dsId?: string) => void;
  onOpenLiveDb: (dsId?: string, dialect?: DialectType) => void;
  onOpenSmartRules: () => void;
  onOpenProfiler: () => void;
  onOpenPii: () => void;
  onOpenViewSynthesis: () => void;
  onRunPreviewContextChange?: (ctx: LivePreviewLaunchContext | null) => void;
  onOpenScopeModal: () => void;
  onUpdateProjectScope?: (nextTables: string[]) => Promise<void>;
  onOpenNewProject: () => void;
  onRequestDeleteProject: () => void;
  onConfigDraftChange: (next: ProjectConfig) => void;
  onSaveConfig: (updated: ProjectConfig) => Promise<void>;
  onRevertConfig: () => void;
  onYamlChange: (val: string) => void;
  onRevertYaml: () => void;
  onSaveYaml: () => Promise<void>;
  onApplyValidationFix: (fix: ValidationQuickFix) => Promise<void>;
  onRunsChanged: () => void;
  onImportZip: (file: File | null) => Promise<void>;
}

export function WorkspaceMainContent({
  section,
  rulesTab,
  activeWs,
  workspaces,
  workspacesLoading = false,
  schema,
  config,
  savedConfig,
  activeTableDef,
  selectedTable,
  focusRuleSection,
  focusColumn,
  yamlText,
  isConfigDirty,
  isYamlDirty,
  projectVersion,
  storageMode,
  storageEngine,
  yamlInitialTab,
  settingsInitialTab,
  copyMaskInitialTab = 'scope',
  liveValidationIssues,
  authMe,
  activeUserRole,
  canEditActive,
  canRunActive,
  canManageActive,
  canCreateProjects,
  canDeleteActive,
  onSetSection,
  onRulesTabChange,
  onNavigateTo,
  onSwitchProject,
  onLoadWorkspaces,
  onRefreshActiveProject,
  onOpenUploadDdl,
  onOpenLiveDb,
  onOpenSmartRules,
  onOpenProfiler,
  onOpenPii,
  onOpenViewSynthesis,
  onRunPreviewContextChange,
  onOpenScopeModal,
  onUpdateProjectScope,
  onOpenNewProject,
  onRequestDeleteProject,
  onConfigDraftChange,
  onSaveConfig,
  onRevertConfig,
  onYamlChange,
  onRevertYaml,
  onSaveYaml,
  onApplyValidationFix,
  onRunsChanged,
  onImportZip,
}: WorkspaceMainContentProps) {
  return (
    <Suspense
      fallback={
        <Center mih={280}>
          <Loader size="sm" color="indigo" />
        </Center>
      }
    >
      {section === 'admin' ? (
        <AdminPortalView
          currentUserId={authMe?.user?.userId ?? null}
          onBackToWorkspace={() => onSetSection('sources')}
          onOpenProject={async (projName) => {
            await onSwitchProject(projName);
            onSetSection('sources');
          }}
          onWorkspacesChanged={async (selectName) => {
            await onLoadWorkspaces(selectName);
          }}
        />
      ) : activeWs && schema && config ? (
        <>
          {section === 'sources' && (
            <DataSourcesView
              workspace={activeWs}
              schema={schema}
              config={config}
              isDirty={isConfigDirty}
              canEdit={canEditActive}
              onRefresh={onRefreshActiveProject}
              onOpenUploadDdl={onOpenUploadDdl}
              onOpenLiveDb={onOpenLiveDb}
              onOpenSmartRules={onOpenSmartRules}
              onOpenZeroPiiProfiler={onOpenProfiler}
              onOpenAutoPii={onOpenPii}
              onOpenViewSynthesis={onOpenViewSynthesis}
              onOpenScopeModal={onOpenScopeModal}
              onUpdateProjectScope={onUpdateProjectScope}
              onConfigChange={onConfigDraftChange}
              onSaveConfig={onSaveConfig}
              onSelectTable={(fq, focusSec) =>
                onNavigateTo('rules', { table: fq, focusSection: focusSec ?? null, pushHistory: true })
              }
            />
          )}

          {section === 'diagram' && (
            <ErDiagram
              workspace={activeWs}
              schema={schema}
              config={config}
              selectedTable={selectedTable}
              isDirty={isConfigDirty}
              canEdit={canEditActive}
              onConfigChange={onConfigDraftChange}
              onSaveConfig={onSaveConfig}
              onUpdateProjectScope={onUpdateProjectScope}
              onSelectTable={(fq, focusSec, focusCol) =>
                onNavigateTo('rules', {
                  table: fq,
                  focusSection: focusSec ?? null,
                  focusColumn: focusCol ?? null,
                  pushHistory: true,
                })
              }
              onMappingCreated={onRefreshActiveProject}
              onOpenScopeModal={onOpenScopeModal}
              onOpenUploadDdl={onOpenUploadDdl}
              onOpenLiveDb={onOpenLiveDb}
            />
          )}

          {(section === 'business-rules' || section === 'templates') && (
            <RulesAndGatesView
              workspace={activeWs}
              schema={schema}
              config={config}
              isDirty={isConfigDirty}
              canEdit={canEditActive}
              hideInlineSaveActions
              activeTab={section === 'templates' ? 'templates' : rulesTab}
              onTabChange={onRulesTabChange}
              onConfigChange={onConfigDraftChange}
              onSaveConfig={onSaveConfig}
              onRevertConfig={onRevertConfig}
              onJumpToTable={(fq, focusSec) =>
                onNavigateTo('rules', { table: fq, focusSection: focusSec ?? null, pushHistory: true })
              }
              onRefreshProject={onRefreshActiveProject}
            />
          )}

          {section === 'rules' &&
            (activeTableDef ? (
              <ColumnRulesEditor
                key={`${activeWs}::${selectedTable}`}
                workspace={activeWs}
                table={activeTableDef}
                allTables={schema.tables}
                config={config}
                isDirty={isConfigDirty}
                canEdit={canEditActive}
                hideInlineSaveActions
                focusRuleSection={focusRuleSection}
                focusColumn={focusColumn}
                validationIssues={liveValidationIssues}
                onApplyFix={onApplyValidationFix}
                onConfigChange={onConfigDraftChange}
                onSaveConfig={onSaveConfig}
                onRevertConfig={onRevertConfig}
                onJumpToTable={(fq, focusSec) =>
                  onNavigateTo('rules', { table: fq, focusSection: focusSec ?? null, pushHistory: true })
                }
              />
            ) : (
              <Text c="dimmed">Select a table from Schema or upload a DDL to configure column rules.</Text>
            ))}

          {section === 'vending' && (
            <DataVendingTab workspace={activeWs} tables={schema.tables} canEdit={canEditActive} canRun={canRunActive} />
          )}

          {section === 'yaml' && (
            <YamlCiCdView
              workspace={activeWs}
              seed={config.seed}
              yamlText={yamlText}
              isYamlDirty={isYamlDirty}
              canEdit={canEditActive}
              hideInlineSaveActions
              currentVersion={projectVersion}
              storageMode={storageMode}
              storageEngine={storageEngine}
              initialTab={yamlInitialTab}
              onYamlChange={onYamlChange}
              onRevertYaml={onRevertYaml}
              onSaveYaml={onSaveYaml}
              onRestored={async () => {
                await onRefreshActiveProject();
              }}
            />
          )}

          {section === 'runs' && (
            <RunPanel
              key={activeWs}
              workspace={activeWs}
              defaultSeed={config.seed}
              dataSources={schema.dataSources}
              tables={schema.tables}
              projectTables={config.projectTables}
              draftConfig={config}
              onUpdateDraftConfig={onConfigDraftChange}
              canRun={canRunActive}
              canEdit={canEditActive}
              currentUserId={authMe?.user?.userId ?? null}
              currentUserEmail={authMe?.user?.email ?? null}
              hasUnsavedChanges={isConfigDirty}
              onSaveDraft={() => onSaveConfig(config)}
              validationIssues={liveValidationIssues}
              onApplyFix={onApplyValidationFix}
              onPreviewContextChange={onRunPreviewContextChange}
              onOpenColumnInspector={(tbl, col) => {
                const match = schema.tables.find((t) => {
                  const fq = formatTableId(t.id);
                  const sql = t.id.schema ? `${t.id.schema}.${t.id.name}` : t.id.name;
                  return (
                    fq.toLowerCase() === tbl.toLowerCase() ||
                    sql.toLowerCase() === tbl.toLowerCase() ||
                    t.id.name.toLowerCase() === tbl.toLowerCase()
                  );
                });
                onNavigateTo('rules', {
                  table: match ? formatTableId(match.id) : tbl,
                  focusColumn: col,
                  pushHistory: true,
                });
              }}
            />
          )}

          {section === 'copy-mask' && (
            <CopyMaskView
              key={`mask-${activeWs}`}
              workspace={activeWs}
              dataSources={schema.dataSources}
              tables={schema.tables}
              config={config}
              savedMaskingTables={savedConfig?.masking?.tables ?? {}}
              initialTab={copyMaskInitialTab}
              isDirty={isConfigDirty}
              canEditPolicy={canEditActive}
              hideInlineSaveActions
              canRun={canRunActive}
              currentUserId={authMe?.user?.userId ?? null}
              currentUserEmail={authMe?.user?.email ?? null}
              onConfigChange={onConfigDraftChange}
              onSaveConfig={onSaveConfig}
              onRevertConfig={onRevertConfig}
              onRunCreated={onRunsChanged}
            />
          )}

          {section === 'settings' && (
            <ProjectSettingsView
              workspace={activeWs}
              config={config}
              isDirty={isConfigDirty}
              canEdit={canEditActive}
              hideInlineSaveActions
              myRole={activeUserRole}
              canManage={canManageActive}
              canCreateProject={canCreateProjects}
              allowProjectDelete={canDeleteActive}
              initialTab={settingsInitialTab}
              onConfigChange={onConfigDraftChange}
              onSaveConfig={onSaveConfig}
              onRevertConfig={onRevertConfig}
              onRenamed={async (newName) => {
                await onLoadWorkspaces(newName);
              }}
              onCloned={async (clonedName) => {
                await onLoadWorkspaces(clonedName);
                onNavigateTo('sources');
              }}
              onImportZip={onImportZip}
              onRequestDelete={onRequestDeleteProject}
            />
          )}
        </>
      ) : (
        <Stack align="center" justify="center" mih={340} gap="sm" ta="center">
          {workspacesLoading || workspaces.length > 0 ? (
            <>
              <Loader size="sm" color="indigo" />
              <Text fw={600} size="sm" c="dimmed">
                {workspacesLoading ? 'Loading workspace…' : 'Loading project…'}
              </Text>
            </>
          ) : (
            <>
              <Text fw={600} size="sm">
                No projects assigned to your account yet
              </Text>
              <Text size="xs" c="dimmed" maw={460}>
                {authMe?.user
                  ? `Signed in as ${authMe.user.email}. Ask your Project Admin or Platform Admin to grant your user or OIDC group access to a project${canCreateProjects ? ', or create a new project below' : ''}.`
                  : 'Create your first project to get started.'}
              </Text>
              {canCreateProjects && (
                <Button leftSection={<Plus size={15} />} onClick={onOpenNewProject}>
                  Create Your First Project
                </Button>
              )}
            </>
          )}
        </Stack>
      )}
    </Suspense>
  );
}
