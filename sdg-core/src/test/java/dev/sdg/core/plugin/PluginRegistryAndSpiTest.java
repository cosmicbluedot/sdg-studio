package dev.sdg.core.plugin;

import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.config.DataSourceConfig;
import dev.sdg.core.config.GeneratorType;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.generator.ColumnValueGenerator;
import dev.sdg.core.generator.CounterRng;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.parser.DriverLoader;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PluginRegistryAndSpiTest {

    @Test
    void nativeImageGuardBlocksDynamicPluginsAndDriversDirectories(@TempDir Path tempDir) {
        String prev = System.getProperty("org.graalvm.nativeimage.imagecode");
        try {
            System.setProperty("org.graalvm.nativeimage.imagecode", "runtime");
            assertThat(PluginRegistry.isNativeImageRuntime()).isTrue();
            assertThatThrownBy(() -> PluginRegistry.loadFromDirectory(tempDir))
                    .isInstanceOf(UnsupportedOperationException.class);
            assertThatThrownBy(() -> DriverLoader.loadDriversFromDirectory(tempDir))
                    .isInstanceOf(UnsupportedOperationException.class);
        } finally {
            if (prev == null) {
                System.clearProperty("org.graalvm.nativeimage.imagecode");
            } else {
                System.setProperty("org.graalvm.nativeimage.imagecode", prev);
            }
            assertThat(PluginRegistry.isNativeImageRuntime()).isFalse();
        }
    }

    @Test
    void loadsTier2IsolatedPluginJarAndWiresPayloadAndCustomRuleSpis(@TempDir Path tempDir) throws Exception {
        Path pluginsDir = tempDir.resolve("plugins");
        Path subPluginDir = pluginsDir.resolve("acme-pack");
        Files.createDirectories(subPluginDir);

        Path jarPath = buildTestPluginJar(tempDir.resolve("build"), subPluginDir.resolve("acme-spi.jar"));

        try (PluginRegistry isolated = PluginRegistry.createIsolated()) {
            assertThat(isolated.loadDirectory(null)).isZero();
            assertThat(isolated.loadDirectory(tempDir.resolve("missing"))).isZero();
            assertThatThrownBy(() -> isolated.loadDirectory(jarPath))
                    .isInstanceOf(IllegalArgumentException.class);

            int loaded = isolated.loadDirectory(pluginsDir);
            assertThat(loaded).isEqualTo(5);

            assertThat(DialectRegistry.get("ACME_DB").defaultSchema()).isEqualTo("acme");
            assertThat(DialectRegistry.detectDialectIdFromJdbcUrl("jdbc:acmedb://host:1234/db"))
                    .isEqualTo(DialectId.of("ACME_DB"));

            assertThat(isolated.lookupRowSinkProvider("acme_fmt")).isPresent();
            assertThat(isolated.lookupBulkWriter(DialectId.of("ACME_DB"), Map.of())).isPresent();
            assertThat(isolated.lookupPayloadRenderer("ACME_PROTO")).isPresent();
            assertThat(isolated.lookupCustomRuleProvider("ACME_IBAN")).isPresent();
            assertThat(isolated.lookupRowSinkProvider("missing")).isEmpty();
            assertThat(isolated.lookupBulkWriter(null, null)).isEmpty();
            assertThat(isolated.lookupPayloadRenderer(" ")).isEmpty();
            assertThat(isolated.lookupCustomRuleProvider(null)).isEmpty();
        }

        // Also cover top-level plugins/*.jar + static PluginRegistry accessors
        Path flatPlugins = tempDir.resolve("flat-plugins");
        Files.createDirectories(flatPlugins);
        Files.copy(jarPath, flatPlugins.resolve("acme-flat.jar"));
        assertThat(PluginRegistry.loadFromDirectory(flatPlugins)).isEqualTo(5);
        assertThat(PluginRegistry.registeredSinkFormats()).contains("ACME_FMT");
        assertThat(PluginRegistry.registeredDialects()).containsKey("ACME_DB");
        assertThat(PluginRegistry.findRowSinkProvider("acme_fmt")).isPresent();
        assertThat(PluginRegistry.findBulkWriter(DialectId.of("ACME_DB"), Map.of())).isPresent();
        assertThat(PluginRegistry.findBulkWriter(DialectId.POSTGRESQL, Map.of())).isEmpty();
        assertThat(PluginRegistry.findBulkWriter(DialectId.of("ACME_DB"), Map.of("mode", "fast"))).isPresent();
        assertThat(PluginRegistry.findPayloadRenderer("ACME_PROTO")).isPresent();
        assertThat(PluginRegistry.findCustomRuleProvider("ACME_IBAN")).isPresent();
        PluginRegistry.registerDialect(DialectRegistry.get(DialectId.DUCKDB));
        PluginRegistry.registerRowSinkProvider(new RowSinkProvider() {
            @Override public String formatId() { return "CUSTOM_SINK"; }
            @Override public String displayName() { return "Custom"; }
            @Override public RowSink create(PluginSinkContext ctx) { return row -> {}; }
        });
        assertThat(PluginRegistry.findRowSinkProvider("CUSTOM_SINK")).isPresent();
        assertThatThrownBy(() -> PluginRegistry.registerPayloadRenderer(new PayloadRenderer() {
            @Override public String rendererId() { return " "; }
            @Override public String render(String t, Map<String, Object> r, Map<String, Object> p) { return ""; }
        })).isInstanceOf(IllegalArgumentException.class);
        PluginSinkContext nullSinkCtx = new PluginSinkContext(null, "fmt", null, null, null);
        assertThat(nullSinkCtx.options()).isEmpty();
        PluginWriterContext nullWriterCtx = new PluginWriterContext(DialectId.GENERIC, null, null, null, null, null, null);
        assertThat(nullWriterCtx.options()).isEmpty();
        assertThat(DriverLoader.loadDriversFromDirectory(null)).isZero();
        assertThat(DriverLoader.loadDriversFromDirectory(tempDir.resolve("missing-drivers"))).isZero();
        PluginRegistry.closeAll();

        // Verify global registration + PayloadTemplateRenderer + ColumnValueGenerator + Validator
        PluginRegistry.registerPayloadRenderer(new PayloadRenderer() {
            @Override public String rendererId() { return "PROTO_TEST"; }
            @Override public String render(String template, Map<String, Object> rowValues, Map<String, Object> params) {
                return "PROTO(" + rowValues.getOrDefault("id", "0") + "):" + template;
            }
        });
        PluginRegistry.registerCustomRuleProvider(new CustomRuleProvider() {
            @Override public String ruleType() { return "IBAN_TEST"; }
            @Override public Object generateValue(Map<String, Object> ruleParams, Map<String, Object> rowValues, long randomSeed) {
                String prefix = String.valueOf(ruleParams.getOrDefault("country", "DE"));
                return prefix + String.format("%08d", Math.floorMod(randomSeed, 100_000_000L));
            }
        });

        try {
            ColumnValueGenerator gen = new ColumnValueGenerator();
            TableDef tbl = new TableDef(
                    TableId.of("acct"),
                    List.of(
                            ColumnDef.builder("id", LogicalType.INTEGER).nullable(false).build(),
                            ColumnDef.builder("payload", LogicalType.STRING).length(128).build(),
                            ColumnDef.builder("iban", LogicalType.STRING).length(32).build()
                    ),
                    List.of("id"), List.of(), List.of(), List.of()
            );

            ColumnRuleConfig payloadRule = new ColumnRuleConfig();
            payloadRule.setType(GeneratorType.PAYLOAD);
            payloadRule.setPayloadFormat("PROTO_TEST");
            payloadRule.setPayloadTemplate("v1");
            Object rendered = gen.generate(
                    tbl, tbl.columns().get(1), payloadRule, 0L, new CounterRng(42L), null, Map.of("id", 77), 0.0).value();
            assertThat(rendered).isEqualTo("PROTO(77):v1");

            ColumnRuleConfig customRule = new ColumnRuleConfig();
            customRule.setType(GeneratorType.CUSTOM);
            customRule.setCustomRuleType("IBAN_TEST");
            customRule.setCustomRuleParams(Map.of("country", "NL"));
            Object first = gen.generate(
                    tbl, tbl.columns().get(2), customRule, 0L, new CounterRng(99L), null, Map.of(), 0.0).value();
            Object second = gen.generate(
                    tbl, tbl.columns().get(2), customRule, 0L, new CounterRng(99L), null, Map.of(), 0.0).value();
            assertThat(first).asString().startsWith("NL").hasSize(10);
            assertThat(first).isEqualTo(second);

            ProjectConfig cfg = new ProjectConfig();
            cfg.setDialectId(DialectId.DUCKDB);
            DataSourceConfig ds = new DataSourceConfig("ds1", "Duck", DialectId.COCKROACHDB);
            cfg.setDataSources(List.of(ds));
            TableConfig tc = new TableConfig();
            tc.getColumns().put("iban", customRule);
            cfg.getTables().put("acct", tc);

            ProjectConfigLoader loader = new ProjectConfigLoader();
            String yaml = loader.toYaml(cfg);
            assertThat(yaml).contains("dialect: \"DUCKDB\"").doesNotContain("dialectId");
            ProjectConfig reloaded = loader.parseYaml(yaml);
            assertThat(reloaded.getDialectId()).isEqualTo(DialectId.DUCKDB);
            assertThat(reloaded.getDataSources().getFirst().getDialectId()).isEqualTo(DialectId.COCKROACHDB);
            assertThat(loader.validate(new SchemaModel(DialectId.DUCKDB, List.of(tbl)), reloaded)).isEmpty();

            ColumnRuleConfig unknownCustom = new ColumnRuleConfig();
            unknownCustom.setType(GeneratorType.CUSTOM);
            unknownCustom.setCustomRuleType("MISSING_RULE");
            tc.getColumns().put("iban", unknownCustom);
            assertThat(loader.validate(new SchemaModel(DialectId.DUCKDB, List.of(tbl)), cfg))
                    .anyMatch(msg -> msg.contains("Unknown CustomRuleProvider"));
        } finally {
            PluginRegistry.global().clearAllForTests();
        }
    }

    @Test
    void rejectsSymlinkEscapeInPluginsDirectory(@TempDir Path tempDir) throws IOException {
        Path pluginsDir = tempDir.resolve("plugins");
        Path outsideDir = tempDir.resolve("outside");
        Files.createDirectories(pluginsDir);
        Files.createDirectories(outsideDir);
        Path outsideJar = outsideDir.resolve("evil.jar");
        Files.writeString(outsideJar, "not-a-jar");
        Path link = pluginsDir.resolve("evil.jar");
        Files.createSymbolicLink(link, outsideJar);

        try (PluginRegistry reg = PluginRegistry.createIsolated()) {
            assertThatThrownBy(() -> reg.loadDirectory(pluginsDir))
                    .isInstanceOf(SecurityException.class);
        }
    }

    private static Path buildTestPluginJar(Path buildDir, Path outputJar) throws Exception {
        Path srcDir = buildDir.resolve("src/acme");
        Path classesDir = buildDir.resolve("classes");
        Files.createDirectories(srcDir);
        Files.createDirectories(classesDir);

        String src = """
                package acme;
                import dev.sdg.core.dialect.*;
                import dev.sdg.core.generator.*;
                import dev.sdg.core.plugin.*;
                import java.util.*;

                public final class AcmePlugin {
                    public static final class AcmeDialect implements DatabaseDialect {
                        private static final DialectCapabilities CAPS = DialectCapabilities.builder()
                                .jdbcUrlPrefixes(List.of("jdbc:acmedb:"))
                                .displayName("AcmeDB")
                                .build();
                        @Override public DialectId dialectId() { return DialectId.of("ACME_DB"); }
                        @Override public DialectCapabilities capabilities() { return CAPS; }
                        @Override public String defaultSchema() { return "acme"; }
                    }
                    public static final class AcmeSink implements RowSinkProvider {
                        @Override public String formatId() { return "acme_fmt"; }
                        @Override public String displayName() { return "Acme Format"; }
                        @Override public RowSink create(PluginSinkContext ctx) {
                            return row -> {};
                        }
                    }
                    public static final class AcmeWriter implements BulkWriterProvider {
                        @Override public DialectId dialectId() { return DialectId.of("ACME_DB"); }
                        @Override public boolean supports(DialectId id, Map<String, String> options) { return true; }
                        @Override public AutoCloseable createWriter(PluginWriterContext ctx) { return () -> {}; }
                    }
                    public static final class AcmeRenderer implements PayloadRenderer {
                        @Override public String rendererId() { return "ACME_PROTO"; }
                        @Override public String render(String template, Map<String, Object> rowValues, Map<String, Object> params) {
                            return "acme:" + template;
                        }
                    }
                    public static final class AcmeRule implements CustomRuleProvider {
                        @Override public String ruleType() { return "ACME_IBAN"; }
                        @Override public Object generateValue(Map<String, Object> p, Map<String, Object> r, long seed) {
                            return "ACME-" + seed;
                        }
                    }
                }
                """;
        Path javaFile = srcDir.resolve("AcmePlugin.java");
        Files.writeString(javaFile, src, StandardCharsets.UTF_8);

        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertThat(compiler).isNotNull();
        int rc = compiler.run(null, null, null,
                "-cp", System.getProperty("java.class.path"),
                "-d", classesDir.toString(),
                javaFile.toString());
        assertThat(rc).isZero();

        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(outputJar))) {
            try (var walk = Files.walk(classesDir)) {
                for (Path p : walk.filter(Files::isRegularFile).toList()) {
                    String entryName = classesDir.relativize(p).toString().replace('\\', '/');
                    jos.putNextEntry(new JarEntry(entryName));
                    jos.write(Files.readAllBytes(p));
                    jos.closeEntry();
                }
            }
            writeService(jos, "dev.sdg.core.dialect.DatabaseDialect", "acme.AcmePlugin$AcmeDialect\n");
            writeService(jos, "dev.sdg.core.plugin.RowSinkProvider", "acme.AcmePlugin$AcmeSink\n");
            writeService(jos, "dev.sdg.core.plugin.BulkWriterProvider", "acme.AcmePlugin$AcmeWriter\n");
            writeService(jos, "dev.sdg.core.plugin.PayloadRenderer", "acme.AcmePlugin$AcmeRenderer\n");
            writeService(jos, "dev.sdg.core.plugin.CustomRuleProvider", "acme.AcmePlugin$AcmeRule\n");
        }
        return outputJar;
    }

    private static void writeService(JarOutputStream jos, String spi, String impl) throws IOException {
        jos.putNextEntry(new JarEntry("META-INF/services/" + spi));
        jos.write(impl.getBytes(StandardCharsets.UTF_8));
        jos.closeEntry();
    }
}
