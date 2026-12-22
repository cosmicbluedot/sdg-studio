# Contributing to SDG Studio

Thank you for your interest in contributing to **SDG Studio**! SDG Studio is licensed under the [Apache License 2.0](LICENSE) and welcomes bug reports, documentation improvements, dialect enhancements, engine optimizations, UI accessibility fixes, and new integrations.

By participating in this project, you agree to abide by our [Code of Conduct](CODE_OF_CONDUCT.md). If you discover a security vulnerability, please follow [SECURITY.md](SECURITY.md) and open a private security advisory rather than a public issue.

---

## Repository Structure

| Path | Description |
|---|---|
| `sdg-core/` | Pure Java 25 schema parser, dependency planner, business invariants & rules engine, statistical/copula engine, Zero-PII profiler, NIST SP 800-38G FF1 & HMAC masking, Jazzer fuzzers (`src/fuzz/java/`), JMH benchmarks, `@PublicApi` surface, and security validators (uses standalone `spring-expression` only — zero Spring Boot/IoC dependencies). |
| `sdg-exporters/` | Direct JDBC batch & native bulk loaders (PostgreSQL `COPY`, tuned JDBC batch, gated MySQL `LOAD DATA LOCAL INFILE`), atomic dialect SQL scripts, streaming FastCSV, JSON/NDJSON, and offline bulk scripts. |
| `sdg-exporter-parquet/` | Pure Java 25 NIO Apache Parquet exporter. |
| `sdg-cli/` | Picocli CLI (`sdg`), 6 Draft-07 JSON output schemas, and GraalVM 25 Native Image build profile (`-Pnative`). |
| `sdg-server/` | Spring Boot 4 REST server, Platform API v1 (`/api/v1/**`, 74 paths / 85 ops), OIDC BFF, RBAC, 16-table Liquibase metadata DB, S3 artifact store, Redis SSE relay, durable webhook outbox, OpenTelemetry tracing, and embedded SPA. |
| `sdg-spring-boot-starter/` | Spring Boot 4 starter & JUnit 5 `@SdgSeed` / `@SdgVend` test extensions. |
| `sdg-it/` | Standalone real-database & OIDC Testcontainers integration suite (`-Pit`): PostgreSQL 17, MySQL 8.4, SQL Server 2022, Oracle Free 23ai, Multi-Replica Outbox, Keycloak 26.8.2 OIDC, and multi-DB Liquibase migrations + rollback/reload. |
| `sdg-ui/` | React 19 + TypeScript + Mantine 8 + CodeMirror 6 + React Flow Web Studio (`84.3%` line / `72.3%` branch full-UI Vitest coverage). |
| `sdg-e2e/` | 22-flow Playwright end-to-end tests + Light & Dark **WCAG 2.2 AA** `axe-core` accessibility audits. |
| `sdg-sdk-ts/`, `sdg-sdk-python/` | Zero-dependency TypeScript (`@sdg-studio/sdk`) and Python (`sdg-studio-client`) clients with retries, timeouts, typed errors, and OpenAPI parity tests. |
| `charts/sdg-studio/` | Production Kubernetes Helm chart (with `values.schema.json` and 18-panel Grafana dashboard). |
| `action.yml` | Reusable GitHub Action for schema drift, rule validation, and quality-gate assertions. |

---

## Zero-Host-SDK Container Dev Workflow

You do **not** need JDK 25, Maven, or Node 26 installed locally. Every build, lint, test, and E2E check runs reproducibly inside containers using **Podman** (or **Docker** — substitute `docker` for `podman` below).

### 1. Java 25 Backend, Static Analysis, Fuzzing & Integration Suites

```bash
# Full Maven verify: Enforcer, SpotBugs Medium + find-sec-bugs, ArchUnit, OpenAPI sync,
# jqwik properties, Jazzer fuzz tests, CLI JSON schemas, JaCoCo Line+Branch gates & CycloneDX SBOM
podman compose --profile dev run --rm maven-dev mvn -B verify

# Real-database & Keycloak OIDC Testcontainers suite (requires Docker/Podman socket)
./mvnw -B -Pit -pl sdg-it verify

# Optional PITest mutation testing (core security, FF1/FPE, planner & config)
podman compose --profile dev run --rm maven-dev mvn -B -Pmutation -pl sdg-core test-compile org.pitest:pitest-maven:mutationCoverage

# Optional JMH hot-path micro-benchmarks
podman compose --profile dev run --rm maven-dev mvn -B -Pjmh -pl sdg-core test-compile exec:exec
```

### 2. Web UI (Node 26 Active LTS: OpenAPI Sync, Biome, Full-UI Coverage, Vite & Budget)

```bash
podman run --rm -v ./sdg-ui:/ui -w /ui node:26-alpine sh -c \
  "npm ci --no-audit --no-fund && npm run check:api-types && npm run lint && npm run format:check && npm run test:coverage && npm run build && npm run check:budget"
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

### 4. Playwright E2E & WCAG 2.2 AA (`axe-core`) Audit

```bash
# Start local stack in dev auth mode (http://localhost:8080)
podman compose up -d --build

# Run full 22-flow Playwright E2E + Light/Dark WCAG 2.2 AA axe-core accessibility & RBAC lockout suite
podman run --rm --network=host -v ./sdg-e2e:/e2e -w /e2e \
  -e SDG_BASE_URL=http://localhost:8080 \
  mcr.microsoft.com/playwright:v1.66.1-noble \
  sh -c "npm ci --no-audit --no-fund && npx playwright test"
