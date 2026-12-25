import { type MutableRefObject, useCallback, useEffect, useRef, useState } from 'react';
import type { BusinessRuleSectionId } from '../components/BusinessRulesPanel';
import type { SettingsViewTab } from '../components/ProjectSettingsView';
import type { RulesAndGatesTab } from '../components/RulesAndGatesView';
import type { YamlViewTab } from '../components/YamlCiCdView';
import {
  type AuthMeResponse,
  formatSqlTableName,
  formatTableId,
  type SchemaResponse,
  type WorkspaceSummary,
} from '../types';
import { buildRoutePath, type NavSection, parseRoute, SECTION_LABELS } from '../utils/routing';

export interface NavEntry {
  section: NavSection;
  table: string | null;
  label: string;
}

interface UseWorkspaceNavigationOptions {
  activeWs: string | null;
  workspaces: WorkspaceSummary[];
  schema: SchemaResponse | null;
  preferredTableRef: MutableRefObject<string | undefined>;
  authLoaded: boolean;
  authMe: AuthMeResponse | null;
  appBrandName: string;
  hasUnsaved: boolean;
  undoCount: number;
  onSwitchProject: (name: string, preferredTable?: string) => Promise<void>;
  onGlobalSave: (section: NavSection) => Promise<void>;
  onUndoDraft: () => void;
  onToggleCommandPalette: () => void;
}

function isEditableTarget(target: EventTarget | null): boolean {
  const el = target as HTMLElement | null;
  if (!el) return false;
  return (
    el.tagName === 'INPUT' ||
    el.tagName === 'TEXTAREA' ||
    el.tagName === 'SELECT' ||
    el.isContentEditable ||
    Boolean(el.closest('.cm-content'))
  );
}

const VALID_YAML_TABS = new Set<YamlViewTab>(['yaml', 'cicd', 'webhooks', 'history']);

function resolveInitialSection(): NavSection {
  const sec = parseRoute().section ?? 'sources';
  return sec === 'templates' ? 'business-rules' : sec;
}

function resolveInitialRulesTab(): RulesAndGatesTab {
  const parsed = parseRoute();
  if (parsed.tab === 'gates') return 'gates';
  return parsed.tab === 'templates' || parsed.section === 'templates' ? 'templates' : 'rules';
}

function resolveInitialYamlTab(): YamlViewTab {
  const parsed = parseRoute();
  if (parsed.section === 'yaml' && parsed.tab && VALID_YAML_TABS.has(parsed.tab as YamlViewTab)) {
    return parsed.tab as YamlViewTab;
  }
  return 'yaml';
}

