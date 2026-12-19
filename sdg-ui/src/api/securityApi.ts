import type {
  AdminOverviewResponse,
  AdminProjectSummaryRow,
  AdminSummaryResponse,
  AdminUserRecord,
  AdminUserSummaryRow,
  ApiTokenRecord,
  AuditEvent,
  AuthMeResponse,
  CreatedApiToken,
  MembershipRecord,
  PageResponse,
  ProjectMembershipsResponse,
  ProjectRole,
  SecretProvidersResponse,
  TeamDetailPageResponse,
  TeamRecord,
  TeamSummaryRecord,
} from '../types';
import { buildApiPath, request } from './http';

export const securityApi = {
  getAuthMe: () => request<AuthMeResponse>('/api/auth/me'),

  getSecretProviders: () =>
    request<SecretProvidersResponse>(buildApiPath('/api/v1/secrets/providers')),

  switchDevPersona: (persona: string) =>
    request<AuthMeResponse>('/api/auth/dev-switch', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ persona }),
    }),

  logout: () => request<{ loggedOut: boolean; endSessionUrl?: string }>('/api/auth/logout', { method: 'POST' }),

  listMemberships: (name: string) =>
    request<ProjectMembershipsResponse>(`/api/v1/projects/${encodeURIComponent(name)}/memberships`),

  grantMembership: (
    name: string,
    payload: { principalType: 'USER' | 'GROUP'; principalId: string; role: ProjectRole }
  ) =>
    request<MembershipRecord>(`/api/v1/projects/${encodeURIComponent(name)}/memberships`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
    }),

  revokeMembership: (name: string, membershipId: string) =>
    request<void>(
      `/api/v1/projects/${encodeURIComponent(name)}/memberships/${encodeURIComponent(membershipId)}`,
      { method: 'DELETE' }
    ),

  listApiTokens: () => request<ApiTokenRecord[]>('/api/tokens'),

  createApiToken: (payload: {
    tokenName: string;
    projectScope?: string | null;
    role: ProjectRole;
    expiresInDays?: number;
  }) =>
    request<CreatedApiToken>('/api/tokens', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
    }),

  revokeApiToken: (tokenId: string) =>
    request<void>(`/api/tokens/${encodeURIComponent(tokenId)}`, { method: 'DELETE' }),

  getAdminOverview: () => request<AdminOverviewResponse>('/api/admin/overview'),

  getAdminSummary: () => request<AdminSummaryResponse>('/api/admin/summary'),

  listAdminProjectsPage: (params: { q?: string; dialect?: string; page?: number; size?: number }) => {
    const qs = new URLSearchParams();
    if (params.q) qs.set('q', params.q);
    if (params.dialect && params.dialect !== 'ALL') qs.set('dialect', params.dialect);
    qs.set('page', String(params.page ?? 0));
    qs.set('size', String(params.size ?? 10));
    return request<PageResponse<AdminProjectSummaryRow>>(`/api/admin/projects?${qs.toString()}`);
  },

  listAdminTeamsPage: (params: { q?: string; page?: number; size?: number }) => {
    const qs = new URLSearchParams();
    if (params.q) qs.set('q', params.q);
    qs.set('page', String(params.page ?? 0));
    qs.set('size', String(params.size ?? 10));
    return request<PageResponse<TeamSummaryRecord>>(`/api/admin/teams?${qs.toString()}`);
  },

  getAdminTeamMembersPage: (teamName: string, params: { q?: string; page?: number; size?: number }) => {
    const qs = new URLSearchParams();
    if (params.q) qs.set('q', params.q);
    qs.set('page', String(params.page ?? 0));
    qs.set('size', String(params.size ?? 15));
    return request<TeamDetailPageResponse>(
      `/api/admin/teams/${encodeURIComponent(teamName)}/members?${qs.toString()}`
    );
  },

  listAdminUsersPage: (params: { q?: string; filter?: string; page?: number; size?: number }) => {
    const qs = new URLSearchParams();
    if (params.q) qs.set('q', params.q);
    if (params.filter && params.filter !== 'ALL') qs.set('filter', params.filter);
    qs.set('page', String(params.page ?? 0));
    qs.set('size', String(params.size ?? 15));
    return request<PageResponse<AdminUserSummaryRow>>(`/api/admin/users?${qs.toString()}`);
  },

  getAdminUserDetail: (userId: string) =>
    request<AdminUserRecord>(`/api/admin/users/${encodeURIComponent(userId)}`),

  listAdminAuditPage: (params: { q?: string; category?: string; page?: number; size?: number }) => {
    const qs = new URLSearchParams();
    if (params.q) qs.set('q', params.q);
    if (params.category && params.category !== 'ALL') qs.set('category', params.category);
    qs.set('page', String(params.page ?? 0));
    qs.set('size', String(params.size ?? 15));
    return request<PageResponse<AuditEvent>>(`/api/admin/audit?${qs.toString()}`);
  },

  listAdminTokens: () => request<ApiTokenRecord[]>('/api/admin/tokens'),

  exportMetaDdlUrl: (dialect: string, schema?: string) => {
    const qs = new URLSearchParams({ dialect });
    if (schema?.trim()) qs.set('schema', schema.trim());
    return `/api/admin/meta-ddl?${qs.toString()}`;
  },

  setUserAppAdmin: (userId: string, appAdmin: boolean) =>
    request<AdminUserRecord>(`/api/admin/users/${encodeURIComponent(userId)}/app-admin`, {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ appAdmin }),
    }),

  listUsers: () => request<AdminUserRecord[]>('/api/users'),

  listTeams: () => request<TeamRecord[]>('/api/teams'),

  createTeam: (payload: { teamName: string; description: string }) =>
    request<TeamRecord>('/api/teams', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
    }),

  deleteTeam: (teamName: string) =>
    request<{ deleted: string }>(`/api/teams/${encodeURIComponent(teamName)}`, {
      method: 'DELETE',
    }),

  addTeamMember: (teamName: string, email: string) =>
    request<TeamRecord>(`/api/teams/${encodeURIComponent(teamName)}/members`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ email }),
    }),

  removeTeamMember: (teamName: string, email: string) =>
    request<TeamRecord>(
      `/api/teams/${encodeURIComponent(teamName)}/members?email=${encodeURIComponent(email)}`,
      { method: 'DELETE' }
    ),
};
