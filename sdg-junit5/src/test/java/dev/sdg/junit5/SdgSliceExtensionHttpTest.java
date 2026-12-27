package dev.sdg.junit5;

import com.sun.net.httpserver.HttpServer;
import dev.sdg.core.schema.SchemaModel;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.ParameterContext;
import org.junit.jupiter.api.extension.ParameterResolutionException;
import org.junit.jupiter.api.extension.ParameterResolver;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SdgSliceExtensionHttpTest {

    private static HttpServer server;
    private static final CopyOnWriteArrayList<String> calls = new CopyOnWriteArrayList<>();
    private static String baseUrl;

    @BeforeAll
    static void startMockServer() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/projects/demo/scenarios/vip-user/checkout", ex -> {
            calls.add("CHECKOUT:" + ex.getRequestHeaders().getFirst("X-SDG-API-Key"));
            byte[] payload = """
                    {
                      "lease": {
                        "leaseId": "lease-junit5-1",
                        "seed": 777,
                        "rowCounts": {"public.customers": 1}
                      },
                      "servedFromPool": true,
                      "format": "JSON",
                      "qualityPassed": true,
                      "truncated": false,
                      "columns": {"public.customers": ["customer_id", "email"]},
                      "tables": {"public.customers": [{"customer_id": 10, "email": "vip@example.test"}]}
                    }
                    """.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, payload.length);
            ex.getResponseBody().write(payload);
            ex.close();
        });
        server.createContext("/api/v1/projects/demo/leases/lease-junit5-1/release", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            calls.add("RELEASE:" + body);
            byte[] payload = "{\"rolledBackRows\":0}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, payload.length);
            ex.getResponseBody().write(payload);
            ex.close();
        });
        server.createContext("/api/v1/projects/demo/vend", ex -> {
            String reqBody = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            calls.add("VEND:" + ex.getRequestHeaders().getFirst("X-SDG-API-Key") + ":" + reqBody);
            byte[] payload = """
                    {
                      "vendId": "vend-99",
                      "seed": 55,
                      "format": "SQL",
                      "qualityPassed": true,
                      "truncated": false,
                      "rowCounts": {"customers": 1},
                      "columns": {"customers": ["customer_id"]},
                      "tables": {"customers": [{"customer_id": 1}]},
                      "formattedText": "INSERT INTO customers VALUES (1);",
                      "formattedFiles": {"customers.sql": "INSERT INTO customers VALUES (1);"}
                    }
                    """.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, payload.length);
            ex.getResponseBody().write(payload);
            ex.close();
        });
        server.createContext("/api/v1/projects/broken/vend", ex -> {
            byte[] payload = "{\"detail\":\"boom\"}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(500, payload.length);
            ex.getResponseBody().write(payload);
            ex.close();
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        System.setProperty("sdg.server.url", baseUrl + "/");
        System.setProperty("sdg.api.key", "sdg_pat_junit5");
    }

    @AfterAll
    static void stopMockServer() {
        System.clearProperty("sdg.server.url");
        System.clearProperty("sdg.api.key");
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    @Order(1)
    @SdgSlice(project = "demo", scenario = "vip-user", ttlSeconds = 120, burnAfterUse = true, skipRollback = true)
    void checksOutScenarioLeaseAndInjectsSliceData(SdgSliceData slice, VendingLease lease) {
        assertThat(slice.local()).isFalse();
        assertThat(lease.isLocal()).isFalse();
        assertThat(slice.leaseId()).isEqualTo("lease-junit5-1");
        assertThat(lease.servedFromPool()).isTrue();
        assertThat(slice.seed()).isEqualTo(777L);
        assertThat(slice.rowCount("customers")).isEqualTo(1);
        assertThat(slice.table("customers")).hasSize(1);
        assertThat(slice.columnNames("customers")).containsExactly("customer_id", "email");
    }

    @Test
    @Order(2)
    void releasesPreviousScenarioLeaseAutomatically() {
        assertThat(calls).hasSize(2);
        assertThat(calls.get(0)).isEqualTo("CHECKOUT:sdg_pat_junit5");
        assertThat(calls.get(1)).startsWith("RELEASE:").contains("\"burn\":true").contains("\"skipRollback\":true");
    }

    @Test
    @Order(3)
    @SdgSlice(project = "demo", rows = 2, seed = 55L, tables = {"customers"}, format = "SQL")
    void callsStatelessVendWhenScenarioIsOmitted(SdgSliceData slice) {
        assertThat(slice.leaseId()).isEqualTo("vend-99");
        assertThat(slice.formattedText()).isEqualTo("INSERT INTO customers VALUES (1);");
        assertThat(slice.formattedFiles()).containsKey("customers.sql");
    }

    static class CaptureCtx implements ParameterResolver {
        @Override
        public boolean supportsParameter(ParameterContext pc, ExtensionContext ec) {
            return pc.getParameter().getType() == ExtensionContext.class;
        }

        @Override
        public Object resolveParameter(ParameterContext pc, ExtensionContext ec) {
            return ec;
        }
    }

    static class Fixtures {
        void noAnnotation(SdgSliceData slice, VendingLease lease, SchemaModel schema, String bad) {}

        @SdgSlice(project = "", serverUrl = "http://127.0.0.1:1")
        void missingProject() {}

        @SdgSlice(project = "broken")
        void httpError() {}

        @SdgSlice(project = "demo")
        void validHttp(SchemaModel schema) {}

        @SdgSlice(projectFile = "classpath:sdg-junit5/does-not-exist.yaml", serverUrl = "")
        void missingClasspath() {}
    }

    @Test
    @Order(4)
    @ExtendWith(CaptureCtx.class)
    void coversErrorAndUnsupportedParameterBranches(ExtensionContext realCtx) throws Exception {
        SdgSliceExtension ext = new SdgSliceExtension();
        Method noAnn = Fixtures.class.getDeclaredMethod(
                "noAnnotation", SdgSliceData.class, VendingLease.class, SchemaModel.class, String.class);
        Parameter sliceParam = noAnn.getParameters()[0];
        Parameter leaseParam = noAnn.getParameters()[1];
        Parameter schemaParam = noAnn.getParameters()[2];
        Parameter badParam = noAnn.getParameters()[3];

        assertThat(ext.supportsParameter(paramCtx(sliceParam), realCtx)).isTrue();
        assertThat(ext.supportsParameter(paramCtx(leaseParam), realCtx)).isTrue();
        assertThat(ext.supportsParameter(paramCtx(schemaParam), realCtx)).isTrue();
        assertThat(ext.supportsParameter(paramCtx(badParam), realCtx)).isFalse();

        ExtensionContext noAnnCtx = wrapCtx(realCtx, Fixtures.class, noAnn);
        ext.beforeEach(noAnnCtx);
        assertThatThrownBy(() -> ext.resolveParameter(paramCtx(sliceParam), noAnnCtx))
                .isInstanceOf(ParameterResolutionException.class);
        ext.afterEach(noAnnCtx);

        ExtensionContext missingProjectCtx = wrapCtx(
                realCtx, Fixtures.class, Fixtures.class.getDeclaredMethod("missingProject"));
        assertThatThrownBy(() -> ext.beforeEach(missingProjectCtx))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("requires project()");

        ExtensionContext httpErrCtx = wrapCtx(
                realCtx, Fixtures.class, Fixtures.class.getDeclaredMethod("httpError"));
        assertThatThrownBy(() -> ext.beforeEach(httpErrCtx))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("500");

        ExtensionContext validHttpCtx = wrapCtx(
                realCtx, Fixtures.class, Fixtures.class.getDeclaredMethod("validHttp", SchemaModel.class));
        ext.beforeEach(validHttpCtx);
        assertThatThrownBy(() -> ext.resolveParameter(paramCtx(schemaParam), validHttpCtx))
                .isInstanceOf(ParameterResolutionException.class)
                .hasMessageContaining("local @SdgSlice mode");
        assertThatThrownBy(() -> ext.resolveParameter(paramCtx(badParam), validHttpCtx))
                .isInstanceOf(ParameterResolutionException.class)
                .hasMessageContaining("Unsupported");
        ext.afterEach(validHttpCtx);

        String prevUrl = System.getProperty("sdg.server.url");
        System.clearProperty("sdg.server.url");
        try {
            ExtensionContext missingCpCtx = wrapCtx(
                    realCtx, Fixtures.class, Fixtures.class.getDeclaredMethod("missingClasspath"));
            assertThatThrownBy(() -> ext.beforeEach(missingCpCtx))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("not found");
        } finally {
            if (prevUrl != null) {
                System.setProperty("sdg.server.url", prevUrl);
            }
        }
    }

    private static ParameterContext paramCtx(Parameter p) {
        return (ParameterContext) Proxy.newProxyInstance(
                ParameterContext.class.getClassLoader(),
                new Class<?>[]{ParameterContext.class},
                (proxy, method, args) -> "getParameter".equals(method.getName()) ? p : null
        );
    }

    private static ExtensionContext wrapCtx(ExtensionContext real, Class<?> cls, Method m) {
        return (ExtensionContext) Proxy.newProxyInstance(
                ExtensionContext.class.getClassLoader(),
                new Class<?>[]{ExtensionContext.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getTestClass" -> Optional.of(cls);
                    case "getRequiredTestClass" -> cls;
                    case "getTestMethod" -> Optional.ofNullable(m);
                    case "getRequiredTestMethod" -> m;
                    default -> method.invoke(real, args);
                }
        );
    }
}
