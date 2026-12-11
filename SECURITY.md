# Security Policy & Enterprise Architecture Standards

Synthetic Data Generator (**SDG Studio**) is engineered for enterprise Dev/QA environments and strict security review boards.

## 1. Security Controls Built Into SDG

### Zero Credential Persistence & Secret Redaction
- Database passwords and optional HMAC masking secrets are **never** written to `sdg-project.yaml`, run metadata JSON files, server logs, or HTTP error responses.
- In SDG Studio Web UI, connection credentials live strictly in browser `sessionStorage` (wiped automatically when the tab closes). In CLI / CI pipelines, pass secrets via environment variables (`$SDG_SRC_PASS`, `$SDG_TGT_PASS`, `SDG_MASK_SECRET`).
- `JdbcSecurityValidator.redactJdbcUrl(...)` and `sanitizeErrorMessage(...)` strip embedded JDBC URL passwords and secret tokens before logging or returning REST responses.

### JDBC Injection, SSRF & Deserialization RCE Protection (`JdbcSecurityValidator`)
- Every JDBC connection across the server and CLI validates the URL against a strict scheme allowlist (`jdbc:postgresql:`, `jdbc:mysql:`, `jdbc:sqlserver:`, `jdbc:db2:`, `jdbc:oracle:`).
- Blocks known dangerous JDBC driver properties (`autoDeserialize`, `queryInterceptors`, `statementInterceptors`, `allowLoadLocalInfile`, `allowUrlInLocalInfile`, `socketFactory`, `sslfactory`, `loggerFile`, `INIT=`, `RUNSCRIPT`, `ldap:`, `rmi:`, `jndi:`, `file://`).
- Enforces **Production Target Guard** (`protectedHostPatterns`, defaulting to `(?i).*prod.*` and `(?i).*prd.*`) on all Direct DB writes, AND blocks accidental **Source == Target self-overwrite** during Copy-and-Mask migrations unless explicitly overridden.

### Read-Only Source Enforcement & SQL Predicate Sanitization (`SqlSafetyGuard`)
- All Copy-and-Mask source connections invoke `connection.setReadOnly(true)` (best-effort across drivers) and enforce query timeouts.
- Optional per-table `WHERE` subset filters are validated by `SqlSafetyGuard` — rejecting statement terminators (`;`), SQL comments (`--`, `/* */`), `UNION`, DML/DDL keywords (`INSERT`, `UPDATE`, `DELETE`, `DROP`, `ALTER`, `TRUNCATE`, `EXEC`, `MERGE`), sleep/file functions, and unbalanced quotes/parentheses.
- All table and column identifiers are dialect-quoted via `DatabaseDialect.quoteIdentifier(...)` and strictly sourced from introspected schema metadata.

### Cryptographically Keyed PII Masking (`HmacSHA256`)
- `DataMasker` uses keyed **`HmacSHA256`** (`javax.crypto.Mac`) with deterministic seed + optional `SDG_MASK_SECRET` / session salt.
- Masked tokens are non-reversible (resistant to dictionary/rainbow-table attacks against SSNs, emails, and phone numbers) while remaining 100% deterministic across tables and databases so relational joins stay intact.
- Dry-Run Preview and Migration Audit Reports perform automated **zero-PII-leak verification** across all masked columns.

### Sandboxed Expression Evaluation & Upload Hardening
- Custom `COMPUTED` and `CONDITIONAL` SpEL expressions execute exclusively inside Spring's `SimpleEvaluationContext.forReadOnlyDataBinding()` — blocking arbitrary Java type instantiation (`T(java.lang.Runtime)`), reflection, and method invocation.
- Workspace ZIP imports enforce **Zip-Slip path canonicalization**, **Zip-Bomb bounds** (max 500 entries, max 50 MB decompressed), and a strict file extension allowlist (`.yaml`, `.yml`, `.sql`, `.ddl`, `.csv`, `.json`, `.txt`, `.md`).
- Runtime JDBC driver JAR uploads verify PKZip magic bytes (`50 4B 03 04`) and can be disabled entirely in shared deployments via `SDG_ALLOW_DRIVER_UPLOAD=false` (and project deletion via `SDG_ALLOW_PROJECT_DELETE=false`).

### HTTP Security Headers (`SecurityHeadersFilter` & `GlobalExceptionHandler`)
- All responses include `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`, `Referrer-Policy: no-referrer`, `Permissions-Policy`, and a strict `Content-Security-Policy` (`frame-ancestors 'none'`, `object-src 'none'`).
- All `/api/**` responses include `Cache-Control: no-store, no-cache, must-revalidate`.
- `GlobalExceptionHandler` returns sanitized structured JSON errors and suppresses internal JVM stack traces from HTTP responses.

---

## 2. Hardened Shared Deployment Checklist

When hosting SDG Studio for a team (e.g., on internal Kubernetes / OpenShift / Podman):
1. Terminate TLS (HTTPS) at your ingress/reverse proxy and place SDG behind your corporate SSO / OIDC proxy (e.g., OAuth2 Proxy, Envoy, or Ping/Okta gateway).
2. Set `SDG_ALLOW_PROJECT_DELETE=false` and `SDG_ALLOW_DRIVER_UPLOAD=false` (pre-mount vetted JDBC driver JARs read-only into `/app/drivers:ro`).
3. Provide a dedicated `SDG_MASK_SECRET` environment variable from your secrets manager (Vault / AWS Secrets Manager / Kubernetes Secret) for production-to-QA Copy & Mask pipelines.
4. Use dedicated **read-only** database accounts for Source connections and **non-production** Dev/QA accounts for Target connections.

---

## 3. Reporting a Vulnerability

Please open a private security advisory in the repository rather than filing a public issue with exploit details.
