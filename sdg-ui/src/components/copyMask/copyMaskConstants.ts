import type {
  DataSourceConfig,
  DialectType,
  ExportFormat,
  MaskingConfig,
  MaskStrategy,
  ProjectConfig,
} from '../../types';
import { isSecretReference } from '../runs/runTargetStorage';

export const FORMAT_OPTIONS: { value: ExportFormat; label: string }[] = [
  { value: 'JDBC', label: 'Direct Target DB (JDBC)' },
  { value: 'SQL', label: 'SQL Script' },
  { value: 'CSV', label: 'CSV' },
  { value: 'JSON', label: 'JSON' },
  { value: 'NDJSON', label: 'NDJSON' },
  { value: 'PARQUET', label: 'Parquet' },
  { value: 'DELTA', label: 'Delta Lake' },
  { value: 'CDC_DEBEZIUM', label: 'Debezium CDC' },
  { value: 'DOCUMENT_NDJSON', label: 'Document NDJSON' },
  { value: 'ELASTICSEARCH_BULK', label: 'Elasticsearch _bulk' },
];

export const MASK_STRATEGIES: { group: string; items: { value: MaskStrategy; label: string }[] }[] = [
  {
    group: 'Format-Preserving Encryption (Bijective / Reversible)',
    items: [
      { value: 'FPE_FORMAT', label: 'FPE · Format & Case Preserving' },
      { value: 'FPE_CREDIT_CARD', label: 'FPE · Card (BIN + Luhn)' },
      { value: 'FPE_SSN', label: 'FPE · SSN (Delimiter Preserving)' },
      { value: 'FPE_IBAN', label: 'FPE · IBAN (Country + mod-97)' },
      { value: 'FPE_INTEGER', label: 'FPE · Integer ID (PK/FK Safe)' },
    ],
  },
  {
    group: 'Identity & Contact',
    items: [
      { value: 'FIRST_NAME', label: 'First Name' },
      { value: 'LAST_NAME', label: 'Last Name' },
      { value: 'FULL_NAME', label: 'Full Name' },
      { value: 'EMAIL', label: 'Email (@example.test)' },
      { value: 'EMAIL_PRESERVE_DOMAIN', label: 'Email (Preserve Domain)' },
      { value: 'PHONE', label: 'Phone Number' },
      { value: 'SSN', label: 'Test SSN (9xx-xx-xxxx)' },
    ],
  },
  {
    group: 'Location & Org',
    items: [
      { value: 'ADDRESS', label: 'Street Address' },
      { value: 'CITY', label: 'City' },
      { value: 'ZIP', label: 'ZIP / Postal Code' },
      { value: 'COMPANY', label: 'Company Name' },
    ],
  },
  {
    group: 'Financial & Codes',
    items: [
      { value: 'CREDIT_CARD', label: 'Luhn Test Card' },
      { value: 'ACCOUNT_CODE', label: 'Account / Member Code' },
      { value: 'HASH_PRESERVE_FORMAT', label: 'Format-Preserving HMAC' },
    ],
  },
  {
    group: 'Dates & Numbers',
    items: [
      { value: 'DATE_SHIFT', label: 'Date Shift (±30 days)' },
      { value: 'NUMERIC_NOISE', label: 'Numeric Noise (±15%)' },
    ],
  },
  {
    group: 'Redaction',
    items: [
      { value: 'TEXT_REDACT', label: 'Redact Free Text' },
      { value: 'CONSTANT', label: 'Fixed Constant (REDACTED)' },
      { value: 'NULLIFY', label: 'Set to NULL' },
    ],
  },
];

export function isFpeStrategy(strategy: MaskStrategy | null | undefined): boolean {
  return (
    strategy === 'FPE_FORMAT' ||
    strategy === 'FPE_CREDIT_CARD' ||
    strategy === 'FPE_SSN' ||
    strategy === 'FPE_IBAN' ||
    strategy === 'FPE_INTEGER'
  );
}

export interface SessionCreds {
  sourceDsId: string;
  sourceUrl: string;
  sourceUser: string;
  sourcePass: string;
  targetUrl: string;
  targetUser: string;
  targetPass: string;
  targetLoadMode: 'APPEND' | 'CLEAN_AND_LOAD';
}

export function credStorageKey(workspace: string): string {
  return `sdg.copyMaskCreds.${workspace}`;
}

type StoredSessionCreds = Omit<SessionCreds, 'sourcePass' | 'targetPass'> & {
  sourcePassRef?: string;
  targetPassRef?: string;
};