export function useWorkspaceNavigation({
  activeWs,
  workspaces,
  schema,
  preferredTableRef,
  authLoaded,
  authMe,
  appBrandName,
  hasUnsaved,
  undoCount,
  onSwitchProject,
  onGlobalSave,
  onUndoDraft,
  onToggleCommandPalette,
}: UseWorkspaceNavigationOptions) {
  const [selectedTable, setSelectedTable] = useState<string | null>(() => parseRoute().table ?? null);
  const [focusRuleSection, setFocusRuleSection] = useState<BusinessRuleSectionId | null>(null);
  const [focusColumn, setFocusColumn] = useState<string | null>(null);
  const [section, setSection] = useState<NavSection>(resolveInitialSection);
  const [rulesTab, setRulesTab] = useState<RulesAndGatesTab>(resolveInitialRulesTab);
  const [navHistory, setNavHistory] = useState<NavEntry[]>([]);
  const [yamlInitialTab, setYamlInitialTab] = useState<YamlViewTab>(resolveInitialYamlTab);
  const [settingsInitialTab, setSettingsInitialTab] = useState<SettingsViewTab>('general');
  const applyingRouteRef = useRef(false);
  const prevWsRef = useRef<string | null>(activeWs);

  // Reset per-project navigation breadcrumbs when active project changes
  useEffect(() => {
    const prev = prevWsRef.current;
    if (prev === activeWs) return;
    prevWsRef.current = activeWs;
    setNavHistory([]);
    if (prev !== null || !activeWs) {
      setSelectedTable(null);
    }
  }, [activeWs]);

  // Keep selectedTable valid as schema loads or changes for the active project
  useEffect(() => {
    if (!activeWs || !schema) return;
    const preferred = preferredTableRef.current;
    if (preferred) {
      preferredTableRef.current = undefined;
      if (schema.tables.some((t) => formatTableId(t.id) === preferred)) {
        setSelectedTable(preferred);
        return;
      }
    }
    if (schema.tables.length === 0) {
      setSelectedTable(null);
      return;
    }
    setSelectedTable((prev) => {
      if (prev && schema.tables.some((t) => formatTableId(t.id) === prev)) return prev;
      return formatTableId(schema.tables[0].id);
    });
  }, [activeWs, schema, preferredTableRef]);

  const describeView = useCallback(
    (sec: NavSection, tbl: string | null): string => {
      if (sec === 'rules' && tbl) {
        const found = schema?.tables.find((t) => formatTableId(t.id) === tbl);
        return found ? formatSqlTableName(found.id) : tbl;
      }
      return SECTION_LABELS[sec];
    },
    [schema]
  );

  const navigateTo = useCallback(
    (
      rawNextSection: NavSection,
      opts?: {
        table?: string | null;
        focusSection?: BusinessRuleSectionId | null;
        focusColumn?: string | null;
        rulesTab?: RulesAndGatesTab;
        pushHistory?: boolean;
      }
    ) => {
      const nextSection: NavSection = rawNextSection === 'templates' ? 'business-rules' : rawNextSection;
      const nextRulesTab: RulesAndGatesTab | undefined = rawNextSection === 'templates' ? 'templates' : opts?.rulesTab;
      const nextTable = opts?.table !== undefined ? opts.table : selectedTable;
      const isDifferent =
        nextSection !== section ||
        (nextSection === 'rules' && nextTable !== selectedTable) ||
        (nextSection === 'business-rules' && nextRulesTab !== undefined && nextRulesTab !== rulesTab);
      if (opts?.pushHistory && isDifferent) {
        setNavHistory((prev) => [
          ...prev.slice(-14),
          { section, table: selectedTable, label: describeView(section, selectedTable) },
        ]);
      } else if (!opts?.pushHistory && nextSection !== 'rules') {
        setNavHistory([]);
      }
      if (opts?.table !== undefined) setSelectedTable(opts.table);
      if (nextRulesTab !== undefined) {
        setRulesTab(nextRulesTab);
      } else if (nextSection === 'business-rules' && section !== 'business-rules') {
        setRulesTab('rules');
      }
      setFocusRuleSection(opts?.focusSection ?? null);
      setFocusColumn(opts?.focusColumn ?? null);
      setSection(nextSection);
    },
    [describeView, rulesTab, section, selectedTable]
  );

  const handleGoBack = useCallback(() => {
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
  }, [navHistory, navigateTo]);

  // Global Cmd+K / Ctrl+K command palette & Cmd+Shift+Enter jump to Generate (Runs)
  useEffect(() => {
    const onKeyDown = (e: KeyboardEvent) => {
      if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === 'k') {
        e.preventDefault();
        onToggleCommandPalette();
        return;
      }
      if ((e.metaKey || e.ctrlKey) && e.shiftKey && e.key === 'Enter') {
        if (isEditableTarget(e.target)) return;
        e.preventDefault();
        setSection('runs');
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [onToggleCommandPalette]);

  // Global Cmd+S / Ctrl+S save shortcut, Cmd+Z undo, and tab-close guard
  useEffect(() => {
    if (!hasUnsaved) return;
    const onKeyDown = (e: KeyboardEvent) => {
      if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === 's') {
        e.preventDefault();
        void onGlobalSave(section);
        return;
      }
      if (
        (e.metaKey || e.ctrlKey) &&
        !e.shiftKey &&
        e.key.toLowerCase() === 'z' &&
        section !== 'yaml' &&
        undoCount > 0
      ) {
        if (isEditableTarget(e.target)) return;
        e.preventDefault();
        onUndoDraft();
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
  }, [hasUnsaved, onGlobalSave, onUndoDraft, section, undoCount]);

  // Sync active project, section, tab, and selected table to clean History API URLs
  useEffect(() => {
    if (applyingRouteRef.current || (!activeWs && section !== 'admin')) return;
    const activeTab =
      section === 'business-rules' && (rulesTab === 'templates' || rulesTab === 'gates') ? rulesTab : null;
    const targetUrl = buildRoutePath(activeWs, section, selectedTable, activeTab);
    const currentUrl = `${window.location.pathname}${window.location.search}`;
    const hasLegacyHash = window.location.hash.startsWith('#/');
    const parsedCurrent = parseRoute();
    if (currentUrl !== targetUrl || hasLegacyHash) {
      if (hasLegacyHash || parsedCurrent.redirected || window.location.pathname === '/') {
        window.history.replaceState(null, '', targetUrl);
      } else {
        window.history.pushState(null, '', targetUrl);
      }
    }
  }, [activeWs, section, selectedTable, rulesTab]);

  // Honor browser back/forward navigation, redirect aliases, and legacy hash links
  useEffect(() => {
    const onRouteChange = () => {
      const parsed = parseRoute();
      if (!parsed.section && !parsed.ws) return;
      applyingRouteRef.current = true;

      const applyParsed = () => {
        if (parsed.section === 'business-rules') {
          setRulesTab(parsed.tab === 'gates' ? 'gates' : parsed.tab === 'templates' ? 'templates' : 'rules');
        }
        if (parsed.section === 'yaml' && parsed.tab && VALID_YAML_TABS.has(parsed.tab as YamlViewTab)) {
          setYamlInitialTab(parsed.tab as YamlViewTab);
        }
        if (parsed.table) setSelectedTable(parsed.table);
        if (parsed.section) setSection(parsed.section);
        if (parsed.redirected && parsed.ws && parsed.section) {
          const canonical = buildRoutePath(parsed.ws, parsed.section, parsed.table ?? null, parsed.tab);
          window.history.replaceState(null, '', canonical);
        }
      };

      if (parsed.ws && parsed.ws !== activeWs && workspaces.some((w) => w.name === parsed.ws)) {
        void onSwitchProject(parsed.ws, parsed.table).finally(() => {
          applyParsed();
          applyingRouteRef.current = false;
        });
      } else {
        applyParsed();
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
  }, [activeWs, onSwitchProject, workspaces]);

  // Keep document.title synchronized with active workspace & section
  useEffect(() => {
    if (authLoaded && authMe?.authMode === 'oidc' && !authMe.authenticated) {
      document.title = `Sign in · ${appBrandName}`;
      return;
    }
    const label =
      section === 'business-rules' && rulesTab === 'templates'
        ? 'Column Templates'
        : section === 'business-rules' && rulesTab === 'gates'
          ? 'Quality Gates'
          : SECTION_LABELS[section];
    const parts = [label];
    if (activeWs && section !== 'admin') parts.push(activeWs);
    parts.push(appBrandName);
    document.title = parts.join(' · ');
  }, [section, rulesTab, activeWs, appBrandName, authLoaded, authMe]);

  return {
    section,
    setSection,
    rulesTab,
    setRulesTab,
    selectedTable,
    setSelectedTable,
    focusRuleSection,
    focusColumn,
    navHistory,
    setNavHistory,
    yamlInitialTab,
    setYamlInitialTab,
    settingsInitialTab,
    setSettingsInitialTab,
    describeView,
    navigateTo,
    handleGoBack,
  };
}
