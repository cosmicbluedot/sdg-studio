import { Alert, AppShell, Text, useMantineColorScheme } from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { ShieldCheck } from 'lucide-react';
import { useCallback, useState } from 'react';
import { AuthzProvider } from './auth/AuthzContext';
import { ErrorBoundary } from './components/ErrorBoundary';
import { AppHeader } from './components/layout/AppHeader';
import { AppSidebar } from './components/layout/AppSidebar';
import { OidcSignInGate } from './components/layout/OidcSignInGate';
import { UnsavedChangesBar } from './components/layout/UnsavedChangesBar';
import { WorkspaceBreadcrumbBar } from './components/layout/WorkspaceBreadcrumbBar';
import { WorkspaceDialogs } from './components/layout/WorkspaceDialogs';
import { WorkspaceMainContent } from './components/layout/WorkspaceMainContent';
import type { LivePreviewLaunchContext } from './components/preview/LivePreviewDrawer';
import { ValidationIssuesBanner } from './components/ValidationIssuesBanner';
import { useLiveDbModal } from './hooks/useLiveDbModal';
import { useProjectDraft } from './hooks/useProjectDraft';
import { useSidebarResize } from './hooks/useSidebarResize';
import { useWorkspaceModals } from './hooks/useWorkspaceModals';
import { useWorkspaceNavigation } from './hooks/useWorkspaceNavigation';
import { useWorkspaceSession } from './hooks/useWorkspaceSession';
import { formatTableId, type SchemaDiff } from './types';

