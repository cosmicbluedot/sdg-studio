package dev.sdg.core.api;

import dev.sdg.core.config.FpeAlgorithm;
import dev.sdg.core.config.FpeColumnConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.generator.DataMasker;
import dev.sdg.core.generator.FormatPreservingCipher;
import dev.sdg.core.generator.NistFf1Cipher;
import dev.sdg.core.generator.QualityReport;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.generator.SeedFileLoader;
import dev.sdg.core.generator.SyntheticDataGenerator;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.parser.JdbcSchemaIntrospector;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.security.JdbcSecurityValidator;
import dev.sdg.core.security.SecretReferenceResolver;
import org.junit.jupiter.api.Test;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies {@link PublicApi} contract metadata and runtime presence across all primary
 * {@code sdg-core} entry-point types.
 */
class PublicApiContractTest {

    @Test
    void publicApiAnnotationHasRuntimeRetentionAndAnnotatesAllPrimaryEntryPoints() {
        assertThat(PublicApi.class.isAnnotationPresent(Documented.class)).isTrue();
        assertThat(PublicApi.class.getAnnotation(Retention.class).value()).isEqualTo(RetentionPolicy.RUNTIME);
        assertThat(PublicApi.class.getAnnotation(Target.class).value())
                .containsExactlyInAnyOrder(ElementType.TYPE, ElementType.METHOD);

        List<Class<?>> entryPoints = List.of(
                SyntheticDataGenerator.class,
                ProjectConfig.class,
                SchemaModel.class,
                TableDef.class,
                ColumnDef.class,
                DatabaseDialect.class,
                DialectRegistry.class,
                FormatPreservingCipher.class,
                NistFf1Cipher.class,
                FpeAlgorithm.class,
                FpeColumnConfig.class,
                SeedFileLoader.class,
                DdlSchemaParser.class,
                JdbcSchemaIntrospector.class,
                ProjectConfigLoader.class,
                SecretReferenceResolver.class,
                JdbcSecurityValidator.class,
                RowSink.class,
                DataMasker.class,
                QualityReport.class
        );

        for (Class<?> type : entryPoints) {
            assertThat(type.isAnnotationPresent(PublicApi.class))
                    .as("Primary sdg-core entry point %s must be annotated with @PublicApi", type.getName())
                    .isTrue();
        }
    }
}
