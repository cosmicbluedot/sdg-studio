package dev.sdg.server;

import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.parser.DriverLoader;
import dev.sdg.exporters.BulkLoadReport;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Driver;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Manages JDBC driver discovery and guarded runtime JAR uploads.
 */
@Service
public class DriverManagementService {

    private final Path driversRoot;
    private final boolean allowDriverUpload;

    public DriverManagementService(SdgProperties props) throws IOException {
        this.driversRoot = Path.of(props.driversDir()).toAbsolutePath().normalize();
        this.allowDriverUpload = props.isDriverUploadAllowed();
        Files.createDirectories(this.driversRoot);
    }

    public ApiDtos.DriversResponse listDrivers() throws IOException {
        List<Driver> registered = Collections.list(DriverManager.getDrivers());
        List<ApiDtos.DriverDialectStatus> statuses = new ArrayList<>();
        statuses.add(probeDriver(DialectId.POSTGRESQL, "PostgreSQL", "jdbc:postgresql://localhost:5432/db", "Built-in (postgresql.jar)", registered));
        statuses.add(probeDriver(DialectId.MYSQL, "MySQL", "jdbc:mysql://localhost:3306/db", "Built-in (mysql-connector-j.jar)", registered));
        statuses.add(probeDriver(DialectId.MARIADB, "MariaDB", "jdbc:mariadb://localhost:3306/db", "Built-in (mysql-connector-j.jar) or MariaDB Connector/J", registered));
        statuses.add(probeDriver(DialectId.COCKROACHDB, "CockroachDB", "jdbc:cockroachdb://localhost:26257/defaultdb", "Built-in PostgreSQL wire-compatible or CockroachDB JAR", registered));
        statuses.add(probeDriver(DialectId.SQL_SERVER, "Microsoft SQL Server", "jdbc:sqlserver://localhost:1433;databaseName=db", "Upload mssql-jdbc-*.jar", registered));
        statuses.add(probeDriver(DialectId.DB2_ZOS, "IBM DB2 (z/OS & LUW)", "jdbc:db2://localhost:50000/DB", "Upload db2jcc4.jar (+ license JAR)", registered));
        statuses.add(probeDriver(DialectId.ORACLE, "Oracle Database", "jdbc:oracle:thin:@localhost:1521:ORCL", "Upload ojdbc11.jar", registered));
        statuses.add(probeDriver(DialectId.DUCKDB, "DuckDB", "jdbc:duckdb::memory:", "Upload duckdb_jdbc-*.jar", registered));
        statuses.add(probeDriver(DialectId.CLICKHOUSE, "ClickHouse", "jdbc:clickhouse://localhost:8123/default", "Upload clickhouse-jdbc-*.jar", registered));

        Set<String> covered = Set.of(
                "POSTGRESQL", "MYSQL", "MARIADB", "COCKROACHDB", "SQL_SERVER",
                "DB2_ZOS", "DB2_LUW", "ORACLE", "DUCKDB", "CLICKHOUSE", "GENERIC"
        );
        Set<String> seenCustom = new LinkedHashSet<>();
        for (DatabaseDialect dialect : DialectRegistry.allDialects()) {
            String id = dialect.dialectId().id();
            if (covered.contains(id) || !seenCustom.add(id)) {
                continue;
            }
            List<String> prefixes = dialect.capabilities().jdbcUrlPrefixes();
            String probeUrl = prefixes.isEmpty() ? "jdbc:" + id.toLowerCase(Locale.ROOT) + "://localhost/db" : prefixes.getFirst() + "//localhost/db";
            statuses.add(probeDriver(dialect.dialectId(), dialect.capabilities().displayName(), probeUrl, "Plugin dialect (" + id + ")", registered));
        }

        List<String> jars = new ArrayList<>();
        if (Files.isDirectory(driversRoot)) {
            try (Stream<Path> files = Files.list(driversRoot)) {
                files.filter(f -> f.toString().toLowerCase(Locale.ROOT).endsWith(".jar"))
                        .map(f -> Objects.requireNonNull(f.getFileName()).toString())
                        .sorted()
                        .forEach(jars::add);
            }
        }
        return new ApiDtos.DriversResponse(List.copyOf(statuses), jars);
    }

    public ApiDtos.DriversResponse uploadDriverJar(String filename, byte[] jarBytes) throws IOException {
        if (!allowDriverUpload) {
            throw new SecurityException("Runtime JDBC driver uploads are disabled by server policy (SDG_ALLOW_DRIVER_UPLOAD=false)");
        }
        String safeFile = sanitizeFileName(filename, "driver.jar");
        if (!safeFile.toLowerCase(Locale.ROOT).endsWith(".jar")) {
            throw new IllegalArgumentException("Only .jar JDBC driver files are supported");
        }
        if (jarBytes == null || jarBytes.length < 4
                || jarBytes[0] != 0x50 || jarBytes[1] != 0x4B || jarBytes[2] != 0x03 || jarBytes[3] != 0x04) {
            throw new SecurityException("Uploaded file does not have a valid JAR/ZIP archive header");
        }
        Path root = driversRoot.toAbsolutePath().normalize();
        Files.createDirectories(root);
        Path target = root.resolve(safeFile).normalize();
        if (!target.startsWith(root)) {
            throw new SecurityException("Driver filename escapes configured drivers directory");
        }
        Files.write(target, jarBytes);
        DriverLoader.loadDriversFromDirectory(root);
        return listDrivers();
    }

    private static ApiDtos.DriverDialectStatus probeDriver(
            DialectId dialect,
            String displayName,
            String probeUrl,
            String hint,
            List<Driver> registered
    ) {
        String capability = BulkLoadReport.capabilityLabelForDialect(dialect);
        for (Driver d : registered) {
            try {
                if (d.acceptsURL(probeUrl)) {
                    return new ApiDtos.DriverDialectStatus(dialect, displayName, true, d.getClass().getName(), hint, capability);
                }
            } catch (Exception ignored) {}
        }
        return new ApiDtos.DriverDialectStatus(dialect, displayName, false, null, hint, capability);
    }

    private static String sanitizeFileName(String raw, String fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        String base = Objects.toString(Path.of(raw).getFileName(), "").replaceAll("[^A-Za-z0-9._-]", "_");
        return base.isEmpty() ? fallback : base;
    }
}
