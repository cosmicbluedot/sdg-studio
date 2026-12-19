import { Suspense, lazy, useEffect, useRef, useState } from 'react';
import {
  ActionIcon,
  Alert,
  AppShell,
  Avatar,
  Badge,
  Breadcrumbs,
  Button,
  Center,
  Code,
  Divider,
  Group,
  Kbd,
  Loader,
  Menu,
  Modal,
  MultiSelect,
  NavLink,
  Paper,
  PasswordInput,
  Select,
  Stack,
  Text,
  Textarea,
  TextInput,
  ThemeIcon,
  Title,
  Tooltip,
  UnstyledButton,
  useMantineColorScheme,
} from '@mantine/core';
import { Dropzone } from '@mantine/dropzone';
import { notifications } from '@mantine/notifications';
import {
  AlertTriangle,
  ArrowLeft,
  ChevronDown,
  Database,
  FileCode2,
  FolderKanban,
  GitBranch,
  History,
  KeyRound,
  Layers,
  LogIn,
  LogOut,
  Moon,
  Play,
  Plus,
  RotateCcw,
  Save,
  Search,
  Settings,
  ShieldAlert,
  ShieldCheck,
  SlidersHorizontal,
  Sparkles,
  Sun,
  Table2,
  Trash2,
  Upload,
  UserCheck,
} from 'lucide-react';
import { ApiConflictError, api } from './api';
import { AuthzProvider } from './auth/AuthzContext';
import type { BusinessRuleSectionId } from './components/BusinessRulesPanel';
import { ErrorBoundary } from './components/ErrorBoundary';
import type { SettingsViewTab } from './components/ProjectSettingsView';
import { TableScopePicker } from './components/TableScopePicker';
import { ValidationIssuesBanner } from './components/ValidationIssuesBanner';
import type { YamlViewTab } from './components/YamlCiCdView';
import { countProjectBusinessRules, roleBadgeColor } from './utils/projectHelpers';

