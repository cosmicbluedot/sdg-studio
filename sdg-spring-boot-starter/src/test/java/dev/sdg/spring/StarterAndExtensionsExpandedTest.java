package dev.sdg.spring;

import com.sun.net.httpserver.HttpServer;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.generator.SyntheticDataGenerator;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.parser.JdbcSchemaIntrospector;
import dev.sdg.exporters.BulkLoadMode;
import dev.sdg.exporters.JdbcBatchExporter;
import dev.sdg.exporters.JdbcRunRollback;
import dev.sdg.spring.test.SdgSeed;
import dev.sdg.spring.test.SdgVend;
import dev.sdg.spring.test.SdgVendExtension;
import dev.sdg.spring.test.VendingLease;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.ParameterContext;
import org.junit.jupiter.api.extension.ParameterResolutionException;
import org.junit.jupiter.api.extension.ParameterResolver;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StarterAndExtensionsExpandedTest {

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    static DataSource createH2SchemaDataSource(String dbName) throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + dbName + ";DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE");
        ds.setUser("sa");
        ds.setPassword("");

        String schemaSql = new ClassPathResource("sdg/schema.sql").getContentAsString(StandardCharsets.UTF_8);
        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            for (String stmt : schemaSql.split(";")) {
                if (!stmt.isBlank()) {
                    st.execute(stmt.trim());
                }
            }
        }
        return ds;
    }

    static int queryCount(DataSource ds, String sql) throws Exception {
        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getInt(1);
        }
    }

    static class CaptureExtensionContext implements ParameterResolver {
        @Override
        public boolean supportsParameter(ParameterContext pc, ExtensionContext ec) {
            return pc.getParameter().getType() == ExtensionContext.class;
        }

        @Override
        public Object resolveParameter(ParameterContext pc, ExtensionContext ec) {
            return ec;
        }
    }

    private static ExtensionContext withTestTarget(ExtensionContext real, Class<?> testClass, Method testMethod) {
        return (ExtensionContext) Proxy.newProxyInstance(
                ExtensionContext.class.getClassLoader(),
                new Class<?>[]{ExtensionContext.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getTestClass" -> Optional.of(testClass);
                    case "getRequiredTestClass" -> testClass;
                    case "getTestMethod" -> Optional.ofNullable(testMethod);
                    case "getRequiredTestMethod" -> {
                        if (testMethod == null) {
                            throw new IllegalStateException("No test method");
                        }
                        yield testMethod;
                    }
                    default -> {
                        try {
                            yield method.invoke(real, args);
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    }
                }
        );
    }

    private static ParameterContext parameterContextFor(Parameter parameter) {
        return (ParameterContext) Proxy.newProxyInstance(
                ParameterContext.class.getClassLoader(),
                new Class<?>[]{ParameterContext.class},
                (proxy, method, args) -> {
                    if ("getParameter".equals(method.getName())) {
                        return parameter;
                    }
                    throw new UnsupportedOperationException(method.getName());
                }
        );
    }

    // -------------------------------------------------------------------------
    // SdgAutoConfiguration & SdgSeedingService tests
    // -------------------------------------------------------------------------

    @Test
    void autoConfigurationCreatesAllBeansAndHonorsCustomOverrides() {
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext(SdgAutoConfiguration.class)) {
            assertThat(ctx.getBean(DdlSchemaParser.class)).isNotNull();
            assertThat(ctx.getBean(ProjectConfigLoader.class)).isNotNull();
            assertThat(ctx.getBean(JdbcSchemaIntrospector.class)).isNotNull();
            assertThat(ctx.getBean(SyntheticDataGenerator.class)).isNotNull();
            assertThat(ctx.getBean(SdgSeedingService.class)).isNotNull();
        }

        DdlSchemaParser customParser = new DdlSchemaParser();
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            ctx.registerBean(DdlSchemaParser.class, () -> customParser);
            ctx.register(SdgAutoConfiguration.class);
            ctx.refresh();
            assertThat(ctx.getBean(DdlSchemaParser.class)).isSameAs(customParser);
            assertThat(ctx.getBean(SdgSeedingService.class)).isNotNull();
        }
    }

    @Test
    void seedingServiceOverloadsResourceFormatsIntrospectionAndErrorPaths(@TempDir Path tempDir) throws Exception {
        DataSource ds = createH2SchemaDataSource("svc_exp_" + UUID.randomUUID().toString().replace("-", ""));
        SdgSeedingService service = new SdgSeedingService();

        // 1. Two-arg overload + bare classpath path (no "classpath:" prefix, non-existent local file)
        SdgSeedingService.SeedReceipt r1 = service.seed(ds, "sdg/sdg-project.yaml");
        assertThat(r1.runId()).isNotBlank();
        assertThat(r1.report().totalRowsGenerated()).isGreaterThan(0);
        assertThat(queryCount(ds, "SELECT COUNT(*) FROM customers")).isEqualTo(8);
        JdbcRunRollback.RollbackResult rb1 = service.rollback(ds, r1);
        assertThat(rb1.totalDeleted()).isGreaterThan(0);
        assertThat(queryCount(ds, "SELECT COUNT(*) FROM customers")).isZero();

        // 2. Rollback guard branches: null receipt, null manifestPath, missing manifestPath
        assertThat(service.rollback(ds, null).runId()).isEqualTo("none");
        assertThat(service.rollback(ds, new SdgSeedingService.SeedReceipt("r", null, null)).runId()).isEqualTo("none");
        assertThat(service.rollback(ds, new SdgSeedingService.SeedReceipt("r", null, tempDir.resolve("missing.jsonl.gz"))).runId())
                .isEqualTo("none");

        // 3. Plain filesystem path + null options + YAML without explicit dialect (auto-detected from JDBC URL)
        String schemaSql = new ClassPathResource("sdg/schema.sql").getContentAsString(StandardCharsets.UTF_8);
        Files.writeString(tempDir.resolve("schema.sql"), schemaSql, StandardCharsets.UTF_8);
        Path fsYaml = tempDir.resolve("fs-project.yaml");
        Files.writeString(fsYaml, """
                name: fs-test
                dialect: null
                seed: 555
                defaultRows: 5
                edgeCaseRate: 0.0
                ddlFiles:
                  - schema.sql
                tables:
                  customers:
                    mode: GENERATE
                    rows: 4
                    columns:
                      customer_code:
                        type: PATTERN
                        mask: "FS-#######"
                  orders:
                    mode: GENERATE
                    parentTable: customers
                    minPerParent: 1
                    maxPerParent: 1
                  order_items:
                    mode: GENERATE
                    parentTable: orders
                    minPerParent: 1
                    maxPerParent: 1
                """, StandardCharsets.UTF_8);

        SdgSeedingService.SeedReceipt r2 = service.seed(ds, fsYaml.toString(), null);
        assertThat(queryCount(ds, "SELECT COUNT(*) FROM customers")).isEqualTo(4);
        service.rollback(ds, r2);
        assertThat(queryCount(ds, "SELECT COUNT(*) FROM customers")).isZero();

        // 4. file: URI + 5-arg SeedOptions constructor + introspectLive=true + CLEAN_AND_LOAD
        SdgSeedingService.SeedOptions fiveArgOpts = new SdgSeedingService.SeedOptions(
                888L, JdbcBatchExporter.LoadMode.CLEAN_AND_LOAD, true, List.of(), false
        );
        SdgSeedingService.SeedReceipt r3 = service.seed(ds, fsYaml.toUri().toString(), fiveArgOpts);
        assertThat(queryCount(ds, "SELECT COUNT(*) FROM customers")).isEqualTo(4);
        assertThat(r3.manifestPath()).exists();

        // 5. Empty ddlFiles triggers live introspection even with introspectLive=false; null loadMode/bulkLoadMode fall back
        Path noDdlYaml = tempDir.resolve("no-ddl.yaml");
        Files.writeString(noDdlYaml, """
                name: live-only
                dialect: GENERIC
                seed: 77
                defaultRows: 3
                edgeCaseRate: 0.0
                tables:
                  customers:
                    mode: GENERATE
                    rows: 3
                    columns:
                      customer_code:
                        type: PATTERN
                        mask: "LV-#######"
                  orders:
                    mode: GENERATE
                    parentTable: customers
                    minPerParent: 1
                    maxPerParent: 1
                  order_items:
                    mode: GENERATE
                    parentTable: orders
                    minPerParent: 1
                    maxPerParent: 1
                """, StandardCharsets.UTF_8);
        SdgSeedingService.SeedOptions nullModesOpts = new SdgSeedingService.SeedOptions(
                null, null, false, List.of(), false, null
        );
        SdgSeedingService.SeedReceipt r4 = service.seed(ds, noDdlYaml.toString(), nullModesOpts);
        assertThat(queryCount(ds, "SELECT COUNT(*) FROM customers")).isEqualTo(7); // 4 + 3 appended
        service.rollback(ds, r4);
        service.rollback(ds, r3);
        assertThat(queryCount(ds, "SELECT COUNT(*) FROM customers")).isZero();

        // 6. Non-file Resource (ByteArrayResource -> isFile() == false -> workspaceDir == null)
        String inMemYaml = Files.readString(noDdlYaml, StandardCharsets.UTF_8);
        ResourceLoader memoryLoader = new DefaultResourceLoader() {
            @Override
            public Resource getResource(String location) {
                if ("classpath:in-memory.yaml".equals(location)) {
                    return new ByteArrayResource(inMemYaml.getBytes(StandardCharsets.UTF_8));
                }
                return super.getResource(location);
            }
        };
        SdgSeedingService memService = new SdgSeedingService(
                memoryLoader, new DdlSchemaParser(), new ProjectConfigLoader(),
                new JdbcSchemaIntrospector(), new SyntheticDataGenerator()
        );
        SdgSeedingService.SeedReceipt r5 = memService.seed(ds, "classpath:in-memory.yaml");
        assertThat(queryCount(ds, "SELECT COUNT(*) FROM customers")).isEqualTo(3);
        memService.rollback(ds, r5);
        assertThat(queryCount(ds, "SELECT COUNT(*) FROM customers")).isZero();

        // 7. Missing project YAML throws IllegalArgumentException
        assertThatThrownBy(() -> service.seed(ds, "classpath:sdg/does-not-exist.yaml"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not found");

        // 8. Missing relative DDL file throws IllegalArgumentException
        Path brokenDdlYaml = tempDir.resolve("broken-ddl.yaml");
        Files.writeString(brokenDdlYaml, """
                name: broken
                dialect: GENERIC
                ddlFiles:
                  - missing-schema.sql
                """, StandardCharsets.UTF_8);
        assertThatThrownBy(() -> service.seed(ds, brokenDdlYaml.toString()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("missing-schema.sql");
    }

    // -------------------------------------------------------------------------
    // @SdgSeed class-level, named DataSource bean, fallback service, rollbackAfter=false
    // -------------------------------------------------------------------------

    @Configuration
    static class NamedDataSourceOnlyConfig {
        @Bean("secondarySeedDs")
        DataSource secondarySeedDs() throws Exception {
            return createH2SchemaDataSource("seed_named_ds_only");
        }
    }

    @Configuration
    @Import(SdgAutoConfiguration.class)
    static class AutoConfigSeedConfig {
        @Bean
        DataSource primarySeedDs() throws Exception {
            return createH2SchemaDataSource("seed_autoconfig_norb");
        }
    }

    @Nested
    @ExtendWith(SpringExtension.class)
    @ContextConfiguration(classes = NamedDataSourceOnlyConfig.class)
    @SdgSeed(
            project = "classpath:sdg/sdg-project.yaml",
            dataSourceBean = "secondarySeedDs",
            rollbackAfter = true,
            schemas = {"", "public"}
    )
    class ClassLevelSdgSeedWithNamedBeanAndFallbackServiceTest {

        @Autowired
        @Qualifier("secondarySeedDs")
        DataSource secondaryDs;

        @Test
        void classLevelAnnotationSeedsNamedDataSourceUsingFallbackService() throws Exception {
            // Method has no @SdgSeed -> covers beforeEach(ann==null) & afterEach(stored==null)
            // Class has @SdgSeed without seed override -> covers Long.MIN_VALUE default seed,
            // schemas filter with blank + non-blank entries, named DataSource bean lookup,
            // fallback new SdgSeedingService(), and class-level afterAll rollback.
            assertThat(queryCount(secondaryDs, "SELECT COUNT(*) FROM customers")).isEqualTo(8);
            assertThat(queryCount(secondaryDs, "SELECT COUNT(*) FROM orders")).isGreaterThanOrEqualTo(8);
        }
    }

    @Nested
    @ExtendWith(SpringExtension.class)
    @ContextConfiguration(classes = AutoConfigSeedConfig.class)
    @SdgSeed(
            project = "classpath:sdg/sdg-project.yaml",
            seed = 2026,
            rollbackAfter = false
    )
    class ClassAndMethodSeedWithoutRollbackTest {

        @Autowired
        DataSource primaryDs;

        @Test
        @SdgSeed(
                project = "classpath:sdg/sdg-project.yaml",
                loadMode = JdbcBatchExporter.LoadMode.CLEAN_AND_LOAD,
                rollbackAfter = false,
                introspectLive = true,
                bulkLoadMode = BulkLoadMode.JDBC_BATCH
        )
        void methodLevelCleanAndLoadWithoutRollbackAndLiveIntrospection() throws Exception {
            assertThat(queryCount(primaryDs, "SELECT COUNT(*) FROM customers")).isEqualTo(8);
            assertThat(queryCount(primaryDs, "SELECT COUNT(*) FROM order_items")).isGreaterThanOrEqualTo(8);
        }
    }

    // -------------------------------------------------------------------------
    // @SdgVend class-level, minimal payload, explicit apiKey, and failure paths
    // -------------------------------------------------------------------------

    @SdgVend(project = "demo", scenario = "class-scenario", apiKey = "explicit-class-key")
    static class ClassLevelVendHolder {
        void methodWithoutAnnotation() {}
    }

    static class VendTargetFixtures {
        void unannotatedMethod(String notALease, VendingLease lease) {}

        @SdgVend(project = "demo", scenario = "no-url")
        void missingServerUrlMethod() {}

        @SdgVend(project = "demo", scenario = "error-500")
        void failingCheckoutMethod() {}

        @SdgVend(project = "demo", scenario = "blank-lease", skipRollback = true)
        void blankLeaseIdMethod() {}

        @SdgVend(project = "demo", scenario = "minimal", burnAfterUse = false, skipRollback = true)
        void minimalResponseNoKeyMethod() {}
    }

    @Test
    @ExtendWith(CaptureExtensionContext.class)
    void exercisesAllSdgVendExtensionBranchesAndErrorPaths(ExtensionContext realCtx) throws Exception {
        CopyOnWriteArrayList<String> recordedRequests = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/projects/demo/scenarios/minimal/checkout", ex -> {
            String apiKey = ex.getRequestHeaders().getFirst("X-SDG-API-Key");
            String reqBody = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            recordedRequests.add("MINIMAL_CHECKOUT:" + apiKey + ":" + reqBody);
            byte[] payload = """
                    {
                      "lease": {
                        "leaseId": "lease-min-1",
                        "seed": 12
                      },
                      "servedFromPool": false,
                      "formattedText": "INSERT INTO t VALUES (1);"
                    }
                    """.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, payload.length);
            ex.getResponseBody().write(payload);
            ex.close();
        });
        server.createContext("/api/v1/projects/demo/leases/lease-min-1/release", ex -> {
            String apiKey = ex.getRequestHeaders().getFirst("X-SDG-API-Key");
            String reqBody = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            recordedRequests.add("MINIMAL_RELEASE:" + apiKey + ":" + reqBody);
            byte[] payload = "{}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, payload.length);
            ex.getResponseBody().write(payload);
            ex.close();
        });
        server.createContext("/api/v1/projects/demo/scenarios/class-scenario/checkout", ex -> {
            String apiKey = ex.getRequestHeaders().getFirst("X-SDG-API-Key");
            recordedRequests.add("CLASS_CHECKOUT:" + apiKey);
            byte[] payload = """
                    {
                      "lease": {
                        "leaseId": "lease-cls-1",
                        "seed": 34,
                        "rowCounts": {"t": 2}
                      },
                      "servedFromPool": true,
                      "tables": {"t": [{"id": 1}, {"id": 2}]}
                    }
                    """.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, payload.length);
            ex.getResponseBody().write(payload);
            ex.close();
        });
        server.createContext("/api/v1/projects/demo/leases/lease-cls-1/release", ex -> {
            recordedRequests.add("CLASS_RELEASE:" + ex.getRequestHeaders().getFirst("X-SDG-API-Key"));
            byte[] payload = "{}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, payload.length);
            ex.getResponseBody().write(payload);
            ex.close();
        });
        server.createContext("/api/v1/projects/demo/scenarios/blank-lease/checkout", ex -> {
            byte[] payload = """
                    {
                      "lease": {
                        "leaseId": "   ",
                        "seed": 5
                      }
                    }
                    """.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, payload.length);
            ex.getResponseBody().write(payload);
            ex.close();
        });
        server.createContext("/api/v1/projects/demo/scenarios/error-500/checkout", ex -> {
            byte[] payload = "internal error".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(500, payload.length);
            ex.getResponseBody().write(payload);
            ex.close();
        });
        server.start();

        SdgVendExtension ext = new SdgVendExtension();
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
        String prevUrl = System.getProperty("sdg.server.url");
        String prevKey = System.getProperty("sdg.api.key");
        try {
            // 1. supportsParameter true/false
            Method unannotated = VendTargetFixtures.class.getDeclaredMethod("unannotatedMethod", String.class, VendingLease.class);
            Parameter stringParam = unannotated.getParameters()[0];
            Parameter leaseParam = unannotated.getParameters()[1];
            assertThat(ext.supportsParameter(parameterContextFor(stringParam), realCtx)).isFalse();
            assertThat(ext.supportsParameter(parameterContextFor(leaseParam), realCtx)).isTrue();

            // 2. Unannotated method -> beforeEach no-op, afterEach no-op, resolveParameter throws
            ExtensionContext unannotatedCtx = withTestTarget(realCtx, VendTargetFixtures.class, unannotated);
            ext.beforeEach(unannotatedCtx);
            assertThatThrownBy(() -> ext.resolveParameter(parameterContextFor(leaseParam), unannotatedCtx))
                    .isInstanceOf(ParameterResolutionException.class)
                    .hasMessageContaining("No active @SdgVend lease");
            ext.afterEach(unannotatedCtx);

            // 3. Missing serverUrl -> IllegalStateException (also exercises blank sysprop + env fallback)
            System.setProperty("sdg.server.url", "   ");
            System.clearProperty("sdg.api.key");
            Method missingUrlMethod = VendTargetFixtures.class.getDeclaredMethod("missingServerUrlMethod");
            ExtensionContext missingUrlCtx = withTestTarget(realCtx, VendTargetFixtures.class, missingUrlMethod);
            assertThatThrownBy(() -> ext.beforeEach(missingUrlCtx))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("requires serverUrl");

            // 4. HTTP 500 -> IllegalStateException
            System.setProperty("sdg.server.url", baseUrl);
            Method errMethod = VendTargetFixtures.class.getDeclaredMethod("failingCheckoutMethod");
            ExtensionContext errCtx = withTestTarget(realCtx, VendTargetFixtures.class, errMethod);
            assertThatThrownBy(() -> ext.beforeEach(errCtx))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("HTTP 500");

            // 5. Minimal response (null tables, null rowCounts, formattedText present, blank apiKey, ttlSeconds=0)
            System.clearProperty("sdg.api.key");
            Method minimalMethod = VendTargetFixtures.class.getDeclaredMethod("minimalResponseNoKeyMethod");
            ExtensionContext minimalCtx = withTestTarget(realCtx, VendTargetFixtures.class, minimalMethod);
            ext.beforeEach(minimalCtx);
            VendingLease minLease = (VendingLease) ext.resolveParameter(parameterContextFor(leaseParam), minimalCtx);
            assertThat(minLease.leaseId()).isEqualTo("lease-min-1");
            assertThat(minLease.tables()).isEmpty();
            assertThat(minLease.rowCounts()).isEmpty();
            assertThat(minLease.formattedText()).isEqualTo("INSERT INTO t VALUES (1);");
            assertThat(minLease.servedFromPool()).isFalse();
            ext.afterEach(minimalCtx);

            assertThat(recordedRequests).anySatisfy(r ->
                    assertThat(r).startsWith("MINIMAL_CHECKOUT:null:").doesNotContain("ttlSeconds"));
            assertThat(recordedRequests).anySatisfy(r ->
                    assertThat(r).startsWith("MINIMAL_RELEASE:null:").contains("\"skipRollback\":true"));

            // 6. Class-level @SdgVend with explicit apiKey (method has no annotation)
            Method clsMethod = ClassLevelVendHolder.class.getDeclaredMethod("methodWithoutAnnotation");
            ExtensionContext clsCtx = withTestTarget(realCtx, ClassLevelVendHolder.class, clsMethod);
            ext.beforeEach(clsCtx);
            VendingLease clsLease = (VendingLease) ext.resolveParameter(parameterContextFor(leaseParam), clsCtx);
            assertThat(clsLease.leaseId()).isEqualTo("lease-cls-1");
            assertThat(clsLease.rowCounts()).containsEntry("t", 2);
            ext.afterEach(clsCtx);
            assertThat(recordedRequests).contains("CLASS_CHECKOUT:explicit-class-key", "CLASS_RELEASE:explicit-class-key");

            // 7. Blank leaseId -> afterEach returns cleanly without sending release HTTP call
            Method blankLeaseMethod = VendTargetFixtures.class.getDeclaredMethod("blankLeaseIdMethod");
            ExtensionContext blankLeaseCtx = withTestTarget(realCtx, VendTargetFixtures.class, blankLeaseMethod);
            int countBefore = recordedRequests.size();
            ext.beforeEach(blankLeaseCtx);
            ext.afterEach(blankLeaseCtx);
            assertThat(recordedRequests).hasSize(countBefore);
        } finally {
            if (prevUrl == null) System.clearProperty("sdg.server.url");
            else System.setProperty("sdg.server.url", prevUrl);
            if (prevKey == null) System.clearProperty("sdg.api.key");
            else System.setProperty("sdg.api.key", prevKey);
            server.stop(0);
        }
    }
}
