# `@sdg-studio/test`

Dual-mode TypeScript and Playwright test helper for SDG Studio.

- **Local default:** invokes `sdg vend` (`SDG_BIN`, `sdg` on `PATH`, or `java -jar sdg-cli.jar`) offline when `SDG_URL` is unset.
- **Server mode:** delegates to `@sdg-studio/sdk` (`checkout` + automatic `release` when `scenario` is set, or `/vend`) when `SDG_URL` or `serverUrl` is set.
