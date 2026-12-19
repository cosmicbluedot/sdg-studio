import type { DataSourceConfig, JdbcTargetSpec } from '../../types';

const SECRET_REF_PATTERN = /^(env|file|vault|aws-sm):.+$/i;

export function isSecretReference(value: string | null | undefined): boolean {
  return Boolean(value && SECRET_REF_PATTERN.test(value.trim()));
}

export function runTargetSessionKey(workspace: string): string {
  return `sdg.jdbcTargets.${workspace}`;
}

type StoredRunTarget = Omit<JdbcTargetSpec, 'password'> & {
  /** Safe server-side secret pointer (env:, file:, vault:, aws-sm:) — NEVER a literal password. */
  passwordRef?: string;
};

export function persistRunTargetsWithoutPasswords(
  workspace: string,
  map: Record<string, JdbcTargetSpec>
): void {
  try {
    const sanitized: Record<string, StoredRunTarget> = {};
    for (const [k, v] of Object.entries(map)) {
      const { password, ...rest } = v;
      sanitized[k] = isSecretReference(password)
        ? { ...rest, passwordRef: password.trim() }
        : rest;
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
      if (Object.values(saved).some((v) => Boolean(v?.password))) {
        const cleaned: Record<string, JdbcTargetSpec> = {};
        for (const [k, v] of Object.entries(saved)) {
          cleaned[k] = {
            jdbcUrl: v.jdbcUrl ?? '',
            username: v.username ?? '',
            password: isSecretReference(v.passwordRef) ? v.passwordRef! : '',
            loadMode: v.loadMode ?? 'APPEND',
            allowProdOverride: v.allowProdOverride ?? false,
            bulkLoadMode: v.bulkLoadMode ?? 'AUTO',
            allowLocalInfile: v.allowLocalInfile ?? false,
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
      // Literal passwords stay strictly in React memory; only safe server-side secret references are restored
      password: isSecretReference(prev?.passwordRef) ? prev!.passwordRef!.trim() : '',
      loadMode: prev?.loadMode ?? 'APPEND',
      allowProdOverride: prev?.allowProdOverride ?? false,
      bulkLoadMode: prev?.bulkLoadMode ?? 'AUTO',
      allowLocalInfile: prev?.allowLocalInfile ?? false,
    };
  }
  return result;
}
