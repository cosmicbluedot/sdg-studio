import type { DataSourceConfig, JdbcTargetSpec } from '../../types';

const SECRET_REF_PATTERN = /^(env|file|vault|aws-sm):([^\r\n]+)$/i;

export function isSecretReference(value: string | null | undefined): boolean {
  return Boolean(value && SECRET_REF_PATTERN.test(value.trim()));
}

export function runTargetSessionKey(workspace: string): string {
  return `sdg.jdbcTargets.${workspace}`;
}

/** Non-credential JDBC target settings safe to store in browser sessionStorage. */
type StoredRunTarget = Omit<JdbcTargetSpec, 'password'>;

export function persistRunTargetsWithoutPasswords(workspace: string, map: Record<string, JdbcTargetSpec>): void {
  try {
    const sanitized: Record<string, StoredRunTarget> = {};
    for (const [k, v] of Object.entries(map)) {
      sanitized[k] = {
        jdbcUrl: v.jdbcUrl,
        username: v.username,
        loadMode: v.loadMode,
        allowProdOverride: v.allowProdOverride,
        bulkLoadMode: v.bulkLoadMode,
        allowLocalInfile: v.allowLocalInfile,
        provisionMissingTables: v.provisionMissingTables,
      };
    }
    window.sessionStorage.setItem(runTargetSessionKey(workspace), JSON.stringify(sanitized));
  } catch {
    // ignore storage errors
  }
}

export function loadInitialRunTargets(
  workspace: string,
  dataSources: DataSourceConfig[]
): Record<string, JdbcTargetSpec> {
  let saved: Record<string, Partial<JdbcTargetSpec> & { passwordRef?: string }> = {};
  try {
    const raw = window.sessionStorage.getItem(runTargetSessionKey(workspace));
    if (raw) {
      saved = JSON.parse(raw) as Record<string, Partial<JdbcTargetSpec> & { passwordRef?: string }>;
      if (Object.values(saved).some((v) => Boolean(v?.password || v?.passwordRef))) {
        const cleaned: Record<string, JdbcTargetSpec> = {};
        for (const [k, v] of Object.entries(saved)) {
          cleaned[k] = {
            jdbcUrl: v.jdbcUrl ?? '',
            username: v.username ?? '',
            password: '',
            loadMode: v.loadMode ?? 'APPEND',
            allowProdOverride: v.allowProdOverride ?? false,
            bulkLoadMode: v.bulkLoadMode ?? 'AUTO',
            allowLocalInfile: v.allowLocalInfile ?? false,
            provisionMissingTables: v.provisionMissingTables ?? false,
          };
        }
        persistRunTargetsWithoutPasswords(workspace, cleaned);
      }
    }
  } catch {
    // ignore storage errors
  }

  const result: Record<string, JdbcTargetSpec> = {};
  const list =
    dataSources.length > 0
      ? dataSources
      : [{ id: 'default', name: 'Default Database', dialect: 'GENERIC' as const, ddlFiles: [] }];

  for (const ds of list) {
    const prev = saved[ds.id];
    const url = prev?.jdbcUrl || ds.jdbcUrl || '';
    const isLocalDemo = url.includes('sdg-postgres') || url.includes('sdg-mysql');
    result[ds.id] = {
      jdbcUrl: url,
      username: prev?.username ?? (isLocalDemo ? 'sdg' : ''),
      // Passwords and secret pointers stay strictly in React component memory
      password: '',
      loadMode: prev?.loadMode ?? 'APPEND',
      allowProdOverride: prev?.allowProdOverride ?? false,
      bulkLoadMode: prev?.bulkLoadMode ?? 'AUTO',
      allowLocalInfile: prev?.allowLocalInfile ?? false,
      provisionMissingTables: prev?.provisionMissingTables ?? false,
    };
  }
  return result;
}

export function applyCredentialsAcrossTargets(
  prev: Record<string, JdbcTargetSpec>,
  sources: DataSourceConfig[]
): Record<string, JdbcTargetSpec> {
  const first = prev[sources[0]?.id];
  if (!first) return prev;
  const next: Record<string, JdbcTargetSpec> = {};
  for (const ds of sources) {
    const cur = prev[ds.id] ?? {
      jdbcUrl: ds.jdbcUrl ?? '',
      username: '',
      password: '',
      loadMode: 'APPEND' as const,
      allowProdOverride: false,
    };
    next[ds.id] = { ...cur, username: first.username, password: first.password };
  }
  return next;
}
