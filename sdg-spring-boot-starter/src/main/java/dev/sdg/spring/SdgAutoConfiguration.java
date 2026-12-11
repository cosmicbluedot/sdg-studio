package dev.sdg.spring;

import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.generator.SyntheticDataGenerator;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.parser.JdbcSchemaIntrospector;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.ResourceLoader;

/**
 * Spring Boot 4 auto-configuration exposing {@link SdgSeedingService} and SDG core engine beans.
 */
@AutoConfiguration
public class SdgAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public DdlSchemaParser sdgDdlSchemaParser() {
        return new DdlSchemaParser();
    }

    @Bean
    @ConditionalOnMissingBean
    public ProjectConfigLoader sdgProjectConfigLoader() {
        return new ProjectConfigLoader();
    }

    @Bean
    @ConditionalOnMissingBean
    public JdbcSchemaIntrospector sdgJdbcSchemaIntrospector() {
        return new JdbcSchemaIntrospector();
    }

    @Bean
    @ConditionalOnMissingBean
    public SyntheticDataGenerator sdgSyntheticDataGenerator() {
        return new SyntheticDataGenerator();
    }

    @Bean
    @ConditionalOnMissingBean
    public SdgSeedingService sdgSeedingService(
            ResourceLoader resourceLoader,
            DdlSchemaParser ddlParser,
            ProjectConfigLoader configLoader,
            JdbcSchemaIntrospector introspector,
            SyntheticDataGenerator generator
    ) {
        return new SdgSeedingService(resourceLoader, ddlParser, configLoader, introspector, generator);
    }
}
