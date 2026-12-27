package dev.sdg.core.parser;

import dev.sdg.core.plugin.PluginRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.ServiceLoader;
import java.util.stream.Stream;

/**
 * Dynamically loads external JDBC driver JARs (e.g., IBM DB2 z/OS jcc + license JARs) from a
 * {@code drivers/} directory and registers delegating shims with {@link DriverManager}.
 */
public final class DriverLoader {

    private static final Logger log = LoggerFactory.getLogger(DriverLoader.class);

    private DriverLoader() {}

    public static int loadDriversFromDirectory(Path driversDir) throws IOException {
        if (driversDir == null) {
            return 0;
        }
        if (PluginRegistry.isNativeImageRuntime()) {
            throw new UnsupportedOperationException(
                    "Dynamic JDBC driver loading from --drivers-dir is not supported in GraalVM native-image runtime.");
        }
        if (!Files.isDirectory(driversDir)) {
            return 0;
        }
        Path rootReal = driversDir.toRealPath();
        List<URL> jarUrls = new ArrayList<>();
        try (Stream<Path> files = Files.list(rootReal)) {
            for (Path p : files.toList()) {
                Path fn = p.getFileName();
                if (fn == null || !fn.toString().endsWith(".jar")) {
                    continue;
                }
                Path realJar = p.toRealPath();
                if (!realJar.startsWith(rootReal)) {
                    throw new SecurityException("JDBC driver JAR escapes drivers directory: " + p);
                }
                jarUrls.add(realJar.toUri().toURL());
            }
        }
        if (jarUrls.isEmpty()) {
            return 0;
        }

        URLClassLoader loader = new URLClassLoader(jarUrls.toArray(URL[]::new), DriverLoader.class.getClassLoader());
        ServiceLoader<Driver> discovered = ServiceLoader.load(Driver.class, loader);
        int registered = 0;
        for (Driver driver : discovered) {
            try {
                DriverManager.registerDriver(new DelegatingDriver(driver));
                registered++;
                log.info("Registered external JDBC driver: {} ({})",
                        driver.getClass().getName(), driver.getMajorVersion() + "." + driver.getMinorVersion());
            } catch (SQLException e) {
                log.warn("Failed to register JDBC driver {}: {}", driver.getClass().getName(), e.getMessage());
            }
        }
        return registered;
    }

    private static final class DelegatingDriver implements Driver {
        private final Driver delegate;

        DelegatingDriver(Driver delegate) {
            this.delegate = delegate;
        }

        @Override
        public Connection connect(String url, Properties info) throws SQLException {
            return delegate.connect(url, info);
        }

        @Override
        public boolean acceptsURL(String url) throws SQLException {
            return delegate.acceptsURL(url);
        }

        @Override
        public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) throws SQLException {
            return delegate.getPropertyInfo(url, info);
        }

        @Override
        public int getMajorVersion() {
            return delegate.getMajorVersion();
        }

        @Override
        public int getMinorVersion() {
            return delegate.getMinorVersion();
        }

        @Override
        public boolean jdbcCompliant() {
            return delegate.jdbcCompliant();
        }

        @Override
        public java.util.logging.Logger getParentLogger() throws SQLFeatureNotSupportedException {
            return delegate.getParentLogger();
        }
    }
}
