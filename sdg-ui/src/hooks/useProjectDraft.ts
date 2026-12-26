import { notifications } from '@mantine/notifications';
import { useQueryClient } from '@tanstack/react-query';
import { useCallback, useEffect, useRef, useState } from 'react';
import { ApiConflictError, api } from '../api';
import type { ConflictState } from '../components/layout/ConflictResolutionModal';
import { queryKeys } from '../queryClient';
import type { ProjectConfig, SchemaResponse, ValidationIssue, ValidationQuickFix } from '../types';
import type { NavSection } from '../utils/routing';

const MAX_UNDO_STEPS = 25;

interface UseProjectDraftOptions {
  activeWs: string | null;
  schema: SchemaResponse | null;
  serverConfig: ProjectConfig | null;
  serverVersion: number | null;
  serverYaml: string | null;
  serverSyncNonce: number;
  canEditActive: boolean;
  onRefreshActiveProject: () => Promise<void>;
}

export function useProjectDraft({
  activeWs,
  schema,
  serverConfig,
  serverVersion,
  serverYaml,
  serverSyncNonce,
  canEditActive,
  onRefreshActiveProject,
}: UseProjectDraftOptions) {
  const queryClient = useQueryClient();

  const [config, setConfig] = useState<ProjectConfig | null>(null);
  const [savedConfig, setSavedConfig] = useState<ProjectConfig | null>(null);
  const [undoStack, setUndoStack] = useState<ProjectConfig[]>([]);
  const [yamlText, setYamlText] = useState('');
  const [savedYamlText, setSavedYamlText] = useState('');
  const [projectVersion, setProjectVersion] = useState<number | null>(null);
  const [liveValidationIssues, setLiveValidationIssues] = useState<ValidationIssue[]>([]);
  const [globalSaving, setGlobalSaving] = useState(false);
  const [conflictState, setConflictState] = useState<ConflictState | null>(null);

  const isConfigDirty = config != null && savedConfig != null && JSON.stringify(config) !== JSON.stringify(savedConfig);
  const isYamlDirty = yamlText !== savedYamlText;

  const isConfigDirtyRef = useRef(isConfigDirty);
  isConfigDirtyRef.current = isConfigDirty;
  const isYamlDirtyRef = useRef(isYamlDirty);
  isYamlDirtyRef.current = isYamlDirty;

  const syncedConfigMetaRef = useRef<{ ws: string | null; nonce: number; hydrated: boolean }>({
    ws: null,
    nonce: -1,
    hydrated: false,
  });
  const syncedYamlMetaRef = useRef<{ ws: string | null; nonce: number; hydrated: boolean }>({
    ws: null,
    nonce: -1,
    hydrated: false,
  });

  // Reset local draft buffers immediately when switching projects or clearing selection
  useEffect(() => {
    if (syncedConfigMetaRef.current.ws === activeWs) return;
    syncedConfigMetaRef.current = { ws: activeWs, nonce: -1, hydrated: false };
    syncedYamlMetaRef.current = { ws: activeWs, nonce: -1, hydrated: false };
    setConfig(null);
    setSavedConfig(null);
    setUndoStack([]);
    setYamlText('');
    setSavedYamlText('');
    setProjectVersion(null);
    setLiveValidationIssues([]);
    setConflictState(null);
  }, [activeWs]);

  // Hydrate editable config draft from React Query cache when switching, refreshing, or when clean
  useEffect(() => {
    if (!activeWs || !serverConfig) return;
    const meta = syncedConfigMetaRef.current;
    const forceSync = meta.ws !== activeWs || !meta.hydrated || meta.nonce !== serverSyncNonce;
    if (!forceSync && isConfigDirtyRef.current) return;

    syncedConfigMetaRef.current = { ws: activeWs, nonce: serverSyncNonce, hydrated: true };
    setConfig(structuredClone(serverConfig));
    setSavedConfig(structuredClone(serverConfig));
    setUndoStack([]);
    setProjectVersion(serverVersion);
  }, [activeWs, serverConfig, serverVersion, serverSyncNonce]);

  // Hydrate editable YAML draft from React Query cache when switching, refreshing, or when clean
  useEffect(() => {
    if (!activeWs || serverYaml === null) return;
    const meta = syncedYamlMetaRef.current;
    const forceSync = meta.ws !== activeWs || !meta.hydrated || meta.nonce !== serverSyncNonce;
    if (!forceSync && isYamlDirtyRef.current) return;

    syncedYamlMetaRef.current = { ws: activeWs, nonce: serverSyncNonce, hydrated: true };
    setYamlText(serverYaml);
    setSavedYamlText(serverYaml);
  }, [activeWs, serverYaml, serverSyncNonce]);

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

  const handleConfigDraftChange = useCallback(
    (next: ProjectConfig) => {
      if (config && JSON.stringify(config) !== JSON.stringify(next)) {
        const snapshot = structuredClone(config);
        setUndoStack((prev) => [...prev.slice(-(MAX_UNDO_STEPS - 1)), snapshot]);
      }
      setConfig(next);
    },
    [config]
  );

  const handleUndoDraft = useCallback(() => {
    setUndoStack((prev) => {
      if (prev.length === 0) return prev;
      const previous = prev[prev.length - 1];
      setConfig(previous);
      return prev.slice(0, -1);
    });
  }, []);

  const handleApplyValidationFix = useCallback(
    async (fix: ValidationQuickFix) => {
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
    },
    [activeWs, config, handleConfigDraftChange]
  );

  const handleSaveConfig = useCallback(
    async (updated: ProjectConfig, forceOverwrite = false) => {
      if (!activeWs) return;
      try {
        const { data: saved, version } = await api.saveConfig(
          activeWs,
          updated,
          forceOverwrite ? null : projectVersion
        );
        const freshYaml = await api.getConfigYaml(activeWs);
        const nextVersion = version ?? projectVersion;
        setConfig(saved);
        setSavedConfig(structuredClone(saved));
        setUndoStack([]);
        if (version != null) setProjectVersion(version);
        setYamlText(freshYaml);
        setSavedYamlText(freshYaml);
        queryClient.setQueryData(queryKeys.projectConfig(activeWs), { data: saved, version: nextVersion });
        queryClient.setQueryData(queryKeys.projectYaml(activeWs), freshYaml);
        await queryClient.invalidateQueries({ queryKey: queryKeys.projectSchema(activeWs) });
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
    },
    [activeWs, projectVersion, queryClient]
  );

  const handleRevertConfig = useCallback(() => {
    if (!savedConfig) return;
    setConfig(structuredClone(savedConfig));
    setUndoStack([]);
    notifications.show({ title: 'Changes reverted', message: 'Restored last saved table rules.', color: 'gray' });
  }, [savedConfig]);

  const handleSaveYaml = useCallback(
    async (forceOverwrite = false) => {
      if (!activeWs) return;
      try {
        const { data: saved, version } = await api.saveConfigYaml(
          activeWs,
          yamlText,
          forceOverwrite ? null : projectVersion
        );
        const freshYaml = await api.getConfigYaml(activeWs);
        const nextVersion = version ?? projectVersion;
        setConfig(saved);
        setSavedConfig(structuredClone(saved));
        setUndoStack([]);
        if (version != null) setProjectVersion(version);
        setYamlText(freshYaml);
        setSavedYamlText(freshYaml);
        queryClient.setQueryData(queryKeys.projectConfig(activeWs), { data: saved, version: nextVersion });
        queryClient.setQueryData(queryKeys.projectYaml(activeWs), freshYaml);
        await queryClient.invalidateQueries({ queryKey: queryKeys.projectSchema(activeWs) });
        notifications.show({
          title: 'YAML Saved',
          message: `sdg-project.yaml saved as v${version ?? projectVersion ?? 1}`,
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
    },
    [activeWs, projectVersion, queryClient, yamlText]
  );

  const handleRevertYaml = useCallback(() => {
    setYamlText(savedYamlText);
    notifications.show({ title: 'YAML reverted', message: 'Restored last saved sdg-project.yaml.', color: 'gray' });
  }, [savedYamlText]);

  const handleGlobalSave = useCallback(
    async (section: NavSection) => {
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
          notifications.show({
            title: 'Changes Saved',
            message: `Saved configuration for ${activeWs}.`,
            color: 'teal',
          });
        } catch (e) {
          notifications.show({ title: 'Save failed', message: String(e), color: 'red' });
        } finally {
          setGlobalSaving(false);
        }
      }
    },
    [activeWs, canEditActive, config, globalSaving, handleSaveConfig, handleSaveYaml, isConfigDirty, isYamlDirty]
  );

  const handleReloadFromDdls = useCallback(async () => {
    if (!activeWs) return;
    await api.reloadFromDdls(activeWs);
    await onRefreshActiveProject();
    notifications.show({
      title: 'Reloaded from DDLs',
      message: 'Cleared live DB cache and restored DDL schema',
      color: 'indigo',
    });
  }, [activeWs, onRefreshActiveProject]);

  const handleForceSaveConflict = useCallback(
    async (pending: ConflictState) => {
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
    },
    [handleSaveConfig, handleSaveYaml]
  );

  const hasUnsaved = canEditActive && (isConfigDirty || isYamlDirty);

  return {
    config,
    savedConfig,
    undoStack,
    yamlText,
    setYamlText,
    savedYamlText,
    projectVersion,
    liveValidationIssues,
    setLiveValidationIssues,
    globalSaving,
    conflictState,
    setConflictState,
    isConfigDirty,
    isYamlDirty,
    hasUnsaved,
    handleConfigDraftChange,
    handleUndoDraft,
    handleApplyValidationFix,
    handleSaveConfig,
    handleRevertConfig,
    handleSaveYaml,
    handleRevertYaml,
    handleGlobalSave,
    handleReloadFromDdls,
    handleForceSaveConflict,
  };
}
