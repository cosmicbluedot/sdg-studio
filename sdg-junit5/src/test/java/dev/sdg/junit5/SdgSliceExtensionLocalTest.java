package dev.sdg.junit5;

import dev.sdg.core.schema.SchemaModel;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SdgSliceExtensionLocalTest {

    @Test
    @SdgSlice(projectFile = "classpath:sdg-junit5/sdg-project.yaml", rows = 3, seed = 4242L)
    void vendsLocalSliceFromClasspathWithAssertions(SdgSliceData slice, VendingLease lease, SchemaModel schema) {
        assertThat(slice.local()).isTrue();
        assertThat(lease.isLocal()).isTrue();
        assertThat(slice.leaseId()).startsWith("local-");
        assertThat(slice.seed()).isEqualTo(4242L);
        assertThat(slice.qualityPassed()).isTrue();
        assertThat(slice.format()).isEqualTo("JSON");
        assertThat(slice.tableNames()).isNotEmpty();
        assertThat(slice.columnNames("customers")).contains("customer_id", "tier");

        SdgAssertions.assertRowCount(slice, "customers", 3);
        SdgAssertions.assertRowCount(lease, "customers", 3);
        SdgAssertions.assertNoNulls(slice, "customers", "customer_id", "customer_code", "tier");
        SdgAssertions.assertNoNulls(lease, "orders", "order_id", "customer_id");
        SdgAssertions.assertColumnValues(slice, "customers", "tier", List.of("BRONZE", "SILVER", "GOLD"));
        SdgAssertions.assertColumnValues(lease, "order_items", "quantity",
                v -> v instanceof Number n && n.intValue() >= 1 && n.intValue() <= 5);
        SdgAssertions.assertAllForeignKeysValid(slice, schema);
        SdgAssertions.assertAllForeignKeysValid(lease, schema);
    }

    @Test
    @SdgSlice(
            projectFile = "sdg-junit5/sdg-project.yaml",
            rows = 2,
            tables = {"customers"},
            includeChildren = false,
            format = "SQL"
    )
    void vendsBareClasspathSubsetAndSqlFormat(SdgSliceData slice) {
        SdgAssertions.assertRowCount(slice, "customers", 2);
        assertThat(slice.table("orders")).isEmpty();
        assertThat(slice.format()).isEqualTo("SQL");
        assertThat(slice.formattedText()).contains("INSERT INTO");
        assertThat(slice.formattedFiles()).isNotEmpty();
    }

    @Test
    @SdgSlice(projectFile = "classpath:sdg-junit5/sdg-project.yaml", rows = 2, format = "CSV")
    void vendsCsvFormattedFiles(SdgSliceData slice) {
        assertThat(slice.format()).isEqualTo("CSV");
        assertThat(slice.formattedText()).isNull();
        assertThat(slice.formattedFiles()).isNotEmpty();
    }

    @Nested
    @SdgSlice(project = "class-proj", projectFile = "classpath:sdg-junit5/sdg-project.yaml", rows = 2)
    class ClassLevelAnnotationTest {

        @Test
        void inheritsClassLevelSdgSliceAnnotation(SdgSliceData slice) {
            assertThat(slice.project()).isEqualTo("class-proj");
            SdgAssertions.assertRowCount(slice, "customers", 2);
        }
    }

    @Test
    void resolvesFilesystemDirectoryAndFileUriViaResolver(@TempDir Path tempDir) throws Exception {
        String schemaSql = new String(
                getClass().getClassLoader().getResourceAsStream("sdg-junit5/schema.sql").readAllBytes());
        String projectYaml = new String(
                getClass().getClassLoader().getResourceAsStream("sdg-junit5/sdg-project.yaml").readAllBytes());
        Files.writeString(tempDir.resolve("schema.sql"), schemaSql);
        Path yamlPath = tempDir.resolve("sdg-project.yaml");
        Files.writeString(yamlPath, projectYaml);

        LocalProjectResolver resolver = new LocalProjectResolver();
        assertThat(resolver.resolveSnapshot(tempDir.toString()).schema().tableCount()).isEqualTo(3);
        assertThat(resolver.resolveSnapshot(yamlPath.toUri().toString()).schema().tableCount()).isEqualTo(3);
        assertThatThrownBy(() -> resolver.resolveSnapshot("file:invalid uri with spaces"))
                .isInstanceOf(java.io.IOException.class);
        assertThatThrownBy(() -> resolver.resolveSnapshot(tempDir.resolve("missing.yaml").toString()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void resolvesClasspathResourcesFromJarArchive(@TempDir Path tempDir) throws Exception {
        String schemaSql;
        String projectYaml;
        try (InputStream sIn = getClass().getClassLoader().getResourceAsStream("sdg-junit5/schema.sql");
             InputStream yIn = getClass().getClassLoader().getResourceAsStream("sdg-junit5/sdg-project.yaml")) {
            schemaSql = new String(sIn.readAllBytes(), StandardCharsets.UTF_8);
            projectYaml = new String(yIn.readAllBytes(), StandardCharsets.UTF_8);
        }

        Path jarPath = tempDir.resolve("sdg-test-bundle.jar");
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(jarPath))) {
            writeEntry(jos, "bundle/sdg-project.yaml", projectYaml);
            writeEntry(jos, "bundle/schema.sql", schemaSql);
            writeEntry(jos, "implicit/sdg-project.yaml", "name: implicit\ndialect: GENERIC\n");
            writeEntry(jos, "implicit/schema.sql", schemaSql);
            writeEntry(jos, "empty/sdg-project.yaml", "name: empty\ndialect: GENERIC\n");
            writeEntry(jos, "broken/sdg-project.yaml", "name: broken\ndialect: GENERIC\nddlFiles:\n  - missing.sql\n");
        }

        ClassLoader prevCl = Thread.currentThread().getContextClassLoader();
        try (URLClassLoader jarCl = new URLClassLoader(new URL[]{jarPath.toUri().toURL()}, prevCl)) {
            Thread.currentThread().setContextClassLoader(jarCl);
            LocalProjectResolver resolver = new LocalProjectResolver();
            assertThat(resolver.resolveSnapshot("classpath:bundle/sdg-project.yaml").schema().tableCount()).isEqualTo(3);
            assertThat(resolver.resolveSnapshot("classpath:implicit/sdg-project.yaml").schema().tableCount()).isEqualTo(3);
            assertThat(resolver.resolveSnapshot("classpath:empty/sdg-project.yaml").schema().tableCount()).isZero();
            assertThatThrownBy(() -> resolver.resolveSnapshot("classpath:broken/sdg-project.yaml"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("missing.sql");
        } finally {
            Thread.currentThread().setContextClassLoader(prevCl);
        }
    }

    private static void writeEntry(JarOutputStream jos, String name, String content) throws Exception {
        jos.putNextEntry(new JarEntry(name));
        jos.write(content.getBytes(StandardCharsets.UTF_8));
        jos.closeEntry();
    }
}
