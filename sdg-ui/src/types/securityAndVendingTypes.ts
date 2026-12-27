import type { BulkLoadMode } from './runAndMaskingTypes';
import type { DataSourceConfig, DialectType } from './schemaTypes';

export type ProjectRole = 'VIEWER' | 'RUNNER' | 'EDITOR' | 'PROJECT_ADMIN';

/** Fine-grained project capabilities matching dev.sdg.server.security.Permission 1:1. */
export type ProjectPermission =
  | 'PROJECT_READ'
  | 'PROJECT_EDIT'
  | 'PROJECT_DELETE'
  | 'PII_POLICY_EDIT'
  | 'SCHEMA_EDIT'
  | 'REVISION_RESTORE'
  | 'RUN_READ'
  | 'RUN_EXECUTE'
  | 'RUN_COPY_MASK_EXECUTE'
  | 'RUN_ROLLBACK'
  | 'JOB_APPROVE'
  | 'MEMBERSHIP_MANAGE'
  | 'AUDIT_READ';

/** Global platform capabilities issued by /api/auth/me. */
export type GlobalPermission =
  | 'PROJECT_CREATE'
  | 'ADMIN_PORTAL_ACCESS'
  | 'API_TOKEN_MANAGE'
  | 'DRIVER_UPLOAD'
  | 'USERS_MANAGE'
  | 'GLOBAL_AUDIT_READ';

export interface WorkspaceSummary {
  name: string;
  dialect: DialectType;
  seed: number;
  ddlFileCount: number;
  tableCount: number;
  dataSourceCount: number;
  ddlFiles: string[];
  dataSources: DataSourceConfig[];
  sample: boolean;
  version?: number;
  myRole?: ProjectRole;
  myPermissions?: ProjectPermission[];
}

export interface DevPersona {
  id: string;
  email: string;
  displayName: string;
  roleBadge: string;
  description: string;
  appAdmin: boolean;
  groups: string[];
}

export interface AuthUserInfo {
  userId: string;
  email: string;
  displayName: string;
  appAdmin: boolean;
  groups: string[];
  authMethod: string;
  canCreateProject: boolean;
  canAccessAdminPortal: boolean;
  canManageApiTokens: boolean;
  globalPermissions?: GlobalPermission[];
}

export interface UserProjectRole {
  projectName: string;
  role: string;
  source: string;
}

export interface AdminUserRecord {
  userId: string;
  issuer: string;
  subject: string;
  email: string;
  displayName: string;
  appAdmin: boolean;
  createdAt: string;
  lastLoginAt: string | null;
  teams?: string[];
  projectRoles?: UserProjectRole[];
}

export interface TeamRecord {
  teamName: string;
  description: string;
  createdBy: string | null;
  createdAt: string;
  members: string[];
}

export interface MembershipRecord {
  membershipId: string;
  projectName: string;
  principalType: 'USER' | 'GROUP';
  principalId: string;
  role: ProjectRole;
  grantedBy: string | null;
  grantedAt: string;
}

export interface AdminProjectRow {
  name: string;
  dialect: string;
  tableCount: number;
  dataSourceCount: number;
  version: number;
  sample: boolean;
  myRole: ProjectRole;
  memberCount: number;
  memberships: MembershipRecord[];
}

export interface RoleCapabilityRow {
  role: string;
  description: string;
  permissions: string[];
}

export interface ApiTokenRecord {
  tokenId: string;
  tokenName: string;
  ownerUserId: string;
  projectScope: string | null;
  role: ProjectRole;
  expiresAt: string | null;
  revokedAt: string | null;
  createdAt: string;
}

export interface AuditEvent {
  eventId: string;
  occurredAt: string;
  actorId: string | null;
  actorEmail: string | null;
  action: string;
  projectName: string | null;
  targetEnv: string | null;
  metadata: Record<string, unknown>;
}

export interface AdminOverviewResponse {
  isAppAdmin: boolean;
  storageMode: string;
  storageEngine: string;
  projects: AdminProjectRow[];
  users: AdminUserRecord[];
  teams: TeamRecord[];
  auditEvents: AuditEvent[];
  tokens: ApiTokenRecord[];
  roleCapabilities: RoleCapabilityRow[];
}

export interface PageResponse<T> {
  items: T[];
  page: number;
  size: number;
  totalElements: number;
  totalPages: number;
}

export interface AdminSummaryResponse {
  isAppAdmin: boolean;
  storageMode: string;
  storageEngine: string;
  migrationMode: string;
  projectCount: number;
  accessibleProjectCount: number;
  teamCount: number;
  userCount: number;
  auditCount: number;
  activeTokenCount: number;
  roleCapabilities: RoleCapabilityRow[];
}

export interface AdminProjectSummaryRow {
  name: string;
  dialect: string;
  tableCount: number;
  dataSourceCount: number;
  version: number;
  sample: boolean;
  myRole: ProjectRole;
  teamCount: number;
  userCount: number;
  memberCount: number;
}

