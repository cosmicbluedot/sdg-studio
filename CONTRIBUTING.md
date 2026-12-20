# Contributing to SDG Studio

Thank you for your interest in contributing to **SDG Studio**! SDG Studio is licensed under the [Apache License 2.0](LICENSE) and welcomes bug reports, documentation improvements, dialect enhancements, engine optimizations, UI accessibility fixes, and new integrations.

By participating in this project, you agree to abide by our [Code of Conduct](CODE_OF_CONDUCT.md). If you discover a security vulnerability, please follow [SECURITY.md](SECURITY.md) and open a private security advisory rather than a public issue.

---

## Repository Structure

| Path | Description |
|---|---|
| `sdg-core/` | Pure Java 25 schema parser, dependency planner, business invariants & rules engine, statistical/copula engine, Zero-PII profiler, FPE & HMAC masking, and security validators (zero Spring Boot/IoC/server dependencies — uses standalone `spring-expression` for sandboxed SpEL). |
| `sdg-exporters/` | Direct JDBC batch & native bulk loaders (PostgreSQL `COPY`, tuned JDBC batch, gated MySQL `LOAD DATA LOCAL INFILE`), SQL, CSV (FastCSV), JSON/NDJSON, and offline bulk scripts. |
| `sdg-exporter-parquet/` | Pure Java 25 NIO Apache Parquet exporter. |
| `sdg-cli/` | Picocli CLI (`sdg`) + GraalVM 25 Native Image build profile (`-Pnative`). |
| `sdg-server/` | Spring Boot 4 REST server, Platform API v1 (`/api/v1/**`), OIDC BFF, RBAC, Liquibase metadata DB, S3 artifact store, Redis SSE relay, webhooks, and embedded SPA. |
| `sdg-spring-boot-starter/` | Spring Boot 4 starter & JUnit 5 `@SdgSeed` / `@SdgVend` test extensions. |
| `sdg-ui/` | React 19 + TypeScript + Mantine 8 + CodeMirror 6 + React Flow Web Studio. |
| `sdg-e2e/` | Playwright end-to-end tests + WCAG 2.1 AA `axe-core` Light & Dark accessibility audits. |
| `sdg-sdk-ts/`, `sdg-sdk-python/` | Zero-dependency TypeScript (`@sdg-studio/sdk`) and Python (`sdg-studio-client`) clients. |
| `charts/sdg-studio/` | Production Kubernetes Helm chart. |
| `action.yml` | Reusable GitHub Action for schema drift, rule validation, and quality-gate assertions. |

---

## Zero-Host-SDK Container Dev Workflow

You do **not** need JDK 25, Maven, or Node 26 installed locally. Every build, lint, test, and E2E check runs reproducibly inside containers using **Podman** (or **Docker** — substitute `docker` for `podman` below).

### 1. Java 25 Backend & ArchUnit Suite

```bash
# Run all Maven unit/integration tests, ArchUnit boundary checks, OpenAPI sync, and JaCoCo
podman compose --profile dev run --rm maven-dev mvn -B test

# Package all modules & generate the CycloneDX SBOM
podman compose --profile dev run --rm maven-dev mvn -B package
```

### 2. Web UI (Node 26 Active LTS: OpenAPI Sync, Biome, Vitest, Vite & Bundle Budget)

```bash
podman run --rm -v ./sdg-ui:/ui -w /ui node:26-alpine sh -c \
  "npm ci --no-audit --no-fund && npm run check:api-types && npm run lint && npm run format:check && npm test && npm run build && npm run check:budget"
```

When you modify REST DTOs or OpenAPI annotations in `sdg-server`, regenerate the OpenAPI spec and synced TypeScript client types before committing:

```bash
# 1. Regenerate sdg-ui/openapi/platform-openapi.json via server tests (if updated)
podman compose --profile dev run --rm maven-dev mvn -B -pl sdg-server test

# 2. Regenerate TypeScript API types
podman run --rm -v ./sdg-ui:/ui -w /ui node:26-alpine sh -c "npm run gen:api-types"
```

### 3. TypeScript & Python SDKs + JSON Schema

