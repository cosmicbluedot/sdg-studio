import { notifications } from '@mantine/notifications';
import { useQueryClient } from '@tanstack/react-query';
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { api } from '../api';
import { queryKeys } from '../queryClient';
import type { AuthMeResponse, ProjectRole } from '../types';
import { parseRoute } from '../utils/routing';
import {
  useAppMetadataQuery,
  useAuthMeQuery,
  useProjectConfigQuery,
  useProjectRunsQuery,
  useProjectSchemaQuery,
  useProjectsQuery,
  useProjectYamlQuery,
} from './useProjectQueries';

interface UseWorkspaceSessionOptions {
  onBeforeProjectSwitch?: () => void;
}

export function useWorkspaceSession({ onBeforeProjectSwitch }: UseWorkspaceSessionOptions = {}) {
  const queryClient = useQueryClient();
  const [activeWs, setActiveWs] = useState<string | null>(null);
  const [serverSyncNonce, setServerSyncNonce] = useState(0);
  const preferredTableRef = useRef<string | undefined>(undefined);
  const onBeforeSwitchRef = useRef(onBeforeProjectSwitch);
  onBeforeSwitchRef.current = onBeforeProjectSwitch;

  const authMeQuery = useAuthMeQuery();
  const authMe = authMeQuery.data ?? null;
  const authLoaded = !authMeQuery.isPending;
  const isOidcSignInRequired = Boolean(authLoaded && authMe?.authMode === 'oidc' && !authMe.authenticated);
  const canLoadWorkspaceData = authLoaded && !isOidcSignInRequired;

  const metadataQuery = useAppMetadataQuery(canLoadWorkspaceData);
  const projectsQuery = useProjectsQuery(canLoadWorkspaceData);
  const workspaces = useMemo(() => projectsQuery.data ?? [], [projectsQuery.data]);
  const workspacesLoading = !authLoaded || (canLoadWorkspaceData && projectsQuery.isPending);

  const schemaQuery = useProjectSchemaQuery(activeWs, canLoadWorkspaceData);
  const configQuery = useProjectConfigQuery(activeWs, canLoadWorkspaceData);
  const yamlQuery = useProjectYamlQuery(activeWs, canLoadWorkspaceData);
  const runsQuery = useProjectRunsQuery(activeWs, canLoadWorkspaceData);

  const schema = schemaQuery.data ?? null;
  const serverConfig = configQuery.data?.data ?? null;
  const serverVersion = configQuery.data?.version ?? null;
  const serverYaml = yamlQuery.data ?? null;
  const projectRunCount = runsQuery.data?.length ?? 0;

  const allowProjectDelete = metadataQuery.data?.allowProjectDelete !== false;
  const storageMode = metadataQuery.data?.storageMode ?? 'filesystem';
  const storageEngine = metadataQuery.data?.storageEngine ?? 'Local Filesystem';

  // Listen for session expiration events dispatched by the HTTP client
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

  // Surface initial workspace list failures cleanly
  useEffect(() => {
    if (!projectsQuery.isError) return;
    notifications.show({
      id: 'sdg-workspaces-load-error',
      title: 'Load error',
      message: String(projectsQuery.error),
      color: 'red',
    });
  }, [projectsQuery.isError, projectsQuery.error]);

  // Select initial project once the project list resolves (honoring URL route)
  useEffect(() => {
    if (!canLoadWorkspaceData || !projectsQuery.isSuccess) return;
    if (workspaces.length === 0) {
      if (activeWs !== null) setActiveWs(null);
      return;
    }
    if (activeWs && workspaces.some((w) => w.name === activeWs)) return;
    const initialRoute = parseRoute();
    const routeWs = initialRoute.ws && workspaces.some((w) => w.name === initialRoute.ws) ? initialRoute.ws : null;
    const chosen = routeWs ?? workspaces[0].name;
    preferredTableRef.current = routeWs ? initialRoute.table : undefined;
    setActiveWs(chosen);
  }, [canLoadWorkspaceData, projectsQuery.isSuccess, workspaces, activeWs]);

  const clearActiveProject = useCallback(() => {
    preferredTableRef.current = undefined;
    setActiveWs(null);
  }, []);

  const switchProject = useCallback(
    async (name: string, preferredTable?: string) => {
      preferredTableRef.current = preferredTable;
      onBeforeSwitchRef.current?.();
      setActiveWs(name);
      await Promise.all([
        queryClient.ensureQueryData({
          queryKey: queryKeys.projectSchema(name),
          queryFn: () => api.getSchema(name),
        }),
        queryClient.ensureQueryData({
          queryKey: queryKeys.projectConfig(name),
          queryFn: () => api.getConfigWithVersion(name),
        }),
        queryClient.ensureQueryData({
          queryKey: queryKeys.projectYaml(name),
          queryFn: () => api.getConfigYaml(name),
        }),
        queryClient.ensureQueryData({
          queryKey: queryKeys.projectRuns(name),
          queryFn: () => api.listWorkspaceRuns(name),
        }),
      ]);
    },
    [queryClient]
  );

  const refreshActiveProject = useCallback(
    async (targetWs?: string) => {
      const ws = targetWs ?? activeWs;
      if (!ws) return;
      await Promise.all([
        queryClient.fetchQuery({
          queryKey: queryKeys.projects,
          queryFn: () => api.listWorkspaces(),
          staleTime: 0,
        }),
        queryClient.fetchQuery({
          queryKey: queryKeys.projectSchema(ws),
          queryFn: () => api.getSchema(ws),
          staleTime: 0,
        }),
        queryClient.fetchQuery({
          queryKey: queryKeys.projectConfig(ws),
          queryFn: () => api.getConfigWithVersion(ws),
          staleTime: 0,
        }),
        queryClient.fetchQuery({
          queryKey: queryKeys.projectYaml(ws),
          queryFn: () => api.getConfigYaml(ws),
          staleTime: 0,
        }),
        queryClient.fetchQuery({
          queryKey: queryKeys.projectRuns(ws),
          queryFn: () => api.listWorkspaceRuns(ws),
          staleTime: 0,
        }),
      ]);
      setServerSyncNonce((n) => n + 1);
    },
    [activeWs, queryClient]
  );

  const loadWorkspaces = useCallback(
    async (selectName?: string) => {
      const list = await queryClient.fetchQuery({
        queryKey: queryKeys.projects,
        queryFn: () => api.listWorkspaces(),
        staleTime: 0,
      });
      const initialRoute = parseRoute();
      const chosen = selectName ?? activeWs ?? initialRoute.ws ?? list[0]?.name ?? null;
      if (chosen && list.some((w) => w.name === chosen)) {
        if (chosen === activeWs) {
          await refreshActiveProject(chosen);
        } else {
          await switchProject(chosen, chosen === initialRoute.ws ? initialRoute.table : undefined);
        }
      } else if (list.length > 0) {
        await switchProject(list[0].name);
      } else {
        clearActiveProject();
      }
    },
    [activeWs, clearActiveProject, queryClient, refreshActiveProject, switchProject]
  );

  const invalidateProjectRuns = useCallback(
    (project?: string | null) => {
      const target = project ?? activeWs;
      if (!target) return;
      void queryClient.invalidateQueries({ queryKey: queryKeys.projectRuns(target) });
    },
    [activeWs, queryClient]
  );

  const handleSwitchDevPersona = useCallback(
    async (email: string, onResetAdminSection: () => void) => {
      try {
        const updated = await api.switchDevPersona(email);
        queryClient.setQueryData(queryKeys.authMe, updated);
        if (!updated.user?.canAccessAdminPortal) {
          onResetAdminSection();
        }
        notifications.show({
          title: 'Switched persona',
          message: `Active as ${updated.user?.displayName ?? email} (${updated.user?.appAdmin ? 'APP_ADMIN' : (updated.user?.groups?.[0] ?? 'USER')})`,
          color: 'indigo',
        });
        queryClient.removeQueries({ queryKey: queryKeys.projects });
        await loadWorkspaces(activeWs ?? undefined);
      } catch (e) {
        notifications.show({ title: 'Persona switch failed', message: String(e), color: 'red' });
      }
    },
    [activeWs, loadWorkspaces, queryClient]
  );

  const handleLogout = useCallback(async () => {
    try {
      const res = await api.logout();
      if (res.endSessionUrl) {
        window.location.href = res.endSessionUrl;
        return;
      }
      queryClient.setQueryData<AuthMeResponse | null>(queryKeys.authMe, (prev) =>
        prev ? { ...prev, authenticated: false, user: null } : null
      );
      queryClient.removeQueries({ queryKey: queryKeys.projects });
      clearActiveProject();
    } catch (e) {
      notifications.show({ title: 'Sign out failed', message: String(e), color: 'red' });
    }
  }, [clearActiveProject, queryClient]);

  const activeSummary = useMemo(() => workspaces.find((w) => w.name === activeWs) ?? null, [workspaces, activeWs]);
  const dataSources = schema?.dataSources ?? [];
  const isMultiDs = dataSources.length > 1;
  const openAuthMode = authMe?.authMode === 'none';
  const activeUserRole: ProjectRole | 'APP_ADMIN' = authMe?.user?.appAdmin
    ? 'APP_ADMIN'
    : (activeSummary?.myRole ?? 'VIEWER');

  const permissions = useMemo(() => {
    const activePermSet = new Set(activeSummary?.myPermissions ?? []);
    const globalPermSet = new Set(authMe?.user?.globalPermissions ?? []);
    const canActive = (perm: string) => openAuthMode || activePermSet.has(perm as never);
    const canGlobal = (perm: string) => openAuthMode || globalPermSet.has(perm as never);
    return {
      canEditActive: canActive('PROJECT_EDIT'),
      canManageActive: canActive('MEMBERSHIP_MANAGE'),
      canRunActive: canActive('RUN_EXECUTE'),
      canDeleteActive: allowProjectDelete && Boolean(activeWs) && canActive('PROJECT_DELETE'),
      canCreateProjects: canGlobal('PROJECT_CREATE'),
    };
  }, [activeSummary?.myPermissions, authMe?.user?.globalPermissions, openAuthMode, allowProjectDelete, activeWs]);

  const projectSelectData = useMemo(() => {
    const myProjects = workspaces.filter((w) => !w.sample).map((w) => ({ value: w.name, label: w.name }));
    const sampleProjects = workspaces
      .filter((w) => w.sample)
      .map((w) => ({ value: w.name, label: `${w.name} (Sample)` }));
    return [
      ...(myProjects.length > 0 ? [{ group: 'My Projects', items: myProjects }] : []),
      ...(sampleProjects.length > 0 ? [{ group: 'Sample Projects', items: sampleProjects }] : []),
    ];
  }, [workspaces]);

  const appBrandName = authMe?.appName?.trim() || 'SDG Studio';

  return {
    authMe,
    authLoaded,
    isOidcSignInRequired,
    appBrandName,
    workspaces,
    workspacesLoading,
    activeWs,
    activeSummary,
    schema,
    serverConfig,
    serverVersion,
    serverYaml,
    serverSyncNonce,
    dataSources,
    isMultiDs,
    projectRunCount,
    allowProjectDelete,
    storageMode,
    storageEngine,
    openAuthMode,
    activeUserRole,
    ...permissions,
    projectSelectData,
    preferredTableRef,
    switchProject,
    loadWorkspaces,
    refreshActiveProject,
    clearActiveProject,
    invalidateProjectRuns,
    handleSwitchDevPersona,
    handleLogout,
  };
}
