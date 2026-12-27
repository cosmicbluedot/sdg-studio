# `pytest-sdg`

Dual-mode `pytest` plugin and assertion helpers for SDG Studio.

- **Local default:** invokes `sdg vend` (`SDG_BIN`, `sdg` on `PATH`, or `java -jar sdg-cli.jar`) offline when `SDG_URL` is unset.
- **Server mode:** delegates to `sdg-studio-client` (`SdgClient.checkout` + automatic `release_lease` when `scenario` is set, or `vend`) when `SDG_URL` or `server_url` is set.
