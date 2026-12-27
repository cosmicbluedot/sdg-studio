import { QueryClient, QueryClientContext, useQuery } from '@tanstack/react-query';
import { useContext } from 'react';
import { api } from '../api';
import { queryKeys } from '../queryClient';
import type { WorkspaceMetadataResponse } from '../types';

const FALLBACK_QUERY_CLIENT = new QueryClient();

export function useAuthMeQuery() {
  return useQuery({
    queryKey: queryKeys.authMe,
    queryFn: () => api.getAuthMe(),
    staleTime: 30_000,
    retry: false,
  });
}

export function useAppMetadataQuery(enabled = true) {
  return useQuery({
    queryKey: queryKeys.appMetadata,
    queryFn: () => api.getMetadata(),
    enabled,
    staleTime: 60_000,
    retry: false,
  });
}

export function useOptionalAppMetadata(): WorkspaceMetadataResponse | undefined {
  const client = useContext(QueryClientContext);
  const { data } = useQuery(
    {
      queryKey: queryKeys.appMetadata,
      queryFn: () => api.getMetadata(),
      enabled: Boolean(client),
      staleTime: 60_000,
      retry: false,
    },
    client ?? FALLBACK_QUERY_CLIENT
  );
  return client ? data : undefined;
}

export function useSecretProvidersQuery(enabled = true) {
  return useQuery({
    queryKey: queryKeys.secretProviders,
    queryFn: () => api.getSecretProviders(),
    enabled,
    staleTime: 60_000,
  });
}

export function useProjectsQuery(enabled = true) {
  return useQuery({
    queryKey: queryKeys.projects,
    queryFn: () => api.listWorkspaces(),
    enabled,
  });
}

export function useProjectSchemaQuery(project: string | null, enabled = true) {
  return useQuery({
    queryKey: queryKeys.projectSchema(project ?? ''),
    queryFn: () => api.getSchema(project!),
    enabled: enabled && Boolean(project),
  });
}

export function useProjectConfigQuery(project: string | null, enabled = true) {
  return useQuery({
    queryKey: queryKeys.projectConfig(project ?? ''),
    queryFn: () => api.getConfigWithVersion(project!),
    enabled: enabled && Boolean(project),
  });
}

export function useProjectYamlQuery(project: string | null, enabled = true) {
  return useQuery({
    queryKey: queryKeys.projectYaml(project ?? ''),
    queryFn: () => api.getConfigYaml(project!),
    enabled: enabled && Boolean(project),
  });
}

export function useProjectRunsQuery(project: string | null, enabled = true) {
  return useQuery({
    queryKey: queryKeys.projectRuns(project ?? ''),
    queryFn: () => api.listWorkspaceRuns(project!),
    enabled: enabled && Boolean(project),
    staleTime: 0,
    refetchOnMount: 'always',
  });
}

export function useProjectWebhooksQuery(project: string | null, enabled = true) {
  return useQuery({
    queryKey: queryKeys.projectWebhooks(project ?? ''),
    queryFn: () => api.listWebhooks(project!),
    enabled: enabled && Boolean(project),
  });
}

export function useVendingScenariosQuery(project: string | null, enabled = true) {
  return useQuery({
    queryKey: queryKeys.vendingScenarios(project ?? ''),
    queryFn: () => api.listVendScenarios(project!),
    enabled: enabled && Boolean(project),
  });
}

export function useVendLeasesQuery(project: string | null, scenario?: string | null, enabled = true) {
  const scenarioKey = scenario ?? '';
  return useQuery({
    queryKey: queryKeys.vendingLeases(project ?? '', scenarioKey),
    queryFn: () => api.listVendLeases(project!, scenario ?? undefined, 100),
    enabled: enabled && Boolean(project),
  });
}
