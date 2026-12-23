import { Suspense, lazy } from 'react';
import { Badge, Button, Center, Group, Loader, Paper, Stack, Text } from '@mantine/core';
import { Play, Plus, Sparkles } from 'lucide-react';
import type {
  AuthMeResponse,
  DialectType,
  ProjectConfig,
  SchemaResponse,
  TableDef,
  ValidationIssue,
  ValidationQuickFix,
  WorkspaceSummary,
} from '../../types';
import type { NavSection } from '../../utils/routing';
import type { BusinessRuleSectionId } from '../BusinessRulesPanel';
import type { SettingsViewTab } from '../ProjectSettingsView';
import type { YamlViewTab } from '../YamlCiCdView';
import type { LivePreviewLaunchContext } from '../preview/LivePreviewDrawer';

const AdminPortalView = lazy(() => import('../AdminPortalView').then((m) => ({ default: m.AdminPortalView })));
const BusinessRulesOverview = lazy(() =>
  import('../BusinessRulesOverview').then((m) => ({ default: m.BusinessRulesOverview }))
);
const ColumnRulesEditor = lazy(() => import('../ColumnRulesEditor').then((m) => ({ default: m.ColumnRulesEditor })));
const CopyMaskView = lazy(() => import('../CopyMaskView').then((m) => ({ default: m.CopyMaskView })));
const DataSourcesView = lazy(() => import('../DataSourcesView').then((m) => ({ default: m.DataSourcesView })));
const ErDiagram = lazy(() => import('../ErDiagram').then((m) => ({ default: m.ErDiagram })));
const ProjectSettingsView = lazy(() =>
  import('../ProjectSettingsView').then((m) => ({ default: m.ProjectSettingsView }))
);
const RunPanel = lazy(() => import('../RunPanel').then((m) => ({ default: m.RunPanel })));
const TemplatesView = lazy(() => import('../TemplatesView').then((m) => ({ default: m.TemplatesView })));
const YamlCiCdView = lazy(() => import('../YamlCiCdView').then((m) => ({ default: m.YamlCiCdView })));

interface WorkspaceMainContentProps {
  section: NavSection;
  activeWs: string | null;
  workspaces: WorkspaceSummary[];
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
  liveValidationIssues: ValidationIssue[];
  authMe: AuthMeResponse | null;
  activeUserRole: string;
  canEditActive: boolean;
  canRunActive: boolean;
  canManageActive: boolean;
  canCreateProjects: boolean;
  canDeleteActive: boolean;
  onSetSection: (sec: NavSection) => void;
  onNavigateTo: (
    nextSection: NavSection,
    opts?: {
      table?: string | null;
      focusSection?: BusinessRuleSectionId | null;
      focusColumn?: string | null;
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
  activeWs,
  workspaces,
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
  liveValidationIssues,
  authMe,
  activeUserRole,
  canEditActive,
  canRunActive,
  canManageActive,
  canCreateProjects,
  canDeleteActive,
  onSetSection,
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
            <Stack gap="md">
              {(schema.tables.length === 0 || Object.keys(config.tables ?? {}).length === 0) && (
                <Paper withBorder p="md" radius="md" style={{ borderLeft: '4px solid var(--mantine-color-indigo-6)' }}>
                  <Group justify="space-between" wrap="wrap" gap="sm">
                    <div>
                      <Text fw={700} size="sm">
                        Quick Start Workflow for {activeWs}
                      </Text>
                      <Text size="xs" c="dimmed">
                        1. Upload DDLs or Connect Live DB below → 2. Click Auto-Configure Rules → 3. Generate SQL or
                        load directly into your DBs.
                      </Text>
                    </div>
                    <Group gap="xs">
                      <Badge size="sm" color={schema.tables.length > 0 ? 'teal' : 'indigo'} variant="light">
                        {schema.tables.length > 0 ? `✓ ${schema.tables.length} tables loaded` : '1. Load schema'}
                      </Badge>
                      {schema.tables.length > 0 && (
                        <Button
                          size="xs"
                          variant="default"
                          leftSection={<Sparkles size={13} />}
                          onClick={onOpenSmartRules}
                        >
                          2. Auto-Configure Rules
                        </Button>
                      )}
                      {schema.tables.length > 0 && (
                        <Button
                          size="xs"
                          variant="filled"
                          color="indigo"
                          leftSection={<Play size={13} />}
                          onClick={() => onSetSection('runs')}
                        >
                          3. Generate Data
                        </Button>
                      )}
                    </Group>
                  </Group>
                </Paper>
              )}

              <DataSourcesView
                workspace={activeWs}
                schema={schema}
                config={config}
                canEdit={canEditActive}
                onRefresh={onRefreshActiveProject}
                onOpenUploadDdl={onOpenUploadDdl}
                onOpenLiveDb={onOpenLiveDb}
                onOpenZeroPiiProfiler={onOpenProfiler}
                onOpenAutoPii={onOpenPii}
                onOpenViewSynthesis={onOpenViewSynthesis}
                onOpenScopeModal={onOpenScopeModal}
                onUpdateProjectScope={onUpdateProjectScope}
                onSelectTable={(fq, focusSec) =>
                  onNavigateTo('rules', { table: fq, focusSection: focusSec ?? null, pushHistory: true })
                }
              />
            </Stack>
          )}

