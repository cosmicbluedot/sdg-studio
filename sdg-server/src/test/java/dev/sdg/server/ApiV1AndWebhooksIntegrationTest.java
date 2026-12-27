package dev.sdg.server;

import com.sun.net.httpserver.HttpServer;
import dev.sdg.server.security.DevPersonaFilter;
import dev.sdg.server.webhooks.WebhookService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class ApiV1AndWebhooksIntegrationTest {

    @TempDir
    static Path tempRoot;

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("sdg.storage-mode", () -> "database");
        r.add("sdg.meta-db.url", () -> "jdbc:h2:mem:sdg_api_v1_test;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        r.add("sdg.meta-db.username", () -> "sa");
        r.add("sdg.meta-db.password", () -> "");
        r.add("sdg.auth.mode", () -> "dev");
        r.add("sdg.workspaces-dir", () -> tempRoot.resolve("ws").toString());
        r.add("sdg.runs-dir", () -> tempRoot.resolve("runs").toString());
        r.add("sdg.output-dir", () -> tempRoot.resolve("out").toString());
        r.add("sdg.drivers-dir", () -> tempRoot.resolve("drivers").toString());
        r.add("sdg.examples-dir", () -> tempRoot.resolve("examples").toString());
        r.add("sdg.allow-private-jdbc-hosts", () -> "true");
    }

    @Autowired
    MockMvc mvc;

    private final JsonMapper mapper = JsonMapper.builder().build();

    @Test
    void supportsCanonicalV1LifecycleValidation422AndDocs() throws Exception {
        // 422 ProblemDetail with fieldErrors on invalid project name
        mvc.perform(post("/api/v1/projects")
                        .header(DevPersonaFilter.HEADER_NAME, "admin")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"../bad name!\"}"))
                .andExpect(status().is(422))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("validation_error"))
                .andExpect(jsonPath("$.fieldErrors.length()", greaterThanOrEqualTo(1)))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("name"));

        // 201 Created + Location + rate limit headers
        mvc.perform(post("/api/v1/projects")
                        .header(DevPersonaFilter.HEADER_NAME, "admin")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"orders-v1\",\"dialect\":\"POSTGRESQL\",\"defaultRows\":3}"))
                .andExpect(status().isCreated())
                .andExpect(header().string(HttpHeaders.LOCATION, "/api/v1/projects/orders-v1"))
                .andExpect(header().exists("X-RateLimit-Limit"))
                .andExpect(header().exists("X-RateLimit-Remaining"));

        // Cursor-paginated list
        mvc.perform(get("/api/v1/projects?limit=10")
                        .header(DevPersonaFilter.HEADER_NAME, "admin"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isArray())
                .andExpect(jsonPath("$.total", greaterThanOrEqualTo(1)));

        // Canonical GET single project summary
        mvc.perform(get("/api/v1/projects/orders-v1")
                        .header(DevPersonaFilter.HEADER_NAME, "admin"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("orders-v1"))
                .andExpect(jsonPath("$.dialect").value("POSTGRESQL"));

        // PATCH rename
        mvc.perform(patch("/api/v1/projects/orders-v1")
                        .header(DevPersonaFilter.HEADER_NAME, "admin")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"orders-renamed\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("orders-renamed"));

        // 201 Created scenario + 204 Delete
        mvc.perform(post("/api/v1/projects/orders-renamed/scenarios")
                        .header(DevPersonaFilter.HEADER_NAME, "admin")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"slug\":\"smoke-user\",\"displayName\":\"Smoke\",\"rowsPerTable\":2,\"poolTargetSize\":0}"))
                .andExpect(status().isCreated())
                .andExpect(header().string(HttpHeaders.LOCATION, "/api/v1/projects/orders-renamed/scenarios/smoke-user"));

        mvc.perform(delete("/api/v1/projects/orders-renamed/scenarios/smoke-user")
                        .header(DevPersonaFilter.HEADER_NAME, "admin"))
                .andExpect(status().isNoContent());

        // 204 Delete project, then 404 on subsequent GET
        mvc.perform(delete("/api/v1/projects/orders-renamed")
                        .header(DevPersonaFilter.HEADER_NAME, "admin"))
                .andExpect(status().isNoContent());

        mvc.perform(get("/api/v1/projects/orders-renamed")
                        .header(DevPersonaFilter.HEADER_NAME, "admin"))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("not_found"));

        // OpenAPI 3.1 + zero-JS docs
        mvc.perform(get("/api/v1/openapi.json"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.openapi").value("3.1.0"))
                .andExpect(jsonPath("$.info.version").value("0.11.0"))
                .andExpect(jsonPath("$.paths['/api/v1/projects']").exists())
                .andExpect(jsonPath("$.paths['/api/v1/projects/{project}/webhooks/{webhookId}/deliveries'].get").exists())
                .andExpect(jsonPath("$.paths['/api/v1/projects/{project}/config'].get.responses['200'].content['application/json'].schema['$ref']")
                        .value("#/components/schemas/ProjectConfigDocument"))
                .andExpect(jsonPath("$.paths['/api/v1/projects/{project}/schema'].get.responses['200'].content['application/json'].schema['$ref']")
                        .value("#/components/schemas/ProjectSchemaResponse"))
                .andExpect(jsonPath("$.paths['/api/v1/projects/{project}/revisions/{revNo}/restore'].post.responses['200'].content['application/json'].schema['$ref']")
                        .value("#/components/schemas/ProjectConfigDocument"))
                .andExpect(jsonPath("$.paths['/api/v1/projects/{project}/profile/attestation'].post.requestBody.content['application/json'].schema['$ref']")
                        .value("#/components/schemas/StatisticalProfileDocument"))
                .andExpect(jsonPath("$.components.schemas.WebhookDeliveryView").exists())
                .andExpect(jsonPath("$.components.schemas.ValidationIssue").exists())
                .andExpect(jsonPath("$.components.schemas.ConfigRevisionView").exists())
                .andExpect(jsonPath("$.paths['/api/v1/projects/{name}/profile/jdbc'].post").exists())
                .andExpect(jsonPath("$.paths['/api/stats/preview-curve'].post").exists())
                .andExpect(jsonPath("$.paths['/api/v1/projects/{name}/validate'].post").exists())
                .andExpect(jsonPath("$.paths['/api/v1/projects/{name}/subset/plan'].post").exists())
                .andExpect(jsonPath("$.paths['/api/v1/projects/{project}/config/yaml'].get").exists())
                .andExpect(jsonPath("$.paths['/api/auth/me'].get").exists())
                .andExpect(jsonPath("$.paths['/api/admin/overview'].get").exists());

        mvc.perform(get("/api/v1/docs"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_HTML))
                .andExpect(content().string(containsString("SDG Studio Platform API")))
                .andExpect(content().string(containsString("/api/v1/projects/{project}/webhooks")));
    }

    @Test
    void deliversSignedHmacSha256WebhooksAndRejectsMetadataSsrfUrls() throws Exception {
        mvc.perform(post("/api/v1/projects")
                        .header(DevPersonaFilter.HEADER_NAME, "admin")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"wh-proj\",\"dialect\":\"POSTGRESQL\",\"defaultRows\":2}"))
                .andExpect(status().isCreated());

        mvc.perform(post("/api/v1/projects/wh-proj/ddls/text?filename=init.sql")
                        .header(DevPersonaFilter.HEADER_NAME, "admin")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("CREATE TABLE accounts (id INT PRIMARY KEY, code VARCHAR(20));"))
                .andExpect(status().isOk());

        // Reject cloud metadata URL
        mvc.perform(post("/api/v1/projects/wh-proj/webhooks")
                        .header(DevPersonaFilter.HEADER_NAME, "admin")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetUrl\":\"http://169.254.169.254/latest/meta-data/\",\"events\":[\"run.completed\"]}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("forbidden"));

        // Local receiver capturing headers & payload
        record Received(String event, String delivery, String timestamp, String signature, String body) {}
        CopyOnWriteArrayList<Received> received = new CopyOnWriteArrayList<>();
        CountDownLatch runEventLatch = new CountDownLatch(1);
        HttpServer receiver = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        receiver.createContext("/hook", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String ev = ex.getRequestHeaders().getFirst("X-SDG-Event");
            received.add(new Received(
                    ev,
                    ex.getRequestHeaders().getFirst("X-SDG-Delivery"),
                    ex.getRequestHeaders().getFirst("X-SDG-Timestamp"),
                    ex.getRequestHeaders().getFirst("X-SDG-Signature"),
                    body
            ));
            ex.sendResponseHeaders(200, -1);
            ex.close();
            if ("run.completed".equals(ev)) runEventLatch.countDown();
        });
        receiver.start();

        try {
            String hookUrl = "http://127.0.0.1:" + receiver.getAddress().getPort() + "/hook";
            MvcResult createRes = mvc.perform(post("/api/v1/projects/wh-proj/webhooks")
                            .header(DevPersonaFilter.HEADER_NAME, "admin")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"targetUrl\":\"" + hookUrl + "\",\"events\":[\"run.completed\",\"run.failed\"]}"))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.signingSecret", containsString("whsec_")))
                    .andReturn();
            JsonNode created = mapper.readTree(createRes.getResponse().getContentAsString());
            String webhookId = created.get("webhookId").asText();
            String secret = created.get("signingSecret").asText();

            // Subsequent GET masks the signing secret
            mvc.perform(get("/api/v1/projects/wh-proj/webhooks")
                            .header(DevPersonaFilter.HEADER_NAME, "admin"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$[0].signingSecret", containsString("••••")));

            // Trigger a test ping and verify HMAC-SHA256 signature
            mvc.perform(post("/api/v1/projects/wh-proj/webhooks/" + webhookId + "/test")
                            .header(DevPersonaFilter.HEADER_NAME, "admin"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.delivered").value(true))
                    .andExpect(jsonPath("$.statusCode").value(200));

            assertThat(received).hasSize(1);
            Received ping = received.getFirst();
            assertThat(ping.event()).isEqualTo("webhook.test");
            String expectedSig = "sha256=" + WebhookService.computeHmacSha256(secret, ping.timestamp() + "." + ping.body());
            assertThat(ping.signature()).isEqualTo(expectedSig);

            // Start a canonical v1 run (202 Accepted + Location + Retry-After) and wait for async run.completed webhook
            mvc.perform(post("/api/v1/projects/wh-proj/runs")
                            .header(DevPersonaFilter.HEADER_NAME, "admin")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"formats\":[\"SQL\"]}"))
                    .andExpect(status().isAccepted())
                    .andExpect(header().string(HttpHeaders.LOCATION, containsString("/api/v1/runs/")))
                    .andExpect(header().string(HttpHeaders.RETRY_AFTER, "2"));

            assertThat(runEventLatch.await(10, TimeUnit.SECONDS)).isTrue();
            Received runEv = received.stream().filter(r -> "run.completed".equals(r.event())).findFirst().orElseThrow();
            assertThat(runEv.signature()).isEqualTo(
                    "sha256=" + WebhookService.computeHmacSha256(secret, runEv.timestamp() + "." + runEv.body()));

            mvc.perform(delete("/api/v1/projects/wh-proj/webhooks/" + webhookId)
                            .header(DevPersonaFilter.HEADER_NAME, "admin"))
                    .andExpect(status().isNoContent());
        } finally {
            receiver.stop(0);
        }
    }

    @Test
    void listsWebhookDeliveryHistoryAndRespectsLimit() throws Exception {
        mvc.perform(post("/api/v1/projects")
                        .header(DevPersonaFilter.HEADER_NAME, "admin")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"wh-deliveries-v1\",\"dialect\":\"POSTGRESQL\",\"defaultRows\":2}"))
                .andExpect(status().isCreated());

        HttpServer receiver = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        receiver.createContext("/hook", ex -> {
            ex.getRequestBody().readAllBytes();
            ex.sendResponseHeaders(200, -1);
            ex.close();
        });
        receiver.start();

        try {
            String hookUrl = "http://127.0.0.1:" + receiver.getAddress().getPort() + "/hook";
            MvcResult createRes = mvc.perform(post("/api/v1/projects/wh-deliveries-v1/webhooks")
                            .header(DevPersonaFilter.HEADER_NAME, "admin")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"targetUrl\":\"" + hookUrl + "\",\"events\":[\"run.completed\"]}"))
                    .andExpect(status().isCreated())
                    .andReturn();
            String webhookId = mapper.readTree(createRes.getResponse().getContentAsString())
                    .get("webhookId").asText();

            for (int i = 0; i < 2; i++) {
                mvc.perform(post("/api/v1/projects/wh-deliveries-v1/webhooks/" + webhookId + "/test")
                                .header(DevPersonaFilter.HEADER_NAME, "admin"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.delivered").value(true));
            }

            mvc.perform(get("/api/v1/projects/wh-deliveries-v1/webhooks/" + webhookId + "/deliveries")
                            .header(DevPersonaFilter.HEADER_NAME, "admin"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.length()").value(2))
                    .andExpect(jsonPath("$[0].deliveryId").isNotEmpty())
                    .andExpect(jsonPath("$[0].webhookId").value(webhookId))
                    .andExpect(jsonPath("$[0].projectName").value("wh-deliveries-v1"))
                    .andExpect(jsonPath("$[0].eventType").value("webhook.test"))
                    .andExpect(jsonPath("$[0].status").value("DELIVERED"))
                    .andExpect(jsonPath("$[0].attempts").value(1))
                    .andExpect(jsonPath("$[0].maxAttempts").value(1))
                    .andExpect(jsonPath("$[0].lastStatusCode").value(200));

            mvc.perform(get("/api/v1/projects/wh-deliveries-v1/webhooks/" + webhookId + "/deliveries?limit=1")
                            .header(DevPersonaFilter.HEADER_NAME, "admin"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.length()").value(1))
                    .andExpect(jsonPath("$[0].webhookId").value(webhookId));
        } finally {
            receiver.stop(0);
        }
    }
}