```

### 5. Kubernetes Helm Chart & Documentation Site Verification

```bash
# Strict Helm chart lint + schema & template verification
podman run --rm --entrypoint sh -v ./charts/sdg-studio:/chart:ro alpine/helm:3.17.2 -c \
  "helm lint /chart --strict && helm template test /chart --set auth.oidc.issuerUri=https://idp.example.com --set auth.oidc.clientId=sdg --set storage.metaDb.url=jdbc:postgresql://pg:5432/sdg_meta --set artifacts.s3.bucket=sdg-runs > /dev/null"

# Executable documentation snippets + example project validation
podman compose --profile dev run --rm maven-dev bash scripts/verify-doc-snippets.sh

# Strict MkDocs Material site build & link check
podman run --rm -e HOME=/tmp -v "$(pwd):/docs" \
  squidfunk/mkdocs-material:9.6.14@sha256:eb04b60c566a8862be6b553157c16a92fbbfc45d71b7e4e8593526aecca63f52 \
  build --strict && rm -rf site
```

---

## Architecture & Coding Conventions

### Backend (Java 25 + Spring Boot 4)
- **ArchUnit boundaries are enforced during `./mvnw verify`:**
  - `sdg-core` must remain independent of Spring Boot/Web/IoC and `sdg-server` (standalone `spring-expression` only).
  - No `@RestController` may reference `java.sql.DriverManager` directly.
  - All REST controllers must mount under `/api*`.
- **Serialization & Errors:** Use Jackson 3 (`tools.jackson.*`), Java `record` DTOs with Jakarta Validation annotations, and RFC 9457 `ProblemDetail` errors.
- **Security invariants:**
  - Never persist cleartext DB passwords or masking secrets to YAML, DB, logs, or API responses.
  - Route every JDBC URL and outbound webhook URL through `JdbcSecurityValidator`.
  - Sanitize all user-supplied SQL predicates through `SqlSafetyGuard`.
  - Use Spring's `SimpleEvaluationContext.forReadOnlyDataBinding()` for expression evaluation.
  - Keep `sdg-core/src/fuzz/java/` Jazzer fuzzers passing with zero uncaught crashes.
- **Native CLI reflection guard:** When adding CLI config or DTO classes serialized by `sdg-cli`, keep `sdg-cli/src/main/resources/META-INF/native-image/dev.sdg/sdg-models/reflect-config.json` up to date (`NativeReflectConfigCoverageTest` verifies coverage).

### Frontend (React 19 + TypeScript + Mantine 8)
- **Lint & formatting:** Enforced with Biome (`npm run lint` and `npm run format:check`).
- **Bundle budget:** Entry chunk must stay `<= 40 kB` gzip and total eager bundle `<= 260 kB` gzip (`npm run check:budget`). Keep heavy views (CodeMirror, React Flow, Admin Portal) lazy-loaded.
- **Accessibility:** All new UI controls must satisfy **WCAG 2.2 AA** contrast and minimum target size (`24x24px`) in both Light and Dark themes, support full keyboard navigation, and pass `sdg-e2e` `axe-core` checks.

### Code Hygiene Ratchet (File-Size Ceiling & SpotBugs Scope Guard)
- Every new Java, TypeScript, and Python production source file must stay **`<= 550` LOC** (`scripts/check-code-hygiene.mjs`, enforced on every PR in `.github/workflows/ci.yml`).
- Existing files above 550 LOC are locked at their current line count in `scripts/code-hygiene-baseline.json` so they can only shrink, never grow. After decomposing a grandfathered file, run `node scripts/check-code-hygiene.mjs --tighten` to ratchet the baseline downward (it never raises caps).
- Every `<Match>` rule in `spotbugs-exclude.xml` must include a preceding `<!-- justification -->` comment and explicit `<Class>`/`<Package>` scope (unscoped global bug suppressions fail CI).

### Commits & Pull Requests
- Use clear, scoped [Conventional Commits](https://www.conventionalcommits.org/) (e.g., `feat(core): ...`, `fix(ui): ...`, `docs(ops): ...`, `chore(helm): ...`).
- Keep PRs focused and include tests for new behavior or bug fixes.

---

## Pull Request Checklist

Before requesting review, verify:
- [ ] Java verify passes (`./mvnw -B verify`: Enforcer, SpotBugs `Medium` + `find-sec-bugs`, ArchUnit, OpenAPI sync, `jqwik`, Jazzer fuzz tests, JaCoCo gates).
- [ ] Frontend OpenAPI types check, Biome `lint` + `format:check`, full-UI Vitest coverage, Vite build, and bundle budget pass (`sdg-ui`).
- [ ] Any UI or RBAC changes pass the 22-flow Playwright E2E + `axe-core` WCAG 2.2 AA suite (`sdg-e2e`).
- [ ] Any chart, doc, or workflow YAML changes pass `helm lint --strict`, `verify-doc-snippets.sh`, and `mkdocs build --strict`.
- [ ] No secrets, tokens, or real PII appear in code, tests, examples, or screenshots.
- [ ] Documentation (`README.md`, `docs/`, or `CHANGELOG.md`) is updated where user-facing behavior changed.
