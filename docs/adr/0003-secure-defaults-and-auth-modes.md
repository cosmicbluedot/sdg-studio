# ADR-0003: Secure-by-Default Binding, OIDC BFF, and Opt-In Driver Upload

- **Status:** Accepted
- **Date:** 2026-12-21

## Context
Developer tools must be frictionless on a local workstation yet never expose unauthenticated administrative endpoints or arbitrary JAR execution (`URLClassLoader`) if deployed directly to a shared network or Kubernetes cluster.

## Decision
1. Default bare-metal `server.address` to `127.0.0.1` (`SERVER_ADDRESS`), and enforce `SecurityStartupGuard` on startup: if `SDG_AUTH_MODE` is `none` or `dev` on a non-loopback address (including container `0.0.0.0`), refuse to start unless `SDG_ALLOW_INSECURE=true` is explicitly set.
2. Disable runtime JDBC driver JAR upload (`SDG_ALLOW_DRIVER_UPLOAD=false`) by default in **every** auth mode; recommend read-only `/app/ext-drivers:ro` mounts for proprietary drivers (`jcc`, `mssql-jdbc`, `ojdbc11`).
3. Use Backend-for-Frontend (BFF) OIDC sessions (`HttpOnly; SameSite=Lax`) in `oidc` mode so no JWTs or OAuth client secrets are ever exposed to browser JavaScript.
4. Bind all local `compose.yaml` service ports strictly to `127.0.0.1`.

## Consequences
- **Pros:** Eliminates accidental unauthenticated RCE on `docker run` and LAN exposure of local demo databases/Keycloak; enforced by unit tests and live container checks in CI.
- **Cons:** Local Docker users intentionally running without OIDC must pass `-e SDG_ALLOW_INSECURE=true` (already configured in `compose.yaml` with `127.0.0.1` port bindings).