export function loadSessionCreds(workspace: string, dataSources: DataSourceConfig[]): SessionCreds {
  const firstDs = dataSources[0];
  try {
    const raw = window.sessionStorage.getItem(credStorageKey(workspace));
    if (raw) {
      const parsed = JSON.parse(raw) as Partial<SessionCreds> & { sourcePassRef?: string; targetPassRef?: string };
      // Strip any legacy saved literal passwords immediately — literal passwords live in React memory only
      if (parsed.sourcePass || parsed.targetPass) {
        const sanitized: Partial<StoredSessionCreds> = {
          sourceDsId: parsed.sourceDsId,
          sourceUrl: parsed.sourceUrl,
          sourceUser: parsed.sourceUser,
          targetUrl: parsed.targetUrl,
          targetUser: parsed.targetUser,
          targetLoadMode: parsed.targetLoadMode,
          ...(isSecretReference(parsed.sourcePassRef) ? { sourcePassRef: parsed.sourcePassRef } : {}),
          ...(isSecretReference(parsed.targetPassRef) ? { targetPassRef: parsed.targetPassRef } : {}),
        };
        window.sessionStorage.setItem(credStorageKey(workspace), JSON.stringify(sanitized));
      }
      return {
        sourceDsId: parsed.sourceDsId ?? firstDs?.id ?? 'default',
        sourceUrl: parsed.sourceUrl ?? firstDs?.jdbcUrl ?? '',
        sourceUser: parsed.sourceUser ?? '',
        sourcePass: isSecretReference(parsed.sourcePassRef) ? parsed.sourcePassRef!.trim() : '',
        targetUrl: parsed.targetUrl ?? '',
        targetUser: parsed.targetUser ?? '',
        targetPass: isSecretReference(parsed.targetPassRef) ? parsed.targetPassRef!.trim() : '',
        targetLoadMode: parsed.targetLoadMode === 'CLEAN_AND_LOAD' ? 'CLEAN_AND_LOAD' : 'APPEND',
      };
    }
  } catch {
    // ignore storage errors
  }
  return {
    sourceDsId: firstDs?.id ?? 'default',
    sourceUrl: firstDs?.jdbcUrl ?? '',
    sourceUser: '',
    sourcePass: '',
    targetUrl: '',
    targetUser: '',
    targetPass: '',
    targetLoadMode: 'APPEND',
  };
}

export function saveSessionCreds(workspace: string, creds: SessionCreds): void {
  try {
    const { sourcePass, targetPass, ...rest } = creds;
    const safe: StoredSessionCreds = {
      ...rest,
      ...(isSecretReference(sourcePass) ? { sourcePassRef: sourcePass.trim() } : {}),
      ...(isSecretReference(targetPass) ? { targetPassRef: targetPass.trim() } : {}),
    };
    window.sessionStorage.setItem(credStorageKey(workspace), JSON.stringify(safe));
  } catch {
    // ignore storage errors
  }
}

export function guessDefaultMaskStrategy(col: { name: string; logicalType: string }): MaskStrategy {
  const norm = col.name.replace(/_/g, '').toLowerCase();
  if (col.logicalType === 'DATE' || col.logicalType === 'TIMESTAMP') return 'DATE_SHIFT';
  if (
    col.logicalType === 'DECIMAL' ||
    col.logicalType === 'INTEGER' ||
    col.logicalType === 'BIGINT' ||
    col.logicalType === 'DOUBLE'
  ) {
    return 'NUMERIC_NOISE';
  }
  if (norm === 'firstname' || norm === 'fname' || norm === 'givenname') return 'FIRST_NAME';
  if (norm === 'lastname' || norm === 'lname' || norm === 'surname') return 'LAST_NAME';
  if (norm === 'fullname' || norm.includes('customername') || norm.includes('contactname')) return 'FULL_NAME';
  if (norm.includes('email')) return 'EMAIL';
  if (norm.includes('phone') || norm.includes('mobile')) return 'PHONE';
  if (norm.includes('ssn') || norm.includes('taxid')) return 'SSN';
  if (norm.includes('street') || norm.includes('address')) return 'ADDRESS';
  if (norm === 'city' || norm === 'cityname') return 'CITY';
  if (norm === 'zip' || norm === 'zipcode' || norm === 'postalcode') return 'ZIP';
  if (norm.includes('company') || norm.includes('vendor')) return 'COMPANY';
  if (norm.includes('cardnum') || norm.includes('creditcard')) return 'CREDIT_CARD';
  if (norm === 'bio' || norm === 'notes' || norm.includes('comment')) return 'TEXT_REDACT';
  return 'HASH_PRESERVE_FORMAT';
}

