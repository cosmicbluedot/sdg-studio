# External JDBC Drivers Directory

Drop internal or licensed JDBC driver JARs here so SDG loads them dynamically at runtime without rebuilding containers.

For example, when connecting to **IBM DB2 for z/OS**, place your organization's licensed JARs here:
- `jcc-*.jar` (or `db2jcc4.jar`)
- `db2jcc_license_cisuz.jar`

When running in Podman/Docker, mount this folder into `/app/drivers`.
All `*.jar` files in this directory are excluded from Git via `.gitignore`.
