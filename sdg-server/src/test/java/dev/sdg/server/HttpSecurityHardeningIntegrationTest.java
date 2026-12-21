package dev.sdg.server;

import dev.sdg.server.security.ApiTokenAuthenticationFilter;
import dev.sdg.server.security.DevPersonaFilter;
import dev.sdg.server.security.ProjectRole;
import dev.sdg.server.security.SecurityRepository;
import dev.sdg.server.storage.StorageConfiguration;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.forwardedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class HttpSecurityHardeningIntegrationTest {

    @TempDir
    static Path tempRoot;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("sdg.storage-mode", () -> "database");
        registry.add("sdg.meta-db.url", () -> "jdbc:h2:mem:sdg_wave1_test;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        registry.add("sdg.meta-db.username", () -> "sa");
        registry.add("sdg.meta-db.password", () -> "");
        registry.add("sdg.auth.mode", () -> "dev");
        registry.add("sdg.workspaces-dir", () -> tempRoot.resolve("workspaces").toString());
        registry.add("sdg.output-dir", () -> tempRoot.resolve("output").toString());
        registry.add("sdg.runs-dir", () -> tempRoot.resolve("runs").toString());
        registry.add("sdg.examples-dir", () -> Path.of("../examples").toAbsolutePath().normalize().toString());
    }

    @Autowired MockMvc mvc;
    @Autowired ApplicationContext context;
    @Autowired SdgProperties props;
    @Autowired StorageConfiguration.StorageBackend storageBackend;
    @Autowired SecurityRepository securityRepo;

    private final JsonMapper mapper = JsonMapper.builder().build();

    @Test
    void hasSingleGlobalExceptionHandlerReturningRfc9457AndRequestId() throws Exception {
        Map<String, Object> advices = context.getBeansWithAnnotation(RestControllerAdvice.class);
        assertThat(advices).hasSize(1);
        assertThat(advices.values().iterator().next()).isInstanceOf(GlobalExceptionHandler.class);

        // Generated request ID + RFC 9457 fields on 404
        mvc.perform(get("/api/v1/projects/does-not-exist-w1/config")
                        .header(DevPersonaFilter.HEADER_NAME, "admin"))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(header().string(RequestIdFilter.HEADER_NAME, startsWith("req_")))
                .andExpect(jsonPath("$.type").value("urn:sdg:error:not_found"))
                .andExpect(jsonPath("$.title").value("Not Found"))
                .andExpect(jsonPath("$.status").value(404))
                .andExpect(jsonPath("$.code").value("not_found"))
                .andExpect(jsonPath("$.detail").isNotEmpty())
                .andExpect(jsonPath("$.message").isNotEmpty())
                .andExpect(jsonPath("$.error").value("Not Found"))
                .andExpect(jsonPath("$.requestId", startsWith("req_")))
                .andExpect(jsonPath("$.timestamp").isNotEmpty());

        // Missing project summary also returns 404 ProblemDetail
        mvc.perform(get("/api/v1/projects/does-not-exist-w1")
                        .header(DevPersonaFilter.HEADER_NAME, "admin"))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("not_found"));

        // Unsupported HTTP method returns 405 Method Not Allowed (not 500)
        mvc.perform(put("/api/v1/projects/does-not-exist-w1")
                        .header(DevPersonaFilter.HEADER_NAME, "admin"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("method_not_allowed"));

        // Safe inbound X-Request-Id echoed verbatim
        mvc.perform(get("/api/v1/projects/does-not-exist-w1/config")
                        .header(DevPersonaFilter.HEADER_NAME, "admin")
                        .header(RequestIdFilter.HEADER_NAME, "trace-abc-123"))
                .andExpect(status().isNotFound())
                .andExpect(header().string(RequestIdFilter.HEADER_NAME, "trace-abc-123"))
                .andExpect(jsonPath("$.requestId").value("trace-abc-123"));

        // Unsafe inbound X-Request-Id replaced
        mvc.perform(get("/api/v1/projects/does-not-exist-w1/config")
                        .header(DevPersonaFilter.HEADER_NAME, "admin")
                        .header(RequestIdFilter.HEADER_NAME, "bad value! <script>"))
                .andExpect(status().isNotFound())
                .andExpect(header().string(RequestIdFilter.HEADER_NAME, startsWith("req_")));
    }

    @Test
    void enforcesHstsOnSecureAndForwardedHttpsOnly() throws Exception {
        mvc.perform(get("/api/auth/me"))
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist("Strict-Transport-Security"));

        mvc.perform(get("/api/auth/me").secure(true))
                .andExpect(status().isOk())
                .andExpect(header().string("Strict-Transport-Security", "max-age=31536000; includeSubDomains"));

        mvc.perform(get("/api/auth/me").header("X-Forwarded-Proto", "https"))
                .andExpect(status().isOk())
                .andExpect(header().string("Strict-Transport-Security", "max-age=31536000; includeSubDomains"));
    }

    @Test
    void enforcesConfiguredCorsWithPatchAndExposedHeaders() throws Exception {
        mvc.perform(options("/api/v1/projects")
                        .header(HttpHeaders.ORIGIN, "http://localhost:5173")
                        .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "PATCH"))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, "http://localhost:5173"))
                .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_ALLOW_METHODS, containsString("PATCH")));

        mvc.perform(options("/api/v1/projects")
                        .header(HttpHeaders.ORIGIN, "https://evil.example")
                        .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "GET"))
                .andExpect(header().doesNotExist(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN));
    }

    @Test
    void blocksMysqlLocalInfileByDefaultAndPersistsTriggeredBy() throws Exception {
        mvc.perform(post("/api/v1/projects")
                        .header(DevPersonaFilter.HEADER_NAME, "admin")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"w1-sec\",\"dialect\":\"POSTGRESQL\",\"seed\":7,\"defaultRows\":2}"))
                .andExpect(status().isCreated());

        mvc.perform(post("/api/v1/projects/w1-sec/ddls/text?filename=schema.sql")
                        .header(DevPersonaFilter.HEADER_NAME, "admin")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("CREATE TABLE items (id INT PRIMARY KEY, label VARCHAR(40));"))
                .andExpect(status().isOk());

        // Generate with allowLocalInfile=true rejected synchronously with 403 ProblemDetail
        mvc.perform(post("/api/v1/projects/w1-sec/runs")
                        .header(DevPersonaFilter.HEADER_NAME, "admin")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"formats\":[\"SQL\"],\"allowLocalInfile\":true}"))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("forbidden"))
                .andExpect(jsonPath("$.detail", containsString("LOCAL INFILE")));

        // Copy-mask with allowLocalInfile=true rejected synchronously with 403
        mvc.perform(post("/api/v1/projects/w1-sec/copy-mask")
                        .header(DevPersonaFilter.HEADER_NAME, "admin")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "sourceJdbcUrl": "jdbc:postgresql://src.example:5432/app",
                                  "formats": ["SQL"],
                                  "allowLocalInfile": true
                                }
                                """))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail", containsString("LOCAL INFILE")));

        // Copy-mask with blocked URL-encoded JDBC param & embedded password never echoes password
        mvc.perform(post("/api/v1/projects/w1-sec/copy-mask")
                        .header(DevPersonaFilter.HEADER_NAME, "admin")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "sourceJdbcUrl": "jdbc:mysql://u:TopSecret999@src.example:3306/app?%61llowLoadLocalInfile=true&password=AlsoSecret888",
                                  "formats": ["SQL"]
                                }
                                """))
                .andExpect(status().isForbidden())
                .andExpect(content().string(not(containsString("TopSecret999"))))
                .andExpect(content().string(not(containsString("AlsoSecret888"))));

        // Vending checkout with allowLocalInfile=true rejected without consuming pool item
        mvc.perform(post("/api/v1/projects/w1-sec/scenarios")
                        .header(DevPersonaFilter.HEADER_NAME, "admin")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"slug\":\"s1\",\"displayName\":\"S1\",\"rowsPerTable\":1,\"poolTargetSize\":1,\"autoReplenish\":false}"))
                .andExpect(status().isCreated());

        mvc.perform(post("/api/v1/projects/w1-sec/scenarios/s1/refill")
                        .header(DevPersonaFilter.HEADER_NAME, "admin")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"count\":1}"))
                .andExpect(status().isOk());

        mvc.perform(post("/api/v1/projects/w1-sec/scenarios/s1/checkout")
                        .header(DevPersonaFilter.HEADER_NAME, "admin")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "targetJdbc": {
                                    "jdbcUrl": "jdbc:mysql://tgt.example:3306/app",
                                    "allowLocalInfile": true
                                  }
                                }
                                """))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail", containsString("LOCAL INFILE")));

        // Valid checkout proves pool item was not consumed
        mvc.perform(post("/api/v1/projects/w1-sec/scenarios/s1/checkout")
                        .header(DevPersonaFilter.HEADER_NAME, "admin")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.servedFromPool").value(true));

        // Real generation run stores caller's actorLabel in sdg_runs.triggered_by (not hardcoded "local-user")
        MvcResult startRes = mvc.perform(post("/api/v1/projects/w1-sec/runs")
                        .header(DevPersonaFilter.HEADER_NAME, "admin")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"formats\":[\"SQL\"]}"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.triggeredBy").value("admin@sdg.local"))
                .andReturn();
        String runId = mapper.readTree(startRes.getResponse().getContentAsString()).get("runId").asText();

        String dbTriggeredBy = JdbcClient.create(storageBackend.managedDataSource())
                .sql("SELECT triggered_by FROM sdg_runs WHERE run_id = :id")
                .param("id", runId)
                .query(String.class)
                .single();
        assertThat(dbTriggeredBy).isEqualTo("admin@sdg.local");

        // Wait briefly for async run to settle before @TempDir cleanup
        long deadline = System.currentTimeMillis() + 10_000L;
        while (System.currentTimeMillis() < deadline) {
            String body = mvc.perform(get("/api/v1/runs/" + runId)
                            .header(DevPersonaFilter.HEADER_NAME, "admin"))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            JsonNode node = mapper.readTree(body);
            String st = node.get("status").asText();
            if (!"PENDING".equals(st) && !"RUNNING".equals(st)) {
                assertThat(st).isEqualTo("COMPLETED");
                assertThat(node.get("triggeredBy").asText()).isEqualTo("admin@sdg.local");
                break;
            }
            Thread.sleep(50);
        }
    }

    @Test
    void defaultsDriverUploadOffInAllModesAndRejectsUploadWith403() throws Exception {
        // Opt-in everywhere: default configuration disables driver uploads even in dev mode
        assertThat(props.allowDriverUpload()).isFalse();
        assertThat(props.isDriverUploadAllowed()).isFalse();
        assertThat(props.isInsecureAllowed()).isFalse();
        assertThat(props.isMysqlLocalInfileAllowed()).isFalse();

        MockMultipartFile jar = new MockMultipartFile(
                "file", "custom-driver.jar", "application/java-archive",
                new byte[]{0x50, 0x4B, 0x03, 0x04, 0x00, 0x00}
        );
        mvc.perform(multipart("/api/drivers/upload")
                        .file(jar)
                        .header(DevPersonaFilter.HEADER_NAME, "admin"))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("forbidden"))
                .andExpect(jsonPath("$.detail", containsString("SDG_ALLOW_DRIVER_UPLOAD")));

        SdgProperties oidcDefault = new SdgProperties(
                null, null, null, null, null, null,
                true, null, false, true, List.of(), null, null, "auto",
                null, new SdgProperties.AuthProperties("oidc", null), null);
        assertThat(oidcDefault.isDriverUploadAllowed()).isFalse();

        SdgProperties oidcExplicitOn = new SdgProperties(
                null, null, null, null, null, null,
                true, Boolean.TRUE, false, true, List.of(), null, null, "auto",
                null, new SdgProperties.AuthProperties("oidc", null), null);
        assertThat(oidcExplicitOn.isDriverUploadAllowed()).isTrue();

        SdgProperties devDefault = new SdgProperties(
                null, null, null, null, null, null,
                true, null, false, true, List.of(), null, null, "auto",
                null, new SdgProperties.AuthProperties("dev", null), null);
        assertThat(devDefault.isDriverUploadAllowed()).isFalse();

        SdgProperties noneDefault = new SdgProperties(
                null, null, null, null, null, null,
                true, null, false, true, List.of(), null, null, "auto",
                null, new SdgProperties.AuthProperties("none", null), null);
        assertThat(noneDefault.isDriverUploadAllowed()).isFalse();

        SdgProperties noneExplicitOn = new SdgProperties(
                null, null, null, null, null, null,
                true, Boolean.TRUE, false, true, List.of(), null, null, "auto",
                null, new SdgProperties.AuthProperties("none", null), null);
        assertThat(noneExplicitOn.isDriverUploadAllowed()).isTrue();
    }

    @Test
    void forwardsCleanSpaHistoryRoutesIncludingDottedTableNamesToIndexHtml() throws Exception {
        mvc.perform(get("/projects/banking-db2-zos/tables/CORE.MEMBER")
                        .header(DevPersonaFilter.HEADER_NAME, "admin"))
                .andExpect(status().isOk())
                .andExpect(forwardedUrl("/index.html"));

        mvc.perform(get("/admin")
                        .header(DevPersonaFilter.HEADER_NAME, "admin"))
                .andExpect(status().isOk())
                .andExpect(forwardedUrl("/index.html"));

        mvc.perform(get("/projects/demo/runs")
                        .header(DevPersonaFilter.HEADER_NAME, "admin"))
                .andExpect(status().isOk())
                .andExpect(forwardedUrl("/index.html"));
    }

    @Test
    void enforcesSpaCookieCsrfInDevModeWhileAllowingStatelessAndCookieLessCalls() throws Exception {
        // Cookie-less dev request bypasses CSRF
        mvc.perform(post("/api/v1/projects")
                        .header(DevPersonaFilter.HEADER_NAME, "admin")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"dev-csrf-cookieless\",\"dialect\":\"POSTGRESQL\",\"defaultRows\":2}"))
                .andExpect(status().isCreated());

        // Browser cookie-carrying request without X-XSRF-TOKEN is rejected with 403
        mvc.perform(post("/api/v1/projects")
                        .cookie(new Cookie(DevPersonaFilter.COOKIE_NAME, "admin"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"dev-csrf-blocked\",\"dialect\":\"POSTGRESQL\"}"))
                .andExpect(status().isForbidden());

        // Browser cookie-carrying request WITH matching XSRF-TOKEN cookie + X-XSRF-TOKEN header succeeds
        String xsrf = "dev-xsrf-token-123";
        mvc.perform(post("/api/v1/projects")
                        .cookie(new Cookie(DevPersonaFilter.COOKIE_NAME, "admin"), new Cookie("XSRF-TOKEN", xsrf))
                        .header("X-XSRF-TOKEN", xsrf)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"dev-csrf-valid\",\"dialect\":\"POSTGRESQL\",\"defaultRows\":2}"))
                .andExpect(status().isCreated());

        // Cleanup via stateless X-SDG-API-Key bypasses CSRF even when cookies are present
        var pat = securityRepo.createApiToken(
                "dev-csrf-pat", "admin-owner", null, ProjectRole.PROJECT_ADMIN,
                java.time.Instant.now().plus(1, java.time.temporal.ChronoUnit.DAYS));
        mvc.perform(delete("/api/v1/projects/dev-csrf-valid")
                        .cookie(new Cookie(DevPersonaFilter.COOKIE_NAME, "auditor"), new Cookie("XSRF-TOKEN", xsrf))
                        .header(ApiTokenAuthenticationFilter.API_KEY_HEADER, pat.plaintextSecret()))
                .andExpect(status().isNoContent());

        mvc.perform(delete("/api/v1/projects/dev-csrf-cookieless")
                        .header(DevPersonaFilter.HEADER_NAME, "admin"))
                .andExpect(status().isNoContent());
    }
}
