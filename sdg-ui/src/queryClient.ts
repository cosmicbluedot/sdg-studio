import { QueryClient } from '@tanstack/react-query';

export const queryClient = new QueryClient({
  defaultOptions: {
    queries: {
      staleTime: 15_000,
      gcTime: 5 * 60_000,
      retry: 1,
      refetchOnWindowFocus: false,
    },
  },
});

export const queryKeys = {
  authMe: ['auth', 'me'] as const,
  secretProviders: ['security', 'secret-providers'] as const,
  projects: ['projects'] as const,
  projectRuns: (project: string) => ['projects', project, 'runs'] as const,
  projectSchema: (project: string) => ['projects', project, 'schema'] as const,
  projectWebhooks: (project: string) => ['projects', project, 'webhooks'] as const,
  vendingScenarios: (project: string) => ['projects', project, 'vending', 'scenarios'] as const,
};
