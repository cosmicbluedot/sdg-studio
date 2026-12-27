import { notifications } from '@mantine/notifications';
import { useQueryClient } from '@tanstack/react-query';
import { useState } from 'react';
import { api } from '../api';
import { queryKeys } from '../queryClient';
import type { DialectType, ProjectConfig, RuleSuggestion, SchemaDiff, SchemaResponse } from '../types';
import type { NavSection } from '../utils/routing';

interface UseWorkspaceModalsOptions {
  activeWs: string | null;
  config: ProjectConfig | null;
  onDriftDetected: (diff: SchemaDiff) => void;
  onRefreshProject: () => Promise<void>;
  onLoadWorkspaces: (selectName?: string) => Promise<void>;
  onSwitchProject: (name: string) => Promise<void>;
  onClearActiveProject: () => void;
  onSaveConfig: (updated: ProjectConfig) => Promise<void>;
  onSetSection: (sec: NavSection) => void;
}

export function useWorkspaceModals({
  activeWs,
  config,
  onDriftDetected,
  onRefreshProject,
  onLoadWorkspaces,
  onSwitchProject,
  onClearActiveProject,
  onSaveConfig,
  onSetSection,
}: UseWorkspaceModalsOptions) {
  const queryClient = useQueryClient();
  // Project Scope modal
  const [scopeModalOpen, setScopeModalOpen] = useState(false);
  const [scopeDraft, setScopeDraft] = useState<string[]>([]);
  const [savingScope, setSavingScope] = useState(false);

  // New / Delete project modals
  const [newWsOpen, setNewWsOpen] = useState(false);
  const [newWsName, setNewWsName] = useState('');
  const [newWsDialect, setNewWsDialect] = useState<DialectType>('DB2_ZOS');
  const [deleteWsOpen, setDeleteWsOpen] = useState(false);
  const [deletingWs, setDeletingWs] = useState(false);

  // Upload DDL modal
  const [ddlOpen, setDdlOpen] = useState(false);
  const [ddlTargetDs, setDdlTargetDs] = useState<string | undefined>(undefined);
  const [ddlPasteName, setDdlPasteName] = useState('schema.sql');
  const [ddlPasteSql, setDdlPasteSql] = useState('');

  // Smart Rules Auto-Configure modal
  const [smartModalOpen, setSmartModalOpen] = useState(false);
  const [smartLoading, setSmartLoading] = useState(false);
  const [smartApplying, setSmartApplying] = useState(false);
  const [smartSuggestions, setSmartSuggestions] = useState<RuleSuggestion[]>([]);

  function openProjectScopeModal() {
    setScopeDraft(config?.projectTables ?? []);
    setScopeModalOpen(true);
  }

  async function handleUpdateProjectScope(nextTables: string[]) {
    if (!config) return;
    setSavingScope(true);
    try {
      const updated: ProjectConfig = { ...config, projectTables: nextTables };
      await onSaveConfig(updated);
      notifications.show({
        title: 'Project Table Scope Updated',
        message:
          nextTables.length > 0
            ? `Scoped project to ${nextTables.length.toLocaleString()} core table(s) (+ FK parents when needed).`
            : 'Cleared scope — all schema tables are now active.',
        color: 'indigo',
      });
    } finally {
      setSavingScope(false);
    }
  }

  async function handleSaveProjectScope() {
    if (!config) return;
    await handleUpdateProjectScope(scopeDraft);
    setScopeModalOpen(false);
  }

  async function handleCreateWorkspace() {
    try {
      const created = await api.createWorkspace({ name: newWsName, dialect: newWsDialect });
      setNewWsOpen(false);
      setNewWsName('');
      notifications.show({ title: 'Project created', message: created.name, color: 'teal' });
      await onLoadWorkspaces(created.name);
      onSetSection('sources');
    } catch (e) {
      notifications.show({ title: 'Error', message: String(e), color: 'red' });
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
      queryClient.removeQueries({ queryKey: ['projects', toDelete] });
      const remaining = await queryClient.fetchQuery({
        queryKey: queryKeys.projects,
        queryFn: () => api.listWorkspaces(),
        staleTime: 0,
      });
      if (remaining.length > 0) {
        await onSwitchProject(remaining[0].name);
      } else {
        onClearActiveProject();
      }
    } catch (e) {
      notifications.show({ title: 'Delete failed', message: String(e), color: 'red' });
    } finally {
      setDeletingWs(false);
    }
  }

  function openUploadDdl(dsId?: string) {
    setDdlTargetDs(dsId);
    setDdlPasteName(dsId ? `${dsId}.sql` : 'schema.sql');
    setDdlOpen(true);
  }

  function joinRelativeDdlPath(relativePath: string | undefined, filename: string): string | undefined {
    const cleanRel = relativePath?.trim().replace(/^\/+|\/+$/g, '');
    if (!cleanRel) return undefined;
    if (/\.(sql|xml|ya?ml|json)$/i.test(cleanRel) || filename.includes('/')) {
      return cleanRel;
    }
    return `${cleanRel}/${filename}`;
  }

  async function handleUploadDdlFiles(files: File[], relativePath?: string) {
    if (!activeWs || files.length === 0) return;
    try {
      let lastRes: SchemaResponse | null = null;
      for (const f of files) {
        const rel = joinRelativeDdlPath(relativePath, f.name);
        lastRes = rel
          ? await api.uploadDdlFile(activeWs, f, ddlTargetDs, rel)
          : await api.uploadDdlFile(activeWs, f, ddlTargetDs);
      }
      if (lastRes?.diff?.hasChanges) onDriftDetected(lastRes.diff);
      setDdlOpen(false);
      await onRefreshProject();
      notifications.show({
        title: 'Schema Uploaded',
        message: `Parsed ${lastRes?.tables.length ?? 0} tables`,
        color: 'teal',
      });
    } catch (e) {
      notifications.show({ title: 'Schema upload failed', message: String(e), color: 'red' });
    }
  }

  async function handlePasteDdl(relativePath?: string) {
    if (!activeWs || !ddlPasteSql.trim()) return;
    try {
      const effectiveName = joinRelativeDdlPath(relativePath, ddlPasteName) ?? ddlPasteName;
      const res = await api.uploadDdlText(activeWs, effectiveName, ddlPasteSql, ddlTargetDs);
      if (res.diff?.hasChanges) onDriftDetected(res.diff);
      setDdlOpen(false);
      setDdlPasteSql('');
      await onRefreshProject();
      notifications.show({ title: 'Schema Parsed', message: `Loaded ${res.tables.length} tables`, color: 'teal' });
    } catch (e) {
      notifications.show({ title: 'Schema parse error', message: String(e), color: 'red' });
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
      await onRefreshProject();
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
      await onLoadWorkspaces(imported.name);
      onSetSection('sources');
    } catch (e) {
      notifications.show({ title: 'Import failed', message: String(e), color: 'red' });
    }
  }

  return {
    scopeModalOpen,
    setScopeModalOpen,
    scopeDraft,
    setScopeDraft,
    savingScope,
    openProjectScopeModal,
    handleSaveProjectScope,
    handleUpdateProjectScope,
    newWsOpen,
    setNewWsOpen,
    newWsName,
    setNewWsName,
    newWsDialect,
    setNewWsDialect,
    handleCreateWorkspace,
    deleteWsOpen,
    setDeleteWsOpen,
    deletingWs,
    handleDeleteWorkspace,
    ddlOpen,
    setDdlOpen,
    ddlTargetDs,
    ddlPasteName,
    setDdlPasteName,
    ddlPasteSql,
    setDdlPasteSql,
    openUploadDdl,
    handleUploadDdlFiles,
    handlePasteDdl,
    smartModalOpen,
    setSmartModalOpen,
    smartLoading,
    smartApplying,
    smartSuggestions,
    handleOpenSmartRules,
    handleApplySmartRules,
    handleImportZip,
  };
}