          {section === 'diagram' && (
            <ErDiagram
              workspace={activeWs}
              schema={schema}
              config={config}
              selectedTable={selectedTable}
              canEdit={canEditActive}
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
            />
          )}

          {section === 'business-rules' && (
            <BusinessRulesOverview
              workspace={activeWs}
              schema={schema}
              config={config}
              isDirty={isConfigDirty}
              canEdit={canEditActive}
              onConfigChange={onConfigDraftChange}
              onSaveConfig={onSaveConfig}
              onRevertConfig={onRevertConfig}
              onJumpToTable={(fq, focusSec) =>
                onNavigateTo('rules', { table: fq, focusSection: focusSec ?? null, pushHistory: true })
              }
            />
          )}

          {section === 'templates' && (
            <TemplatesView
              schema={schema}
              config={config}
              isDirty={isConfigDirty}
              canEdit={canEditActive}
              onConfigChange={onConfigDraftChange}
              onSaveConfig={onSaveConfig}
              onRevertConfig={onRevertConfig}
              onOpenBusinessRules={() => onNavigateTo('business-rules', { pushHistory: true })}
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
              <Text c="dimmed">Select a table from the left sidebar or upload a DDL under Data Sources.</Text>
            ))}

          {section === 'yaml' && (
            <YamlCiCdView
              workspace={activeWs}
              seed={config.seed}
              tables={schema.tables}
              yamlText={yamlText}
              isYamlDirty={isYamlDirty}
              canEdit={canEditActive}
              canRun={canRunActive}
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
              canRun={canRunActive}
              canEdit={canEditActive}
              hasUnsavedChanges={isConfigDirty}
              onSaveDraft={() => onSaveConfig(config)}
              validationIssues={liveValidationIssues}
              onApplyFix={onApplyValidationFix}
              onPreviewContextChange={onRunPreviewContextChange}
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
              isDirty={isConfigDirty}
              canEditPolicy={canEditActive}
              canRun={canRunActive}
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
          <Text fw={600} size="sm">
            {workspaces.length === 0 ? 'No projects assigned to your account yet' : 'Loading project...'}
          </Text>
          {workspaces.length === 0 && (
            <Text size="xs" c="dimmed" maw={460}>
              {authMe?.user
                ? `Signed in as ${authMe.user.email}. Ask your Project Admin or Platform Admin to grant your user or OIDC group access to a project${canCreateProjects ? ', or create a new project below' : ''}.`
                : 'Create your first project to get started.'}
            </Text>
          )}
          {workspaces.length === 0 && canCreateProjects && (
            <Button leftSection={<Plus size={15} />} onClick={onOpenNewProject}>
              Create Your First Project
            </Button>
          )}
        </Stack>
      )}
    </Suspense>
  );
}
