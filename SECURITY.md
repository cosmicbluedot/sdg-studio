# Security Policy & Enterprise Architecture Standards

Synthetic Data Generator (**SDG Studio**) is engineered for enterprise Dev/QA environments and strict security review boards. See the full [STRIDE Threat Model](docs/THREAT_MODEL.md) and [Architecture Decision Records](docs/adr/) for trust boundaries and design rationales.

## 1. Supported Versions

| Version | Supported |
|---|---|
| `0.11.x` (current release) | Yes — actively receives security fixes |

---

## 2. Security Controls Built Into SDG

### Secure-by-Default Binding & Authentication Guard (`SecurityStartupGuard`)
- Bare-metal `sdg-server` defaults to binding strictly to loopback (`SERVER_ADDRESS=127.0.0.1`).
- In container deployments (`SERVER_ADDRESS=0.0.0.0`), `SecurityStartupGuard` **refuses to start** in unauthenticated modes (`SDG_AUTH_MODE=none` or `dev`) unless `SDG_ALLOW_INSECURE=true` is explicitly set to acknowledge local-only exposure. Production and shared deployments must use `SDG_AUTH_MODE=oidc` (the default in the Helm chart).
- All local `compose.yaml` service ports (`sdg-server`, PostgreSQL, MySQL, Keycloak, SQL Server, DB2) bind strictly to `127.0.0.1` so demo databases and IdP consoles are never exposed to the local network.

### Zero Credential Persistence & Secret Redaction
- Database passwords and optional HMAC masking secrets are **never** written to `sdg-project.yaml`, run metadata JSON files, server logs, or HTTP error responses.
- In SDG Studio Web UI, database passwords live strictly in **React component memory only** (never written to `sessionStorage`, `localStorage`, YAML, DB, or logs; any legacy browser entries containing passwords are scrubbed on load). In CLI / CI pipelines, pass secrets via `--password-env`, `--password-stdin`, `env:VAR` references, or `.env` files (never hardcode credentials in shell arguments or YAML).
- `JdbcSecurityValidator.redactJdbcUrl(...)` and `sanitizeErrorMessage(...)` strip embedded JDBC URL passwords and secret tokens before logging or returning REST responses.

### JDBC Injection, SSRF & SQL Script Escaping (`JdbcSecurityValidator`, `DatabaseDialect`)
- Every JDBC connection across the server and CLI validates the URL against a strict scheme allowlist (`jdbc:postgresql:`, `jdbc:mysql:`, `jdbc:mariadb:`, `jdbc:cockroachdb:`, `jdbc:sqlserver:`, `jdbc:db2:`, `jdbc:oracle:`, `jdbc:clickhouse:`, `jdbc:duckdb:` — with file-backed `jdbc:duckdb:<path>` blocked in server mode — plus registered plugin dialect prefixes).
- Blocks known dangerous JDBC driver properties (`autoDeserialize`, `queryInterceptors`, `statementInterceptors`, `allowLoadLocalInfile`, `allowLoadLocalInfileInPath`, `allowUrlInLocalInfile`, `allowMultiQueries`, `socketFactory`, `customSocketFactory`, `sslfactory`, `sslPasswordCallback`, `authenticationPluginClassName`, `connectionLifecycleInterceptors`, `exceptionInterceptors`, `loggerFile`, `sslkey=`, `sslcert=`, `sslrootcert=`, `factory=`, `INIT=`, `RUNSCRIPT`, `javax.naming`, `org.springframework`, `ldap:`, `rmi:`, `jndi:`, `gopher:`, `jar:`, `file://`) inspected across the raw URL and up to **3 percent-decoded passes** (preserving `+` and rejecting encoded control characters).
- Unconditionally blocks **cloud metadata endpoints** (`169.254.169.254`, `169.254.170.2`, `169.254.169.253`, `fd00:ec2::254`, `metadata.google.internal`, `metadata.goog`, `metadata.azure.internal`), including hex/decimal IPv4, IPv4-mapped IPv6 literals, multi-host strings, and Oracle TNS `(HOST=...)` descriptors, for both JDBC URLs and outbound webhook targets. Set `SDG_ALLOW_PRIVATE_JDBC_HOSTS=false` in multi-tenant production to block loopback/RFC-1918 targets.
- MySQL `LOAD DATA LOCAL INFILE` (in-memory stream only, never filesystem paths) is **disabled server-wide by default** and requires explicit `SDG_ALLOW_MYSQL_LOCAL_INFILE=true` opt-in.
- Direct JDBC inserts use parameterized `PreparedStatement` placeholders exclusively. Offline SQL script exports escape dialect-specific string literals (including MySQL backslashes `\\`, quotes `''`, NUL `\\0`, CR/LF, and Ctrl-Z `\\Z`) and escape embedded quote delimiters in all quoted SQL identifiers (`"`, `` ` ``, `]`).
- Enforces **Production Target Guard** (`protectedHostPatterns`, defaulting to `(?i).*prod.*` and `(?i).*prd.*`) on all Direct DB writes, AND blocks accidental **Source == Target self-overwrite** during Copy-and-Mask migrations unless explicitly overridden.

### Read-Only Source Enforcement & SQL Predicate Sanitization (`SqlSafetyGuard`)
- All Copy-and-Mask source connections invoke `connection.setReadOnly(true)` (best-effort across drivers) and enforce query timeouts.
- Optional per-table `WHERE` subset filters are validated by `SqlSafetyGuard` — rejecting statement terminators (`;`), SQL comments (`--`, `/* */`, `#`), `UNION`, `SELECT` subqueries, DML/DDL keywords (`INSERT`, `UPDATE`, `DELETE`, `DROP`, `ALTER`, `TRUNCATE`, `EXEC`, `MERGE`), sleep/file functions, and unbalanced quotes/parentheses (including MySQL `\'` and PostgreSQL `$$` dollar-quoting).

