package dev.sdg.server;

import dev.sdg.core.parser.DriverLoader;
import dev.sdg.core.plugin.PluginRegistry;
import dev.sdg.server.storage.MetaSchemaDdlExporter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.nio.file.Files;
import java.nio.file.Path;

@SpringBootApplication(exclude = {DataSourceAutoConfiguration.class})
@EnableConfigurationProperties(SdgProperties.class)
@EnableScheduling
public class SdgServerApplication {

    private static final Logger log = LoggerFactory.getLogger(SdgServerApplication.class);

    public static void main(String[] args) throws Exception {
        if (handleOfflineDdlExport(args)) {
            return;
        }
        SpringApplication.run(SdgServerApplication.class, args);
    }

    private static boolean handleOfflineDdlExport(String[] args) throws Exception {
        if (args == null) return false;
        String dialect = null;
        String schema = null;
        String outputFile = null;
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if ("--export-meta-ddl".equals(a) && i + 1 < args.length) {
                dialect = args[++i];
            } else if (a.startsWith("--export-meta-ddl=")) {
                dialect = a.substring("--export-meta-ddl=".length());
            } else if ("--schema".equals(a) && i + 1 < args.length) {
                schema = args[++i];
            } else if (a.startsWith("--schema=")) {
                schema = a.substring("--schema=".length());
            } else if ("--output".equals(a) && i + 1 < args.length) {
                outputFile = args[++i];
            } else if (a.startsWith("--output=")) {
                outputFile = a.substring("--output=".length());
            }
        }
        if (dialect == null) return false;
        String sql = MetaSchemaDdlExporter.exportSql(dialect, schema);
        if (outputFile != null && !outputFile.isBlank()) {
            Path p = Path.of(outputFile);
            Path parent = p.getParent();
            if (parent != null) Files.createDirectories(parent);
            Files.writeString(p, sql);
            System.out.println("Wrote DBA metadata DDL for dialect '" + dialect + "' to " + p.toAbsolutePath());
        } else {
            System.out.println(sql);
        }
        return true;
    }

    @Bean
    ApplicationRunner startupInitializer(SdgProperties props, WorkspaceService workspaceService) {
        return _ -> {
            Path driversDir = Path.of(props.driversDir());
            if (Files.isDirectory(driversDir)) {
                int loaded = DriverLoader.loadDriversFromDirectory(driversDir);
                if (loaded > 0) {
                    log.info("Loaded {} external JDBC driver(s) from {}", loaded, driversDir.toAbsolutePath());
                }
            }
            Path pluginsDir = Path.of(props.pluginsDir());
            if (Files.isDirectory(pluginsDir)) {
                int loadedPlugins = PluginRegistry.loadFromDirectory(pluginsDir);
                if (loadedPlugins > 0) {
                    log.info("Loaded {} plugin SPI provider(s) from {}", loadedPlugins, pluginsDir.toAbsolutePath());
                }
            }
            workspaceService.seedExamplesIfEmpty();
        };
    }
}