export function jdbcUrlPlaceholderForDialect(dialect?: DialectType, role: 'source' | 'target' = 'source'): string {
  switch (String(dialect ?? '').toUpperCase()) {
    case 'DB2_ZOS':
    case 'DB2_LUW':
      return 'jdbc:db2://host:50000/DBNAME';
    case 'ORACLE':
      return 'jdbc:oracle:thin:@//host:1521/FREEPDB1';
    case 'SQL_SERVER':
      return 'jdbc:sqlserver://host:1433;databaseName=app';
    case 'MYSQL':
      return 'jdbc:mysql://host:3306/app';
    case 'MARIADB':
      return 'jdbc:mariadb://host:3306/app';
    case 'COCKROACHDB':
      return 'jdbc:cockroachdb://host:26257/app';
    case 'DUCKDB':
      return 'jdbc:duckdb:';
    case 'CLICKHOUSE':
      return 'jdbc:clickhouse://host:8123/default';
    default:
      return role === 'target' ? 'jdbc:postgresql://qa-host:5432/appdb' : 'jdbc:postgresql://host:5432/app';
  }
}

export function buildCopyMaskCliSnippet(params: {
  workspace: string;
  multiDataSource: boolean;
  creds: SessionCreds;
  formats: ExportFormat[];
  effectiveIncludedTables: string[];
  masking: MaskingConfig;
  config: ProjectConfig;
  sourceDialect?: DialectType;
}): string {
  const { workspace, multiDataSource, creds, formats, effectiveIncludedTables, masking, config, sourceDialect } =
    params;
  const srcPlaceholder = sourceDialect
    ? jdbcUrlPlaceholderForDialect(sourceDialect, 'source')
    : 'jdbc:postgresql://staging-host:5432/appdb';
  const tgtPlaceholder = sourceDialect
    ? jdbcUrlPlaceholderForDialect(sourceDialect, 'target')
    : 'jdbc:postgresql://qa-host:5432/appdb';
  return [
    'java -jar sdg-cli.jar copy-mask \\',
    `  -p workspaces/${workspace}/sdg-project.yaml \\`,
    ...(multiDataSource ? [`  --source-ds "${creds.sourceDsId}" \\`] : []),
    `  --source-url "${creds.sourceUrl || srcPlaceholder}" \\`,
    '  --source-user "$SDG_SRC_USER" --source-password "$SDG_SRC_PASS" \\',
    ...(formats.includes('JDBC')
      ? [
          `  --target-url "${creds.targetUrl || tgtPlaceholder}" \\`,
          '  --target-user "$SDG_TGT_USER" --target-password "$SDG_TGT_PASS" \\',
          `  --load-mode ${creds.targetLoadMode} \\`,
        ]
      : []),
    ...(masking.subset?.enabled && masking.subset.anchorTable
      ? [
          `  --anchor-table "${masking.subset.anchorTable}" \\`,
          `  --subset-mode ${masking.subset.mode ?? 'PERCENT'} \\`,
          ...((masking.subset.mode ?? 'PERCENT') === 'PERCENT'
            ? [`  --subset-percent ${masking.subset.percent ?? 10} \\`]
            : []),
          ...(masking.subset.mode === 'ROW_COUNT' ? [`  --subset-rows ${masking.subset.rowCount ?? 500} \\`] : []),
          ...(masking.subset.whereClause
            ? [`  --subset-where "${masking.subset.whereClause.replace(/\\/g, '\\\\').replace(/"/g, '\\"')}" \\`]
            : []),
          ...(masking.subset.fullCopyTables?.length
            ? [`  --full-copy-tables "${masking.subset.fullCopyTables.join(',')}" \\`]
            : []),
          ...(masking.subset.excludedTables?.length
            ? [`  --exclude-tables "${masking.subset.excludedTables.join(',')}" \\`]
            : []),
        ]
      : effectiveIncludedTables.length > 0
        ? [`  --tables "${effectiveIncludedTables.join(',')}" \\`]
        : []),
    `  --fk-mode ${masking.fkMode ?? 'FK_COHERENT'} \\`,
    `  --max-rows ${masking.defaultMaxRowsPerTable ?? 5000} \\`,
    `  --batch-size ${masking.batchCommitSize ?? config.chunkCommitSize ?? 2000} \\`,
    `  --parallelism ${masking.parallelism ?? 4} \\`,
    `  -f ${formats.join(',') || 'SQL'}`,
  ].join('\n');
}