### Cryptographically Keyed PII Masking (`HmacSHA256`) & NIST SP 800-38G FF1
- `DataMasker` uses keyed **`HmacSHA256`** (`javax.crypto.Mac`) with deterministic seed + optional `SDG_MASK_SECRET` / session salt.
- `FormatPreservingCipher` / `NistFf1Cipher` defaults to standard **NIST SP 800-38G AES-FF1** (`FpeAlgorithm.FF1`) via BouncyCastle (`bcprov-jdk18on`), verified against all 9 official NIST SP 800-38G CAVP test vectors (AES-128/192/256, radices 10 and 36), with `FpeAlgorithm.LEGACY_FEISTEL` retained for backward compatibility and small-domain (`< 1,000,000`) keyed Feistel cycle-walking fallback per NIST SP 800-38G Rev. 1 (see [ADR-0001](docs/adr/0001-format-preserving-cipher.md)). Note: it is not a FIPS 140-3 validated hardware cryptographic module.
- Dry-Run Preview and Migration Audit Reports perform automated **zero-PII-leak verification** across all masked columns.

### Sandboxed Expression Evaluation & Upload Hardening
- Custom `COMPUTED` and `CONDITIONAL` SpEL expressions execute exclusively inside Spring's `SimpleEvaluationContext.forReadOnlyDataBinding()` — the actual sandbox blocking Java type instantiation (`T(java.lang.Runtime)`), reflection, and method invocation.
- Workspace ZIP imports enforce **Zip-Slip path canonicalization**, **Zip-Bomb bounds** (max 500 entries, max 50 MB decompressed), and a strict file extension allowlist (`.yaml`, `.yml`, `.sql`, `.ddl`, `.xml`, `.csv`, `.json`, `.txt`, `.md`).
- Runtime JDBC driver JAR uploads verify PKZip magic bytes (`50 4B 03 04`) and are **disabled by default (`false`) in EVERY authentication mode** (`none`, `dev`, and `oidc`). Pre-mount vetted JDBC driver JARs read-only into `/app/ext-drivers:ro`, or explicitly opt in with `SDG_ALLOW_DRIVER_UPLOAD=true` only in trusted environments.
- Official server and CLI container images execute as non-root **`USER 10001` (`sdg`)** on digest-pinned Eclipse Temurin JRE 25 Alpine with `-XX:+UseCompactObjectHeaders`. Releases are verified with SpotBugs (`Medium` + `find-sec-bugs`), Jazzer fuzzing, CodeQL (`security-extended`), Trivy `CRITICAL` image gates, OpenSSF Scorecard, keyless Cosign container & artifact signatures (`.sigstore.json`), SLSA build provenance (`.intoto.jsonl`), and CycloneDX SBOM attestations.

