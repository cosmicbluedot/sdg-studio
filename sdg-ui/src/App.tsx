import { useEffect, useRef, useState } from 'react';
import { Alert, AppShell, Text, useMantineColorScheme } from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { ShieldCheck } from 'lucide-react';
import { ApiConflictError, api } from './api';
import { AuthzProvider } from './auth/AuthzContext';
import type { BusinessRuleSectionId } from './components/BusinessRulesPanel';
import { ErrorBoundary } from './components/ErrorBoundary';
import { AppHeader } from './components/layout/AppHeader';
import { AppSidebar } from './components/layout/AppSidebar';
import type { ConflictState } from './components/layout/ConflictResolutionModal';
import { OidcSignInGate } from './components/layout/OidcSignInGate';
import { UnsavedChangesBar } from './components/layout/UnsavedChangesBar';
import { WorkspaceBreadcrumbBar } from './components/layout/WorkspaceBreadcrumbBar';
import { WorkspaceDialogs } from './components/layout/WorkspaceDialogs';
import { WorkspaceMainContent } from './components/layout/WorkspaceMainContent';
import type { SettingsViewTab } from './components/ProjectSettingsView';
import { ValidationIssuesBanner } from './components/ValidationIssuesBanner';
import type { YamlViewTab } from './components/YamlCiCdView';
import { useLiveDbModal } from './hooks/useLiveDbModal';
import { useSidebarResize } from './hooks/useSidebarResize';
import { queryClient, queryKeys } from './queryClient';
import {
  formatSqlTableName,
  formatTableId,
  type AuthMeResponse,
  type DialectType,
  type ProjectConfig,
  type RuleSuggestion,
  type SchemaDiff,
  type SchemaResponse,
  type ValidationIssue,
  type ValidationQuickFix,
  type WorkspaceSummary,
} from './types';
import { buildRoutePath, parseRoute, SECTION_LABELS, type NavSection } from './utils/routing';

interface NavEntry {
  section: NavSection;
  table: string | null;
  label: string;
}

const MAX_UNDO_STEPS = 25;

