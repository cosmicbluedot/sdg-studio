# Threat Model (STRIDE)

This document summarizes the security boundaries, trust assumptions, and STRIDE mitigations for **SDG Studio** (`sdg-core`, `sdg-exporters`, `sdg-cli`, `sdg-server`, `sdg-ui`, `action.yml`, and `charts/sdg-studio`).

## Trust Boundaries

1. **Browser / API Caller → `sdg-server`:** Untrusted HTTP requests carrying OIDC BFF `JSESSIONID` cookies, Bearer JWTs, or `X-SDG-API-Key` (`sdg_pat_...`) tokens.
2. **`sdg-server` / `sdg-cli` → Source & Target Databases (JDBC):** Outbound TCP connections to user-configured relational databases (read-only source for introspection/profiling/Copy & Mask; write target for non-production synthetic/masked loads).
3. **`sdg-server` → External Secret Managers & Webhook Receivers:** Outbound HTTP/S calls to Vault, AWS Secrets Manager, OIDC IdPs, and user-registered webhook URLs.
4. **Uploaded Artifacts & User Inputs → Engine:** User-supplied DDL SQL, YAML configs, seed CSVs, ZIP project imports, custom SpEL expressions, and optional JDBC driver JARs.

## STRIDE Analysis & Controls

| Threat | Attack Vector | Mitigations in SDG Studio | Verification |
|---|---|---|---|
| **Spoofing** | Unauthenticated network access; forged/expired JWTs; weak API keys | Bare-metal defaults to `127.0.0.1`; `SecurityStartupGuard` refuses non-loopback startup in `none`/`dev` without `SDG_ALLOW_INSECURE=true`; OIDC BFF `HttpOnly; SameSite=Lax` cookies; 256-bit CSPRNG `sdg_pat_` tokens stored as SHA-256 hex & verified via `MessageDigest.isEqual`. | `SecurityStartupGuardTest`, `KeycloakOidcIT`, `OpenApiAuthorizationMatrixTest` |
| **Tampering** | SQL injection in generated SQL scripts, `WHERE` subset clauses, or quoted identifiers; webhook payload forgery | Parameterized JDBC `PreparedStatement`s; MySQL/ANSI/SQL Server dialect string escaping (`\\`, `''`, `\0`, `N'...'`) and identifier delimiter escaping (`"`, `` ` ``, `]`); `SqlSafetyGuard` AST/lexical predicate guard; HMAC-SHA256 webhook signatures (`X-SDG-Signature-256`) with timestamp window; optimistic concurrency (`ETag`/`If-Match`). | `DatabaseDialectsTest`, `MySqlRealDbIT`, `PostgresRealDbIT`, `SqlSafetyGuardTest` |
| **Repudiation** | Unattributed config edits, token minting, or Copy & Mask runs | Append-only `sdg_audit_log` capturing actor identity, role, action, target project, and request correlation ID (`X-Request-Id`); HMAC-SHA256 signed Zero-PII & Copy-and-Mask compliance attestations. | `SecurityRbacIntegrationTest`, `ApiV1AndWebhooksIntegrationTest` |
| **Information Disclosure** | PII leaking in masked outputs, browser storage, logs, or error bodies; SSRF to cloud metadata (`169.254.169.254`) or internal hosts; symlink file traversal | Automated zero-PII-leak check on Copy & Mask; passwords never persisted to YAML, DB, or `localStorage`/`sessionStorage`; `JdbcSecurityValidator` blocks metadata endpoints (incl. hex/decimal/IPv6-mapped/TNS) unconditionally and RFC-1918 when `SDG_ALLOW_PRIVATE_JDBC_HOSTS=false`; `HttpClient.Redirect.NEVER` prevents redirect SSRF; `SecretReferenceResolver` enforces `toRealPath()` containment + env prefix allowlist; AES-256-GCM encryption for webhook secrets at rest (`SDG_ENCRYPTION_KEY`); RFC 9457 redacted `ProblemDetail`. | `SsrfAndEgressGuardTest`, `SecretReferenceResolverTest`, `JdbcSecurityValidatorTest` |
| **Denial of Service** | Concurrent run exhaustion; Zip bombs; unbounded SpEL compilation; unbounded CSV memory; API flooding | Per-replica concurrent run semaphore (`SDG_MAX_CONCURRENT_RUNS`, HTTP 429); per-caller token-bucket rate limiter; Zip-bomb caps (500 entries / 50 MB); bounded 1,024-entry SpEL cache + 4,096-char cap; streaming FastCSV `SeedFileLoader`; parent-pool memory eviction in `SyntheticDataGenerator`. | `HttpSecurityHardeningIntegrationTest`, `SeedFileLoaderTest` |
| **Elevation of Privilege** | Arbitrary code execution via JDBC driver JAR uploads or SpEL expressions; RBAC bypass on API endpoints; container breakout | `SDG_ALLOW_DRIVER_UPLOAD` defaults to `false` in **every** auth mode; SpEL restricted to `SimpleEvaluationContext.forReadOnlyDataBinding()`; non-root `USER 10001`, `readOnlyRootFilesystem: true`, `capabilities.drop: ["ALL"]`, `seccompProfile: RuntimeDefault` in Helm chart; OpenAPI-derived authorization matrix enforces RBAC on every route. | `OpenApiAuthorizationMatrixTest`, `SpelExpressionEvaluatorTest`, `HttpSecurityHardeningIntegrationTest` |

## Residual Risks & Operator Responsibilities

- **Built-in FPE (`FormatPreservingCipher`)** is a deterministic 10-round Feistel + cycle-walking bijection intended for test-data masking, not a NIST SP 800-38G / FIPS 140-3 validated module (see [ADR-0001](adr/0001-format-preserving-cipher.md)).
- Enabling `SDG_ALLOW_DRIVER_UPLOAD=true` grants `APP_ADMIN` callers code execution inside the server JVM by design (loading arbitrary JDBC JARs); production deployments should keep it `false` and mount vetted JARs read-only into `/app/ext-drivers:ro`.
- Keep `SDG_ALLOW_PRIVATE_JDBC_HOSTS=false` in multi-tenant environments and terminate TLS at your ingress with `SERVER_SERVLET_SESSION_COOKIE_SECURE=true`.
