# Security Policy & Enterprise Architecture Standards

Synthetic Data Generator (**SDG Studio**) is engineered for enterprise Dev/QA environments and strict security review boards.

## 1. Security Controls Built Into SDG

### Zero Credential Persistence & Secret Redaction
- Database passwords and optional HMAC masking secrets are **never** written to `sdg-project.yaml`, run metadata JSON files, server logs, or HTTP error responses.
- In SDG Studio Web UI, database passwords live strictly in **React component memory only** (never written to `sessionStorage`, `localStorage`, YAML, DB, or logs; any legacy browser entries containing passwords are scrubbed on load). In CLI / CI pipelines, pass secrets via `--password-env`, `--password-stdin`, `env:VAR` references, or `.env` files (never hardcode credentials in shell arguments or YAML).
- `JdbcSecurityValidator.redactJdbcUrl(...)` and `sanitizeErrorMessage(...)` strip embedded JDBC URL passwords and secret tokens before logging or returning REST responses.

### JDBC Injection, SSRF & Deserialization RCE Protection (`JdbcSecurityValidator`)
- Every JDBC connection across the server and CLI validates the URL against a strict scheme allowlist (`jdbc:postgresql:`, `jdbc:mysql:`, `jdbc:sqlserver:`, `jdbc:db2:`, `jdbc:oracle:`).
- Blocks known dangerous JDBC driver properties (`autoDeserialize`, `queryInterceptors`, `statementInterceptors`, `allowLoadLocalInfile`, `allowLoadLocalInfileInPath`, `allowUrlInLocalInfile`, `allowMultiQueries`, `socketFactory`, `customSocketFactory`, `sslfactory`, `sslPasswordCallback`, `authenticationPluginClassName`, `connectionLifecycleInterceptors`, `exceptionInterceptors`, `loggerFile`, `sslkey=`, `sslcert=`, `sslrootcert=`, `factory=`, `INIT=`, `RUNSCRIPT`, `javax.naming`, `org.springframework`, `ldap:`, `rmi:`, `jndi:`, `gopher:`, `jar:`, `file://`) inspected across the raw URL and up to **3 percent-decoded passes** (preserving `+` and rejecting encoded control characters).
- Unconditionally blocks **cloud metadata endpoints** (`169.254.169.254`, `169.254.170.2`, `169.254.169.253`, `fd00:ec2::254`, `metadata.google.internal`, `metadata.goog`, `metadata.azure.internal`), including hex/decimal IPv4, IPv4-mapped IPv6 literals, multi-host strings, and Oracle TNS `(HOST=...)` descriptors, for both JDBC URLs and outbound webhook targets. Set `SDG_ALLOW_PRIVATE_JDBC_HOSTS=false` in multi-tenant production to block loopback/RFC-1918 targets.
- MySQL `LOAD DATA LOCAL INFILE` (in-memory stream only, never filesystem paths) is **disabled server-wide by default** and requires explicit `SDG_ALLOW_MYSQL_LOCAL_INFILE=true` opt-in.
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
- Runtime JDBC driver JAR uploads verify PKZip magic bytes (`50 4B 03 04`) and **default to disabled (`false`) when `SDG_AUTH_MODE=oidc`** (enabled in `none`/`dev` modes; override explicitly with `SDG_ALLOW_DRIVER_UPLOAD=true|false`). Project deletion can be restricted via `SDG_ALLOW_PROJECT_DELETE=false`.
- Official server and CLI container images execute as non-root **`USER 10001` (`sdg`)** on Eclipse Temurin JRE 25 Alpine with `-XX:+UseCompactObjectHeaders`.

### HTTP Security Headers (`SecurityHeadersFilter` & `GlobalExceptionHandler`)
- All responses include `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`, `Referrer-Policy: no-referrer`, `Permissions-Policy`, `X-Request-Id` correlation, `Strict-Transport-Security` (when `request.isSecure()` behind `server.forward-headers-strategy: framework`), and a strict `Content-Security-Policy` (`script-src 'self'`, `frame-ancestors 'none'`, `object-src 'none'`).
- All `/api/**` responses include `Cache-Control: no-store, no-cache, must-revalidate` and are protected by per-caller token-bucket rate limiting (`SDG_RATE_LIMIT_ENABLED`, `SDG_RATE_LIMIT_RPM`, `SDG_RATE_LIMIT_VEND_RPM`).
- `GlobalExceptionHandler` returns sanitized **RFC 9457 `ProblemDetail`** (`application/problem+json`) responses with redacted validation details and suppresses internal JVM stack traces.

---

## 2. Hardened Shared Deployment Checklist

When hosting SDG Studio for a team (e.g., on internal Kubernetes / OpenShift / Podman):
1. Terminate TLS (HTTPS) at your ingress/reverse proxy and place SDG behind your corporate SSO / OIDC proxy (e.g., OAuth2 Proxy, Envoy, or Ping/Okta gateway).
2. Set `SDG_ALLOW_PROJECT_DELETE=false`, `SDG_ALLOW_PRIVATE_JDBC_HOSTS=false`, and leave `SDG_ALLOW_DRIVER_UPLOAD` unset (defaults `false` in `oidc` mode; pre-mount vetted JDBC driver JARs read-only into `/app/ext-drivers:ro`). Keep `SDG_ALLOW_MYSQL_LOCAL_INFILE=false` unless required.
3. Configure `SDG_CORS_ALLOWED_ORIGINS` strictly to your deployed UI origin(s), enable structured JSON logging (`SDG_LOG_FORMAT=ecs` or `logstash`), and restrict Prometheus scraping of `/actuator/prometheus` and `/actuator/metrics` to `ROLE_APP_ADMIN` (probes `/actuator/health/liveness` and `/actuator/health/readiness` remain unauthenticated).
4. Provide a dedicated `SDG_MASK_SECRET` environment variable from your secrets manager (Vault / AWS Secrets Manager / Kubernetes Secret) for production-to-QA Copy & Mask pipelines and HMAC-SHA256 signed compliance attestations.
5. Use dedicated **read-only** database accounts for Source connections and **non-production** Dev/QA accounts for Target connections.

---

## 3. Reporting a Vulnerability

Please open a private security advisory in the repository rather than filing a public issue with exploit details.
