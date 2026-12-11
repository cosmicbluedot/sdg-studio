package dev.sdg.server;

import dev.sdg.core.parser.DriverLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.context.annotation.Bean;

import java.nio.file.Files;
import java.nio.file.Path;

@SpringBootApplication(exclude = {DataSourceAutoConfiguration.class})
@EnableConfigurationProperties(SdgProperties.class)
public class SdgServerApplication {

    private static final Logger log = LoggerFactory.getLogger(SdgServerApplication.class);

    public static void main(String[] args) {
        SpringApplication.run(SdgServerApplication.class, args);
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
            workspaceService.seedExamplesIfEmpty();
        };
    }
}
