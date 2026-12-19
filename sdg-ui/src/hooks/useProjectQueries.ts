import { useQuery } from '@tanstack/react-query';
import { api } from '../api';
import { queryKeys } from '../queryClient';

export function useAuthMeQuery() {
  return useQuery({
    queryKey: queryKeys.authMe,
    queryFn: () => api.getAuthMe(),
    staleTime: 30_000,
  });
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

export function useProjectSchemaQuery(project: string | null) {
  return useQuery({
    queryKey: queryKeys.projectSchema(project ?? ''),
    queryFn: () => api.getSchema(project!),
    enabled: Boolean(project),
  });
}

export function useProjectRunsQuery(project: string | null) {
  return useQuery({
    queryKey: queryKeys.projectRuns(project ?? ''),
    queryFn: () => api.listWorkspaceRuns(project!),
    enabled: Boolean(project),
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
