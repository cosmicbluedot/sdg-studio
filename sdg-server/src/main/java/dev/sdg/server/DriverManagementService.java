package dev.sdg.server;

import dev.sdg.core.dialect.DialectType;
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
import java.util.List;
import java.util.Locale;
import java.util.Objects;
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
        List<ApiDtos.DriverDialectStatus> statuses = List.of(
                probeDriver(DialectType.POSTGRESQL, "PostgreSQL", "jdbc:postgresql://localhost:5432/db", "Built-in (postgresql.jar)", registered),
                probeDriver(DialectType.MYSQL, "MySQL / MariaDB", "jdbc:mysql://localhost:3306/db", "Built-in (mysql-connector-j.jar)", registered),
                probeDriver(DialectType.SQL_SERVER, "Microsoft SQL Server", "jdbc:sqlserver://localhost:1433;databaseName=db", "Upload mssql-jdbc-*.jar", registered),
                probeDriver(DialectType.DB2_ZOS, "IBM DB2 (z/OS & LUW)", "jdbc:db2://localhost:50000/DB", "Upload db2jcc4.jar (+ license JAR)", registered),
                probeDriver(DialectType.ORACLE, "Oracle Database", "jdbc:oracle:thin:@localhost:1521:ORCL", "Upload ojdbc11.jar", registered)
        );
        List<String> jars = new ArrayList<>();
        if (Files.isDirectory(driversRoot)) {
            try (Stream<Path> files = Files.list(driversRoot)) {
                files.filter(f -> f.toString().toLowerCase(Locale.ROOT).endsWith(".jar"))
                        .map(f -> Objects.requireNonNull(f.getFileName()).toString())
                        .sorted()
                        .forEach(jars::add);
            }
        }
        return new ApiDtos.DriversResponse(statuses, jars);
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
            DialectType dialect,
            String displayName,
            String probeUrl,
            String hint,
            List<Driver> registered
    ) {
        String capability = BulkLoadReport.capabilityLabel(dialect);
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
