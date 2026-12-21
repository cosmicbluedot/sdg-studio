## Summary

<!-- Briefly describe what this PR changes and why. -->

## Type of Change

- [ ] Bug fix (non-breaking change fixing an issue)
- [ ] New feature (non-breaking change adding functionality)
- [ ] Breaking change (changes existing API, CLI, YAML schema, or Helm values)
- [ ] Security hardening / dependency update
- [ ] Documentation / community / CI / packaging

## Related Issues

<!-- e.g. Fixes #123 -->

## Verification Performed

Check all checks run locally or in containers (see [CONTRIBUTING.md](CONTRIBUTING.md)):

- [ ] Java 25 Maven verify (`./mvnw -B verify`: Enforcer, SpotBugs, ArchUnit, OpenAPI sync, JaCoCo)
- [ ] Web UI checks (`npm run check:api-types`, `npm run lint`, `npm run format:check`, `npm run test:coverage`, `npm run build`, `npm run check:budget`)
- [ ] TypeScript / Python SDK tests & `sdg-project.schema.json` validation
- [ ] Playwright E2E + WCAG 2.2 AA `axe-core` Light/Dark audit (`sdg-e2e`)
- [ ] Helm chart `helm lint --strict` & `helm template` verification (`charts/sdg-studio`)
- [ ] YAML / GitHub workflow syntax validation

## Security & Hygiene Checklist

- [ ] No cleartext passwords, API keys, tokens, or real PII added to code, tests, examples, or docs
- [ ] Any new JDBC/HTTP/SQL paths enforce `JdbcSecurityValidator` / `SqlSafetyGuard` and RBAC checks
- [ ] OpenAPI spec (`sdg-ui/openapi/platform-openapi.json`) and generated UI types are in sync (if API changed)
- [ ] Documentation / `CHANGELOG.md` updated where user-facing behavior changed