```bash
podman run --rm -v .:/repo -w /repo node:26-alpine sh -c \
  "./sdg-ui/node_modules/.bin/tsc -p sdg-sdk-ts/tsconfig.json && node --test sdg-sdk-ts/test/*.test.mjs"

python3 -m py_compile sdg-sdk-python/sdg_client/__init__.py sdg-sdk-python/sdg_client/client.py
PYTHONPATH=sdg-sdk-python python3 -m unittest discover -s sdg-sdk-python/tests -v
python3 -m json.tool sdg-project.schema.json > /dev/null
```

### 4. Playwright E2E & WCAG 2.1 AA (`axe-core`) Audit

```bash
# Start local stack in dev auth mode (http://localhost:8080)
podman compose up -d --build

# Run full Playwright E2E + Light/Dark axe-core accessibility & RBAC lockout suite
podman run --rm --network=host -v ./sdg-e2e:/e2e -w /e2e \
  -e SDG_BASE_URL=http://localhost:8080 \
  mcr.microsoft.com/playwright:v1.66.1-noble \
  sh -c "npm ci --no-audit --no-fund && npx playwright test"
```

### 5. Kubernetes Helm Chart Validation

```bash
podman run --rm --entrypoint sh -v ./charts/sdg-studio:/chart:ro alpine/helm:3.17.2 -c \
  "helm lint /chart --strict && helm template test /chart --set auth.oidc.issuerUri=https://idp.example.com --set auth.oidc.clientId=sdg --set storage.metaDb.url=jdbc:postgresql://pg:5432/sdg_meta --set artifacts.s3.bucket=sdg-runs > /dev/null"
```

---

## Architecture & Coding Conventions

### Backend (Java 25 + Spring Boot 4)
- **ArchUnit boundaries are enforced during `mvn test`:**
  - `sdg-core` must remain independent of Spring Boot/Web/IoC and `sdg-server` (standalone `spring-expression` only).
  - No `@RestController` may reference `java.sql.DriverManager` directly.
  - All REST controllers must mount under `/api*`.
- **Serialization & Errors:** Use Jackson 3 (`tools.jackson.*`), Java `record` DTOs with Jakarta Validation annotations, and RFC 9457 `ProblemDetail` errors.
- **Security invariants:**
  - Never persist cleartext DB passwords or masking secrets to YAML, DB, logs, or API responses.
  - Route every JDBC URL and outbound webhook URL through `JdbcSecurityValidator`.
  - Sanitize all user-supplied SQL predicates through `SqlSafetyGuard`.
  - Use Spring's `SimpleEvaluationContext.forReadOnlyDataBinding()` for expression evaluation.
- **Native CLI reflection guard:** When adding CLI config or DTO classes serialized by `sdg-cli`, keep `sdg-cli/src/main/resources/META-INF/native-image/dev.sdg/sdg-models/reflect-config.json` up to date (`NativeReflectConfigCoverageTest` verifies coverage).

### Frontend (React 19 + TypeScript + Mantine 8)
- **Lint & formatting:** Enforced with Biome (`npm run lint` and `npm run format:check`).
- **Bundle budget:** Entry chunk must stay `<= 40 kB` gzip and total eager bundle `<= 260 kB` gzip (`npm run check:budget`). Keep heavy views (CodeMirror, React Flow, Admin Portal) lazy-loaded.
- **Accessibility:** All new UI controls must satisfy **WCAG 2.1 AA** contrast in both Light and Dark themes, support full keyboard navigation, and pass `sdg-e2e` `axe-core` checks.

### Commits & Pull Requests
- Use clear, scoped [Conventional Commits](https://www.conventionalcommits.org/) (e.g., `feat(core): ...`, `fix(ui): ...`, `docs(ops): ...`, `chore(helm): ...`).
- Keep PRs focused and include tests for new behavior or bug fixes.

---

## Pull Request Checklist

Before requesting review, verify:
- [ ] Java tests, ArchUnit rules, and OpenAPI spec sync pass (`mvn -B test`).
- [ ] Frontend OpenAPI types check, Biome lint, Vitest tests, Vite build, and bundle budget pass (`sdg-ui`).
- [ ] Any UI or RBAC changes pass Playwright E2E + `axe-core` WCAG 2.1 AA checks (`sdg-e2e`).
- [ ] Any chart or workflow YAML changes pass `helm lint --strict` and YAML validation.
- [ ] No secrets, tokens, or real PII appear in code, tests, examples, or screenshots.
- [ ] Documentation (`README.md`, `docs/`, or `CHANGELOG.md`) is updated where user-facing behavior changed.
