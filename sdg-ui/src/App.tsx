import { useEffect, useState } from 'react';
import {
  ActionIcon,
  Alert,
  AppShell,
  Badge,
  Button,
  Card,
  Code,
  CopyButton,
  Divider,
  FileButton,
  Group,
  Kbd,
  Modal,
  MultiSelect,
  NavLink,
  Paper,
  PasswordInput,
  ScrollArea,
  SegmentedControl,
  Select,
  Stack,
  Tabs,
  Text,
  Textarea,
  TextInput,
  ThemeIcon,
  Title,
  Tooltip,
  useMantineColorScheme,
} from '@mantine/core';
import { Dropzone } from '@mantine/dropzone';
import { notifications } from '@mantine/notifications';
import {
  AlertTriangle,
  Check,
  Copy,
  Database,
  Download,
  FileCode2,
  FolderKanban,
  GitBranch,
  Layers,
  Moon,
  Play,
  PlugZap,
  Plus,
  RefreshCw,
  RotateCcw,
  Search,
  ShieldAlert,
  SlidersHorizontal,
  Sparkles,
  Sun,
  Table2,
  Trash2,
  Upload,
} from 'lucide-react';
import { api } from './api';
import { ColumnRulesEditor } from './components/ColumnRulesEditor';
import { CopyMaskView } from './components/CopyMaskView';
import { DataSourcesView, dataSourceColor } from './components/DataSourcesView';
import { ErDiagram } from './components/ErDiagram';
import { ErrorBoundary } from './components/ErrorBoundary';
import { RunPanel } from './components/RunPanel';
import { TableScopePicker } from './components/TableScopePicker';
import { TemplatesView } from './components/TemplatesView';
import {
  formatDialectLabel,
  formatSqlTableName,
  formatTableId,
  resolveProjectScope,
  type DialectType,
  type DriversResponse,
  type ProjectConfig,
  type ProjectScopeFilter,
  type RuleSuggestion,
  type SchemaDiff,
  type SchemaResponse,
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

type NavSection = 'sources' | 'diagram' | 'rules' | 'templates' | 'yaml' | 'runs' | 'copy-mask';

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
  const [sidebarScopeFilter, setSidebarScopeFilter] = useState<ProjectScopeFilter>('project');
  const [scopeModalOpen, setScopeModalOpen] = useState(false);
  const [scopeDraft, setScopeDraft] = useState<string[]>([]);
  const [savingScope, setSavingScope] = useState(false);
  const [selectedTable, setSelectedTable] = useState<string | null>(null);
  const [tableSearch, setTableSearch] = useState('');
  const [section, setSection] = useState<NavSection>('sources');

  // New / Delete Project Modals
  const [allowProjectDelete, setAllowProjectDelete] = useState(true);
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

  // JDBC Drivers Manager Modal
  const [driversOpen, setDriversOpen] = useState(false);
  const [driversInfo, setDriversInfo] = useState<DriversResponse | null>(null);
  const [driverUploading, setDriverUploading] = useState(false);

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

  async function loadWorkspaces(selectName?: string) {
    const list = await api.listWorkspaces();
    setWorkspaces(list);
    const chosen = selectName ?? activeWs ?? list[0]?.name ?? null;
    if (chosen && list.some((w) => w.name === chosen)) {
      await switchProject(chosen);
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

  async function switchProject(name: string) {
    // Strictly clear previous project state first so nothing ever bleeds across projects
    setActiveWs(name);
    setSchema(null);
    setConfig(null);
    setSavedConfig(null);
    setSelectedTable(null);
    setTableSearch('');
    setDriftDiff(null);

    const [s, c, y, runs] = await Promise.all([
      api.getSchema(name),
      api.getConfig(name),
      api.getConfigYaml(name),
      api.listWorkspaceRuns(name),
    ]);
    setSchema(s);
    setConfig(c);
    setSavedConfig(structuredClone(c));
    setYamlText(y);
    setSavedYamlText(y);
    setProjectRunCount(runs.length);
    if (s.tables.length > 0) {
      setSelectedTable(formatTableId(s.tables[0].id));
    }
  }

  async function refreshActiveProject() {
    if (!activeWs) return;
    const [list, s, c, y, runs] = await Promise.all([
      api.listWorkspaces(),
      api.getSchema(activeWs),
      api.getConfig(activeWs),
      api.getConfigYaml(activeWs),
      api.listWorkspaceRuns(activeWs),
    ]);
    setWorkspaces(list);
    setSchema(s);
    setConfig(c);
    setSavedConfig(structuredClone(c));
    setYamlText(y);
    setSavedYamlText(y);
    setProjectRunCount(runs.length);
    if (s.tables.length > 0 && (!selectedTable || !s.tables.some((t) => formatTableId(t.id) === selectedTable))) {
      setSelectedTable(formatTableId(s.tables[0].id));
    }
  }

  useEffect(() => {
    api
      .getMetadata()
      .then((m) => setAllowProjectDelete(m.allowProjectDelete !== false))
      .catch(() => {});
    loadWorkspaces().catch((e) =>
      notifications.show({ title: 'Load error', message: String(e), color: 'red' })
    );
  }, []);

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
      notifications.show({ title: 'Project created', message: created.name, color: 'green' });
      await loadWorkspaces(created.name);
      setSection('sources');
    } catch (e) {
      notifications.show({ title: 'Error', message: String(e), color: 'red' });
    }
  }

  async function handleSaveConfig(updated: ProjectConfig) {
    if (!activeWs) return;
    const saved = await api.saveConfig(activeWs, updated);
    const freshYaml = await api.getConfigYaml(activeWs);
    setConfig(saved);
    setSavedConfig(structuredClone(saved));
    setYamlText(freshYaml);
    setSavedYamlText(freshYaml);
    setSchema(await api.getSchema(activeWs));
  }

  function handleRevertConfig() {
    if (!savedConfig) return;
    setConfig(structuredClone(savedConfig));
    notifications.show({ title: 'Changes reverted', message: 'Restored last saved table rules.', color: 'gray' });
  }

  async function handleSaveYaml() {
    if (!activeWs) return;
    try {
      const saved = await api.saveConfigYaml(activeWs, yamlText);
      const freshYaml = await api.getConfigYaml(activeWs);
      setConfig(saved);
      setSavedConfig(structuredClone(saved));
      setYamlText(freshYaml);
      setSavedYamlText(freshYaml);
      setSchema(await api.getSchema(activeWs));
      notifications.show({ title: 'YAML Saved', message: 'sdg-project.yaml updated', color: 'green' });
    } catch (e) {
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
      notifications.show({ title: 'DDL Uploaded', message: `Parsed ${lastRes?.tables.length ?? 0} tables`, color: 'green' });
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
      notifications.show({ title: 'DDL Parsed', message: `Loaded ${res.tables.length} tables`, color: 'green' });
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
          color: res.connected ? 'green' : 'red',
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
        notifications.show({ title: 'Introspected Live DB', message: `Found ${res.tables.length} tables`, color: 'green' });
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

  async function handleOpenDrivers() {
    setDriversOpen(true);
    try {
      const info = await api.listDrivers();
      setDriversInfo(info);
    } catch (e) {
      notifications.show({ title: 'Could not load drivers', message: String(e), color: 'red' });
    }
  }

  async function handleUploadDriverJar(file: File | null) {
    if (!file) return;
    setDriverUploading(true);
    try {
      const info = await api.uploadDriverJar(file);
      setDriversInfo(info);
      notifications.show({ title: 'JDBC Driver Loaded', message: `${file.name} uploaded and registered live!`, color: 'teal' });
    } catch (e) {
      notifications.show({ title: 'Driver upload failed', message: String(e), color: 'red' });
    } finally {
      setDriverUploading(false);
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
  const projectScope = resolveProjectScope(schema?.tables ?? [], config?.projectTables);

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
      setSidebarScopeFilter(scopeDraft.length > 0 ? 'project' : 'all');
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

  return (
    <AppShell header={{ height: 62 }} navbar={{ width: 290, breakpoint: 'sm' }} padding="lg">
      <AppShell.Header>
        <Group h="100%" px="md" justify="space-between" wrap="nowrap">
          <Group gap="md" wrap="nowrap">
            <Group gap="xs" wrap="nowrap">
              <ThemeIcon size="md" radius="md" color="indigo" variant="filled">
                <Layers size={16} />
              </ThemeIcon>
              <Title order={4}>SDG Studio</Title>
            </Group>

            <Divider orientation="vertical" />

            <Group gap="xs" wrap="nowrap">
              <FolderKanban size={15} opacity={0.65} />
              <Text size="xs" fw={600} c="dimmed">
                Project:
              </Text>
              <Select
                size="xs"
                w={240}
                placeholder="Choose project"
                data={projectSelectData}
                value={activeWs}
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
                <Badge size="xs" color="teal" variant="light">
                  {dataSources.length} Data Sources
                </Badge>
              )}
              {allowProjectDelete && activeWs && (
                <Tooltip label={`Delete project "${activeWs}"`}>
                  <ActionIcon
                    size="sm"
                    variant="subtle"
                    color="red"
                    aria-label="Delete project"
                    onClick={() => setDeleteWsOpen(true)}
                  >
                    <Trash2 size={15} />
                  </ActionIcon>
                </Tooltip>
              )}
            </Group>
          </Group>

          <Group gap="xs" wrap="nowrap">
            <Button
              size="xs"
              variant="default"
              leftSection={<Search size={13} />}
              rightSection={<Kbd size="xs">⌘K</Kbd>}
              onClick={() => {
                setCmdQuery('');
                setCmdOpen(true);
              }}
            >
              Jump
            </Button>
            {activeWs && (schema?.tables.length ?? 0) > 0 && (
              <Tooltip label="Analyze tables, constraints & relationships to auto-suggest realistic rules">
                <Button
                  size="xs"
                  variant="light"
                  color="teal"
                  leftSection={<Sparkles size={14} />}
                  onClick={handleOpenSmartRules}
                >
                  Auto-Configure Rules
                </Button>
              </Tooltip>
            )}
            <Tooltip label="Manage JDBC Drivers (PostgreSQL, MySQL, DB2, SQL Server, Oracle)">
              <Button size="xs" variant="subtle" leftSection={<PlugZap size={14} />} onClick={handleOpenDrivers}>
                Drivers
              </Button>
            </Tooltip>
            {activeWs && (
              <Tooltip label={`Export "${activeWs}" workspace as .zip`}>
                <ActionIcon
                  component="a"
                  href={`/api/workspaces/${encodeURIComponent(activeWs)}/export-zip`}
                  variant="default"
                  aria-label="Export project zip"
                >
                  <Download size={15} />
                </ActionIcon>
              </Tooltip>
            )}
            <FileButton accept=".zip,application/zip" onChange={handleImportZip}>
              {(props) => (
                <Tooltip label="Import workspace .zip">
                  <ActionIcon {...props} variant="default" aria-label="Import project zip">
                    <Upload size={15} />
                  </ActionIcon>
                </Tooltip>
              )}
            </FileButton>
            <Button size="xs" variant="light" leftSection={<Plus size={14} />} onClick={() => setNewWsOpen(true)}>
              New Project
            </Button>
            <ActionIcon variant="default" onClick={() => toggleColorScheme()} aria-label="Toggle theme">
              {colorScheme === 'dark' ? <Sun size={16} /> : <Moon size={16} />}
            </ActionIcon>
          </Group>
        </Group>
      </AppShell.Header>

      <AppShell.Navbar p="sm">
        <Stack gap="xs" h="100%">
          {/* Project-Scoped Primary Navigation */}
          <Stack gap={2}>
            <Text size="xs" fw={700} c="dimmed" tt="uppercase" px="xs" mb={2}>
              Project Workspace
            </Text>
            <NavLink
              active={section === 'sources'}
              label="Data Sources & Mappings"
              leftSection={<Database size={15} />}
              rightSection={
                <Badge size="xs" variant="light" color={isMultiDs ? 'teal' : 'indigo'}>
                  {dataSources.length}
                </Badge>
              }
              onClick={() => setSection('sources')}
            />
            <NavLink
              active={section === 'diagram'}
              label="Schema Map (ER Graph)"
              leftSection={<GitBranch size={15} />}
              onClick={() => setSection('diagram')}
            />
            <NavLink
              active={section === 'templates'}
              label="Templates & Quality Gates"
              leftSection={<SlidersHorizontal size={15} />}
              rightSection={
                Object.keys(config?.templates ?? {}).length + (config?.assertions?.length ?? 0) > 0 ? (
                  <Badge size="xs" variant="light" color="violet">
                    {Object.keys(config?.templates ?? {}).length + (config?.assertions?.length ?? 0)}
                  </Badge>
                ) : null
              }
              onClick={() => setSection('templates')}
            />
            <NavLink
              active={section === 'yaml'}
              label="YAML & CI/CD"
              leftSection={<FileCode2 size={15} />}
              onClick={() => setSection('yaml')}
            />
            <NavLink
              active={section === 'runs'}
              label="Generate & Runs"
              leftSection={<Play size={15} />}
              rightSection={
                projectRunCount > 0 ? (
                  <Badge size="xs" color="indigo" variant="filled">
                    {projectRunCount}
                  </Badge>
                ) : null
              }
              onClick={() => setSection('runs')}
            />
            <NavLink
              active={section === 'copy-mask'}
              label="Copy & Mask (Migrate)"
              leftSection={<ShieldAlert size={15} />}
              rightSection={
                Object.values(config?.masking?.tables ?? {}).reduce((s, c) => s + Object.keys(c ?? {}).length, 0) > 0 ? (
                  <Badge size="xs" color="teal" variant="light">
                    {Object.values(config?.masking?.tables ?? {}).reduce((s, c) => s + Object.keys(c ?? {}).length, 0)} PII
                  </Badge>
                ) : null
              }
              onClick={() => setSection('copy-mask')}
            />
          </Stack>

          <Divider />

          {/* Project Tables (grouped by Data Source if project has multiple data sources) */}
          <Group justify="space-between" px="xs">
            <Text size="xs" fw={700} c="dimmed" tt="uppercase">
              Project Tables ({projectScope.hasScope ? `${projectScope.coreIds.size}/${schema?.tables.length ?? 0}` : (schema?.tables.length ?? 0)})
            </Text>
            {(schema?.tables.length ?? 0) > 1 && (
              <Button
                size="compact-xs"
                variant="subtle"
                color="indigo"
                leftSection={<SlidersHorizontal size={11} />}
                onClick={openProjectScopeModal}
              >
                Scope
              </Button>
            )}
          </Group>

          {projectScope.hasScope && (
            <SegmentedControl
              size="xs"
              fullWidth
              value={sidebarScopeFilter}
              onChange={(v) => setSidebarScopeFilter(v as ProjectScopeFilter)}
              data={[
                { label: `Proj (${projectScope.coreIds.size})`, value: 'project' },
                { label: `+FK (${projectScope.corePlusFkIds.size})`, value: 'with_fk' },
                { label: `All (${schema?.tables.length ?? 0})`, value: 'all' },
              ]}
            />
          )}

          {(schema?.tables.length ?? 0) > 4 && (
            <TextInput
              size="xs"
              placeholder="Search tables..."
              leftSection={<Search size={12} />}
              value={tableSearch}
              onChange={(e) => setTableSearch(e.currentTarget.value)}
            />
          )}

          <ScrollArea style={{ flex: 1 }}>
            <Stack gap="sm">
              {(() => {
                const q = tableSearch.trim().toLowerCase();
                const matchingTables = (schema?.tables ?? []).filter((t) => {
                  const fq = formatTableId(t.id);
                  if (projectScope.hasScope && sidebarScopeFilter === 'project' && !projectScope.coreIds.has(fq)) {
                    return false;
                  }
                  if (projectScope.hasScope && sidebarScopeFilter === 'with_fk' && !projectScope.corePlusFkIds.has(fq)) {
                    return false;
                  }
                  return (
                    !q ||
                    t.id.name.toLowerCase().includes(q) ||
                    (t.id.schema ?? '').toLowerCase().includes(q) ||
                    (t.id.dataSource ?? '').toLowerCase().includes(q)
                  );
                });
                if (isMultiDs) {
                  return dataSources.map((ds, dsIdx) => {
                    const dsTables = matchingTables.filter((t) => t.id.dataSource === ds.id);
                    if (dsTables.length === 0) return null;
                    const color = dataSourceColor(dsIdx);
                    return (
                      <Stack key={ds.id} gap={2}>
                        <Group gap={6} px="xs">
                          <Badge size="xs" color={color} variant="dot">
                            {ds.id}
                          </Badge>
                          <Text size="xs" c="dimmed">
                            {formatDialectLabel(ds.dialect)}
                          </Text>
                        </Group>
                        {dsTables.map((t) => {
                          const fq = formatTableId(t.id);
                          const tc = config?.tables?.[fq] ?? config?.tables?.[formatSqlTableName(t.id)];
                          const mode = tc?.mode ?? 'GENERATE';
                          const isFkRef = projectScope.hasScope && projectScope.fkDepIds.has(fq);
                          return (
                            <NavLink
                              key={fq}
                              active={section === 'rules' && selectedTable === fq}
                              label={t.id.name}
                              description={isFkRef ? `${t.id.schema ?? ''} · FK Ref` : (t.id.schema || undefined)}
                              leftSection={<Table2 size={14} />}
                              rightSection={
                                <Badge size="xs" variant="light" color={mode === 'SKIP' ? 'gray' : isFkRef ? 'teal' : color}>
                                  {isFkRef ? 'FK Ref' : mode === 'SKIP' ? 'Skip' : mode === 'SEED_FILE' ? 'CSV' : tc?.rows ?? (tc?.minPerParent != null ? `${tc.minPerParent}-${tc.maxPerParent}x` : config?.defaultRows)}
                                </Badge>
                              }
                              onClick={() => {
                                setSelectedTable(fq);
                                setSection('rules');
                              }}
                            />
                          );
                        })}
                      </Stack>
                    );
                  });
                }
                return (
                  <Stack gap={2}>
                    {matchingTables.map((t) => {
                      const fq = formatTableId(t.id);
                      const tc = config?.tables?.[fq] ?? config?.tables?.[t.id.name];
                      const mode = tc?.mode ?? 'GENERATE';
                      return (
                        <NavLink
                          key={fq}
                          active={section === 'rules' && selectedTable === fq}
                          label={t.id.name}
                          description={t.id.schema ? `${t.id.schema} · ${t.columns.length} cols` : `${t.columns.length} cols · ${t.foreignKeys.length} FKs`}
                          leftSection={<Table2 size={14} />}
                          rightSection={
                            <Badge size="xs" variant="light" color={mode === 'SKIP' ? 'gray' : mode === 'SEED_FILE' ? 'teal' : 'indigo'}>
                              {mode === 'SKIP' ? 'Skip' : mode === 'SEED_FILE' ? 'CSV' : tc?.rows ?? (tc?.minPerParent != null ? `${tc.minPerParent}-${tc.maxPerParent}x` : config?.defaultRows)}
                            </Badge>
                          }
                          onClick={() => {
                            setSelectedTable(fq);
                            setSection('rules');
                          }}
                        />
                      );
                    })}
                  </Stack>
                );
              })()}
            </Stack>
          </ScrollArea>
        </Stack>
      </AppShell.Navbar>

      <AppShell.Main>
        <ErrorBoundary scopeLabel={section} resetKey={`${activeWs ?? ''}::${section}::${selectedTable ?? ''}`}>
        {schema && schema.validationIssues.length > 0 && (
          <Alert
            color="orange"
            icon={<AlertTriangle size={16} />}
            title="Configuration Validation Warnings"
            mb="md"
          >
            <Group justify="space-between" align="flex-start">
              <Stack gap={2}>
                {schema.validationIssues.map((iss, i) => (
                  <Text key={i} size="xs">
                    • {iss}
                  </Text>
                ))}
              </Stack>
              <Button size="compact-xs" variant="white" color="orange" leftSection={<RefreshCw size={12} />} onClick={handleReloadFromDdls}>
                Reload from DDLs
              </Button>
            </Group>
          </Alert>
        )}

        {activeWs && schema && config ? (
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
                          <Button size="xs" color="teal" variant="light" leftSection={<Sparkles size={13} />} onClick={handleOpenSmartRules}>
                            2. Auto-Configure Rules
                          </Button>
                        )}
                        {schema.tables.length > 0 && (
                          <Button size="xs" variant="light" leftSection={<Play size={13} />} onClick={() => setSection('runs')}>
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
                  onRefresh={refreshActiveProject}
                  onOpenUploadDdl={openUploadDdl}
                  onOpenLiveDb={openLiveDb}
                  onSelectTable={(fq) => {
                    setSelectedTable(fq);
                    setSection('rules');
                  }}
                />
              </Stack>
            )}

            {section === 'diagram' && (
              <ErDiagram
                workspace={activeWs}
                schema={schema}
                config={config}
                selectedTable={selectedTable}
                onSelectTable={(fq) => {
                  setSelectedTable(fq);
                  setSection('rules');
                }}
                onMappingCreated={refreshActiveProject}
                onOpenScopeModal={openProjectScopeModal}
              />
            )}

            {section === 'templates' && (
              <TemplatesView
                schema={schema}
                config={config}
                isDirty={isConfigDirty}
                onConfigChange={setConfig}
                onSaveConfig={handleSaveConfig}
                onRevertConfig={handleRevertConfig}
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
                  onConfigChange={setConfig}
                  onSaveConfig={handleSaveConfig}
                  onRevertConfig={handleRevertConfig}
                />
              ) : (
                <Text c="dimmed">Select a table from the left sidebar or upload a DDL under Data Sources.</Text>
              ))}

            {section === 'yaml' && (
              <Stack gap="md">
                <Card withBorder shadow="xs" padding="md">
                  <Group justify="space-between" mb="sm" wrap="wrap">
                    <div>
                      <Group gap="xs">
                        <Title order={5}>Project Specification (sdg-project.yaml)</Title>
                        {isYamlDirty && (
                          <Badge color="orange" variant="light" size="xs">
                            Unsaved changes
                          </Badge>
                        )}
                      </Group>
                      <Text size="xs" c="dimmed">
                        Version-control this file in Git so your Web UI, CLI, Spring Boot tests, and CI/CD pipelines stay 100% in sync.
                      </Text>
                    </div>
                    <Group gap="xs">
                      <CopyButton value={yamlText}>
                        {({ copied, copy }) => (
                          <Button
                            size="xs"
                            variant="subtle"
                            color={copied ? 'teal' : 'gray'}
                            leftSection={copied ? <Check size={13} /> : <Copy size={13} />}
                            onClick={copy}
                          >
                            {copied ? 'Copied' : 'Copy YAML'}
                          </Button>
                        )}
                      </CopyButton>
                      <Button
                        size="xs"
                        variant="subtle"
                        leftSection={<Download size={13} />}
                        onClick={() => {
                          const blob = new Blob([yamlText], { type: 'text/yaml;charset=utf-8' });
                          const url = URL.createObjectURL(blob);
                          const a = document.createElement('a');
                          a.href = url;
                          a.download = `${activeWs}-sdg-project.yaml`;
                          a.click();
                          URL.revokeObjectURL(url);
                        }}
                      >
                        Download
                      </Button>
                      <Button size="xs" variant="default" leftSection={<RotateCcw size={13} />} disabled={!isYamlDirty} onClick={handleRevertYaml}>
                        Revert
                      </Button>
                      <Button size="xs" disabled={!isYamlDirty} onClick={handleSaveYaml}>
                        Save YAML
                      </Button>
                    </Group>
                  </Group>
                  <Textarea
                    autosize
                    minRows={16}
                    maxRows={28}
                    className="sdg-code-editor"
                    value={yamlText}
                    onChange={(e) => setYamlText(e.currentTarget.value)}
                  />
                </Card>

                <Card withBorder shadow="xs" padding="md">
                  <Title order={5} mb="xs">
                    Ready-to-Copy CLI, CI/CD &amp; Spring Boot 4 Snippets
                  </Title>
                  <Tabs defaultValue="cli">
                    <Tabs.List mb="sm">
                      <Tabs.Tab value="cli">CLI / Podman</Tabs.Tab>
                      <Tabs.Tab value="gha">GitHub Actions</Tabs.Tab>
                      <Tabs.Tab value="gitlab">GitLab CI</Tabs.Tab>
                      <Tabs.Tab value="spring">Spring Boot 4 (@SdgSeed)</Tabs.Tab>
                    </Tabs.List>

                    {(() => {
                      const cliSnippet = `# 1. Validate rules against schema in CI:\npodman run --rm -v ./workspaces:/app/workspaces sdg-cli validate \\\n  -p /app/workspaces/${activeWs}/sdg-project.yaml\n\n# 2. Generate deterministic synthetic data:\npodman run --rm -v ./workspaces:/app/workspaces -v ./output:/app/output sdg-cli generate \\\n  -p /app/workspaces/${activeWs}/sdg-project.yaml \\\n  -f SQL,CSV,PARQUET -o /app/output --seed ${config.seed}`;

                      const ghaSnippet = `name: Seed Synthetic Test Data (${activeWs})\non: [pull_request]\njobs:\n  seed-and-test:\n    runs-on: ubuntu-latest\n    steps:\n      - uses: actions/checkout@v4\n      - name: Validate SDG rules\n        run: |\n          docker run --rm -v "$PWD/workspaces:/app/workspaces" sdg-cli:local \\\n            validate -p /app/workspaces/${activeWs}/sdg-project.yaml\n      - name: Generate deterministic SQL scripts\n        run: |\n          docker run --rm -v "$PWD/workspaces:/app/workspaces" -v "$PWD/output:/app/output" sdg-cli:local \\\n            generate -p /app/workspaces/${activeWs}/sdg-project.yaml -f SQL -o /app/output --seed ${config.seed}`;

                      const gitlabSnippet = `seed_test_data:\n  stage: test\n  image: sdg-cli:local\n  script:\n    - java -jar /app/sdg-cli.jar validate -p workspaces/${activeWs}/sdg-project.yaml\n    - java -jar /app/sdg-cli.jar generate -p workspaces/${activeWs}/sdg-project.yaml -f SQL -o output --seed ${config.seed}\n  artifacts:\n    paths:\n      - output/`;

                      const springSnippet = `// Add dependency: dev.sdg:sdg-spring-boot-starter:0.1.0-SNAPSHOT\n@SpringBootTest\nclass ${activeWs.replace(/[^a-zA-Z0-9]+/g, '_').replace(/^./, (c) => c.toUpperCase())}IntegrationTest {\n\n    @Test\n    @SdgSeed(\n        project = "classpath:sdg/${activeWs}/sdg-project.yaml",\n        seed = ${config.seed}L,\n        rollbackAfter = true\n    )\n    void testsBusinessLogicWithDeterministicData() {\n        // Synthetic rows + parent aggregate rollups are already committed!\n        // Surgical PK-manifest rollback cleans them up automatically after this test.\n    }\n}`;

                      const renderSnippet = (val: string) => (
                        <Stack gap="xs">
                          <Group justify="flex-end">
                            <CopyButton value={val}>
                              {({ copied, copy }) => (
                                <Button
                                  size="compact-xs"
                                  variant="light"
                                  color={copied ? 'teal' : 'indigo'}
                                  leftSection={copied ? <Check size={12} /> : <Copy size={12} />}
                                  onClick={copy}
                                >
                                  {copied ? 'Copied' : 'Copy Snippet'}
                                </Button>
                              )}
                            </CopyButton>
                          </Group>
                          <Code block className="sdg-code-editor">
                            {val}
                          </Code>
                        </Stack>
                      );

                      return (
                        <>
                          <Tabs.Panel value="cli">{renderSnippet(cliSnippet)}</Tabs.Panel>
                          <Tabs.Panel value="gha">{renderSnippet(ghaSnippet)}</Tabs.Panel>
                          <Tabs.Panel value="gitlab">{renderSnippet(gitlabSnippet)}</Tabs.Panel>
                          <Tabs.Panel value="spring">{renderSnippet(springSnippet)}</Tabs.Panel>
                        </>
                      );
                    })()}
                  </Tabs>
                </Card>
              </Stack>
            )}

            {section === 'runs' && (
              <RunPanel
                key={activeWs}
                workspace={activeWs}
                defaultSeed={config.seed}
                dataSources={schema.dataSources}
                tables={schema.tables}
                projectTables={config.projectTables}
                onRunCountChange={setProjectRunCount}
                onOpenCopyMask={() => setSection('copy-mask')}
              />
            )}

            {section === 'copy-mask' && (
              <CopyMaskView
                key={`mask-${activeWs}`}
                workspace={activeWs}
                dataSources={schema.dataSources}
                tables={schema.tables}
                config={config}
                isDirty={isConfigDirty}
                onConfigChange={setConfig}
                onSaveConfig={handleSaveConfig}
                onRevertConfig={handleRevertConfig}
                onRunCreated={() => {
                  api.listWorkspaceRuns(activeWs).then((list) => setProjectRunCount(list.length)).catch(() => {});
                }}
              />
            )}
          </>
        ) : (
          <Stack align="center" justify="center" mih={320} gap="sm">
            <Text c="dimmed">
              {workspaces.length === 0 ? 'No projects yet. Create one to get started.' : 'Loading project...'}
            </Text>
            {workspaces.length === 0 && (
              <Button leftSection={<Plus size={15} />} onClick={() => setNewWsOpen(true)}>
                Create Your First Project
              </Button>
            )}
          </Stack>
        )}
        </ErrorBoundary>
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
              <Button color="teal" loading={dbBusy} onClick={() => handleLiveDbAction('profile')}>
                Privacy-Safe Auto-Profile
              </Button>
            </Group>
          </Group>
        </Stack>
      </Modal>

      {/* Smart Rules Auto-Configure Modal */}
      <Modal
        opened={smartModalOpen}
        onClose={() => setSmartModalOpen(false)}
        title="Auto-Configure Smart Rules"
        size="lg"
      >
        <Stack gap="sm">
          <Text size="sm" c="dimmed">
            SDG analyzed your tables, column names, CHECK/ENUM constraints, and foreign keys. Existing rules you already configured will never be overwritten.
          </Text>
          {smartLoading ? (
            <Text size="sm" c="dimmed">
              Analyzing schema...
            </Text>
          ) : smartSuggestions.length === 0 ? (
            <Alert color="teal" title="Already well configured">
              No additional smart rule suggestions found — your tables already have rules for all detected patterns.
            </Alert>
          ) : (
            <ScrollArea.Autosize mah={380}>
              <Stack gap={6}>
                {smartSuggestions.map((s, idx) => (
                  <Card key={idx} withBorder padding="xs" radius="sm">
                    <Group justify="space-between" wrap="nowrap" gap="xs">
                      <Stack gap={2} style={{ minWidth: 0 }}>
                        <Group gap={6}>
                          <Badge size="xs" color="teal" variant="light">
                            {s.category}
                          </Badge>
                          <Text size="xs" fw={700} ff="monospace" truncate>
                            {s.table} · {s.target}
                          </Text>
                        </Group>
                        <Text size="xs" c="dimmed">
                          {s.summary}
                        </Text>
                      </Stack>
                    </Group>
                  </Card>
                ))}
              </Stack>
            </ScrollArea.Autosize>
          )}
          <Group justify="flex-end" mt="xs">
            <Button variant="default" onClick={() => setSmartModalOpen(false)}>
              Cancel
            </Button>
            {smartSuggestions.length > 0 && (
              <Button
                color="teal"
                loading={smartApplying}
                leftSection={<Sparkles size={14} />}
                onClick={handleApplySmartRules}
              >
                Apply {smartSuggestions.length} Smart Rule{smartSuggestions.length === 1 ? '' : 's'}
              </Button>
            )}
          </Group>
        </Stack>
      </Modal>

      {/* JDBC Drivers Manager Modal */}
      <Modal opened={driversOpen} onClose={() => setDriversOpen(false)} title="JDBC Drivers Manager" size="lg">
        <Stack gap="md">
          <Text size="xs" c="dimmed">
            PostgreSQL and MySQL drivers are bundled out-of-the-box. Upload proprietary enterprise JDBC driver JARs (e.g. DB2 <code>db2jcc4.jar</code>, SQL Server <code>mssql-jdbc.jar</code>, Oracle <code>ojdbc11.jar</code>) to hot-register them without restarting SDG.
          </Text>

          {driversInfo && (
            <Stack gap="xs">
              {driversInfo.dialects.map((d) => (
                <Group
                  key={d.dialect}
                  justify="space-between"
                  px="sm"
                  py={8}
                  style={{ border: '1px solid var(--sdg-border)', borderRadius: 8 }}
                >
                  <div>
                    <Group gap="xs">
                      <Text size="sm" fw={600}>
                        {d.displayName}
                      </Text>
                      <Badge size="xs" color={d.available ? 'teal' : 'gray'} variant={d.available ? 'filled' : 'light'}>
                        {d.available ? 'Loaded' : 'Not installed'}
                      </Badge>
                    </Group>
                    <Text size="xs" c="dimmed" ff="monospace">
                      {d.available ? d.driverClass : d.sampleJarHint}
                    </Text>
                  </div>
                </Group>
              ))}

              {driversInfo.uploadedJars.length > 0 && (
                <Group gap={6} wrap="wrap" mt={4}>
                  <Text size="xs" fw={600} c="dimmed">
                    Uploaded JARs:
                  </Text>
                  {driversInfo.uploadedJars.map((j) => (
                    <Badge key={j} size="xs" variant="outline" color="indigo">
                      {j}
                    </Badge>
                  ))}
                </Group>
              )}
            </Stack>
          )}

          <Group justify="space-between" mt="xs">
            <FileButton accept=".jar" onChange={handleUploadDriverJar}>
              {(props) => (
                <Button {...props} size="xs" variant="light" loading={driverUploading} leftSection={<Upload size={14} />}>
                  Upload JDBC Driver (.jar)
                </Button>
              )}
            </FileButton>
            <Button size="xs" variant="default" onClick={() => setDriversOpen(false)}>
              Close
            </Button>
          </Group>
        </Stack>
      </Modal>

      {/* Command Palette Modal (Cmd+K / Ctrl+K) */}
      <Modal
        opened={cmdOpen}
        onClose={() => setCmdOpen(false)}
        withCloseButton={false}
        size="md"
        padding="sm"
      >
        <Stack gap="xs">
          <TextInput
            autoFocus
            placeholder="Jump to table, project, or action..."
            leftSection={<Search size={15} />}
            value={cmdQuery}
            onChange={(e) => setCmdQuery(e.currentTarget.value)}
          />
          <ScrollArea.Autosize mah={360}>
            <Stack gap={4}>
              {(() => {
                const q = cmdQuery.trim().toLowerCase();
                const actions = [
                  { label: 'Data Sources & Mappings', group: 'Navigate', run: () => setSection('sources') },
                  { label: 'Schema Map (ER Graph)', group: 'Navigate', run: () => setSection('diagram') },
                  { label: 'Templates, Locale & Quality Gates', group: 'Navigate', run: () => setSection('templates') },
                  { label: 'YAML & CI/CD Snippets', group: 'Navigate', run: () => setSection('yaml') },
                  { label: 'Generate & Runs', group: 'Navigate', run: () => setSection('runs') },
                  { label: 'Copy & Mask (Migrate)', group: 'Navigate', run: () => setSection('copy-mask') },
                  { label: 'Manage Project Table Scope', group: 'Action', run: () => openProjectScopeModal() },
                  { label: 'Auto-Configure Smart Rules', group: 'Action', run: () => handleOpenSmartRules() },
                  { label: 'Open JDBC Drivers Manager', group: 'Action', run: () => handleOpenDrivers() },
                  { label: 'Create New Project', group: 'Action', run: () => setNewWsOpen(true) },
                ].filter((a) => !q || a.label.toLowerCase().includes(q));

                const tables = (schema?.tables ?? [])
                  .filter(
                    (t) =>
                      !q ||
                      t.id.name.toLowerCase().includes(q) ||
                      (t.id.schema ?? '').toLowerCase().includes(q) ||
                      (t.id.dataSource ?? '').toLowerCase().includes(q)
                  )
                  .slice(0, 12);

                const matchingProjects = workspaces.filter((w) => w.name !== activeWs && (!q || w.name.toLowerCase().includes(q)));

                return (
                  <>
                    {tables.length > 0 && (
                      <>
                        <Text size="xs" fw={700} c="dimmed" px="xs" pt={4}>
                          Tables in {activeWs}
                        </Text>
                        {tables.map((t) => {
                          const fq = formatTableId(t.id);
                          return (
                            <NavLink
                              key={fq}
                              label={t.id.name}
                              description={t.id.dataSource ? `${t.id.dataSource} · ${t.id.schema ?? ''}` : t.id.schema ?? undefined}
                              leftSection={<Table2 size={14} />}
                              onClick={() => {
                                setSelectedTable(fq);
                                setSection('rules');
                                setCmdOpen(false);
                              }}
                            />
                          );
                        })}
                      </>
                    )}
                    {actions.length > 0 && (
                      <>
                        <Text size="xs" fw={700} c="dimmed" px="xs" pt={4}>
                          Actions &amp; Views
                        </Text>
                        {actions.map((a) => (
                          <NavLink
                            key={a.label}
                            label={a.label}
                            rightSection={
                              <Badge size="xs" variant="light" color="gray">
                                {a.group}
                              </Badge>
                            }
                            onClick={() => {
                              setCmdOpen(false);
                              a.run();
                            }}
                          />
                        ))}
                      </>
                    )}
                    {matchingProjects.length > 0 && (
                      <>
                        <Text size="xs" fw={700} c="dimmed" px="xs" pt={4}>
                          Switch Project
                        </Text>
                        {matchingProjects.map((w) => (
                          <NavLink
                            key={w.name}
                            label={w.name}
                            leftSection={<FolderKanban size={14} />}
                            onClick={() => {
                              setCmdOpen(false);
                              switchProject(w.name);
                            }}
                          />
                        ))}
                      </>
                    )}
                  </>
                );
              })()}
            </Stack>
          </ScrollArea.Autosize>
        </Stack>
      </Modal>

      {/* Schema Drift Diff Modal */}
      <Modal opened={driftDiff != null} onClose={() => setDriftDiff(null)} title="Schema Drift Detected" size="lg">
        {driftDiff && (
          <Stack gap="sm">
            {driftDiff.hasBreakingChanges && (
              <Alert color="red" title="Breaking Schema Drift">
                Existing rules on preserved columns were kept intact. Review breaking column changes below.
              </Alert>
            )}
            {driftDiff.addedTables.length > 0 && (
              <Text size="sm">
                <b>Added tables:</b> {driftDiff.addedTables.map(formatTableId).join(', ')}
              </Text>
            )}
            {driftDiff.removedTables.length > 0 && (
              <Text size="sm" c="red">
                <b>Removed tables:</b> {driftDiff.removedTables.map(formatTableId).join(', ')}
              </Text>
            )}
            {driftDiff.columnChanges.map((cc, i) => (
              <Group key={i} gap="xs">
                <Badge color={cc.breaking ? 'red' : 'indigo'} size="xs">
                  {cc.kind}
                </Badge>
                <Text size="xs" ff="monospace">
                  {formatTableId(cc.tableId)}.{cc.columnName}: {cc.details}
                </Text>
              </Group>
            ))}
            <Group justify="flex-end">
              <Button onClick={() => setDriftDiff(null)}>Acknowledge</Button>
            </Group>
          </Stack>
        )}
      </Modal>
    </AppShell>
  );
}
