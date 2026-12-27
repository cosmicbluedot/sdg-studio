import { Fieldset } from '@mantine/core';
import { createContext, type ReactNode, useContext, useMemo } from 'react';
import type { GlobalPermission, ProjectPermission, ProjectRole } from '../types';

/**
 * Capability-Based Authorization (PBAC) context for SDG Studio.
 *
 * The backend ({@code AuthorizationService} + {@code ProjectRole}) is the single authoritative
 * source of permissions: {@code GET /api/v1/projects} returns {@code myPermissions[]} per project
 * and {@code GET /api/auth/me} returns {@code globalPermissions[]}.
 *
 * UI components NEVER branch on role names ({@code role === 'VIEWER'}). Instead, they declare
 * the capability they require via {@link useAuthz}, {@link Can}, {@link CanGlobal}, or
 * {@link CapabilityFieldset}. Adding a new role on the server automatically adapts the UI with
 * zero frontend role-hierarchy duplication.
 */
export interface AuthzContextValue {
  /** Active project's display role badge (for presentation only — never branch logic on it). */
  role: ProjectRole | 'APP_ADMIN';
  /** True when SDG_AUTH_MODE=none (unrestricted local quickstart). */
  openMode: boolean;
  /** True if the active project grants the requested fine-grained capability. */
  can: (permission: ProjectPermission) => boolean;
  /** True if the active project grants at least one of the listed capabilities. */
  canAny: (...permissions: ProjectPermission[]) => boolean;
  /** True if the active project grants all of the listed capabilities. */
  canAll: (...permissions: ProjectPermission[]) => boolean;
  /** True if the signed-in principal holds the requested global platform capability. */
  canGlobal: (permission: GlobalPermission) => boolean;
}

const ALL_PROJECT_PERMS: readonly ProjectPermission[] = [
  'PROJECT_READ',
  'PROJECT_EDIT',
  'PROJECT_DELETE',
  'PII_POLICY_EDIT',
  'SCHEMA_EDIT',
  'REVISION_RESTORE',
  'RUN_READ',
  'RUN_EXECUTE',
  'RUN_COPY_MASK_EXECUTE',
  'RUN_ROLLBACK',
  'JOB_APPROVE',
  'MEMBERSHIP_MANAGE',
  'AUDIT_READ',
];

const ALL_GLOBAL_PERMS: readonly GlobalPermission[] = [
  'PROJECT_CREATE',
  'ADMIN_PORTAL_ACCESS',
  'API_TOKEN_MANAGE',
  'DRIVER_UPLOAD',
  'USERS_MANAGE',
  'GLOBAL_AUDIT_READ',
];

const defaultValue: AuthzContextValue = {
  role: 'VIEWER',
  openMode: false,
  can: () => false,
  canAny: () => false,
  canAll: () => false,
  canGlobal: () => false,
};

const AuthzContext = createContext<AuthzContextValue>(defaultValue);

interface AuthzProviderProps {
  projectPermissions?: readonly ProjectPermission[];
  globalPermissions?: readonly GlobalPermission[];
  role: ProjectRole | 'APP_ADMIN';
  openMode: boolean;
  children: ReactNode;
}

export function AuthzProvider({ projectPermissions, globalPermissions, role, openMode, children }: AuthzProviderProps) {
  const value = useMemo<AuthzContextValue>(() => {
    const projSet = new Set<ProjectPermission>(openMode ? ALL_PROJECT_PERMS : (projectPermissions ?? []));
    const globSet = new Set<GlobalPermission>(openMode ? ALL_GLOBAL_PERMS : (globalPermissions ?? []));
    return {
      role,
      openMode,
      can: (p) => projSet.has(p),
      canAny: (...ps) => ps.some((p) => projSet.has(p)),
      canAll: (...ps) => ps.every((p) => projSet.has(p)),
      canGlobal: (g) => globSet.has(g),
    };
  }, [projectPermissions, globalPermissions, role, openMode]);

  return <AuthzContext.Provider value={value}>{children}</AuthzContext.Provider>;
}

export function useAuthz(): AuthzContextValue {
  return useContext(AuthzContext);
}

interface CanProps {
  /** Single required capability, or list (any-of by default unless {@code requireAll} is true). */
  do: ProjectPermission | readonly ProjectPermission[];
  requireAll?: boolean;
  fallback?: ReactNode;
  children: ReactNode;
}

/**
 * Declarative capability gate for project-scoped actions.
 * Example: {@code <Can do="PROJECT_EDIT"><Button>Save</Button></Can>}
 */
export function Can({ do: required, requireAll = false, fallback = null, children }: CanProps) {
  const { can, canAny, canAll } = useAuthz();
  const allowed = Array.isArray(required)
    ? requireAll
      ? canAll(...required)
      : canAny(...required)
    : can(required as ProjectPermission);
  return <>{allowed ? children : fallback}</>;
}

interface CanGlobalProps {
  do: GlobalPermission;
  fallback?: ReactNode;
  children: ReactNode;
}

/**
 * Declarative capability gate for platform-level actions (Drivers, Admin Portal, New Project, API Tokens).
 */
export function CanGlobal({ do: required, fallback = null, children }: CanGlobalProps) {
  const { canGlobal } = useAuthz();
  return <>{canGlobal(required) ? children : fallback}</>;
}

interface CapabilityFieldsetProps {
  do: ProjectPermission;
  children: ReactNode;
}

/**
 * Semantic HTML {@code <fieldset disabled>} wrapper powered by server capabilities.
 * Automatically disables every nested input/select/button cleanly without scattering
 * {@code disabled={!canEdit}} across dozens of individual fields.
 */
export function CapabilityFieldset({ do: required, children }: CapabilityFieldsetProps) {
  const { can } = useAuthz();
  return (
    <Fieldset variant="unstyled" disabled={!can(required)} p={0} m={0}>
      {children}
    </Fieldset>
  );
}