export interface TeamSummaryRecord {
  teamName: string;
  description: string;
  createdBy: string | null;
  createdAt: string;
  memberCount: number;
  projectCount: number;
}

export interface TeamDetailPageResponse {
  teamName: string;
  description: string;
  createdBy: string | null;
  createdAt: string;
  members: PageResponse<string>;
  assignedProjects: { projectName: string; role: string }[];
}

export interface AdminUserSummaryRow {
  userId: string;
  issuer: string;
  email: string;
  displayName: string;
  appAdmin: boolean;
  lastLoginAt: string | null;
  teamCount: number;
  projectCount: number;
}

export interface AuthMeResponse {
  authenticated: boolean;
  authMode: 'none' | 'dev' | 'oidc';
  appName?: string;
  providerName: string;
  loginUrl: string | null;
  logoutUrl: string | null;
  user: AuthUserInfo | null;
  devPersonas: DevPersona[];
}

export interface ProjectMembershipsResponse {
  project: string;
  myRole: ProjectRole;
  canManage: boolean;
  memberships: MembershipRecord[];
  roleCapabilities?: RoleCapabilityRow[];
}

export interface CreatedApiToken {
  token: ApiTokenRecord;
  plaintextSecret: string;
}

export interface ProjectRevision {
  revisionId: string;
  projectName: string;
  revNo: number;
  contentHash: string;
  changeSummary: string | null;
  createdBy: string | null;
  createdAt: string;
  configYaml?: string | null;
}

// --- Test Data Vending & Ephemeral Pools ---

export type VendOutputFormat = 'JSON' | 'SQL' | 'CSV';
export type VendSeedMode = 'SEQUENTIAL' | 'RANDOM' | 'FIXED';
export type VendLeaseStatus = 'AVAILABLE' | 'CHECKED_OUT' | 'CONSUMED' | 'EXPIRED_PENDING_ROLLBACK';

export interface VendingScenario {
  scenarioId: string;
  projectName: string;
  slug: string;
  displayName: string;
  description?: string | null;
  subsetTables: string[];
  includeChildren: boolean;
  rowsPerTable: number;
  outputFormat: VendOutputFormat;
  seedMode: VendSeedMode;
  fixedSeed?: number | null;
  nextSeedSeq: number;
  defaultTtlSeconds: number;
  burnAfterUse: boolean;
  poolTargetSize: number;
  autoReplenish: boolean;
  createdBy?: string | null;
  createdAt: string;
  updatedAt: string;
}

export interface VendPoolCounts {
  available: number;
  checkedOut: number;
  consumed: number;
  expiredPendingRollback: number;
}

export interface VendScenarioSummary {
  scenario: VendingScenario;
  counts: VendPoolCounts;
}

export interface VendLeaseView {
  leaseId: string;
  scenarioId: string;
  scenarioSlug: string;
  projectName: string;
  status: VendLeaseStatus;
  seed: number;
  rowCounts: Record<string, number>;
  holder?: string | null;
  manifestRunId?: string | null;
  createdAt: string;
  checkedOutAt?: string | null;
  expiresAt?: string | null;
}

export interface EphemeralJdbcTarget {
  jdbcUrl: string;
  username?: string;
  password?: string;
  dialect?: DialectType;
  allowProdOverride?: boolean;
  bulkLoadMode?: BulkLoadMode;
  allowLocalInfile?: boolean;
}

export interface VendResponse {
  vendId: string;
  workspace: string;
  seed: number;
  durationMs: number;
  format: VendOutputFormat;
  qualityPassed: boolean;
  truncated: boolean;
  replayedFromIdempotencyKey: boolean;
  rowCounts: Record<string, number>;
  columns: Record<string, string[]>;
  tables: Record<string, Record<string, unknown>[]>;
  formattedText?: string | null;
  formattedFiles: Record<string, string>;
}

export interface SaveVendScenarioRequest {
  slug?: string;
  displayName: string;
  description?: string | null;
  subsetTables?: string[];
  includeChildren?: boolean;
  rowsPerTable?: number;
  outputFormat?: VendOutputFormat;
  seedMode?: VendSeedMode;
  fixedSeed?: number | null;
  defaultTtlSeconds?: number;
  burnAfterUse?: boolean;
  poolTargetSize?: number;
  autoReplenish?: boolean;
}

export interface VendCheckoutResponse {
  lease: VendLeaseView;
  replayedFromIdempotencyKey: boolean;
  servedFromPool: boolean;
  format: VendOutputFormat;
  qualityPassed: boolean;
  truncated: boolean;
  columns: Record<string, string[]>;
  tables: Record<string, Record<string, unknown>[]>;
  formattedText?: string | null;
  formattedFiles: Record<string, string>;
}

export interface VendReleaseResponse {
  lease: VendLeaseView;
  rolledBackRows: number;
  message: string;
}

export interface VendRefillResponse {
  scenarioSlug: string;
  added: number;
  counts: VendPoolCounts;
}