export function App() {
  const { colorScheme, toggleColorScheme } = useMantineColorScheme();

  const [workspaces, setWorkspaces] = useState<WorkspaceSummary[]>([]);
  const [activeWs, setActiveWs] = useState<string | null>(null);
  const [schema, setSchema] = useState<SchemaResponse | null>(null);
  const [config, setConfig] = useState<ProjectConfig | null>(null);
  const [savedConfig, setSavedConfig] = useState<ProjectConfig | null>(null);
  const [undoStack, setUndoStack] = useState<ProjectConfig[]>([]);
  const [diffOpen, setDiffOpen] = useState(false);
  const [yamlText, setYamlText] = useState('');
  const [savedYamlText, setSavedYamlText] = useState('');
  const [projectRunCount, setProjectRunCount] = useState(0);
  const [liveValidationIssues, setLiveValidationIssues] = useState<ValidationIssue[]>([]);
  const [scopeModalOpen, setScopeModalOpen] = useState(false);
  const [profilerModalOpen, setProfilerModalOpen] = useState(false);
  const [piiModalOpen, setPiiModalOpen] = useState(false);
  const [scopeDraft, setScopeDraft] = useState<string[]>([]);
  const [savingScope, setSavingScope] = useState(false);
  const [selectedTable, setSelectedTable] = useState<string | null>(() => parseRoute().table ?? null);
  const [focusRuleSection, setFocusRuleSection] = useState<BusinessRuleSectionId | null>(null);
  const [focusColumn, setFocusColumn] = useState<string | null>(null);
  const [section, setSection] = useState<NavSection>(() => parseRoute().section ?? 'sources');
  const [navHistory, setNavHistory] = useState<NavEntry[]>([]);
  const [globalSaving, setGlobalSaving] = useState(false);
  const applyingRouteRef = useRef(false);
  const { sidebarWidth, resizingSidebar, handleStartSidebarResize } = useSidebarResize(246, 210, 420);

  // Auth, RBAC & Access Control state
  const [authMe, setAuthMe] = useState<AuthMeResponse | null>(null);
  const [authLoaded, setAuthLoaded] = useState(false);
  const [accessOpen, setAccessOpen] = useState(false);

  // Project lifecycle, storage metadata & optimistic-locking conflict state
  const [allowProjectDelete, setAllowProjectDelete] = useState(true);
  const [storageMode, setStorageMode] = useState<string>('filesystem');
  const [storageEngine, setStorageEngine] = useState<string>('Local Filesystem');
  const [projectVersion, setProjectVersion] = useState<number | null>(null);
  const [yamlInitialTab, setYamlInitialTab] = useState<YamlViewTab>('yaml');
  const [settingsInitialTab, setSettingsInitialTab] = useState<SettingsViewTab>('general');
  const [conflictState, setConflictState] = useState<ConflictState | null>(null);
  const [newWsOpen, setNewWsOpen] = useState(false);
  const [newWsName, setNewWsName] = useState('');
  const [newWsDialect, setNewWsDialect] = useState<DialectType>('DB2_ZOS');
  const [deleteWsOpen, setDeleteWsOpen] = useState(false);
  const [deletingWs, setDeletingWs] = useState(false);

  // Upload DDL modal state
  const [ddlOpen, setDdlOpen] = useState(false);
  const [ddlTargetDs, setDdlTargetDs] = useState<string | undefined>(undefined);
  const [ddlPasteName, setDdlPasteName] = useState('schema.sql');
  const [ddlPasteSql, setDdlPasteSql] = useState('');

  // Schema drift, Smart Rules, and Command Palette state
  const [driftDiff, setDriftDiff] = useState<SchemaDiff | null>(null);
  const [smartModalOpen, setSmartModalOpen] = useState(false);
  const [smartLoading, setSmartLoading] = useState(false);
  const [smartApplying, setSmartApplying] = useState(false);
  const [smartSuggestions, setSmartSuggestions] = useState<RuleSuggestion[]>([]);
  const [cmdOpen, setCmdOpen] = useState(false);
  const [cmdQuery, setCmdQuery] = useState('');

  const liveDb = useLiveDbModal({
    activeWs,
    schema,
    config,
    onDriftDetected: setDriftDiff,
    onRefreshProject: refreshActiveProject,
  });

  useEffect(() => {
    const onKeyDown = (e: KeyboardEvent) => {
      if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === 'k') {
        e.preventDefault();
        setCmdQuery('');
        setCmdOpen((prev) => !prev);
        return;
      }
      if ((e.metaKey || e.ctrlKey) && e.shiftKey && e.key === 'Enter') {
        const target = e.target as HTMLElement | null;
        if (
          target &&
          (target.tagName === 'INPUT' ||
            target.tagName === 'TEXTAREA' ||
            target.tagName === 'SELECT' ||
            target.isContentEditable ||
            target.closest('.cm-content'))
        ) {
          return;
        }
        e.preventDefault();
        setSection('runs');
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, []);

  function describeView(sec: NavSection, tbl: string | null): string {
    if (sec === 'rules' && tbl) {
      const found = schema?.tables.find((t) => formatTableId(t.id) === tbl);
      return found ? formatSqlTableName(found.id) : tbl;
    }
    return SECTION_LABELS[sec];
  }

  function navigateTo(
    nextSection: NavSection,
    opts?: {
      table?: string | null;
      focusSection?: BusinessRuleSectionId | null;
      focusColumn?: string | null;
      pushHistory?: boolean;
    }
  ) {
    const nextTable = opts?.table !== undefined ? opts.table : selectedTable;
    const isDifferent = nextSection !== section || (nextSection === 'rules' && nextTable !== selectedTable);
    if (opts?.pushHistory && isDifferent) {
      setNavHistory((prev) => [
        ...prev.slice(-14),
        { section, table: selectedTable, label: describeView(section, selectedTable) },
      ]);
    } else if (!opts?.pushHistory && nextSection !== 'rules') {
      setNavHistory([]);
    }
    if (opts?.table !== undefined) setSelectedTable(opts.table);
    setFocusRuleSection(opts?.focusSection ?? null);
    setFocusColumn(opts?.focusColumn ?? null);
    setSection(nextSection);
  }

  function handleGoBack() {
    if (navHistory.length === 0) {
      navigateTo('business-rules');
      return;
    }
    const prev = navHistory[navHistory.length - 1];
    setNavHistory((h) => h.slice(0, -1));
    if (prev.table !== undefined) setSelectedTable(prev.table);
    setFocusRuleSection(null);
    setFocusColumn(null);
    setSection(prev.section);
  }

  // Live debounced draft validation
  useEffect(() => {
    if (!activeWs || !config) {
      setLiveValidationIssues([]);
      return;
    }
    const controller = new AbortController();
    const timer = window.setTimeout(async () => {
      try {
        const res = await api.validateDraft(activeWs, config, controller.signal);
        if (!controller.signal.aborted) setLiveValidationIssues(res);
      } catch {
        if (!controller.signal.aborted && schema?.detailedValidationIssues) {
          setLiveValidationIssues(schema.detailedValidationIssues);
        }
      }
    }, 300);
    return () => {
      window.clearTimeout(timer);
      controller.abort();
    };
  }, [activeWs, config, schema]);

  function handleConfigDraftChange(next: ProjectConfig) {
    if (config && JSON.stringify(config) !== JSON.stringify(next)) {
      const snapshot = structuredClone(config);
      setUndoStack((prev) => [...prev.slice(-(MAX_UNDO_STEPS - 1)), snapshot]);
    }
    setConfig(next);
  }

  function handleUndoDraft() {
    if (undoStack.length === 0) return;
    const previous = undoStack[undoStack.length - 1];
    setUndoStack((prev) => prev.slice(0, -1));
    setConfig(previous);
  }

  async function handleApplyValidationFix(fix: ValidationQuickFix) {
    if (!activeWs || !config) return;
    try {
      const res = await api.applyValidationFix(activeWs, config, fix);
      handleConfigDraftChange(res.config);
      setLiveValidationIssues(res.issues);
      notifications.show({
        color: 'teal',
        title: 'Fix applied to draft',
        message: `${fix.label} — click Save to persist changes.`,
      });
    } catch (e) {
      notifications.show({ color: 'red', title: 'Could not apply fix', message: String(e) });
    }
  }

  // Sync active project, section, and selected table to clean History API URLs
  useEffect(() => {
    if (applyingRouteRef.current || (!activeWs && section !== 'admin')) return;
    const targetPath = buildRoutePath(activeWs, section, selectedTable);
    const hasLegacyHash = window.location.hash.startsWith('#/');
    if (window.location.pathname !== targetPath || hasLegacyHash) {
      if (hasLegacyHash || window.location.pathname === '/') {
        window.history.replaceState(null, '', targetPath);
      } else {
        window.history.pushState(null, '', targetPath);
      }
    }
  }, [activeWs, section, selectedTable]);

  useEffect(() => {
    const onRouteChange = () => {
      const parsed = parseRoute();
      if (!parsed.section && !parsed.ws) return;
      applyingRouteRef.current = true;
      if (parsed.ws && parsed.ws !== activeWs && workspaces.some((w) => w.name === parsed.ws)) {
        switchProject(parsed.ws, parsed.table).finally(() => {
          if (parsed.section) setSection(parsed.section);
          applyingRouteRef.current = false;
        });
      } else {
        if (parsed.table) setSelectedTable(parsed.table);
        if (parsed.section) setSection(parsed.section);
        window.setTimeout(() => {
          applyingRouteRef.current = false;
        }, 0);
      }
    };
    window.addEventListener('popstate', onRouteChange);
    window.addEventListener('hashchange', onRouteChange);
    return () => {
      window.removeEventListener('popstate', onRouteChange);
      window.removeEventListener('hashchange', onRouteChange);
    };
  }, [activeWs, workspaces]);

  async function loadWorkspaces(selectName?: string) {
    const list = await api.listWorkspaces();
    setWorkspaces(list);
    void queryClient.invalidateQueries({ queryKey: queryKeys.projects });
    const initialRoute = parseRoute();
    const chosen = selectName ?? activeWs ?? initialRoute.ws ?? list[0]?.name ?? null;
    if (chosen && list.some((w) => w.name === chosen)) {
      await switchProject(chosen, chosen === initialRoute.ws ? initialRoute.table : undefined);
    } else if (list.length > 0) {
      await switchProject(list[0].name);
    } else {
      setActiveWs(null);
      setSchema(null);
      setConfig(null);
      setSavedConfig(null);
      setSelectedTable(null);
      setProjectRunCount(0);
    }
  }

  async function switchProject(name: string, preferredTable?: string) {
    setActiveWs(name);
    setSchema(null);
    setConfig(null);
    setSavedConfig(null);
    setUndoStack([]);
    setDiffOpen(false);
    setSelectedTable(null);
    setNavHistory([]);
    setDriftDiff(null);

    const [s, cfgRes, y, runs] = await Promise.all([
      api.getSchema(name),
      api.getConfigWithVersion(name),
      api.getConfigYaml(name),
      api.listWorkspaceRuns(name),
    ]);
    setSchema(s);
    setConfig(cfgRes.data);
    setSavedConfig(structuredClone(cfgRes.data));
    setUndoStack([]);
    setProjectVersion(cfgRes.version);
    setYamlText(y);
    setSavedYamlText(y);
    setProjectRunCount(runs.length);
    if (preferredTable && s.tables.some((t) => formatTableId(t.id) === preferredTable)) {
      setSelectedTable(preferredTable);
    } else if (s.tables.length > 0) {
      setSelectedTable(formatTableId(s.tables[0].id));
    }
  }

  async function refreshActiveProject() {
    if (!activeWs) return;
    const [list, s, cfgRes, y, runs] = await Promise.all([
      api.listWorkspaces(),
      api.getSchema(activeWs),
      api.getConfigWithVersion(activeWs),
      api.getConfigYaml(activeWs),
      api.listWorkspaceRuns(activeWs),
    ]);
    setWorkspaces(list);
    setSchema(s);
    setConfig(cfgRes.data);
    setSavedConfig(structuredClone(cfgRes.data));
    setUndoStack([]);
    setProjectVersion(cfgRes.version);
    setYamlText(y);
    setSavedYamlText(y);
    setProjectRunCount(runs.length);
    if (s.tables.length > 0 && (!selectedTable || !s.tables.some((t) => formatTableId(t.id) === selectedTable))) {
      setSelectedTable(formatTableId(s.tables[0].id));
    }
  }

  useEffect(() => {
    const onUnauthorized = () => {
      notifications.show({
        id: 'sdg-session-expired',
        color: 'orange',
        autoClose: 10000,
        title: 'Session expired',
        message: 'Refresh the page or sign in again to load live previews and save changes.',
      });
    };
    window.addEventListener('sdg:unauthorized', onUnauthorized);
    return () => window.removeEventListener('sdg:unauthorized', onUnauthorized);
  }, []);

  useEffect(() => {
    api
      .getAuthMe()
      .then((me) => {
        setAuthMe(me);
        setAuthLoaded(true);
        if (!me.authenticated && me.authMode === 'oidc') return;
        api
          .getMetadata()
          .then((m) => {
            setAllowProjectDelete(m.allowProjectDelete !== false);
            if (m.storageMode) setStorageMode(m.storageMode);
            if (m.storageEngine) setStorageEngine(m.storageEngine);
          })
          .catch(() => {});
        loadWorkspaces().catch((e) =>
          notifications.show({ title: 'Load error', message: String(e), color: 'red' })
        );
      })
      .catch(() => {
        setAuthLoaded(true);
        loadWorkspaces().catch((e) =>
          notifications.show({ title: 'Load error', message: String(e), color: 'red' })
        );
      });
  }, []);

  async function handleSwitchDevPersona(email: string) {
    try {
      const updated = await api.switchDevPersona(email);
      setAuthMe(updated);
      if (section === 'admin' && !updated.user?.canAccessAdminPortal) {
        setSection('sources');
      }
      notifications.show({
        title: 'Switched persona',
        message: `Active as ${updated.user?.displayName ?? email} (${updated.user?.appAdmin ? 'APP_ADMIN' : (updated.user?.groups?.[0] ?? 'USER')})`,
        color: 'indigo',
      });
      await loadWorkspaces(activeWs ?? undefined);
    } catch (e) {
      notifications.show({ title: 'Persona switch failed', message: String(e), color: 'red' });
    }
  }

  async function handleLogout() {
    try {
      const res = await api.logout();
      if (res.endSessionUrl) {
        window.location.href = res.endSessionUrl;
        return;
      }
      setAuthMe((prev) => (prev ? { ...prev, authenticated: false, user: null } : null));
      setWorkspaces([]);
      setActiveWs(null);
      setSchema(null);
      setConfig(null);
    } catch (e) {
      notifications.show({ title: 'Sign out failed', message: String(e), color: 'red' });
    }
  }

  async function handleDeleteWorkspace() {
    if (!activeWs) return;
    setDeletingWs(true);
    const toDelete = activeWs;
    try {
      await api.deleteWorkspace(toDelete);
      setDeleteWsOpen(false);
      notifications.show({ title: 'Project deleted', message: `Removed project "${toDelete}"`, color: 'gray' });
      const remaining = await api.listWorkspaces();
      setWorkspaces(remaining);
      void queryClient.invalidateQueries({ queryKey: queryKeys.projects });
      if (remaining.length > 0) {
        await switchProject(remaining[0].name);
      } else {
        setActiveWs(null);
        setSchema(null);
        setConfig(null);
        setSavedConfig(null);
        setSelectedTable(null);
        setProjectRunCount(0);
      }
    } catch (e) {
      notifications.show({ title: 'Delete failed', message: String(e), color: 'red' });
    } finally {
      setDeletingWs(false);
    }
  }

  async function handleCreateWorkspace() {
    try {
      const created = await api.createWorkspace({ name: newWsName, dialect: newWsDialect });
      setNewWsOpen(false);
      setNewWsName('');
      notifications.show({ title: 'Project created', message: created.name, color: 'teal' });
      await loadWorkspaces(created.name);
      setSection('sources');
    } catch (e) {
      notifications.show({ title: 'Error', message: String(e), color: 'red' });
    }
  }

  async function handleSaveConfig(updated: ProjectConfig, forceOverwrite = false) {
    if (!activeWs) return;
    try {
      const { data: saved, version } = await api.saveConfig(
        activeWs,
        updated,
        forceOverwrite ? null : projectVersion
      );
      const freshYaml = await api.getConfigYaml(activeWs);
      setConfig(saved);
      setSavedConfig(structuredClone(saved));
      setUndoStack([]);
      if (version != null) setProjectVersion(version);
      setYamlText(freshYaml);
      setSavedYamlText(freshYaml);
      setSchema(await api.getSchema(activeWs));
      void queryClient.invalidateQueries({ queryKey: queryKeys.projectSchema(activeWs) });
    } catch (e) {
      if (e instanceof ApiConflictError) {
        setConflictState({
          message: e.message,
          currentVersion: e.currentVersion,
          pendingKind: 'config',
          pendingConfig: updated,
        });
        return;
      }
      throw e;
    }
  }

  function handleRevertConfig() {
    if (!savedConfig) return;
    setConfig(structuredClone(savedConfig));
    setUndoStack([]);
    notifications.show({ title: 'Changes reverted', message: 'Restored last saved table rules.', color: 'gray' });
  }

  async function handleSaveYaml(forceOverwrite = false) {
    if (!activeWs) return;
    try {
      const { data: saved, version } = await api.saveConfigYaml(
        activeWs,
        yamlText,
        forceOverwrite ? null : projectVersion
      );
      const freshYaml = await api.getConfigYaml(activeWs);
      setConfig(saved);
      setSavedConfig(structuredClone(saved));
      setUndoStack([]);
      if (version != null) setProjectVersion(version);
      setYamlText(freshYaml);
      setSavedYamlText(freshYaml);
      setSchema(await api.getSchema(activeWs));
      void queryClient.invalidateQueries({ queryKey: queryKeys.projectSchema(activeWs) });
      notifications.show({
        title: 'YAML Saved',
        message: `sdg-project.yaml saved as v${version ?? (projectVersion ?? 1)}`,
        color: 'teal',
      });
    } catch (e) {
      if (e instanceof ApiConflictError) {
        setConflictState({
          message: e.message,
          currentVersion: e.currentVersion,
          pendingKind: 'yaml',
          pendingYaml: yamlText,
        });
        return;
      }
      notifications.show({ title: 'Invalid YAML', message: String(e), color: 'red' });
    }
  }

  function handleRevertYaml() {
    setYamlText(savedYamlText);
    notifications.show({ title: 'YAML reverted', message: 'Restored last saved sdg-project.yaml.', color: 'gray' });
  }

  function openUploadDdl(dsId?: string) {
    setDdlTargetDs(dsId);
    setDdlPasteName(dsId ? `${dsId}.sql` : 'schema.sql');
    setDdlOpen(true);
  }

  async function handleUploadDdlFiles(files: File[]) {
    if (!activeWs || files.length === 0) return;
    try {
      let lastRes: SchemaResponse | null = null;
      for (const f of files) {
        lastRes = await api.uploadDdlFile(activeWs, f, ddlTargetDs);
      }
      if (lastRes?.diff?.hasChanges) setDriftDiff(lastRes.diff);
      setDdlOpen(false);
      await refreshActiveProject();
      notifications.show({ title: 'DDL Uploaded', message: `Parsed ${lastRes?.tables.length ?? 0} tables`, color: 'teal' });
    } catch (e) {
      notifications.show({ title: 'DDL upload failed', message: String(e), color: 'red' });
    }
  }

  async function handlePasteDdl() {
    if (!activeWs || !ddlPasteSql.trim()) return;
    try {
      const res = await api.uploadDdlText(activeWs, ddlPasteName, ddlPasteSql, ddlTargetDs);
      if (res.diff?.hasChanges) setDriftDiff(res.diff);
      setDdlOpen(false);
      setDdlPasteSql('');
      await refreshActiveProject();
      notifications.show({ title: 'DDL Parsed', message: `Loaded ${res.tables.length} tables`, color: 'teal' });
    } catch (e) {
      notifications.show({ title: 'DDL parse error', message: String(e), color: 'red' });
    }
  }

  async function handleReloadFromDdls() {
    if (!activeWs) return;
    await api.reloadFromDdls(activeWs);
    await refreshActiveProject();
    notifications.show({
      title: 'Reloaded from DDLs',
      message: 'Cleared live DB cache and restored DDL schema',
      color: 'indigo',
    });
  }

  async function handleOpenSmartRules() {
    if (!activeWs) return;
    setSmartLoading(true);
    setSmartModalOpen(true);
    try {
      const res = await api.suggestSmartRules(activeWs, false);
      setSmartSuggestions(res.suggestions);
    } catch (e) {
      notifications.show({ title: 'Smart Rules failed', message: String(e), color: 'red' });
      setSmartModalOpen(false);
    } finally {
      setSmartLoading(false);
    }
  }

  async function handleApplySmartRules() {
    if (!activeWs) return;
    setSmartApplying(true);
    try {
      const res = await api.suggestSmartRules(activeWs, true);
      setSmartModalOpen(false);
      await refreshActiveProject();
      notifications.show({
        title: 'Smart Rules Applied',
        message: `Added ${res.suggestions.length} rule(s) to sdg-project.yaml without overwriting custom rules.`,
        color: 'teal',
      });
    } catch (e) {
      notifications.show({ title: 'Apply failed', message: String(e), color: 'red' });
    } finally {
      setSmartApplying(false);
    }
  }

  async function handleImportZip(file: File | null) {
    if (!file) return;
    try {
      const imported = await api.importWorkspaceZip(file);
      notifications.show({ title: 'Project Imported', message: `Loaded workspace "${imported.name}"`, color: 'teal' });
      await loadWorkspaces(imported.name);
      setSection('sources');
    } catch (e) {
      notifications.show({ title: 'Import failed', message: String(e), color: 'red' });
    }
  }

  const activeSummary = workspaces.find((w) => w.name === activeWs) ?? null;
  const activeTableDef = schema?.tables.find((t) => formatTableId(t.id) === selectedTable) ?? null;
  const dataSources = schema?.dataSources ?? [];
  const isMultiDs = dataSources.length > 1;
  const isConfigDirty =
    config != null && savedConfig != null && JSON.stringify(config) !== JSON.stringify(savedConfig);
  const isYamlDirty = yamlText !== savedYamlText;
  const openAuthMode = authMe?.authMode === 'none';
  const activePermSet = new Set(activeSummary?.myPermissions ?? []);
  const canEditActive = openAuthMode || activePermSet.has('PROJECT_EDIT' as never);

  async function handleGlobalSave() {
    if (!canEditActive || globalSaving) return;
    if (section === 'yaml' && isYamlDirty) {
      setGlobalSaving(true);
      try {
        await handleSaveYaml();
      } finally {
        setGlobalSaving(false);
      }
      return;
    }
    if (isConfigDirty && config) {
      setGlobalSaving(true);
      try {
        await handleSaveConfig(config);
        notifications.show({ title: 'Changes Saved', message: `Saved configuration for ${activeWs}.`, color: 'teal' });
      } catch (e) {
        notifications.show({ title: 'Save failed', message: String(e), color: 'red' });
      } finally {
        setGlobalSaving(false);
      }
    }
  }

  // Global Cmd+S / Ctrl+S save shortcut, Cmd+Z undo, and tab-close guard
  const hasUnsaved = canEditActive && (isConfigDirty || isYamlDirty);
  useEffect(() => {
    if (!hasUnsaved) return;
    const onKeyDown = (e: KeyboardEvent) => {
      if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === 's') {
        e.preventDefault();
        void handleGlobalSave();
        return;
      }
      if (
        (e.metaKey || e.ctrlKey) &&
        !e.shiftKey &&
        e.key.toLowerCase() === 'z' &&
        section !== 'yaml' &&
        undoStack.length > 0
      ) {
        const target = e.target as HTMLElement | null;
        if (
          target &&
          (target.tagName === 'INPUT' ||
            target.tagName === 'TEXTAREA' ||
            target.tagName === 'SELECT' ||
            target.isContentEditable ||
            target.closest('.cm-content'))
        ) {
          return;
        }
        e.preventDefault();
        handleUndoDraft();
      }
    };
    const onBeforeUnload = (e: BeforeUnloadEvent) => {
      e.preventDefault();
      e.returnValue = '';
    };
    window.addEventListener('keydown', onKeyDown);
    window.addEventListener('beforeunload', onBeforeUnload);
    return () => {
      window.removeEventListener('keydown', onKeyDown);
      window.removeEventListener('beforeunload', onBeforeUnload);
    };
  }, [hasUnsaved, config, yamlText, section, activeWs, projectVersion, undoStack]);

  function openProjectScopeModal() {
    setScopeDraft(config?.projectTables ?? []);
    setScopeModalOpen(true);
  }

  async function handleSaveProjectScope() {
    if (!config) return;
    setSavingScope(true);
    try {
      const updated: ProjectConfig = { ...config, projectTables: scopeDraft };
      await handleSaveConfig(updated);
      setScopeModalOpen(false);
      notifications.show({
        title: 'Project Table Scope Updated',
        message:
          scopeDraft.length > 0
            ? `Scoped project to ${scopeDraft.length} core table(s) (+ FK parents when needed).`
            : 'Cleared scope — all schema tables are now shown.',
        color: 'indigo',
      });
    } finally {
      setSavingScope(false);
    }
  }

  const myProjects = workspaces.filter((w) => !w.sample).map((w) => ({ value: w.name, label: w.name }));
  const sampleProjects = workspaces
    .filter((w) => w.sample)
    .map((w) => ({ value: w.name, label: `${w.name} (Sample)` }));
  const projectSelectData = [
    ...(myProjects.length > 0 ? [{ group: 'My Projects', items: myProjects }] : []),
    ...(sampleProjects.length > 0 ? [{ group: 'Sample Projects', items: sampleProjects }] : []),
  ];

  const appBrandName = authMe?.appName?.trim() || 'SDG Studio';

  useEffect(() => {
    if (authLoaded && authMe?.authMode === 'oidc' && !authMe.authenticated) {
      document.title = `Sign in · ${appBrandName}`;
      return;
    }
    const label = SECTION_LABELS[section];
    const parts = [label];
    if (activeWs && section !== 'admin') parts.push(activeWs);
    parts.push(appBrandName);
    document.title = parts.join(' · ');
  }, [section, activeWs, appBrandName, authLoaded, authMe]);

  if (authLoaded && authMe?.authMode === 'oidc' && !authMe.authenticated) {
    return <OidcSignInGate appBrandName={appBrandName} authMe={authMe} />;
  }

  const activeUserRole = authMe?.user?.appAdmin ? 'APP_ADMIN' : (activeSummary?.myRole ?? 'VIEWER');
  const globalPermSet = new Set(authMe?.user?.globalPermissions ?? []);
  const canActive = (perm: string) => openAuthMode || activePermSet.has(perm as never);
  const canGlobal = (perm: string) => openAuthMode || globalPermSet.has(perm as never);

  const canManageActive = canActive('MEMBERSHIP_MANAGE');
  const canRunActive = canActive('RUN_EXECUTE');
  const canDeleteActive = allowProjectDelete && Boolean(activeWs) && canActive('PROJECT_DELETE');
  const canCreateProjects = canGlobal('PROJECT_CREATE');

  return (
    <AuthzProvider
      projectPermissions={activeSummary?.myPermissions}
      globalPermissions={authMe?.user?.globalPermissions}
      role={activeUserRole}
      openMode={openAuthMode}
    >
      <AppShell header={{ height: 62 }} navbar={{ width: sidebarWidth, breakpoint: 'sm' }} padding="lg">
        <AppHeader
          appBrandName={appBrandName}
          colorScheme={colorScheme}
          onToggleColorScheme={() => toggleColorScheme()}
          workspaces={workspaces}
          activeWs={activeWs}
          activeSummary={activeSummary}
          projectSelectData={projectSelectData}
          isMultiDs={isMultiDs}
          dataSourceCount={dataSources.length}
          projectVersion={projectVersion}
          storageEngine={storageEngine}
          tableCount={schema?.tables.length ?? 0}
          section={section}
          authMe={authMe}
          openAuthMode={openAuthMode}
          activeUserRole={activeUserRole}
          canEditActive={canEditActive}
          canCreateProjects={canCreateProjects}
          onGoHome={() => navigateTo('sources')}
          onSwitchProject={switchProject}
          onOpenVersionHistory={() => {
            setYamlInitialTab('history');
            navigateTo('yaml', { pushHistory: true });
          }}
          onOpenCommandPalette={() => {
            setCmdQuery('');
            setCmdOpen(true);
          }}
          onOpenSmartRules={handleOpenSmartRules}
          onOpenNewProject={() => setNewWsOpen(true)}
          onSwitchDevPersona={handleSwitchDevPersona}
          onOpenAdminPortal={() => setSection('admin')}
          onOpenAccessControl={() => setAccessOpen(true)}
          onLogout={handleLogout}
        />

        <AppSidebar
          section={section}
          tableCount={schema?.tables.length ?? 0}
          activeTableDef={activeTableDef}
          config={config}
          projectRunCount={projectRunCount}
          resizingSidebar={resizingSidebar}
          onStartSidebarResize={handleStartSidebarResize}
          onNavigate={(sec) => navigateTo(sec)}
          onOpenYaml={() => {
            setYamlInitialTab('yaml');
            navigateTo('yaml');
          }}
          onOpenSettings={() => {
            setSettingsInitialTab('general');
            navigateTo('settings');
          }}
        />

        <AppShell.Main>
          <ErrorBoundary scopeLabel={section} resetKey={`${activeWs ?? ''}::${section}::${selectedTable ?? ''}`}>
            {activeWs && section !== 'admin' && (navHistory.length > 0 || section === 'rules') && (
              <WorkspaceBreadcrumbBar
                activeWs={activeWs}
                section={section}
                selectedTable={selectedTable}
                tables={schema?.tables ?? []}
                backLabel={navHistory.length > 0 ? navHistory[navHistory.length - 1].label : 'Schema'}
                currentLabel={describeView(section, selectedTable)}
                onGoBack={() => {
                  if (navHistory.length > 0) handleGoBack();
                  else navigateTo('sources');
                }}
                onGoSources={() => navigateTo('sources')}
                onSwitchTable={(tbl) => navigateTo('rules', { table: tbl, focusSection: null, pushHistory: false })}
                onOpenBusinessRules={() => navigateTo('business-rules')}
              />
            )}

            {liveValidationIssues.length > 0 && (
              <div style={{ marginBottom: 12 }}>
                <ValidationIssuesBanner
                  canEdit={canEditActive}
                  issues={liveValidationIssues}
                  onApplyFix={handleApplyValidationFix}
                  onReloadDdls={handleReloadFromDdls}
                />
              </div>
            )}

            {activeWs && authMe && authMe.authMode !== 'none' && !canEditActive && (
              <Alert
                color={canRunActive ? 'teal' : 'gray'}
                variant="light"
                py={8}
                mb="md"
                icon={<ShieldCheck size={16} />}
              >
                <Text size="xs">
                  {canRunActive ? (
                    <>
                      Signed in with <strong>RUNNER</strong> access on <strong>{activeWs}</strong> — you can run{' '}
                      <strong>Generate</strong> and <strong>Copy &amp; Mask</strong> jobs and rollbacks. Schema/rule edits and
                      weakening saved PII masking policies are locked for Editors &amp; Admins.
                    </>
                  ) : (
                    <>
                      Signed in with read-only <strong>VIEWER</strong> access on <strong>{activeWs}</strong> — you can inspect
                      schemas, rules, YAML, and run history, while editing and execution are disabled.
                    </>
                  )}
                </Text>
              </Alert>
            )}

            <WorkspaceMainContent
              section={section}
              activeWs={activeWs}
              workspaces={workspaces}
              schema={schema}
              config={config}
              savedConfig={savedConfig}
              activeTableDef={activeTableDef}
              selectedTable={selectedTable}
              focusRuleSection={focusRuleSection}
              focusColumn={focusColumn}
              yamlText={yamlText}
              isConfigDirty={isConfigDirty}
              isYamlDirty={isYamlDirty}
              projectVersion={projectVersion}
              storageMode={storageMode}
              storageEngine={storageEngine}
              yamlInitialTab={yamlInitialTab}
              settingsInitialTab={settingsInitialTab}
              liveValidationIssues={liveValidationIssues}
              authMe={authMe}
              activeUserRole={activeUserRole}
              canEditActive={canEditActive}
              canRunActive={canRunActive}
              canManageActive={canManageActive}
              canCreateProjects={canCreateProjects}
              canDeleteActive={canDeleteActive}
              onSetSection={setSection}
              onNavigateTo={navigateTo}
              onSwitchProject={switchProject}
              onLoadWorkspaces={loadWorkspaces}
              onRefreshActiveProject={refreshActiveProject}
              onOpenUploadDdl={openUploadDdl}
              onOpenLiveDb={liveDb.open}
              onOpenSmartRules={handleOpenSmartRules}
              onOpenProfiler={() => setProfilerModalOpen(true)}
              onOpenPii={() => setPiiModalOpen(true)}
              onOpenScopeModal={openProjectScopeModal}
              onOpenNewProject={() => setNewWsOpen(true)}
              onRequestDeleteProject={() => setDeleteWsOpen(true)}
              onConfigDraftChange={handleConfigDraftChange}
              onSaveConfig={handleSaveConfig}
              onRevertConfig={handleRevertConfig}
              onYamlChange={setYamlText}
              onRevertYaml={handleRevertYaml}
              onSaveYaml={handleSaveYaml}
              onApplyValidationFix={handleApplyValidationFix}
              onRunCountChange={setProjectRunCount}
              onImportZip={handleImportZip}
            />
          </ErrorBoundary>

          {hasUnsaved && activeWs && section !== 'admin' && (
            <UnsavedChangesBar
              activeWs={activeWs}
              isYamlContext={section === 'yaml' && isYamlDirty}
              undoCount={undoStack.length}
              saving={globalSaving}
              onUndo={handleUndoDraft}
              onReviewDiff={() => setDiffOpen(true)}
              onDiscard={() => {
                if (section === 'yaml' && isYamlDirty) handleRevertYaml();
                else handleRevertConfig();
              }}
              onSave={() => void handleGlobalSave()}
            />
          )}
        </AppShell.Main>

        <WorkspaceDialogs
          activeWs={activeWs}
          section={section}
          schema={schema}
          config={config}
          savedConfig={savedConfig}
          yamlText={yamlText}
          savedYamlText={savedYamlText}
          isYamlDirty={isYamlDirty}
          globalSaving={globalSaving}
          canEditActive={canEditActive}
          workspaces={workspaces}
          authMe={authMe}
          scopeModalOpen={scopeModalOpen}
          scopeDraft={scopeDraft}
          savingScope={savingScope}
          onCloseScope={() => setScopeModalOpen(false)}
          onScopeDraftChange={setScopeDraft}
          onSaveScope={handleSaveProjectScope}
          deleteWsOpen={deleteWsOpen}
          deletingWs={deletingWs}
          onCloseDeleteWs={() => setDeleteWsOpen(false)}
          onConfirmDeleteWs={handleDeleteWorkspace}
          newWsOpen={newWsOpen}
          newWsName={newWsName}
          newWsDialect={newWsDialect}
          onCloseNewWs={() => setNewWsOpen(false)}
          onNewWsNameChange={setNewWsName}
          onNewWsDialectChange={setNewWsDialect}
          onCreateWs={handleCreateWorkspace}
          ddlOpen={ddlOpen}
          ddlTargetDs={ddlTargetDs}
          ddlPasteName={ddlPasteName}
          ddlPasteSql={ddlPasteSql}
          onCloseDdl={() => setDdlOpen(false)}
          onDropDdlFiles={handleUploadDdlFiles}
          onDdlPasteNameChange={setDdlPasteName}
          onDdlPasteSqlChange={setDdlPasteSql}
          onPasteDdlSubmit={handlePasteDdl}
          liveDb={liveDb}
          diffOpen={diffOpen}
          onCloseDiff={() => setDiffOpen(false)}
          onGlobalSave={handleGlobalSave}
          smartModalOpen={smartModalOpen}
          smartLoading={smartLoading}
          smartApplying={smartApplying}
          smartSuggestions={smartSuggestions}
          onCloseSmart={() => setSmartModalOpen(false)}
          onApplySmart={handleApplySmartRules}
          cmdOpen={cmdOpen}
          cmdQuery={cmdQuery}
          onCmdQueryChange={setCmdQuery}
          onCloseCmd={() => setCmdOpen(false)}
          onNavigate={navigateTo}
          onOpenYamlTab={(tab) => {
            setYamlInitialTab(tab);
            navigateTo('yaml', { pushHistory: tab === 'history' });
          }}
          onOpenSettingsTab={(tab) => {
            setSettingsInitialTab(tab);
            navigateTo('settings', { pushHistory: tab === 'drivers' });
          }}
          onOpenAccess={() => setAccessOpen(true)}
          onOpenScope={openProjectScopeModal}
          onOpenSmart={handleOpenSmartRules}
          onOpenProfiler={() => setProfilerModalOpen(true)}
          onOpenPii={() => setPiiModalOpen(true)}
          onOpenNewWs={() => setNewWsOpen(true)}
          onSwitchProject={switchProject}
          driftDiff={driftDiff}
          onCloseDrift={() => setDriftDiff(null)}
          profilerModalOpen={profilerModalOpen}
          onCloseProfiler={() => setProfilerModalOpen(false)}
          piiModalOpen={piiModalOpen}
          onClosePii={() => setPiiModalOpen(false)}
          accessOpen={accessOpen}
          onCloseAccess={() => setAccessOpen(false)}
          onConfigDraftChange={handleConfigDraftChange}
          onValidationIssuesChange={setLiveValidationIssues}
          conflictState={conflictState}
          onCloseConflict={() => setConflictState(null)}
          onReloadLatest={async () => {
            await refreshActiveProject();
            notifications.show({
              title: 'Reloaded latest version',
              message: 'Your workspace is now synced with the newest saved revision.',
              color: 'indigo',
            });
          }}
          onForceSaveConflict={async (pending) => {
            if (pending.pendingKind === 'config' && pending.pendingConfig) {
              await handleSaveConfig(pending.pendingConfig, true);
              notifications.show({
                title: 'Force-saved changes',
                message: 'Saved as a new revision.',
                color: 'orange',
              });
            } else if (pending.pendingKind === 'yaml') {
              await handleSaveYaml(true);
            }
          }}
        />
      </AppShell>
    </AuthzProvider>
  );
}
