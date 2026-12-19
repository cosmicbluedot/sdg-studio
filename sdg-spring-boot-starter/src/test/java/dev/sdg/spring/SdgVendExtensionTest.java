package dev.sdg.spring;

import com.sun.net.httpserver.HttpServer;
import dev.sdg.spring.test.SdgVend;
import dev.sdg.spring.test.VendingLease;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SdgVendExtensionTest {

    private static HttpServer server;
    private static final CopyOnWriteArrayList<String> calls = new CopyOnWriteArrayList<>();

    @BeforeAll
    static void startMockServer() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/projects/demo/scenarios/active-user/checkout", ex -> {
            calls.add("CHECKOUT:" + ex.getRequestHeaders().getFirst("X-SDG-API-Key"));
            byte[] payload = """
                    {
                      "lease": {
                        "leaseId": "lease-42",
                        "seed": 999,
                        "rowCounts": {"public.users": 1}
                      },
                      "servedFromPool": true,
                      "tables": {"public.users": [{"id": 101, "email": "ada@example.test"}]}
                    }
                    """.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, payload.length);
            ex.getResponseBody().write(payload);
            ex.close();
        });
        server.createContext("/api/v1/projects/demo/leases/lease-42/release", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            calls.add("RELEASE:" + body);
            byte[] payload = "{\"rolledBackRows\":0}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, payload.length);
            ex.getResponseBody().write(payload);
            ex.close();
        });
        server.start();
        System.setProperty("sdg.server.url", "http://127.0.0.1:" + server.getAddress().getPort());
        System.setProperty("sdg.api.key", "sdg_pat_test");
    }

    @AfterAll
    static void stopMockServer() {
        System.clearProperty("sdg.server.url");
        System.clearProperty("sdg.api.key");
        if (server != null) server.stop(0);
    }

    @Test
    @Order(1)
    @SdgVend(project = "demo", scenario = "active-user", ttlSeconds = 300, burnAfterUse = true)
    void checksOutAndInjectsVendingLeaseParameter(VendingLease lease) {
        assertThat(lease.leaseId()).isEqualTo("lease-42");
        assertThat(lease.servedFromPool()).isTrue();
        assertThat(lease.seed()).isEqualTo(999L);
        assertThat(lease.rowCounts()).containsEntry("public.users", 1);
        assertThat(lease.tables().get("public.users")).hasSize(1);
    }

    @Test
    @Order(2)
    void automaticallyReleasesLeaseAfterPreviousTest() {
        assertThat(calls).hasSize(2);
        assertThat(calls.get(0)).isEqualTo("CHECKOUT:sdg_pat_test");
        assertThat(calls.get(1)).startsWith("RELEASE:").contains("\"burn\":true");
    }
}