const AdminPortalView = lazy(() =>
  import('./components/AdminPortalView').then((m) => ({ default: m.AdminPortalView }))
);
const BusinessRulesOverview = lazy(() =>
  import('./components/BusinessRulesOverview').then((m) => ({ default: m.BusinessRulesOverview }))
);
const ColumnRulesEditor = lazy(() =>
  import('./components/ColumnRulesEditor').then((m) => ({ default: m.ColumnRulesEditor }))
);
const CopyMaskView = lazy(() =>
  import('./components/CopyMaskView').then((m) => ({ default: m.CopyMaskView }))
);
const DataSourcesView = lazy(() =>
  import('./components/DataSourcesView').then((m) => ({ default: m.DataSourcesView }))
);
const ErDiagram = lazy(() =>
  import('./components/ErDiagram').then((m) => ({ default: m.ErDiagram }))
);
const ProjectSettingsView = lazy(() =>
  import('./components/ProjectSettingsView').then((m) => ({ default: m.ProjectSettingsView }))
);
const RunPanel = lazy(() =>
  import('./components/RunPanel').then((m) => ({ default: m.RunPanel }))
);
const TemplatesView = lazy(() =>
  import('./components/TemplatesView').then((m) => ({ default: m.TemplatesView }))
);
const YamlCiCdView = lazy(() =>
  import('./components/YamlCiCdView').then((m) => ({ default: m.YamlCiCdView }))
);
const AccessControlModal = lazy(() =>
  import('./components/modals/AccessControlModal').then((m) => ({ default: m.AccessControlModal }))
);
const AutoPiiModal = lazy(() =>
  import('./components/modals/AutoPiiModal').then((m) => ({ default: m.AutoPiiModal }))
);
const CommandPaletteModal = lazy(() =>
  import('./components/modals/CommandPaletteModal').then((m) => ({ default: m.CommandPaletteModal }))
);
const SchemaDriftModal = lazy(() =>
  import('./components/modals/SchemaDriftModal').then((m) => ({ default: m.SchemaDriftModal }))
);
const SmartRulesModal = lazy(() =>
  import('./components/modals/SmartRulesModal').then((m) => ({ default: m.SmartRulesModal }))
);
const ZeroPiiProfilerModal = lazy(() =>
  import('./components/modals/ZeroPiiProfilerModal').then((m) => ({ default: m.ZeroPiiProfilerModal }))
);
import {
  formatSqlTableName,
  formatTableId,
  resolveProjectScope,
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

const DIALECTS: { value: DialectType; label: string }[] = [
  { value: 'DB2_ZOS', label: 'IBM DB2 for z/OS' },
  { value: 'DB2_LUW', label: 'IBM DB2 LUW' },
  { value: 'SQL_SERVER', label: 'SQL Server' },
  { value: 'POSTGRESQL', label: 'PostgreSQL' },
  { value: 'MYSQL', label: 'MySQL / MariaDB' },
  { value: 'ORACLE', label: 'Oracle' },
  { value: 'GENERIC', label: 'Generic SQL' },
];

type NavSection = 'sources' | 'diagram' | 'business-rules' | 'rules' | 'templates' | 'yaml' | 'runs' | 'copy-mask' | 'settings' | 'admin';

const VALID_NAV_SECTIONS: Set<NavSection> = new Set([
  'sources',
  'diagram',
  'business-rules',
  'rules',
  'templates',
  'yaml',
  'runs',
  'copy-mask',
  'settings',
  'admin',
]);

const SECTION_LABELS: Record<NavSection, string> = {
  sources: 'Schema',
  diagram: 'Graph',
  'business-rules': 'Rules',
  rules: 'Table Rules',
  templates: 'Templates',
  yaml: 'Integrate',
  runs: 'Runs',
  'copy-mask': 'Migrate',
  settings: 'Settings',
  admin: 'Admin',
};

interface NavEntry {
  section: NavSection;
  table: string | null;
  label: string;
}

function parseRouteHash(): { ws?: string; section?: NavSection; table?: string } {
  const raw = window.location.hash.replace(/^#\/?/, '');
  if (!raw) return {};
  const parts = raw.split('/').map((p) => {
    try {
      return decodeURIComponent(p);
    } catch {
      return p;
    }
  });
  if (parts[0] === 'admin') return { section: 'admin' };
  if (parts[0] !== 'p' || !parts[1]) return {};
  const ws = parts[1];
  if (parts[2] === 'tables' && parts[3]) {
    return { ws, section: 'rules', table: parts[3] };
  }
  const sec = parts[2] as NavSection | undefined;
  if (sec && VALID_NAV_SECTIONS.has(sec)) {
    return { ws, section: sec };
  }
  return { ws };
}

function buildRouteHash(ws: string | null, section: NavSection, table: string | null): string {
  if (section === 'admin') return '#/admin';
  if (!ws) return '#/';
  if (section === 'rules' && table) {
    return `#/p/${encodeURIComponent(ws)}/tables/${encodeURIComponent(table)}`;
  }
  return `#/p/${encodeURIComponent(ws)}/${section}`;
}

export function App() {
  const { colorScheme, toggleColorScheme } = useMantineColorScheme();

  const [workspaces, setWorkspaces] = useState<WorkspaceSummary[]>([]);
  const [activeWs, setActiveWs] = useState<string | null>(null);
  const [schema, setSchema] = useState<SchemaResponse | null>(null);
  const [config, setConfig] = useState<ProjectConfig | null>(null);
  const [savedConfig, setSavedConfig] = useState<ProjectConfig | null>(null);
  const [yamlText, setYamlText] = useState('');
  const [savedYamlText, setSavedYamlText] = useState('');
  const [projectRunCount, setProjectRunCount] = useState(0);
  const [liveValidationIssues, setLiveValidationIssues] = useState<ValidationIssue[]>([]);
  const [scopeModalOpen, setScopeModalOpen] = useState(false);
  const [profilerModalOpen, setProfilerModalOpen] = useState(false);
  const [piiModalOpen, setPiiModalOpen] = useState(false);
  const [scopeDraft, setScopeDraft] = useState<string[]>([]);
  const [savingScope, setSavingScope] = useState(false);
  const [selectedTable, setSelectedTable] = useState<string | null>(() => parseRouteHash().table ?? null);
  const [focusRuleSection, setFocusRuleSection] = useState<BusinessRuleSectionId | null>(null);
  const [section, setSection] = useState<NavSection>(() => parseRouteHash().section ?? 'sources');
  const [navHistory, setNavHistory] = useState<NavEntry[]>([]);
  const [globalSaving, setGlobalSaving] = useState(false);
  const applyingHashRef = useRef(false);

  // Resizable left sidebar state
  const [sidebarWidth, setSidebarWidth] = useState<number>(() => {
    try {
      const saved = Number(window.localStorage.getItem('sdg.sidebarWidth'));
      return Number.isFinite(saved) && saved >= 210 && saved <= 420 ? saved : 246;
    } catch {
      return 246;
    }
  });
  const [resizingSidebar, setResizingSidebar] = useState(false);

  function handleStartSidebarResize(e: React.MouseEvent) {
    e.preventDefault();
    setResizingSidebar(true);
    const startX = e.clientX;
    const startWidth = sidebarWidth;
    let latestWidth = startWidth;
    document.body.style.cursor = 'col-resize';
    document.body.style.userSelect = 'none';

    const onMouseMove = (ev: MouseEvent) => {
      latestWidth = Math.min(420, Math.max(210, startWidth + (ev.clientX - startX)));
      setSidebarWidth(latestWidth);
    };
    const onMouseUp = () => {
      setResizingSidebar(false);
      document.body.style.cursor = '';
      document.body.style.userSelect = '';
      try {
        window.localStorage.setItem('sdg.sidebarWidth', String(Math.round(latestWidth)));
      } catch {
        // ignore storage errors
      }
      window.removeEventListener('mousemove', onMouseMove);
      window.removeEventListener('mouseup', onMouseUp);
    };
    window.addEventListener('mousemove', onMouseMove);
    window.addEventListener('mouseup', onMouseUp);
  }

  // Auth, RBAC & Access Control state
  const [authMe, setAuthMe] = useState<AuthMeResponse | null>(null);
  const [authLoaded, setAuthLoaded] = useState(false);
  const [accessOpen, setAccessOpen] = useState(false);

  // New / Delete Project Modals + Storage Metadata & Version History / Conflict Guard
  const [allowProjectDelete, setAllowProjectDelete] = useState(true);
  const [storageMode, setStorageMode] = useState<string>('filesystem');
  const [storageEngine, setStorageEngine] = useState<string>('Local Filesystem');
  const [projectVersion, setProjectVersion] = useState<number | null>(null);
  const [yamlInitialTab, setYamlInitialTab] = useState<YamlViewTab>('yaml');
  const [settingsInitialTab, setSettingsInitialTab] = useState<SettingsViewTab>('general');
  const [conflictState, setConflictState] = useState<{
    message: string;
    currentVersion: number | null;
    pendingKind: 'config' | 'yaml';
    pendingConfig?: ProjectConfig;
    pendingYaml?: string;
  } | null>(null);
  const [newWsOpen, setNewWsOpen] = useState(false);
  const [newWsName, setNewWsName] = useState('');
  const [newWsDialect, setNewWsDialect] = useState<DialectType>('DB2_ZOS');
  const [deleteWsOpen, setDeleteWsOpen] = useState(false);
  const [deletingWs, setDeletingWs] = useState(false);

  // Upload DDL Modal (scoped to target data source if multi-source)
  const [ddlOpen, setDdlOpen] = useState(false);
  const [ddlTargetDs, setDdlTargetDs] = useState<string | undefined>(undefined);
  const [ddlPasteName, setDdlPasteName] = useState('schema.sql');
  const [ddlPasteSql, setDdlPasteSql] = useState('');

  // Live DB Modal (scoped to target data source)
  const [dbModalOpen, setDbModalOpen] = useState(false);
  const [dbTargetDs, setDbTargetDs] = useState<string | undefined>(undefined);
  const [dbUrl, setDbUrl] = useState('');
  const [dbUser, setDbUser] = useState('');
  const [dbPass, setDbPass] = useState('');
  const [dbSchemas, setDbSchemas] = useState('');
  const [dbDiscoveredSchemas, setDbDiscoveredSchemas] = useState<string[]>([]);
  const [dbDiscoveredTables, setDbDiscoveredTables] = useState<string[]>([]);
  const [dbSelectedTables, setDbSelectedTables] = useState<string[]>([]);
  const [dbDiscovering, setDbDiscovering] = useState(false);
  const [dbBusy, setDbBusy] = useState(false);

  const [driftDiff, setDriftDiff] = useState<SchemaDiff | null>(null);

  // Smart Rules Auto-Configure Modal
  const [smartModalOpen, setSmartModalOpen] = useState(false);
  const [smartLoading, setSmartLoading] = useState(false);
  const [smartApplying, setSmartApplying] = useState(false);
  const [smartSuggestions, setSmartSuggestions] = useState<RuleSuggestion[]>([]);

  // Command Palette (Cmd+K / Ctrl+K)
  const [cmdOpen, setCmdOpen] = useState(false);
  const [cmdQuery, setCmdQuery] = useState('');

  useEffect(() => {
    const onKeyDown = (e: KeyboardEvent) => {
      if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === 'k') {
        e.preventDefault();
        setCmdQuery('');
        setCmdOpen((prev) => !prev);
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
    opts?: { table?: string | null; focusSection?: BusinessRuleSectionId | null; pushHistory?: boolean }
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
    setSection(prev.section);
  }

  // Live debounced draft validation (surfaces blocking ERRORs and advisory WARNINGs + 1-click fixes)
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

  async function handleApplyValidationFix(fix: ValidationQuickFix) {
    if (!activeWs || !config) return;
    try {
      const res = await api.applyValidationFix(activeWs, config, fix);
      setConfig(res.config);
      setLiveValidationIssues(res.issues);
      notifications.show({
        color: 'teal',
        title: 'Fix applied to draft',
        message: `${fix.label} — click Save to persist changes.`,
      });
    } catch (e) {
      notifications.show({
        color: 'red',
        title: 'Could not apply fix',
        message: String(e),
      });
    }
  }

  // Sync active project, section, and selected table to the URL hash (supports Refresh & browser Back/Forward!)
  useEffect(() => {
    if (applyingHashRef.current || !activeWs) return;
    const targetHash = buildRouteHash(activeWs, section, selectedTable);
    if (window.location.hash !== targetHash) {
      window.history.pushState(null, '', targetHash);
    }
  }, [activeWs, section, selectedTable]);

  useEffect(() => {
    const onHashChange = () => {
      const parsed = parseRouteHash();
      if (!parsed.section && !parsed.ws) return;
      applyingHashRef.current = true;
      if (parsed.ws && parsed.ws !== activeWs && workspaces.some((w) => w.name === parsed.ws)) {
        switchProject(parsed.ws, parsed.table).finally(() => {
          if (parsed.section) setSection(parsed.section);
          applyingHashRef.current = false;
        });
      } else {
        if (parsed.table) setSelectedTable(parsed.table);
        if (parsed.section) setSection(parsed.section);
        window.setTimeout(() => {
          applyingHashRef.current = false;
        }, 0);
      }
    };
    window.addEventListener('hashchange', onHashChange);
    return () => window.removeEventListener('hashchange', onHashChange);
  }, [activeWs, workspaces]);

  async function loadWorkspaces(selectName?: string) {
    const list = await api.listWorkspaces();
    setWorkspaces(list);
    const hashRoute = parseRouteHash();
    const chosen = selectName ?? activeWs ?? hashRoute.ws ?? list[0]?.name ?? null;
    if (chosen && list.some((w) => w.name === chosen)) {
      await switchProject(chosen, chosen === hashRoute.ws ? hashRoute.table : undefined);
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
    // Strictly clear previous project state first so nothing ever bleeds across projects
    setActiveWs(name);
    setSchema(null);
    setConfig(null);
    setSavedConfig(null);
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
        if (!me.authenticated && me.authMode === 'oidc') {
          return;
        }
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
        title: `Switched persona`,
        message: `Active as ${updated.user?.displayName ?? email} (${updated.user?.appAdmin ? 'APP_ADMIN' : updated.user?.groups?.[0] ?? 'USER'})`,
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
      if (version != null) setProjectVersion(version);
      setYamlText(freshYaml);
      setSavedYamlText(freshYaml);
      setSchema(await api.getSchema(activeWs));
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
      if (version != null) setProjectVersion(version);
      setYamlText(freshYaml);
      setSavedYamlText(freshYaml);
      setSchema(await api.getSchema(activeWs));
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

  function openLiveDb(dsId?: string, dialect?: DialectType) {
    setDbTargetDs(dsId);
    setDbDiscoveredSchemas([]);
    setDbDiscoveredTables([]);
    const dsCfg = schema?.dataSources.find((d) => d.id === dsId);
    setDbSelectedTables(dsCfg?.includeTables ?? []);
    if (dsCfg?.jdbcUrl) {
      setDbUrl(dsCfg.jdbcUrl);
      const isLocalDemo = dsCfg.jdbcUrl.includes('sdg-postgres') || dsCfg.jdbcUrl.includes('sdg-mysql');
      setDbUser(isLocalDemo ? 'sdg' : '');
      setDbPass(isLocalDemo ? 'sdg_dev_password' : '');
      setDbSchemas((dsCfg.schemas ?? []).join(', '));
    } else if (dialect === 'POSTGRESQL') {
      setDbUrl('jdbc:postgresql://sdg-postgres:5432/sdg_demo');
      setDbUser('sdg');
      setDbPass('sdg_dev_password');
      setDbSchemas('shop');
    } else if (dialect === 'MYSQL') {
      setDbUrl('jdbc:mysql://sdg-mysql:3306/sdg_analytics?allowPublicKeyRetrieval=true&useSSL=false');
      setDbUser('sdg');
      setDbPass('sdg_dev_password');
      setDbSchemas('sdg_analytics');
    } else if (dialect === 'SQL_SERVER') {
      setDbUrl('jdbc:sqlserver://sdg-mssql:1433;databaseName=master;encrypt=false');
      setDbUser('sa');
      setDbPass('');
      setDbSchemas('dbo');
    } else if (dialect === 'DB2_ZOS' || dialect === 'DB2_LUW') {
      setDbUrl('jdbc:db2://host:50000/DBNAME');
      setDbUser('db2inst1');
      setDbPass('');
      setDbSchemas('CORE');
    } else {
      setDbUrl('');
      setDbUser('');
      setDbPass('');
      setDbSchemas('');
    }
    setDbModalOpen(true);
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
    notifications.show({ title: 'Reloaded from DDLs', message: 'Cleared live DB cache and restored DDL schema', color: 'indigo' });
  }

  async function handleDiscoverSchemas() {
    if (!dbUrl.trim()) return;
    setDbDiscovering(true);
    const dsDialect = schema?.dataSources.find((d) => d.id === dbTargetDs)?.dialect ?? config?.dialect;
    try {
      const res = await api.discoverSchemas({
        jdbcUrl: dbUrl,
        username: dbUser,
        password: dbPass,
        dialect: dsDialect,
      });
      if (res.error) {
        notifications.show({ title: 'Discovery failed', message: res.error, color: 'red' });
      } else {
        setDbDiscoveredSchemas(res.items);
        notifications.show({
          title: 'Schemas discovered',
          message: `Found ${res.items.length} schema(s) on target database`,
          color: 'indigo',
        });
      }
    } catch (e) {
      notifications.show({ title: 'Discovery failed', message: String(e), color: 'red' });
    } finally {
      setDbDiscovering(false);
    }
  }

  async function handleDiscoverTables() {
    if (!dbUrl.trim()) return;
    setDbDiscovering(true);
    const dsDialect = schema?.dataSources.find((d) => d.id === dbTargetDs)?.dialect ?? config?.dialect;
    const schemasList = dbSchemas
      .split(',')
      .map((s) => s.trim())
      .filter(Boolean);
    try {
      const res = await api.discoverTables({
        jdbcUrl: dbUrl,
        username: dbUser,
        password: dbPass,
        dialect: dsDialect,
        schemas: schemasList,
      });
      if (res.error) {
        notifications.show({ title: 'Table discovery failed', message: res.error, color: 'red' });
      } else {
        setDbDiscoveredTables(res.items);
        notifications.show({
          title: 'Tables discovered',
          message: `Found ${res.items.length} table(s). Leave filter empty to introspect all, or pick a subset.`,
          color: 'indigo',
        });
      }
    } catch (e) {
      notifications.show({ title: 'Table discovery failed', message: String(e), color: 'red' });
    } finally {
      setDbDiscovering(false);
    }
  }

  async function handleLiveDbAction(mode: 'test' | 'introspect' | 'profile') {
    if (!activeWs) return;
    setDbBusy(true);
    const schemasList = dbSchemas
      .split(',')
      .map((s) => s.trim())
      .filter(Boolean);
    const dsDialect =
      schema?.dataSources.find((d) => d.id === dbTargetDs)?.dialect ?? config?.dialect;

    try {
      if (mode === 'test') {
        const res = await api.testDb({ jdbcUrl: dbUrl, username: dbUser, password: dbPass, dialect: dsDialect });
        notifications.show({
          title: res.connected ? 'Connection OK' : 'Connection Failed',
          message: res.connected ? `${res.productName} ${res.productVersion}` : res.error ?? 'Failed',
          color: res.connected ? 'teal' : 'red',
        });
      } else if (mode === 'introspect') {
        const res = await api.introspectLiveDb(activeWs, {
          jdbcUrl: dbUrl,
          username: dbUser,
          password: dbPass,
          dialect: dsDialect,
          schemas: schemasList,
          dataSourceId: dbTargetDs,
          includeTables: dbSelectedTables,
        });
        if (res.diff?.hasChanges) setDriftDiff(res.diff);
        setDbModalOpen(false);
        await refreshActiveProject();
        notifications.show({ title: 'Introspected Live DB', message: `Found ${res.tables.length} tables`, color: 'teal' });
      } else {
        await api.profileLiveDb(activeWs, {
          jdbcUrl: dbUrl,
          username: dbUser,
          password: dbPass,
          dialect: dsDialect,
          schemas: schemasList,
          dataSourceId: dbTargetDs,
          includeTables: dbSelectedTables,
        });
        setDbModalOpen(false);
        await refreshActiveProject();
        notifications.show({
          title: 'Privacy-Safe Profiling Complete',
          message: 'Auto-suggested code sets, ranges & null rates saved to project YAML',
          color: 'teal',
        });
      }
    } catch (e) {
      notifications.show({ title: 'Database error', message: String(e), color: 'red' });
    } finally {
      setDbBusy(false);
    }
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
  const isConfigDirty = config != null && savedConfig != null && JSON.stringify(config) !== JSON.stringify(savedConfig);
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

  // Global Cmd+S / Ctrl+S save shortcut & browser tab-close guard when unsaved changes exist
  const hasUnsaved = canEditActive && (isConfigDirty || isYamlDirty);
  useEffect(() => {
    if (!hasUnsaved) return;
    const onKeyDown = (e: KeyboardEvent) => {
      if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === 's') {
        e.preventDefault();
        void handleGlobalSave();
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
  }, [hasUnsaved, config, yamlText, section, activeWs, projectVersion]);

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

  // Group project dropdown cleanly into "My Projects" and "Sample Projects"
  const myProjects = workspaces.filter((w) => !w.sample).map((w) => ({ value: w.name, label: w.name }));
  const sampleProjects = workspaces.filter((w) => w.sample).map((w) => ({ value: w.name, label: `${w.name} (Sample)` }));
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

  // OIDC Sign-In Gate (Server-Side BFF: zero MSAL / zero tokens in browser JS)
  if (authLoaded && authMe?.authMode === 'oidc' && !authMe.authenticated) {
    return (
      <Center h="100vh" p="md">
        <Paper withBorder shadow="md" radius="lg" p="xl" maw={440} w="100%">
          <Stack gap="md" align="center" ta="center">
            <ThemeIcon size={52} radius="md" color="indigo" variant="filled">
              <Layers size={28} />
            </ThemeIcon>
            <Stack gap={4}>
              <Title order={3}>{appBrandName}</Title>
              <Text size="sm" c="dimmed">
                Enterprise Synthetic Data Generation &amp; PII Masking Platform
              </Text>
            </Stack>
            <Alert color="indigo" variant="light" w="100%" ta="left">
              <Text size="xs">
                Sign in with your organization identity provider (<strong>{authMe.providerName}</strong>).
                Sessions use server-side <Code fz="11px">HttpOnly</Code> cookies with zero tokens stored in
                browser JavaScript.
              </Text>
            </Alert>
            <Button
              component="a"
              href={authMe.loginUrl ?? '/oauth2/authorization/sdg'}
              fullWidth
              size="md"
              color="indigo"
              leftSection={<LogIn size={16} />}
            >
              Sign in with {authMe.providerName}
            </Button>
          </Stack>
        </Paper>
      </Center>
    );
  }

  // Capability-Driven Authorization (PBAC): permissions come directly from the server
  // (WorkspaceSummary.myPermissions + /api/auth/me globalPermissions) — zero role-hierarchy math in React.
  const activeUserRole = authMe?.user?.appAdmin ? 'APP_ADMIN' : activeSummary?.myRole ?? 'VIEWER';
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
      <AppShell.Header>
        <Group h="100%" px="md" justify="space-between" wrap="nowrap" gap="md">
          <Group gap="sm" wrap="nowrap" style={{ minWidth: 0 }}>
            <Tooltip label={`Go to ${appBrandName} Home`} withArrow>
              <UnstyledButton
                onClick={() => navigateTo('sources')}
                aria-label={`Go to ${appBrandName} Home`}
                style={{ borderRadius: 6, padding: '2px 4px', cursor: 'pointer' }}
              >
                <Group gap="xs" wrap="nowrap">
                  <ThemeIcon size="md" radius="md" color="indigo" variant="filled">
                    <Layers size={16} />
                  </ThemeIcon>
                  <Title order={4} style={{ whiteSpace: 'nowrap' }}>
                    {appBrandName}
                  </Title>
                </Group>
              </UnstyledButton>
            </Tooltip>

            <Divider orientation="vertical" my="sm" />

            <Group gap="xs" wrap="nowrap">
              <FolderKanban size={15} opacity={0.65} />
              <Select
                size="xs"
                w={235}
                comboboxProps={{ width: 330, position: 'bottom-start' }}
                placeholder="Choose project"
                aria-label="Active project"
                data={projectSelectData}
                value={activeWs}
                renderOption={({ option }) => {
                  const ws = workspaces.find((w) => w.name === option.value);
                  const roleLabel = authMe?.user?.appAdmin ? 'APP_ADMIN' : ws?.myRole;
                  return (
                    <Group justify="space-between" wrap="nowrap" gap="xs" w="100%">
                      <Text size="xs" truncate>
                        {option.label}
                      </Text>
                      {!openAuthMode && roleLabel && (
                        <Badge size="xs" variant="light" color={roleBadgeColor(roleLabel)} style={{ flexShrink: 0 }}>
                          {roleLabel}
                        </Badge>
                      )}
                    </Group>
                  );
                }}
                onChange={(v) => {
                  if (v && v !== activeWs) switchProject(v);
                }}
              />
              {activeSummary?.sample && (
                <Badge size="xs" color="gray" variant="light">
                  Sample
                </Badge>
              )}
              {isMultiDs && (
                <Badge size="xs" color="gray" variant="default">
                  {dataSources.length} DBs
                </Badge>
              )}
              {activeWs && projectVersion != null && (
                <Tooltip label={`Open version history (${storageEngine})`}>
                  <Badge
                    size="xs"
                    color="gray"
                    variant="default"
                    style={{ cursor: 'pointer' }}
                    leftSection={<History size={10} />}
                    onClick={() => {
                      setYamlInitialTab('history');
                      navigateTo('yaml', { pushHistory: true });
                    }}
                  >
                    v{projectVersion}
                  </Badge>
                </Tooltip>
              )}
            </Group>
          </Group>

          <Group gap="xs" wrap="nowrap" style={{ flexShrink: 0 }}>
            <Button
              size="xs"
              variant="default"
              w={225}
              justify="space-between"
              leftSection={<Search size={13} opacity={0.65} />}
              rightSection={<Kbd size="xs">⌘K</Kbd>}
              styles={{ label: { flex: 1, textAlign: 'left', fontWeight: 400, color: 'var(--mantine-color-dimmed)' } }}
              onClick={() => {
                setCmdQuery('');
                setCmdOpen(true);
              }}
            >
              Jump to table or page...
            </Button>
            {activeWs && canEditActive && (schema?.tables.length ?? 0) > 0 && (
              <Tooltip label="Analyze tables, constraints & relationships to auto-suggest realistic rules">
                <Button
                  size="xs"
                  variant="default"
                  leftSection={<Sparkles size={13} color="var(--mantine-color-indigo-6)" />}
                  onClick={handleOpenSmartRules}
                >
                  Auto-Configure
                </Button>
              </Tooltip>
            )}
            {canCreateProjects && (
              <Button size="xs" variant="filled" color="indigo" leftSection={<Plus size={14} />} onClick={() => setNewWsOpen(true)}>
                New Project
              </Button>
            )}
            {authMe && authMe.authMode !== 'none' && authMe.user && (
              <Menu position="bottom-end" shadow="md" width={300}>
                <Menu.Target>
                  <Button
                    size="xs"
                    variant={section === 'admin' ? 'light' : 'default'}
                    color={section === 'admin' ? 'indigo' : undefined}
                    px={8}
                    leftSection={
                      <Avatar size={18} radius="xl" color={roleBadgeColor(activeUserRole)}>
                        {(authMe.user.displayName || authMe.user.email).slice(0, 1).toUpperCase()}
                      </Avatar>
                    }
                    rightSection={<ChevronDown size={12} opacity={0.6} />}
                  >
                    <Text size="xs" fw={500} maw={120} truncate>
                      {authMe.user.displayName}
                    </Text>
                  </Button>
                </Menu.Target>
                <Menu.Dropdown>
                  <Paper px="sm" py={8} style={{ background: 'transparent' }}>
                    <Group justify="space-between" wrap="nowrap" gap="xs">
                      <Text size="xs" fw={700} truncate>
                        {authMe.user.displayName}
                      </Text>
                      <Badge size="xs" variant="light" color={roleBadgeColor(activeUserRole)} style={{ flexShrink: 0 }}>
                        {activeUserRole}
                      </Badge>
                    </Group>
                    <Text size="11px" c="dimmed" truncate>
                      {authMe.user.email} · {authMe.authMode === 'dev' ? 'DEV ROLE MODE' : authMe.providerName}
                    </Text>
                  </Paper>
                  <Menu.Divider />
                  {authMe.authMode === 'dev' && authMe.devPersonas.length > 0 && (
                    <>
                      <Menu.Label>Switch Dev Persona (Matches Keycloak Realm)</Menu.Label>
                      {authMe.devPersonas.map((p) => {
                        const isActive = p.email.toLowerCase() === authMe.user?.email.toLowerCase();
                        return (
                          <Menu.Item
                            key={p.id}
                            leftSection={<UserCheck size={14} opacity={isActive ? 1 : 0.45} />}
                            rightSection={
                              <Badge size="xs" variant={isActive ? 'filled' : 'light'} color={roleBadgeColor(p.roleBadge)}>
                                {p.roleBadge}
                              </Badge>
                            }
                            onClick={() => handleSwitchDevPersona(p.email)}
                          >
                            <Text size="xs" fw={isActive ? 700 : 500}>
                              {p.displayName}
                            </Text>
                            <Text size="10px" c="dimmed" lineClamp={1}>
                              {p.email}
                            </Text>
                          </Menu.Item>
                        );
                      })}
                      <Menu.Divider />
                    </>
                  )}
                  {authMe.user.canAccessAdminPortal && (
                    <Menu.Item leftSection={<ShieldCheck size={14} />} onClick={() => setSection('admin')}>
                      {authMe.user.appAdmin ? 'Platform Admin Portal' : 'Project Admin Portal'}
                    </Menu.Item>
                  )}
                  {authMe.user.canManageApiTokens && (
                    <Menu.Item leftSection={<KeyRound size={14} />} onClick={() => setAccessOpen(true)}>
                      CI/CD API Tokens
                    </Menu.Item>
                  )}
                  {authMe.authMode === 'oidc' && (
                    <>
                      <Menu.Divider />
                      <Menu.Item color="red" leftSection={<LogOut size={14} />} onClick={handleLogout}>
                        Sign Out
                      </Menu.Item>
                    </>
                  )}
                </Menu.Dropdown>
              </Menu>
            )}
            <Divider orientation="vertical" my="xs" />
            <ActionIcon variant="default" onClick={() => toggleColorScheme()} aria-label="Toggle theme">
              {colorScheme === 'dark' ? <Sun size={16} /> : <Moon size={16} />}
            </ActionIcon>
          </Group>
        </Group>
      </AppShell.Header>

      <AppShell.Navbar p="sm">
        <div
          className={`sdg-sidebar-resizer${resizingSidebar ? ' sdg-sidebar-resizer--active' : ''}`}
          title="Drag to resize sidebar"
          onMouseDown={handleStartSidebarResize}
        />
        <Stack gap="sm" h="100%" justify="space-between">
          <Stack gap={4}>
            <Text size="11px" fw={600} c="dimmed" tt="uppercase" px={8} pt={2} pb={2} style={{ letterSpacing: '0.04em' }}>
              Project
            </Text>
            <NavLink
              active={section === 'sources' || section === 'rules'}
              label="Schema"
              leftSection={<Database size={15} />}
              rightSection={
                <Badge size="xs" variant="light" color="gray">
                  {schema?.tables.length ?? 0}
                </Badge>
              }
              onClick={() => navigateTo('sources')}
            />
            {section === 'rules' && activeTableDef && (
              <Paper
                ml={14}
                px={8}
                py={5}
                radius="sm"
                withBorder
                style={{
                  borderLeft: '2px solid var(--mantine-color-indigo-6)',
                  background: 'var(--sdg-surface-subtle)',
                }}
              >
                <Group gap={6} wrap="nowrap">
                  <Table2 size={12} color="var(--mantine-color-indigo-6)" style={{ flexShrink: 0 }} />
                  <Text size="xs" fw={500} truncate>
                    {activeTableDef.id.name}
                  </Text>
                </Group>
              </Paper>
            )}
            <NavLink
              active={section === 'diagram'}
              label="Graph"
              leftSection={<GitBranch size={15} />}
              onClick={() => navigateTo('diagram')}
            />
            <NavLink
              active={section === 'business-rules'}
              label="Rules"
              leftSection={<ShieldCheck size={15} />}
              rightSection={
                countProjectBusinessRules(config) > 0 ? (
                  <Badge size="xs" variant="light" color="gray">
                    {countProjectBusinessRules(config)}
                  </Badge>
                ) : null
              }
              onClick={() => navigateTo('business-rules')}
            />
            <NavLink
              active={section === 'templates'}
              label="Templates"
              leftSection={<SlidersHorizontal size={15} />}
              rightSection={
                Object.keys(config?.templates ?? {}).length +
                  (config?.assertions?.length ?? 0) +
                  (config?.invariants?.length ?? 0) >
                0 ? (
                  <Badge size="xs" variant="light" color="gray">
                    {Object.keys(config?.templates ?? {}).length +
                      (config?.assertions?.length ?? 0) +
                      (config?.invariants?.length ?? 0)}
                  </Badge>
                ) : null
              }
              onClick={() => navigateTo('templates')}
            />
            <NavLink
              active={section === 'yaml'}
              label="Integrate"
              leftSection={<FileCode2 size={15} />}
              onClick={() => {
                setYamlInitialTab('yaml');
                navigateTo('yaml');
              }}
            />
            <NavLink
              active={section === 'runs'}
              label="Runs"
              leftSection={<Play size={15} />}
              rightSection={
                projectRunCount > 0 ? (
                  <Badge size="xs" color="gray" variant="light">
                    {projectRunCount}
                  </Badge>
                ) : null
              }
              onClick={() => navigateTo('runs')}
            />
            <NavLink
              active={section === 'copy-mask'}
              label="Migrate"
              leftSection={<ShieldAlert size={15} />}
              rightSection={
                Object.values(config?.masking?.tables ?? {}).reduce((s, c) => s + Object.keys(c ?? {}).length, 0) > 0 ? (
                  <Badge size="xs" color="orange" variant="light">
                    {Object.values(config?.masking?.tables ?? {}).reduce((s, c) => s + Object.keys(c ?? {}).length, 0)} PII
                  </Badge>
                ) : null
              }
              onClick={() => navigateTo('copy-mask')}
            />
            <NavLink
              active={section === 'settings'}
              label="Settings"
              leftSection={<Settings size={15} />}
              onClick={() => {
                setSettingsInitialTab('general');
                navigateTo('settings');
              }}
            />
          </Stack>
        </Stack>
      </AppShell.Navbar>

      <AppShell.Main>
        <ErrorBoundary scopeLabel={section} resetKey={`${activeWs ?? ''}::${section}::${selectedTable ?? ''}`}>
        {/* Context Breadcrumb, Back Navigation & Instant Table Switcher Bar */}
        {activeWs && section !== 'admin' && (navHistory.length > 0 || section === 'rules') && (
          <Group
            justify="space-between"
            wrap="wrap"
            gap="xs"
            px="sm"
            py={6}
            mb="sm"
            style={{
              borderRadius: 8,
              background: 'var(--mantine-color-default)',
              border: '1px solid var(--mantine-color-default-border)',
            }}
          >
            <Group gap="sm" wrap="wrap">
              <Button
                size="compact-xs"
                variant="light"
                color="indigo"
                leftSection={<ArrowLeft size={12} />}
                onClick={() => {
                  if (navHistory.length > 0) handleGoBack();
                  else navigateTo('sources');
                }}
              >
                Back to {navHistory.length > 0 ? navHistory[navHistory.length - 1].label : 'Schema'}
              </Button>
              <Breadcrumbs separator="/" fz="xs">
                <UnstyledButton onClick={() => navigateTo('sources')}>
                  <Text size="xs" c="dimmed" fw={500}>
                    {activeWs}
                  </Text>
                </UnstyledButton>
                {section === 'rules' && (
                  <UnstyledButton onClick={() => navigateTo('sources')}>
                    <Text size="xs" c="dimmed" fw={500}>
                      Tables
                    </Text>
                  </UnstyledButton>
                )}
                {section === 'rules' && (schema?.tables.length ?? 0) > 1 ? (
                  <Select
                    size="xs"
                    w={210}
                    searchable
                    aria-label="Switch active table"
                    data={(schema?.tables ?? []).map((t) => ({
                      value: formatTableId(t.id),
                      label: formatSqlTableName(t.id),
                    }))}
                    value={selectedTable}
                    onChange={(v) => {
                      if (v) navigateTo('rules', { table: v, focusSection: null, pushHistory: false });
                    }}
                  />
                ) : (
                  <Text size="xs" fw={600}>
                    {describeView(section, selectedTable)}
                  </Text>
                )}
              </Breadcrumbs>
            </Group>
            {section === 'rules' && (
              <Button
                size="compact-xs"
                variant="subtle"
                color="gray"
                leftSection={<ShieldCheck size={12} />}
                onClick={() => navigateTo('business-rules')}
              >
                All Business Rules
              </Button>
            )}
          </Group>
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
            onBackToWorkspace={() => setSection('sources')}
            onOpenProject={async (projName) => {
              await switchProject(projName);
              setSection('sources');
            }}
            onWorkspacesChanged={async (selectName) => {
              await loadWorkspaces(selectName);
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
                          1. Upload DDLs or Connect Live DB below → 2. Click Auto-Configure Rules → 3. Generate SQL or load directly into your DBs.
                        </Text>
                      </div>
                      <Group gap="xs">
                        <Badge size="sm" color={schema.tables.length > 0 ? 'teal' : 'indigo'} variant="light">
                          {schema.tables.length > 0 ? `✓ ${schema.tables.length} tables loaded` : '1. Load schema'}
                        </Badge>
                        {schema.tables.length > 0 && (
                          <Button size="xs" variant="default" leftSection={<Sparkles size={13} />} onClick={handleOpenSmartRules}>
                            2. Auto-Configure Rules
                          </Button>
                        )}
                        {schema.tables.length > 0 && (
                          <Button size="xs" variant="filled" color="indigo" leftSection={<Play size={13} />} onClick={() => setSection('runs')}>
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
                  onRefresh={refreshActiveProject}
                  onOpenUploadDdl={openUploadDdl}
                  onOpenLiveDb={openLiveDb}
                  onOpenZeroPiiProfiler={() => setProfilerModalOpen(true)}
                  onOpenAutoPii={() => setPiiModalOpen(true)}
                  onOpenScopeModal={openProjectScopeModal}
                  onSelectTable={(fq, focusSec) =>
                    navigateTo('rules', { table: fq, focusSection: focusSec ?? null, pushHistory: true })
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
                onSelectTable={(fq) => navigateTo('rules', { table: fq, pushHistory: true })}
                onMappingCreated={refreshActiveProject}
                onOpenScopeModal={openProjectScopeModal}
              />
            )}

            {section === 'business-rules' && (
              <BusinessRulesOverview
                workspace={activeWs}
                schema={schema}
                config={config}
                isDirty={isConfigDirty}
                canEdit={canEditActive}
                onConfigChange={setConfig}
                onSaveConfig={handleSaveConfig}
                onRevertConfig={handleRevertConfig}
                onJumpToTable={(fq, focusSec) =>
                  navigateTo('rules', { table: fq, focusSection: focusSec ?? null, pushHistory: true })
                }
              />
            )}

            {section === 'templates' && (
              <TemplatesView
                schema={schema}
                config={config}
                isDirty={isConfigDirty}
                canEdit={canEditActive}
                onConfigChange={setConfig}
                onSaveConfig={handleSaveConfig}
                onRevertConfig={handleRevertConfig}
                onOpenBusinessRules={() => navigateTo('business-rules', { pushHistory: true })}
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
                  validationIssues={liveValidationIssues}
                  onApplyFix={handleApplyValidationFix}
                  onConfigChange={setConfig}
                  onSaveConfig={handleSaveConfig}
                  onRevertConfig={handleRevertConfig}
                  onJumpToTable={(fq, focusSec) =>
                    navigateTo('rules', { table: fq, focusSection: focusSec ?? null, pushHistory: true })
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
                onYamlChange={setYamlText}
                onRevertYaml={handleRevertYaml}
                onSaveYaml={handleSaveYaml}
                onRestored={async () => {
                  await refreshActiveProject();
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
                onSaveDraft={() => handleSaveConfig(config)}
                validationIssues={liveValidationIssues}
                onApplyFix={handleApplyValidationFix}
                onRunCountChange={setProjectRunCount}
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
                onConfigChange={setConfig}
                onSaveConfig={handleSaveConfig}
                onRevertConfig={handleRevertConfig}
                onRunCreated={() => {
                  api.listWorkspaceRuns(activeWs).then((list) => setProjectRunCount(list.length)).catch(() => {});
                }}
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
                onConfigChange={setConfig}
                onSaveConfig={handleSaveConfig}
                onRevertConfig={handleRevertConfig}
                onRenamed={async (newName) => {
                  await loadWorkspaces(newName);
                }}
                onCloned={async (clonedName) => {
                  await loadWorkspaces(clonedName);
                  navigateTo('sources');
                }}
                onImportZip={handleImportZip}
                onRequestDelete={() => setDeleteWsOpen(true)}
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
              <Button leftSection={<Plus size={15} />} onClick={() => setNewWsOpen(true)}>
                Create Your First Project
              </Button>
            )}
          </Stack>
        )}
        </Suspense>
        </ErrorBoundary>

        {/* Sticky Unsaved Changes Bar — never scrolls out of sight; supports Cmd+S / Ctrl+S */}
        {hasUnsaved && activeWs && section !== 'admin' && (
          <Paper
            withBorder
            shadow="md"
            radius="md"
            px="md"
            py="xs"
            mt="md"
            style={{
              position: 'sticky',
              bottom: 12,
              zIndex: 150,
              borderColor: 'var(--mantine-color-indigo-5)',
              background: 'var(--mantine-color-body)',
            }}
          >
            <Group justify="space-between" wrap="wrap" gap="xs">
              <Group gap="xs">
                <Badge color="orange" variant="filled" size="sm">
                  Unsaved Changes
                </Badge>
                <Text size="xs" c="dimmed">
                  {section === 'yaml' && isYamlDirty
                    ? `You have unsaved edits in sdg-project.yaml for ${activeWs}.`
                    : `You have unsaved rule changes in ${activeWs}.`}
                </Text>
              </Group>
              <Group gap="xs">
                <Button
                  size="xs"
                  variant="light"
                  color="red"
                  leftSection={<RotateCcw size={13} />}
                  onClick={() => {
                    if (section === 'yaml' && isYamlDirty) handleRevertYaml();
                    else handleRevertConfig();
                  }}
                >
                  Discard Changes
                </Button>
                <Button
                  size="xs"
                  color="indigo"
                  leftSection={<Save size={13} />}
                  rightSection={<Kbd size="xs">⌘S</Kbd>}
                  loading={globalSaving}
                  onClick={() => void handleGlobalSave()}
                >
                  Save Changes
                </Button>
              </Group>
            </Group>
          </Paper>
        )}
      </AppShell.Main>

      {/* Manage Project Table Scope Modal (for large 100-1000+ table schemas) */}
      <Modal
        opened={scopeModalOpen}
        onClose={() => setScopeModalOpen(false)}
        size="lg"
        title="Manage Project Table Scope"
      >
        <Stack gap="md">
          <Alert color="indigo" variant="light" py={8}>
            <Text size="xs">
              Pick the core tables your project actually uses (e.g., 30 tables out of a 1,000-table schema). The <b>Sidebar</b>, <b>ER Schema Map</b>, <b>Generate &amp; Runs</b>, and <b>Copy &amp; Mask</b> will default to your project scope while letting you toggle to <b>+ FK Dependencies</b> or <b>All Tables</b> anytime.
            </Text>
          </Alert>

          <MultiSelect
            label={`Core Project Tables (${scopeDraft.length} selected of ${schema?.tables.length ?? 0})`}
            placeholder="Leave empty to include all tables..."
            searchable
            clearable
            maxDropdownHeight={280}
            data={(schema?.tables ?? []).map((t) => formatTableId(t.id))}
            value={scopeDraft}
            onChange={setScopeDraft}
          />

          {scopeDraft.length > 0 && schema && (() => {
            const preview = resolveProjectScope(schema.tables, scopeDraft);
            return (
              <Group gap="xs">
                <Badge size="sm" color="indigo" variant="filled">
                  {preview.coreIds.size} Core Project Tables
                </Badge>
                {preview.fkDepIds.size > 0 && (
                  <Badge size="sm" color="teal" variant="light">
                    +{preview.fkDepIds.size} Auto-Resolved FK Parent{preview.fkDepIds.size === 1 ? '' : 's'}
                  </Badge>
                )}
                <Badge size="sm" color="gray" variant="light">
                  {schema.tables.length - preview.corePlusFkIds.size} Hidden by Default
                </Badge>
              </Group>
            );
          })()}

          <Group justify="space-between" mt="xs">
            <Button variant="subtle" size="xs" color="gray" onClick={() => setScopeDraft([])}>
              Clear Scope (Show All)
            </Button>
            <Group gap="xs">
              <Button variant="default" size="xs" onClick={() => setScopeModalOpen(false)}>
                Cancel
              </Button>
              <Button color="indigo" size="xs" loading={savingScope} onClick={handleSaveProjectScope}>
                Save Project Scope
              </Button>
            </Group>
          </Group>
        </Stack>
      </Modal>

      {/* Delete Project Confirmation Modal */}
      <Modal opened={deleteWsOpen} onClose={() => setDeleteWsOpen(false)} title="Delete Project">
        <Stack gap="sm">
          <Alert color="red" icon={<AlertTriangle size={16} />} title="Permanent Action">
            Are you sure you want to permanently delete project <b>{activeWs}</b> along with its saved DDLs, column rules, and configuration?
          </Alert>
          <Text size="xs" c="dimmed">
            Tip: In shared or production deployments, project deletion can be restricted via <code>SDG_ALLOW_PROJECT_DELETE=false</code> (and admin RBAC in a future release).
          </Text>
          <Group justify="flex-end" mt="xs">
            <Button variant="default" onClick={() => setDeleteWsOpen(false)}>
              Cancel
            </Button>
            <Button color="red" loading={deletingWs} leftSection={<Trash2 size={14} />} onClick={handleDeleteWorkspace}>
              Delete Project
            </Button>
          </Group>
        </Stack>
      </Modal>

      {/* New Project Modal */}
      <Modal opened={newWsOpen} onClose={() => setNewWsOpen(false)} title="Create New Project">
        <Stack gap="sm">
          <TextInput
            label="Project Name"
            placeholder="claims-platform"
            value={newWsName}
            onChange={(e) => setNewWsName(e.currentTarget.value)}
          />
          <Select
            label="Primary SQL Dialect (you can add more data sources after creation)"
            data={DIALECTS}
            value={newWsDialect}
            onChange={(v) => setNewWsDialect((v as DialectType) ?? 'DB2_ZOS')}
          />
          <Group justify="flex-end" mt="xs">
            <Button variant="default" onClick={() => setNewWsOpen(false)}>
              Cancel
            </Button>
            <Button onClick={handleCreateWorkspace} disabled={!newWsName.trim()}>
              Create Project
            </Button>
          </Group>
        </Stack>
      </Modal>

      {/* Upload / Paste DDL Modal */}
      <Modal
        opened={ddlOpen}
        onClose={() => setDdlOpen(false)}
        title={`Upload or Paste SQL DDL${ddlTargetDs ? ` (${ddlTargetDs})` : ''}`}
        size="lg"
      >
        <Stack gap="md">
          <Dropzone onDrop={handleUploadDdlFiles} accept={['text/plain', '.sql']}>
            <Group justify="center" gap="md" mih={90} style={{ pointerEvents: 'none' }}>
              <Upload size={26} />
              <div>
                <Text size="sm" fw={600}>
                  Drop DBeaver / SQL DDL files here or click to browse
                </Text>
                <Text size="xs" c="dimmed">
                  Supports DB2 z/OS, DB2 LUW, SQL Server, PostgreSQL, MySQL, and Oracle DDLs
                </Text>
              </div>
            </Group>
          </Dropzone>

          <TextInput label="Or paste DDL as filename" value={ddlPasteName} onChange={(e) => setDdlPasteName(e.currentTarget.value)} />
          <Textarea
            minRows={8}
            ff="monospace"
            placeholder="CREATE TABLE CORE.MEMBER ( ... );"
            value={ddlPasteSql}
            onChange={(e) => setDdlPasteSql(e.currentTarget.value)}
          />
          <Group justify="flex-end">
            <Button onClick={handlePasteDdl} disabled={!ddlPasteSql.trim()}>
              Parse &amp; Save DDL
            </Button>
          </Group>
        </Stack>
      </Modal>

      {/* Live DB Introspect & Privacy-Safe Auto-Profile Modal */}
      <Modal
        opened={dbModalOpen}
        onClose={() => setDbModalOpen(false)}
        title={`Connect Live Database${dbTargetDs ? ` (${dbTargetDs})` : ''}`}
        size="xl"
      >
        <Stack gap="sm">
          <TextInput label="JDBC URL" value={dbUrl} onChange={(e) => setDbUrl(e.currentTarget.value)} />
          <Group grow>
            <TextInput label="Username" autoComplete="off" value={dbUser} onChange={(e) => setDbUser(e.currentTarget.value)} />
            <PasswordInput label="Password" autoComplete="new-password" value={dbPass} onChange={(e) => setDbPass(e.currentTarget.value)} />
          </Group>

          <Stack gap={6}>
            <Group justify="space-between" align="flex-end">
              <Text size="sm" fw={500}>
                Schema Filter
              </Text>
              <Button
                size="compact-xs"
                variant="subtle"
                leftSection={<Search size={12} />}
                loading={dbDiscovering}
                disabled={!dbUrl.trim()}
                onClick={handleDiscoverSchemas}
              >
                Discover Schemas
              </Button>
            </Group>
            {dbDiscoveredSchemas.length > 0 ? (
              <MultiSelect
                searchable
                clearable
                placeholder="Pick one or more schemas (leave empty for all)"
                data={Array.from(
                  new Set([
                    ...dbDiscoveredSchemas,
                    ...dbSchemas
                      .split(',')
                      .map((s) => s.trim())
                      .filter(Boolean),
                  ])
                )}
                value={dbSchemas
                  .split(',')
                  .map((s) => s.trim())
                  .filter(Boolean)}
                onChange={(vals) => {
                  setDbSchemas(vals.join(', '));
                  setDbDiscoveredTables([]);
                }}
              />
            ) : (
              <TextInput
                placeholder="CORE, BILLING (or click Discover Schemas)"
                value={dbSchemas}
                onChange={(e) => setDbSchemas(e.currentTarget.value)}
              />
            )}
          </Stack>

          <TableScopePicker
            discoveredTables={dbDiscoveredTables}
            selectedTables={dbSelectedTables}
            onChange={setDbSelectedTables}
            onDiscoverTables={handleDiscoverTables}
            discovering={dbDiscovering}
            jdbcUrl={dbUrl}
            username={dbUser}
            password={dbPass}
            dialect={schema?.dataSources.find((d) => d.id === dbTargetDs)?.dialect ?? config?.dialect}
            schemas={dbSchemas
              .split(',')
              .map((s) => s.trim())
              .filter(Boolean)}
          />

          <Group justify="space-between" mt="sm">
            <Button variant="default" loading={dbBusy} onClick={() => handleLiveDbAction('test')}>
              Test Connection
            </Button>
            <Group gap="xs">
              <Button variant="light" loading={dbBusy} onClick={() => handleLiveDbAction('introspect')}>
                {dbSelectedTables.length > 0
                  ? `Introspect ${dbSelectedTables.length} Table${dbSelectedTables.length === 1 ? '' : 's'}`
                  : 'Introspect All Tables'}
              </Button>
              <Button color="indigo" loading={dbBusy} onClick={() => handleLiveDbAction('profile')}>
                Privacy-Safe Auto-Profile
              </Button>
            </Group>
          </Group>
        </Stack>
      </Modal>

      <Suspense fallback={null}>
        {smartModalOpen && (
          <SmartRulesModal
            opened={smartModalOpen}
            loading={smartLoading}
            applying={smartApplying}
            suggestions={smartSuggestions}
            onClose={() => setSmartModalOpen(false)}
            onApply={handleApplySmartRules}
          />
        )}

        {cmdOpen && (
          <CommandPaletteModal
            opened={cmdOpen}
            query={cmdQuery}
            activeWs={activeWs}
            tables={schema?.tables ?? []}
            workspaces={workspaces}
            actions={[
              { label: 'Schema (Sources & Tables)', group: 'Navigate', run: () => navigateTo('sources') },
              { label: 'Graph (ER Map)', group: 'Navigate', run: () => navigateTo('diagram') },
              { label: 'Rules (Business Rules & Lifecycles)', group: 'Navigate', run: () => navigateTo('business-rules') },
              { label: 'Templates & Quality Gates', group: 'Navigate', run: () => navigateTo('templates') },
              { label: 'Integrate (YAML, CI/CD, Vending API)', group: 'Navigate', run: () => { setYamlInitialTab('yaml'); navigateTo('yaml'); } },
              { label: 'Runs (Generate & History)', group: 'Navigate', run: () => navigateTo('runs') },
              { label: 'Migrate (Copy & Mask)', group: 'Navigate', run: () => navigateTo('copy-mask') },
              { label: 'Settings (Defaults, Drivers & Access)', group: 'Navigate', run: () => { setSettingsInitialTab('general'); navigateTo('settings'); } },
              { label: 'Version History & Restore', group: 'Action', run: () => { setYamlInitialTab('history'); navigateTo('yaml', { pushHistory: true }); } },
              { label: 'JDBC Drivers Manager', group: 'Action', run: () => { setSettingsInitialTab('drivers'); navigateTo('settings', { pushHistory: true }); } },
              { label: 'Access Control & API Tokens', group: 'Action', run: () => setAccessOpen(true) },
              { label: 'Manage Project Table Scope', group: 'Action', run: () => openProjectScopeModal() },
              { label: 'Auto-Configure Smart Rules', group: 'Action', run: () => handleOpenSmartRules() },
              { label: 'Zero-PII Profile (DB / CSV / profile.json)', group: 'Action', run: () => setProfilerModalOpen(true) },
              { label: 'Auto-PII Scan & Bind Rules', group: 'Action', run: () => setPiiModalOpen(true) },
              { label: 'Create New Project', group: 'Action', run: () => setNewWsOpen(true) },
            ]}
            onQueryChange={setCmdQuery}
            onClose={() => setCmdOpen(false)}
            onSelectTable={(fq) => navigateTo('rules', { table: fq, pushHistory: true })}
            onSwitchProject={switchProject}
          />
        )}

        {driftDiff !== null && (
          <SchemaDriftModal
            workspace={activeWs}
            config={config}
            canEdit={canEditActive}
            driftDiff={driftDiff}
            onApplyHealed={(nextCfg, issues, actions) => {
              setConfig(nextCfg);
              setLiveValidationIssues(issues);
              notifications.show({
                color: 'teal',
                title: 'Schema drift healed',
                message:
                  actions.length > 0
                    ? `Updated ${actions.length} draft item(s) — click Save to persist.`
                    : 'No orphaned rules needed changes.',
              });
            }}
            onClose={() => setDriftDiff(null)}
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
              setConfig(nextCfg);
              setLiveValidationIssues(issues);
              notifications.show({ color: 'teal', title: 'Profile applied to draft', message: summary });
            }}
            onClose={() => setProfilerModalOpen(false)}
          />
        )}

        {activeWs && config && schema && piiModalOpen && (
          <AutoPiiModal
            opened={piiModalOpen}
            workspace={activeWs}
            config={config}
            canEdit={canEditActive}
            onApplyDraft={(nextCfg, issues, summary) => {
              setConfig(nextCfg);
              setLiveValidationIssues(issues);
              notifications.show({ color: 'teal', title: 'PII rules applied to draft', message: summary });
            }}
            onClose={() => setPiiModalOpen(false)}
          />
        )}

        {accessOpen && (
          <AccessControlModal
            opened={accessOpen}
            workspace={activeWs}
            authMe={authMe}
            onClose={() => setAccessOpen(false)}
          />
        )}
      </Suspense>

      <Modal
        opened={conflictState !== null}
        onClose={() => setConflictState(null)}
        title={
          <Group gap="xs">
            <AlertTriangle size={16} color="var(--mantine-color-orange-6)" />
            <Text fw={700} size="sm">
              Concurrent Edit Conflict (409)
            </Text>
          </Group>
        }
      >
        <Stack gap="sm">
          <Alert color="orange" variant="light">
            {conflictState?.message}
          </Alert>
          <Text size="xs" c="dimmed">
            Another tab or teammate saved version{' '}
            <strong>v{conflictState?.currentVersion ?? '?'}</strong> while you were editing. Reload the
            latest version to avoid overwriting their work, or force-save your local changes on top.
          </Text>
          <Group justify="flex-end" gap="xs" mt="xs">
            <Button
              size="xs"
              variant="default"
              onClick={async () => {
                setConflictState(null);
                await refreshActiveProject();
                notifications.show({
                  title: 'Reloaded latest version',
                  message: 'Your workspace is now synced with the newest saved revision.',
                  color: 'indigo',
                });
              }}
            >
              Reload Latest
            </Button>
            <Button
              size="xs"
              color="orange"
              onClick={async () => {
                const pending = conflictState;
                setConflictState(null);
                if (!pending) return;
                if (pending.pendingKind === 'config' && pending.pendingConfig) {
                  await handleSaveConfig(pending.pendingConfig, true);
                  notifications.show({ title: 'Force-saved changes', message: 'Saved as a new revision.', color: 'orange' });
                } else if (pending.pendingKind === 'yaml') {
                  await handleSaveYaml(true);
                }
              }}
            >
              Overwrite Anyway
            </Button>
          </Group>
        </Stack>
      </Modal>
    </AppShell>
    </AuthzProvider>
  );
}