export function App() {
  const { colorScheme, toggleColorScheme } = useMantineColorScheme();
  const { sidebarWidth, resizingSidebar, handleStartSidebarResize } = useSidebarResize(220, 200, 420);
  const [mobileNavOpened, setMobileNavOpened] = useState(false);

  // Lightweight modal / overlay toggles
  const [diffOpen, setDiffOpen] = useState(false);
  const [profilerModalOpen, setProfilerModalOpen] = useState(false);
  const [piiModalOpen, setPiiModalOpen] = useState(false);
  const [livePreviewOpen, setLivePreviewOpen] = useState(false);
  const [livePreviewLayout, setLivePreviewLayout] = useState<'tabs' | 'flow'>('tabs');
  const [runPreviewContext, setRunPreviewContext] = useState<LivePreviewLaunchContext | null>(null);
  const [viewSynthesisOpen, setViewSynthesisOpen] = useState(false);
  const [accessOpen, setAccessOpen] = useState(false);
  const [driftDiff, setDriftDiff] = useState<SchemaDiff | null>(null);
  const [copyMaskInitialTab, setCopyMaskInitialTab] = useState<'scope' | 'policy'>('scope');
  const [cmdOpen, setCmdOpen] = useState(false);
  const [cmdQuery, setCmdQuery] = useState('');

  const handleOpenLivePreview = useCallback(() => {
    setLivePreviewOpen(true);
  }, []);

  const handleBeforeProjectSwitch = useCallback(() => {
    setDiffOpen(false);
    setLivePreviewOpen(false);
    setRunPreviewContext(null);
    setViewSynthesisOpen(false);
    setDriftDiff(null);
  }, []);

  const session = useWorkspaceSession({ onBeforeProjectSwitch: handleBeforeProjectSwitch });

  const draft = useProjectDraft({
    activeWs: session.activeWs,
    schema: session.schema,
    serverConfig: session.serverConfig,
    serverVersion: session.serverVersion,
    serverYaml: session.serverYaml,
    serverSyncNonce: session.serverSyncNonce,
    canEditActive: session.canEditActive,
    onRefreshActiveProject: session.refreshActiveProject,
  });

  const handleToggleCommandPalette = useCallback(() => {
    setCmdQuery('');
    setCmdOpen((prev) => !prev);
  }, []);

  const nav = useWorkspaceNavigation({
    activeWs: session.activeWs,
    workspaces: session.workspaces,
    schema: session.schema,
    preferredTableRef: session.preferredTableRef,
    authLoaded: session.authLoaded,
    authMe: session.authMe,
    appBrandName: session.appBrandName,
    hasUnsaved: draft.hasUnsaved,
    undoCount: draft.undoStack.length,
    onSwitchProject: session.switchProject,
    onGlobalSave: draft.handleGlobalSave,
    onUndoDraft: draft.handleUndoDraft,
    onToggleCommandPalette: handleToggleCommandPalette,
  });

  const liveDb = useLiveDbModal({
    activeWs: session.activeWs,
    schema: session.schema,
    config: draft.config,
    onDriftDetected: setDriftDiff,
    onRefreshProject: session.refreshActiveProject,
  });

  const modals = useWorkspaceModals({
    activeWs: session.activeWs,
    config: draft.config,
    onDriftDetected: setDriftDiff,
    onRefreshProject: session.refreshActiveProject,
    onLoadWorkspaces: session.loadWorkspaces,
    onSwitchProject: session.switchProject,
    onClearActiveProject: session.clearActiveProject,
    onSaveConfig: draft.handleSaveConfig,
    onSetSection: nav.setSection,
  });

  if (session.isOidcSignInRequired && session.authMe) {
    return <OidcSignInGate appBrandName={session.appBrandName} authMe={session.authMe} />;
  }

  const activeTableDef = session.schema?.tables.find((t) => formatTableId(t.id) === nav.selectedTable) ?? null;
  const activeLivePreviewContext = nav.section === 'runs' ? runPreviewContext : null;
  const livePreviewTooltip = activeLivePreviewContext?.scopeLabel
    ? `Preview live rows for ${activeLivePreviewContext.scopeLabel}${activeLivePreviewContext.seed != null ? ` (seed ${activeLivePreviewContext.seed})` : ''}`
    : nav.section === 'rules' && activeTableDef
      ? `Preview live rows for ${activeTableDef.id.name} and its FK parents`
      : 'Synthesize an instant 25-row in-memory preview of your current draft';

  return (
    <AuthzProvider
      projectPermissions={session.activeSummary?.myPermissions}
      globalPermissions={session.authMe?.user?.globalPermissions}
      role={session.activeUserRole}
      openMode={session.openAuthMode}
    >
      <AppShell
        header={{ height: 56 }}
        navbar={{ width: sidebarWidth, breakpoint: 'md', collapsed: { mobile: !mobileNavOpened } }}
        padding="lg"
      >
        <AppHeader
          appBrandName={session.appBrandName}
          colorScheme={colorScheme}
          onToggleColorScheme={() => toggleColorScheme()}
          mobileNavOpened={mobileNavOpened}
          onToggleMobileNav={() => setMobileNavOpened((o) => !o)}
          workspaces={session.workspaces}
          activeWs={session.activeWs}
          activeSummary={session.activeSummary}
          projectSelectData={session.projectSelectData}
          isMultiDs={session.isMultiDs}
          dataSourceCount={session.dataSources.length}
          projectVersion={draft.projectVersion}
          storageEngine={session.storageEngine}
          tableCount={session.schema?.tables.length ?? 0}
          section={nav.section}
          authMe={session.authMe}
          openAuthMode={session.openAuthMode}
          activeUserRole={session.activeUserRole}
          canCreateProjects={session.canCreateProjects}
          onGoHome={() => nav.navigateTo('sources')}
          onSwitchProject={(name) => void session.switchProject(name)}
          onOpenVersionHistory={() => {
            nav.setYamlInitialTab('history');
            nav.navigateTo('yaml', { pushHistory: true });
          }}
          onOpenCommandPalette={() => {
            setCmdQuery('');
            setCmdOpen(true);
          }}
          onOpenLivePreview={handleOpenLivePreview}
          livePreviewTooltip={livePreviewTooltip}
          onOpenNewProject={() => modals.setNewWsOpen(true)}
          onSwitchDevPersona={(email) =>
            void session.handleSwitchDevPersona(email, () => {
              if (nav.section === 'admin') nav.setSection('sources');
            })
          }
          onOpenAdminPortal={() => nav.setSection('admin')}
          onOpenAccessControl={() => setAccessOpen(true)}
          onLogout={() => void session.handleLogout()}
        />

        <AppSidebar
          section={nav.section}
          tables={session.schema?.tables ?? []}
          config={draft.config}
          resizingSidebar={resizingSidebar}
          onStartSidebarResize={handleStartSidebarResize}
          onNavigate={(sec) => {
            if (sec === 'copy-mask') setCopyMaskInitialTab('scope');
            nav.navigateTo(sec);
          }}
          onOpenCopyMaskPolicy={() => {
            setCopyMaskInitialTab('policy');
            nav.navigateTo('copy-mask');
          }}
          onOpenYaml={() => {
            nav.setYamlInitialTab('yaml');
            nav.navigateTo('yaml');
          }}
          onOpenSettings={() => {
            nav.setSettingsInitialTab('general');
            nav.navigateTo('settings');
          }}
          onCloseMobileNav={() => setMobileNavOpened(false)}
        />

        <AppShell.Main pb={draft.hasUnsaved && session.activeWs && nav.section !== 'admin' ? 84 : undefined}>
          <ErrorBoundary
            scopeLabel={nav.section}
            resetKey={`${session.activeWs ?? ''}::${nav.section}::${nav.selectedTable ?? ''}`}
          >
            {session.activeWs && nav.section === 'rules' && (
              <WorkspaceBreadcrumbBar
                activeWs={session.activeWs}
                section={nav.section}
                selectedTable={nav.selectedTable}
                tables={session.schema?.tables ?? []}
                backLabel={nav.navHistory.length > 0 ? nav.navHistory[nav.navHistory.length - 1].label : 'Schema'}
                currentLabel={nav.describeView(nav.section, nav.selectedTable)}
                onGoBack={() => {
                  if (nav.navHistory.length > 0) nav.handleGoBack();
                  else nav.navigateTo('sources');
                }}
                onGoSources={() => nav.navigateTo('sources')}
                onSwitchTable={(tbl) => nav.navigateTo('rules', { table: tbl, focusSection: null, pushHistory: false })}
                onOpenBusinessRules={() => nav.navigateTo('business-rules')}
              />
            )}

            {draft.liveValidationIssues.length > 0 && (
              <div style={{ marginBottom: 12 }}>
                <ValidationIssuesBanner
                  canEdit={session.canEditActive}
                  issues={draft.liveValidationIssues}
                  onApplyFix={draft.handleApplyValidationFix}
                  onJumpToIssue={(table, column) => {
                    const matched = session.schema?.tables.find(
                      (t) =>
                        formatTableId(t.id).toUpperCase() === table.toUpperCase() ||
                        t.id.name.toUpperCase() === table.toUpperCase()
                    );
                    if (matched) {
                      nav.navigateTo('rules', {
                        table: formatTableId(matched.id),
                        focusColumn: column ?? null,
                        pushHistory: true,
                      });
                    }
                  }}
                  onReloadDdls={draft.handleReloadFromDdls}
                />
              </div>
            )}

            {session.activeWs && session.authMe && session.authMe.authMode !== 'none' && !session.canEditActive && (
              <Alert
                color={session.canRunActive ? 'teal' : 'gray'}
                variant="light"
                py={8}
                mb="md"
                icon={<ShieldCheck size={16} />}
              >
                <Text size="xs">
                  {session.canRunActive ? (
                    <>
                      Signed in with <strong>RUNNER</strong> access on <strong>{session.activeWs}</strong> — you can run{' '}
                      <strong>Generate</strong> and <strong>Copy &amp; Mask</strong> jobs and rollbacks. Schema/rule
                      edits and weakening saved PII masking policies are locked for Editors &amp; Admins.
                    </>
                  ) : (
                    <>
                      Signed in with read-only <strong>VIEWER</strong> access on <strong>{session.activeWs}</strong> —
                      you can inspect schemas, rules, YAML, and run history, while editing and execution are disabled.
                    </>
                  )}
                </Text>
              </Alert>
            )}

            <WorkspaceMainContent
              section={nav.section}
              rulesTab={nav.rulesTab}
              activeWs={session.activeWs}
              workspaces={session.workspaces}
              workspacesLoading={session.workspacesLoading}
              schema={session.schema}
              config={draft.config}
              savedConfig={draft.savedConfig}
              activeTableDef={activeTableDef}
              selectedTable={nav.selectedTable}
              focusRuleSection={nav.focusRuleSection}
              focusColumn={nav.focusColumn}
              yamlText={draft.yamlText}
              isConfigDirty={draft.isConfigDirty}
              isYamlDirty={draft.isYamlDirty}
              projectVersion={draft.projectVersion}
              storageMode={session.storageMode}
              storageEngine={session.storageEngine}
              yamlInitialTab={nav.yamlInitialTab}
              settingsInitialTab={nav.settingsInitialTab}
              copyMaskInitialTab={copyMaskInitialTab}
              liveValidationIssues={draft.liveValidationIssues}
              authMe={session.authMe}
              activeUserRole={session.activeUserRole}
              canEditActive={session.canEditActive}
              canRunActive={session.canRunActive}
              canManageActive={session.canManageActive}
              canCreateProjects={session.canCreateProjects}
              canDeleteActive={session.canDeleteActive}
              onSetSection={nav.setSection}
              onRulesTabChange={nav.setRulesTab}
              onNavigateTo={nav.navigateTo}
              onSwitchProject={session.switchProject}
              onLoadWorkspaces={session.loadWorkspaces}
              onRefreshActiveProject={session.refreshActiveProject}
              onOpenUploadDdl={modals.openUploadDdl}
              onOpenLiveDb={liveDb.open}
              onOpenSmartRules={modals.handleOpenSmartRules}
              onOpenProfiler={() => setProfilerModalOpen(true)}
              onOpenPii={() => setPiiModalOpen(true)}
              onOpenViewSynthesis={() => setViewSynthesisOpen(true)}
              onRunPreviewContextChange={setRunPreviewContext}
              onOpenScopeModal={modals.openProjectScopeModal}
              onUpdateProjectScope={modals.handleUpdateProjectScope}
              onOpenNewProject={() => modals.setNewWsOpen(true)}
              onRequestDeleteProject={() => modals.setDeleteWsOpen(true)}
              onConfigDraftChange={draft.handleConfigDraftChange}
              onSaveConfig={draft.handleSaveConfig}
              onRevertConfig={draft.handleRevertConfig}
              onYamlChange={draft.setYamlText}
              onRevertYaml={draft.handleRevertYaml}
              onSaveYaml={draft.handleSaveYaml}
              onApplyValidationFix={draft.handleApplyValidationFix}
              onRunsChanged={() => session.invalidateProjectRuns()}
              onImportZip={modals.handleImportZip}
            />
          </ErrorBoundary>

          {draft.hasUnsaved && session.activeWs && nav.section !== 'admin' && (
            <UnsavedChangesBar
              activeWs={session.activeWs}
              isYamlContext={nav.section === 'yaml' && draft.isYamlDirty}
              undoCount={draft.undoStack.length}
              saving={draft.globalSaving}
              onUndo={draft.handleUndoDraft}
              onReviewDiff={() => setDiffOpen(true)}
              onDiscard={() => {
                if (nav.section === 'yaml' && draft.isYamlDirty) draft.handleRevertYaml();
                else draft.handleRevertConfig();
              }}
              onSave={() => void draft.handleGlobalSave(nav.section)}
            />
          )}
        </AppShell.Main>

        <WorkspaceDialogs
          activeWs={session.activeWs}
          section={nav.section}
          schema={session.schema}
          config={draft.config}
          savedConfig={draft.savedConfig}
          yamlText={draft.yamlText}
          savedYamlText={draft.savedYamlText}
          isConfigDirty={draft.isConfigDirty}
          isYamlDirty={draft.isYamlDirty}
          selectedTable={nav.selectedTable}
          globalSaving={draft.globalSaving}
          canEditActive={session.canEditActive}
          workspaces={session.workspaces}
          authMe={session.authMe}
          scopeModalOpen={modals.scopeModalOpen}
          scopeDraft={modals.scopeDraft}
          savingScope={modals.savingScope}
          onCloseScope={() => modals.setScopeModalOpen(false)}
          onScopeDraftChange={modals.setScopeDraft}
          onSaveScope={modals.handleSaveProjectScope}
          deleteWsOpen={modals.deleteWsOpen}
          deletingWs={modals.deletingWs}
          onCloseDeleteWs={() => modals.setDeleteWsOpen(false)}
          onConfirmDeleteWs={modals.handleDeleteWorkspace}
          newWsOpen={modals.newWsOpen}
          newWsName={modals.newWsName}
          newWsDialect={modals.newWsDialect}
          onCloseNewWs={() => modals.setNewWsOpen(false)}
          onNewWsNameChange={modals.setNewWsName}
          onNewWsDialectChange={modals.setNewWsDialect}
          onCreateWs={modals.handleCreateWorkspace}
          ddlOpen={modals.ddlOpen}
          ddlTargetDs={modals.ddlTargetDs}
          ddlPasteName={modals.ddlPasteName}
          ddlPasteSql={modals.ddlPasteSql}
          onCloseDdl={() => modals.setDdlOpen(false)}
          onDropDdlFiles={modals.handleUploadDdlFiles}
          onDdlPasteNameChange={modals.setDdlPasteName}
          onDdlPasteSqlChange={modals.setDdlPasteSql}
          onPasteDdlSubmit={modals.handlePasteDdl}
          liveDb={liveDb}
          diffOpen={diffOpen}
          onCloseDiff={() => setDiffOpen(false)}
          onGlobalSave={() => draft.handleGlobalSave(nav.section)}
          smartModalOpen={modals.smartModalOpen}
          smartLoading={modals.smartLoading}
          smartApplying={modals.smartApplying}
          smartSuggestions={modals.smartSuggestions}
          onCloseSmart={() => modals.setSmartModalOpen(false)}
          onApplySmart={modals.handleApplySmartRules}
          cmdOpen={cmdOpen}
          cmdQuery={cmdQuery}
          onCmdQueryChange={setCmdQuery}
          onCloseCmd={() => setCmdOpen(false)}
          onNavigate={nav.navigateTo}
          onOpenYamlTab={(tab) => {
            nav.setYamlInitialTab(tab);
            nav.navigateTo('yaml', { pushHistory: tab === 'history' });
          }}
          onOpenSettingsTab={(tab) => {
            nav.setSettingsInitialTab(tab);
            nav.navigateTo('settings', { pushHistory: tab === 'drivers' });
          }}
          onOpenAccess={() => setAccessOpen(true)}
          onOpenScope={modals.openProjectScopeModal}
          onOpenSmart={modals.handleOpenSmartRules}
          onOpenProfiler={() => setProfilerModalOpen(true)}
          onOpenPii={() => setPiiModalOpen(true)}
          onOpenLivePreview={handleOpenLivePreview}
          onOpenViewSynthesis={() => setViewSynthesisOpen(true)}
          onOpenNewWs={() => modals.setNewWsOpen(true)}
          onToggleColorScheme={() => toggleColorScheme()}
          onSwitchProject={(name) => void session.switchProject(name)}
          driftDiff={driftDiff}
          onCloseDrift={() => setDriftDiff(null)}
          profilerModalOpen={profilerModalOpen}
          onCloseProfiler={() => setProfilerModalOpen(false)}
          piiModalOpen={piiModalOpen}
          onClosePii={() => setPiiModalOpen(false)}
          livePreviewOpen={livePreviewOpen}
          livePreviewContext={activeLivePreviewContext}
          livePreviewLayout={livePreviewLayout}
          onLivePreviewLayoutChange={setLivePreviewLayout}
          onCloseLivePreview={() => setLivePreviewOpen(false)}
          viewSynthesisOpen={viewSynthesisOpen}
          onCloseViewSynthesis={() => setViewSynthesisOpen(false)}
          accessOpen={accessOpen}
          onCloseAccess={() => setAccessOpen(false)}
          onConfigDraftChange={draft.handleConfigDraftChange}
          onValidationIssuesChange={draft.setLiveValidationIssues}
          conflictState={draft.conflictState}
          onCloseConflict={() => draft.setConflictState(null)}
          onReloadLatest={async () => {
            await session.refreshActiveProject();
            notifications.show({
              title: 'Reloaded latest version',
              message: 'Your workspace is now synced with the newest saved revision.',
              color: 'indigo',
            });
          }}
          onForceSaveConflict={draft.handleForceSaveConflict}
        />
      </AppShell>
    </AuthzProvider>
  );
}