### HTTP Security Headers (`SecurityHeadersFilter` & `GlobalExceptionHandler`)
- All responses include `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`, `Referrer-Policy: no-referrer`, `Permissions-Policy`, `X-Request-Id` correlation, `Strict-Transport-Security` (when `request.isSecure()` behind `server.forward-headers-strategy: framework`), and a strict `Content-Security-Policy` (`script-src 'self'`, `frame-ancestors 'none'`, `object-src 'none'`).
- All `/api/**` responses include `Cache-Control: no-store, no-cache, must-revalidate` and are protected by per-caller token-bucket rate limiting (`SDG_RATE_LIMIT_ENABLED`, `SDG_RATE_LIMIT_RPM`, `SDG_RATE_LIMIT_VEND_RPM`).
- `GlobalExceptionHandler` returns sanitized **RFC 9457 `ProblemDetail`** (`application/problem+json`) responses with redacted validation details and suppresses internal JVM stack traces.

---

## 3. Hardened Shared Deployment Checklist

When hosting SDG Studio for a team (e.g., on internal Kubernetes / OpenShift / Podman):
1. Terminate TLS (HTTPS) at your ingress/reverse proxy and enable `SDG_AUTH_MODE=oidc` with `SERVER_SERVLET_SESSION_COOKIE_SECURE=true`.
2. Set `SDG_ALLOW_PROJECT_DELETE=false`, `SDG_ALLOW_PRIVATE_JDBC_HOSTS=false`, keep `SDG_ALLOW_DRIVER_UPLOAD=false` (pre-mount vetted JDBC driver JARs read-only into `/app/ext-drivers:ro`), and keep `SDG_ALLOW_MYSQL_LOCAL_INFILE=false` unless required.
3. Configure `SDG_CORS_ALLOWED_ORIGINS` strictly to your deployed UI origin(s), enable structured JSON logging (`SDG_LOG_FORMAT=ecs` or `logstash`), set `SDG_ENCRYPTION_KEY` for AES-256-GCM webhook secret encryption at rest, and restrict `/actuator/prometheus` and `/actuator/metrics` to `ROLE_APP_ADMIN`.
4. Provide a dedicated `SDG_MASK_SECRET` from your secrets manager (Vault / AWS Secrets Manager / Kubernetes Secret) for Copy & Mask pipelines and HMAC-SHA256 compliance attestations.
5. Use dedicated **read-only** database accounts for Source connections and **non-production** Dev/QA accounts for Target connections.

---

## 4. Reporting a Vulnerability

**Please do not report security vulnerabilities in public GitHub issues, discussions, or pull requests.**

1. **How to report:** Open a private report via GitHub Security Advisories at https://github.com/cosmicbluedot/sdg-studio/security/advisories/new.
2. **What to include:** Affected version / commit SHA, component (`sdg-core`, `sdg-exporters`, `sdg-server`, `sdg-ui`, Helm chart, or container image), reproduction steps or minimal PoC, and potential security impact.
3. **Response timeline:**
   - **Acknowledgement:** within **48 hours**.
   - **Initial triage & severity assessment:** within **7 calendar days**.
   - **Fix & coordinated disclosure:** Critical and High vulnerabilities are prioritized for immediate patch releases; we coordinate public disclosure once a fixed release is published (target <= 30 days, or up to 90 days for complex architectural fixes).
4. **Scope notes:** Reports requiring `SDG_ALLOW_INSECURE=true` or `SDG_ALLOW_DRIVER_UPLOAD=true` on an intentionally exposed single-user workstation are treated as configuration hardening notes rather than vulnerabilities, unless a bypass exists when those flags are at their secure defaults (`false`).
