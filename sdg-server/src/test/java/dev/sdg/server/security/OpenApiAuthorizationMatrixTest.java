package dev.sdg.server.security;

import com.sun.net.httpserver.HttpServer;
import dev.sdg.server.api.PlatformOpenApiBuilder;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.AbstractMockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Live OpenAPI 3.1 authorization matrix verification running against the real Spring Boot
 * {@code SDG_AUTH_MODE=oidc} security filter chain.
 *
 * <p>Guarantees two non-negotiable security invariants:
 * <ol>
 *   <li>Every single operation declared in {@link PlatformOpenApiBuilder#buildSpec()} outside the
 *       explicit public allowlist rejects anonymous callers with {@code 401}/{@code 403} (and
 *       strictly {@code 401 Unauthorized} when double-submit CSRF is satisfied), with zero
 *       unverified operations.</li>
 *   <li>All five RBAC personas ({@code APP_ADMIN}, {@code PROJECT_ADMIN}, {@code EDITOR},
 *       {@code RUNNER}, {@code VIEWER}) obey the exact role authorization matrix across global
 *       admin routes, scoped Admin Portal routes, project write routes, run execution routes,
 *       and project read routes.</li>
 * </ol>
 */
@SpringBootTest
@AutoConfigureMockMvc
class OpenApiAuthorizationMatrixTest {

    private static final String ISSUER_URI = "https://idp.matrix.example/realms/sdg";
    private static final String CLIENT_ID = "sdg-studio";
    private static final String TEST_KID = "sdg-matrix-kid";
    private static final String SEEDED_PROJECT = "enterprise-invariants";
    private static final String TEST_CSRF_TOKEN = "matrix-double-submit-csrf-token";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final Pattern UNRESOLVED_PATH_PARAM = Pattern.compile("\\{[^}]+}");

    /**
     * Explicit allowlist of operations inside {@link PlatformOpenApiBuilder#buildSpec()} that
     * {@link SecurityConfig} intentionally exposes via {@code permitAll()}.
     *
     * <p>Out-of-spec public API docs routes ({@code GET /api/v1/openapi.json},
     * {@code GET /api/v1/docs}) are verified separately alongside this allowlist.
     */
    private static final Set<String> PUBLIC_OPENAPI_OPERATIONS = Set.of(
            "GET /api/auth/me"
    );

    private static final Set<String> HTTP_METHODS = Set.of(
            "get", "post", "put", "patch", "delete", "head", "options"
    );

    @TempDir
    static Path tempRoot;

    private static HttpServer mockIdpServer;
    private static RSAPublicKey rsaPublicKey;
    private static RSAPrivateKey rsaPrivateKey;

    private static synchronized int ensureMockIdpStarted() {
        if (mockIdpServer != null) {
            return mockIdpServer.getAddress().getPort();
        }
        try {
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
            kpg.initialize(2048);
            KeyPair kp = kpg.generateKeyPair();
            rsaPublicKey = (RSAPublicKey) kp.getPublic();
            rsaPrivateKey = (RSAPrivateKey) kp.getPrivate();

            mockIdpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            mockIdpServer.createContext("/realms/sdg/protocol/openid-connect/certs", exchange -> {
                String jwks = "{\"keys\":[{\"kty\":\"RSA\",\"kid\":\"" + TEST_KID + "\",\"use\":\"sig\",\"alg\":\"RS256\","
                        + "\"n\":\"" + base64UrlUInt(rsaPublicKey.getModulus()) + "\","
                        + "\"e\":\"" + base64UrlUInt(rsaPublicKey.getPublicExponent()) + "\"}]}";
                byte[] body = jwks.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
            mockIdpServer.start();
            return mockIdpServer.getAddress().getPort();
        } catch (Exception e) {
            throw new IllegalStateException("Failed to start mock OIDC JWKS server", e);
        }
    }

    @AfterAll
    static void stopMockIdp() {
        if (mockIdpServer != null) {
            mockIdpServer.stop(0);
            mockIdpServer = null;
        }
    }

    @DynamicPropertySource
    static void registerOidcProps(DynamicPropertyRegistry registry) {
        int idpPort = ensureMockIdpStarted();
        registry.add("sdg.storage-mode", () -> "filesystem");
        registry.add("sdg.auth.mode", () -> "oidc");
        registry.add("sdg.auth.oidc.provider-name", () -> "Matrix OIDC IdP");
        registry.add("sdg.auth.oidc.issuer-uri", () -> ISSUER_URI);
        registry.add("sdg.auth.oidc.backchannel-uri", () -> "http://127.0.0.1:" + idpPort + "/realms/sdg");
        registry.add("sdg.auth.oidc.client-id", () -> CLIENT_ID);
        registry.add("sdg.auth.oidc.client-secret", () -> "matrix-oidc-secret");
        registry.add("sdg.rate-limit.requests-per-minute", () -> "5000");
        registry.add("sdg.rate-limit.vend-requests-per-minute", () -> "5000");
        registry.add("sdg.workspaces-dir", () -> tempRoot.resolve("workspaces").toString());
        registry.add("sdg.output-dir", () -> tempRoot.resolve("output").toString());
        registry.add("sdg.runs-dir", () -> tempRoot.resolve("runs").toString());
        registry.add("sdg.drivers-dir", () -> tempRoot.resolve("drivers").toString());
        registry.add("sdg.examples-dir", () -> Path.of("../examples").toAbsolutePath().normalize().toString());
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    SecurityRepository securityRepo;

    private enum Persona {
        APP_ADMIN("sub-matrix-admin", "matrix.admin@corp.example", "Matrix Admin", List.of("/sdg-admins")),
        PROJECT_ADMIN("sub-matrix-lead", "matrix.lead@corp.example", "Matrix Project Lead", List.of("sdg-project-leads")),
        EDITOR("sub-matrix-editor", "matrix.editor@corp.example", "Matrix Editor", List.of("sdg-editors")),
        RUNNER("sub-matrix-runner", "matrix.runner@corp.example", "Matrix Runner", List.of("sdg-qa-runners")),
        VIEWER("sub-matrix-viewer", "matrix.viewer@corp.example", "Matrix Viewer", List.of("sdg-auditors"));

        final String subject;
        final String email;
        final String displayName;
        final List<String> groups;

        Persona(String subject, String email, String displayName, List<String> groups) {
            this.subject = subject;
            this.email = email;
            this.displayName = displayName;
            this.groups = groups;
        }
    }

    private enum AccessExpectation {
        ALLOW_200,
        ALLOW_NOT_403,
        DENY_403
    }

    private record RoleMatrixRow(
            String label,
            Map<Persona, AccessExpectation> expectedByPersona,
            RequestFactory requestFactory
    ) {}

    @FunctionalInterface
    private interface RequestFactory {
        MockHttpServletRequestBuilder build() throws Exception;
    }

    @Test
    @SuppressWarnings("unchecked")
    void walksEveryOpenApiOperationAndProvesAnonymousAccessIsDeniedInOidcMode() throws Exception {
        // 1. Public OpenAPI spec & docs endpoints remain reachable without auth
        String liveOpenApiJson = mvc.perform(get("/api/v1/openapi.json"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.openapi").value("3.1.0"))
                .andReturn().getResponse().getContentAsString();
        JsonNode livePathsNode = MAPPER.readTree(liveOpenApiJson).get("paths");

        mvc.perform(get("/api/v1/docs"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_HTML));

        // 2. Read the canonical OpenAPI spec directly from PlatformOpenApiBuilder and cross-check path count
        Map<String, Object> spec = PlatformOpenApiBuilder.buildSpec();
        Map<String, Object> paths = (Map<String, Object>) spec.get("paths");
        assertThat(paths)
                .as("OpenAPI spec must declare at least 70 paths")
                .isNotNull()
                .hasSizeGreaterThanOrEqualTo(70);
        assertThat(livePathsNode.size())
                .as("Live /api/v1/openapi.json paths must match PlatformOpenApiBuilder.buildSpec()")
                .isEqualTo(paths.size());

        // 3. Walk EVERY SINGLE path + HTTP method in the spec — zero unverified operations allowed
        int totalOperations = 0;
        int verifiedOperations = 0;
        int publicVerified = 0;
        int protectedVerified = 0;
        Set<String> seenPublicOperations = new LinkedHashSet<>();

        for (Map.Entry<String, Object> pathEntry : paths.entrySet()) {
            String pathTemplate = pathEntry.getKey();
            Map<String, Object> pathItem = (Map<String, Object>) pathEntry.getValue();
            assertThat(pathItem)
                    .as("Path '%s' must declare at least one HTTP method", pathTemplate)
                    .isNotEmpty();

            for (Map.Entry<String, Object> methodEntry : pathItem.entrySet()) {
                String methodLower = methodEntry.getKey().toLowerCase(Locale.ROOT);
                assertThat(HTTP_METHODS)
                        .as("Unexpected non-HTTP operation key '%s' under path '%s'", methodLower, pathTemplate)
                        .contains(methodLower);

                totalOperations++;
                String httpMethod = methodLower.toUpperCase(Locale.ROOT);
                String opKey = httpMethod + " " + pathTemplate;
                String resolvedPath = resolvePathTemplate(pathTemplate);
                assertThat(resolvedPath)
                        .as("Path parameters must be completely substituted for %s", opKey)
                        .doesNotContain("{")
                        .doesNotContain("}");

                Map<String, Object> operation = (Map<String, Object>) methodEntry.getValue();
                boolean isMutating = !("GET".equals(httpMethod) || "HEAD".equals(httpMethod) || "OPTIONS".equals(httpMethod));

                if (PUBLIC_OPENAPI_OPERATIONS.contains(opKey)) {
                    mvc.perform(buildOperationRequest(httpMethod, resolvedPath, operation))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.authenticated").value(false))
                            .andExpect(jsonPath("$.authMode").value("oidc"));
                    seenPublicOperations.add(opKey);
                    publicVerified++;
                    verifiedOperations++;
                    continue;
                }

                // (a) Unauthenticated request WITHOUT CSRF: must be 401 (GET) or 403/401 (mutating), NEVER 2xx/404/405/500
                int rawAnonStatus = mvc.perform(buildOperationRequest(httpMethod, resolvedPath, operation))
                        .andReturn().getResponse().getStatus();
                if (!isMutating) {
                    assertThat(rawAnonStatus)
                            .as("Anonymous %s (%s) must return 401 Unauthorized", opKey, resolvedPath)
                            .isEqualTo(401);
                } else {
                    assertThat(rawAnonStatus)
                            .as("Anonymous %s (%s) without CSRF must be rejected with 401 or 403", opKey, resolvedPath)
                            .isIn(401, 403);
                }

                // (b) Unauthenticated request WITH valid double-submit CSRF token:
                // Proves Spring Security authentication (not merely CSRF) blocks EVERY non-public operation with 401!
                MvcResult csrfPassedAnon = mvc.perform(buildOperationRequest(httpMethod, resolvedPath, operation)
                                .cookie(new Cookie("XSRF-TOKEN", TEST_CSRF_TOKEN))
                                .header("X-XSRF-TOKEN", TEST_CSRF_TOKEN))
                        .andReturn();
                assertThat(csrfPassedAnon.getResponse().getStatus())
                        .as("Anonymous %s (%s) with valid CSRF must be rejected by auth with strictly 401",
                                opKey, resolvedPath)
                        .isEqualTo(401);
                assertThat(csrfPassedAnon.getResponse().getContentAsString())
                        .as("401 payload for %s should come from OIDC AuthenticationEntryPoint", opKey)
                        .contains("\"status\":401");

                protectedVerified++;
                verifiedOperations++;
            }
        }

        // 4. Verify dev-persona header spoofing is completely ignored in OIDC mode
        mvc.perform(get("/api/v1/projects/" + SEEDED_PROJECT)
                        .header(DevPersonaFilter.HEADER_NAME, "admin@sdg.local"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/admin/teams")
                        .header(DevPersonaFilter.HEADER_NAME, "admin@sdg.local"))
                .andExpect(status().isUnauthorized());

        // 5. Coverage assertions: >= 70 paths, >= 80 operations, zero unverified operations, zero stale allowlist entries
        assertThat(totalOperations)
                .as("OpenAPI spec must cover at least 80 operations")
                .isGreaterThanOrEqualTo(80);
        assertThat(verifiedOperations)
                .as("Zero OpenAPI operations may remain unverified")
                .isEqualTo(totalOperations);
        assertThat(seenPublicOperations)
                .as("Every allowlisted public OpenAPI operation must exist in the live spec")
                .containsExactlyInAnyOrderElementsOf(PUBLIC_OPENAPI_OPERATIONS);
        assertThat(protectedVerified)
                .isEqualTo(totalOperations - publicVerified);
    }

    @Test
    void enforcesTableDrivenFivePersonaRoleMatrixAcrossAdminWriteRunAndReadRoutes() throws Exception {
        Map<Persona, String> bearerTokens = new EnumMap<>(Persona.class);
        for (Persona persona : Persona.values()) {
            bearerTokens.put(persona, signPersonaJwt(persona));
        }

        // Fetch a valid ProjectConfig document for enterprise-invariants to test PUT /config cleanly
        String rawConfigJson = mvc.perform(get("/api/v1/projects/" + SEEDED_PROJECT + "/config")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + bearerTokens.get(Persona.APP_ADMIN)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        ObjectNode editableConfig = (ObjectNode) MAPPER.readTree(rawConfigJson);
        editableConfig.remove("multiDataSource");
        String validConfigJson = MAPPER.writeValueAsString(editableConfig);

        List<String> createdRunIds = new ArrayList<>();
        List<String> createdWebhookIds = new ArrayList<>();

        try {
            // 1. Table-driven 5-persona RBAC matrix across global admin, scoped admin, write, execution, and read routes
            List<RoleMatrixRow> matrix = List.of(
                    // Strictly APP_ADMIN global routes
                    new RoleMatrixRow(
                            "GET /api/admin/teams (APP_ADMIN only)",
                            matrix(AccessExpectation.ALLOW_200, AccessExpectation.DENY_403, AccessExpectation.DENY_403,
                                    AccessExpectation.DENY_403, AccessExpectation.DENY_403),
                            () -> get("/api/admin/teams")
                    ),
                    new RoleMatrixRow(
                            "GET /api/admin/users (APP_ADMIN only)",
                            matrix(AccessExpectation.ALLOW_200, AccessExpectation.DENY_403, AccessExpectation.DENY_403,
                                    AccessExpectation.DENY_403, AccessExpectation.DENY_403),
                            () -> get("/api/admin/users")
                    ),
                    new RoleMatrixRow(
                            "GET /api/admin/meta-ddl (APP_ADMIN only)",
                            matrix(AccessExpectation.ALLOW_200, AccessExpectation.DENY_403, AccessExpectation.DENY_403,
                                    AccessExpectation.DENY_403, AccessExpectation.DENY_403),
                            () -> get("/api/admin/meta-ddl").param("dialect", "postgresql")
                    ),
                    new RoleMatrixRow(
                            "GET /actuator/prometheus (ROLE_APP_ADMIN only)",
                            matrix(AccessExpectation.ALLOW_200, AccessExpectation.DENY_403, AccessExpectation.DENY_403,
                                    AccessExpectation.DENY_403, AccessExpectation.DENY_403),
                            () -> get("/actuator/prometheus")
                    ),
                    new RoleMatrixRow(
                            "GET /api/admin/kms/status (APP_ADMIN only)",
                            matrix(AccessExpectation.ALLOW_200, AccessExpectation.DENY_403, AccessExpectation.DENY_403,
                                    AccessExpectation.DENY_403, AccessExpectation.DENY_403),
                            () -> get("/api/admin/kms/status")
                    ),
                    new RoleMatrixRow(
                            "POST /api/admin/audit/verify (APP_ADMIN only)",
                            matrix(AccessExpectation.ALLOW_200, AccessExpectation.DENY_403, AccessExpectation.DENY_403,
                                    AccessExpectation.DENY_403, AccessExpectation.DENY_403),
                            () -> post("/api/admin/audit/verify")
                    ),
                    new RoleMatrixRow(
                            "GET /api/admin/audit/export (APP_ADMIN only)",
                            matrix(AccessExpectation.ALLOW_200, AccessExpectation.DENY_403, AccessExpectation.DENY_403,
                                    AccessExpectation.DENY_403, AccessExpectation.DENY_403),
                            () -> get("/api/admin/audit/export").param("format", "ocsf")
                    ),
                    new RoleMatrixRow(
                            "GET /api/admin/retention/status (APP_ADMIN only)",
                            matrix(AccessExpectation.ALLOW_200, AccessExpectation.DENY_403, AccessExpectation.DENY_403,
                                    AccessExpectation.DENY_403, AccessExpectation.DENY_403),
                            () -> get("/api/admin/retention/status")
                    ),
                    new RoleMatrixRow(
                            "POST /api/admin/retention/gc?dryRun=true (APP_ADMIN only)",
                            matrix(AccessExpectation.ALLOW_200, AccessExpectation.DENY_403, AccessExpectation.DENY_403,
                                    AccessExpectation.DENY_403, AccessExpectation.DENY_403),
                            () -> post("/api/admin/retention/gc").param("dryRun", "true")
                    ),
                    new RoleMatrixRow(
                            "GET /api/admin/ops/quotas (APP_ADMIN only)",
                            matrix(AccessExpectation.ALLOW_200, AccessExpectation.DENY_403, AccessExpectation.DENY_403,
                                    AccessExpectation.DENY_403, AccessExpectation.DENY_403),
                            () -> get("/api/admin/ops/quotas")
                    ),
                    new RoleMatrixRow(
                            "GET /api/admin/support-bundle (APP_ADMIN only)",
                            matrix(AccessExpectation.ALLOW_200, AccessExpectation.DENY_403, AccessExpectation.DENY_403,
                                    AccessExpectation.DENY_403, AccessExpectation.DENY_403),
                            () -> get("/api/admin/support-bundle")
                    ),
                    new RoleMatrixRow(
                            "GET /api/v1/approvals/pending?project=enterprise-invariants (APP_ADMIN + PROJECT_ADMIN)",
                            matrix(AccessExpectation.ALLOW_200, AccessExpectation.ALLOW_200, AccessExpectation.DENY_403,
                                    AccessExpectation.DENY_403, AccessExpectation.DENY_403),
                            () -> get("/api/v1/approvals/pending").param("project", SEEDED_PROJECT)
                    ),
                    new RoleMatrixRow(
                            "GET /api/v1/projects/{project}/quotas (all 5 roles with RUN_READ)",
                            matrix(AccessExpectation.ALLOW_200, AccessExpectation.ALLOW_200, AccessExpectation.ALLOW_200,
                                    AccessExpectation.ALLOW_200, AccessExpectation.ALLOW_200),
                            () -> get("/api/v1/projects/" + SEEDED_PROJECT + "/quotas")
                    ),

                    // Scoped Admin Portal routes (APP_ADMIN global + PROJECT_ADMIN scoped; EDITOR/RUNNER/VIEWER denied)
                    new RoleMatrixRow(
                            "GET /api/admin/overview (APP_ADMIN global, PROJECT_ADMIN scoped)",
                            matrix(AccessExpectation.ALLOW_200, AccessExpectation.ALLOW_200, AccessExpectation.DENY_403,
                                    AccessExpectation.DENY_403, AccessExpectation.DENY_403),
                            () -> get("/api/admin/overview")
                    ),
                    new RoleMatrixRow(
                            "GET /api/admin/audit (APP_ADMIN global, PROJECT_ADMIN scoped)",
                            matrix(AccessExpectation.ALLOW_200, AccessExpectation.ALLOW_200, AccessExpectation.DENY_403,
                                    AccessExpectation.DENY_403, AccessExpectation.DENY_403),
                            () -> get("/api/admin/audit")
                    ),

                    // Project admin audit route
                    new RoleMatrixRow(
                            "GET /api/v1/projects/{project}/audit (APP_ADMIN + PROJECT_ADMIN)",
                            matrix(AccessExpectation.ALLOW_200, AccessExpectation.ALLOW_200, AccessExpectation.DENY_403,
                                    AccessExpectation.DENY_403, AccessExpectation.DENY_403),
                            () -> get("/api/v1/projects/" + SEEDED_PROJECT + "/audit")
                    ),

                    // Project config/schema write routes (APP_ADMIN, PROJECT_ADMIN, EDITOR allowed; RUNNER, VIEWER denied)
                    new RoleMatrixRow(
                            "PUT /api/v1/projects/{project}/config (EDITOR+)",
                            matrix(AccessExpectation.ALLOW_200, AccessExpectation.ALLOW_200, AccessExpectation.ALLOW_200,
                                    AccessExpectation.DENY_403, AccessExpectation.DENY_403),
                            () -> put("/api/v1/projects/" + SEEDED_PROJECT + "/config")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(validConfigJson)
                    ),
                    new RoleMatrixRow(
                            "POST /api/v1/projects/{project}/webhooks (EDITOR+)",
                            matrix(AccessExpectation.ALLOW_NOT_403, AccessExpectation.ALLOW_NOT_403, AccessExpectation.ALLOW_NOT_403,
                                    AccessExpectation.DENY_403, AccessExpectation.DENY_403),
                            () -> post("/api/v1/projects/" + SEEDED_PROJECT + "/webhooks")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"targetUrl\":\"https://198.51.100.10/sdg-hook\",\"events\":[\"run.completed\"],\"enabled\":false}")
                    ),
                    new RoleMatrixRow(
                            "POST /api/v1/projects/{project}/packs/apply (EDITOR+)",
                            matrix(AccessExpectation.ALLOW_200, AccessExpectation.ALLOW_200, AccessExpectation.ALLOW_200,
                                    AccessExpectation.DENY_403, AccessExpectation.DENY_403),
                            () -> post("/api/v1/projects/" + SEEDED_PROJECT + "/packs/apply")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"packId\":\"BANKING_LEDGER\",\"save\":false}")
                    ),

                    // Project execution routes (RUNNER+ allowed; VIEWER denied)
                    new RoleMatrixRow(
                            "POST /api/v1/projects/{project}/runs (RUNNER+)",
                            matrix(AccessExpectation.ALLOW_NOT_403, AccessExpectation.ALLOW_NOT_403, AccessExpectation.ALLOW_NOT_403,
                                    AccessExpectation.ALLOW_NOT_403, AccessExpectation.DENY_403),
                            () -> post("/api/v1/projects/" + SEEDED_PROJECT + "/runs")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"formats\":[\"SQL\"],\"subsetTables\":[\"public.service_plans\"],\"includeChildTables\":false}")
                    ),
                    new RoleMatrixRow(
                            "POST /api/v1/projects/{project}/runs with chaosConfig (RUNNER+)",
                            matrix(AccessExpectation.ALLOW_NOT_403, AccessExpectation.ALLOW_NOT_403, AccessExpectation.ALLOW_NOT_403,
                                    AccessExpectation.ALLOW_NOT_403, AccessExpectation.DENY_403),
                            () -> post("/api/v1/projects/" + SEEDED_PROJECT + "/runs")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"formats\":[\"SQL\"],\"subsetTables\":[\"public.service_plans\"],\"includeChildTables\":false,"
                                            + "\"chaosConfig\":{\"enabled\":true,\"rate\":0.2,\"modes\":[\"BAD_DATE_FORMAT\"]}}")
                    ),

                    // Project & catalog read routes (all 5 personas including VIEWER allowed)
                    new RoleMatrixRow(
                            "GET /api/v1/packs (all 5 roles)",
                            matrix(AccessExpectation.ALLOW_200, AccessExpectation.ALLOW_200, AccessExpectation.ALLOW_200,
                                    AccessExpectation.ALLOW_200, AccessExpectation.ALLOW_200),
                            () -> get("/api/v1/packs")
                    ),
                    new RoleMatrixRow(
                            "GET /api/v1/projects/{project} (all 5 roles)",
                            matrix(AccessExpectation.ALLOW_200, AccessExpectation.ALLOW_200, AccessExpectation.ALLOW_200,
                                    AccessExpectation.ALLOW_200, AccessExpectation.ALLOW_200),
                            () -> get("/api/v1/projects/" + SEEDED_PROJECT)
                    ),
                    new RoleMatrixRow(
                            "GET /api/v1/projects/{project}/config (all 5 roles)",
                            matrix(AccessExpectation.ALLOW_200, AccessExpectation.ALLOW_200, AccessExpectation.ALLOW_200,
                                    AccessExpectation.ALLOW_200, AccessExpectation.ALLOW_200),
                            () -> get("/api/v1/projects/" + SEEDED_PROJECT + "/config")
                    ),
                    new RoleMatrixRow(
                            "GET /api/v1/projects/{project}/schema (all 5 roles)",
                            matrix(AccessExpectation.ALLOW_200, AccessExpectation.ALLOW_200, AccessExpectation.ALLOW_200,
                                    AccessExpectation.ALLOW_200, AccessExpectation.ALLOW_200),
                            () -> get("/api/v1/projects/" + SEEDED_PROJECT + "/schema")
                    ),
                    new RoleMatrixRow(
                            "POST /api/v1/projects/{project}/preview/live (all 5 roles)",
                            matrix(AccessExpectation.ALLOW_200, AccessExpectation.ALLOW_200, AccessExpectation.ALLOW_200,
                                    AccessExpectation.ALLOW_200, AccessExpectation.ALLOW_200),
                            () -> post("/api/v1/projects/" + SEEDED_PROJECT + "/preview/live")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"focusTable\":\"public.service_plans\",\"rows\":3,\"seed\":42}")
                    ),
                    new RoleMatrixRow(
                            "POST /api/v1/projects/{project}/views/analyze (all 5 roles)",
                            matrix(AccessExpectation.ALLOW_200, AccessExpectation.ALLOW_200, AccessExpectation.ALLOW_200,
                                    AccessExpectation.ALLOW_200, AccessExpectation.ALLOW_200),
                            () -> post("/api/v1/projects/" + SEEDED_PROJECT + "/views/analyze")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"viewSql\":\"SELECT plan_id, plan_code FROM service_plans\",\"previewRows\":5}")
                    ),
                    new RoleMatrixRow(
                            "POST /api/v1/projects/{project}/preview/micro (all 5 roles)",
                            matrix(AccessExpectation.ALLOW_200, AccessExpectation.ALLOW_200, AccessExpectation.ALLOW_200,
                                    AccessExpectation.ALLOW_200, AccessExpectation.ALLOW_200),
                            () -> post("/api/v1/projects/" + SEEDED_PROJECT + "/preview/micro")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"focusTable\":\"public.service_plans\",\"rows\":3,\"seed\":42}")
                    ),
                    new RoleMatrixRow(
                            "POST /api/v1/projects/{project}/runs/plan-shards (all 5 roles)",
                            matrix(AccessExpectation.ALLOW_200, AccessExpectation.ALLOW_200, AccessExpectation.ALLOW_200,
                                    AccessExpectation.ALLOW_200, AccessExpectation.ALLOW_200),
                            () -> post("/api/v1/projects/" + SEEDED_PROJECT + "/runs/plan-shards")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"mode\":\"COMPONENT\",\"shardCount\":2}")
                    ),
                    new RoleMatrixRow(
                            "POST /api/v1/projects/{project}/rules/compile (all 5 roles)",
                            matrix(AccessExpectation.ALLOW_200, AccessExpectation.ALLOW_200, AccessExpectation.ALLOW_200,
                                    AccessExpectation.ALLOW_200, AccessExpectation.ALLOW_200),
                            () -> post("/api/v1/projects/" + SEEDED_PROJECT + "/rules/compile")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"prompt\":\"rate must be between 0.05 and 0.15\"}")
                    ),
                    new RoleMatrixRow(
                            "POST /api/v1/projects/{project}/warehouse-ddl (all 5 roles)",
                            matrix(AccessExpectation.ALLOW_200, AccessExpectation.ALLOW_200, AccessExpectation.ALLOW_200,
                                    AccessExpectation.ALLOW_200, AccessExpectation.ALLOW_200),
                            () -> post("/api/v1/projects/" + SEEDED_PROJECT + "/warehouse-ddl")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"target\":\"SNOWFLAKE\",\"stage\":\"SDG_STAGE\",\"uriPrefix\":\"exports/v1\"}")
                    )
            );

            for (RoleMatrixRow row : matrix) {
                for (Persona persona : Persona.values()) {
                    AccessExpectation expected = row.expectedByPersona().get(persona);
                    MvcResult result = mvc.perform(row.requestFactory().build()
                                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + bearerTokens.get(persona)))
                            .andReturn();
                    int actualStatus = result.getResponse().getStatus();
                    String body = result.getResponse().getContentAsString();

                    switch (expected) {
                        case ALLOW_200 -> assertThat(actualStatus)
                                .as("[%s] persona=%s expected 200 OK but got %d (body=%s)",
                                        row.label(), persona, actualStatus, body)
                                .isEqualTo(200);
                        case ALLOW_NOT_403 -> {
                            assertThat(actualStatus)
                                    .as("[%s] persona=%s expected 2xx (not 401/403) but got %d (body=%s)",
                                            row.label(), persona, actualStatus, body)
                                    .isBetween(200, 299);
                            trackCreatedArtifacts(row.label(), body, createdRunIds, createdWebhookIds,
                                    "Bearer " + bearerTokens.get(Persona.APP_ADMIN));
                        }
                        case DENY_403 -> assertThat(actualStatus)
                                .as("[%s] persona=%s expected 403 Forbidden but got %d (body=%s)",
                                        row.label(), persona, actualStatus, body)
                                .isEqualTo(403);
                    }
                }
            }

            // 2. Verify POST /api/drivers/upload enforces APP_ADMIN RBAC BEFORE driver-upload policy toggle
            MockMultipartFile jar = new MockMultipartFile(
                    "file", "matrix-driver.jar", "application/java-archive",
                    new byte[]{0x50, 0x4B, 0x03, 0x04, 0x00, 0x00}
            );
            mvc.perform(multipart("/api/drivers/upload")
                            .file(jar)
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + bearerTokens.get(Persona.APP_ADMIN)))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.detail", containsString("SDG_ALLOW_DRIVER_UPLOAD")))
                    .andExpect(jsonPath("$.detail", not(containsString("APP_ADMIN"))));

            for (Persona nonAppAdmin : List.of(Persona.PROJECT_ADMIN, Persona.EDITOR, Persona.RUNNER, Persona.VIEWER)) {
                mvc.perform(multipart("/api/drivers/upload")
                                .file(jar)
                                .header(HttpHeaders.AUTHORIZATION, "Bearer " + bearerTokens.get(nonAppAdmin)))
                        .andExpect(status().isForbidden())
                        .andExpect(jsonPath("$.detail", containsString("APP_ADMIN")));
            }

            // 3. Verify PROJECT_ADMIN Admin Portal scoping: cannot see unassigned projects
            mvc.perform(get("/api/admin/overview")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + bearerTokens.get(Persona.PROJECT_ADMIN)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.isAppAdmin").value(false))
                    .andExpect(jsonPath("$.projects[*].name", hasItem(SEEDED_PROJECT)))
                    .andExpect(jsonPath("$.projects[*].name", not(hasItem("banking-db2-zos"))))
                    .andExpect(jsonPath("$.projects[*].name", not(hasItem("orders-sqlserver"))));

            // 4. Verify scoped API tokens (sdg_pat_*) never gain Admin Portal access even with PROJECT_ADMIN role
            SecurityRepository.CreatedApiToken patProjectAdmin = securityRepo.createApiToken(
                    "matrix-pat-admin", "u-pat", SEEDED_PROJECT, ProjectRole.PROJECT_ADMIN,
                    Instant.now().plus(1, ChronoUnit.DAYS)
            );
            for (String adminRoute : List.of("/api/admin/overview", "/api/admin/teams", "/api/admin/audit")) {
                mvc.perform(get(adminRoute)
                                .header(ApiTokenAuthenticationFilter.API_KEY_HEADER, patProjectAdmin.plaintextSecret()))
                        .andExpect(status().isForbidden());
            }
            mvc.perform(get("/api/v1/projects/" + SEEDED_PROJECT + "/config")
                            .header(ApiTokenAuthenticationFilter.API_KEY_HEADER, patProjectAdmin.plaintextSecret()))
                    .andExpect(status().isOk());

            // 5. Cross-project tenant isolation: VIEWER assigned to enterprise-invariants cannot read ecommerce-postgres
            mvc.perform(get("/api/v1/projects/ecommerce-postgres/config")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + bearerTokens.get(Persona.VIEWER)))
                    .andExpect(status().isForbidden());
            mvc.perform(post("/api/v1/projects/ecommerce-postgres/warehouse-ddl")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + bearerTokens.get(Persona.VIEWER))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"target\":\"SNOWFLAKE\"}"))
                    .andExpect(status().isForbidden());

            // 6. Target-schema provisioning RBAC matrix in OIDC mode:
            //    VIEWER denied on /plan & /apply; RUNNER denied on CLEAN_RECREATE; EDITOR passes RBAC (hits 400 confirmation)
            String planPayload = "{\"jdbcUrl\":\"jdbc:postgresql://127.0.0.1:5432/qa_db\",\"mode\":\"CREATE_MISSING\"}";
            mvc.perform(post("/api/v1/projects/" + SEEDED_PROJECT + "/target-schema/plan")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + bearerTokens.get(Persona.VIEWER))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(planPayload))
                    .andExpect(status().isForbidden());
            mvc.perform(post("/api/v1/projects/" + SEEDED_PROJECT + "/target-schema/apply")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + bearerTokens.get(Persona.VIEWER))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(planPayload))
                    .andExpect(status().isForbidden());
            String cleanPayload = "{\"jdbcUrl\":\"jdbc:postgresql://127.0.0.1:5432/qa_db\",\"mode\":\"CLEAN_RECREATE\"}";
            mvc.perform(post("/api/v1/projects/" + SEEDED_PROJECT + "/target-schema/apply")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + bearerTokens.get(Persona.RUNNER))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(cleanPayload))
                    .andExpect(status().isForbidden());
            mvc.perform(post("/api/v1/projects/" + SEEDED_PROJECT + "/target-schema/apply")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + bearerTokens.get(Persona.EDITOR))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(cleanPayload))
                    .andExpect(status().isBadRequest());

            // 7. Verify GET /api/v1/runs/{runId}/parquet-preview allows all 5 roles with RUN_READ
            MvcResult parquetStart = mvc.perform(post("/api/v1/projects/" + SEEDED_PROJECT + "/runs")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + bearerTokens.get(Persona.APP_ADMIN))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"formats\":[\"PARQUET\"],\"subsetTables\":[\"public.service_plans\"],\"includeChildTables\":false}"))
                    .andExpect(status().isAccepted())
                    .andReturn();
            String pqRunId = MAPPER.readTree(parquetStart.getResponse().getContentAsString()).get("runId").asString();
            createdRunIds.add(pqRunId);
            awaitRunTerminal(pqRunId, "Bearer " + bearerTokens.get(Persona.APP_ADMIN));
            String pqRunJson = mvc.perform(get("/api/v1/runs/" + pqRunId)
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + bearerTokens.get(Persona.APP_ADMIN)))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            String pqFile = null;
            for (JsonNode fn : MAPPER.readTree(pqRunJson).path("exportedFiles")) {
                if (fn.asString().endsWith(".parquet")) { pqFile = fn.asString(); break; }
            }
            assertThat(pqFile).isNotBlank();
            for (Persona persona : Persona.values()) {
                mvc.perform(get("/api/v1/runs/" + pqRunId + "/parquet-preview")
                                .param("file", pqFile)
                                .param("limit", "5")
                                .header(HttpHeaders.AUTHORIZATION, "Bearer " + bearerTokens.get(persona)))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.runId").value(pqRunId))
                        .andExpect(jsonPath("$.schema").isArray());
            }

            // 8. Verify HEAD and Range GET on /api/v1/runs/{runId}/files/** enforce auth (401) and cross-project tenant isolation (403)
            String fileUrl = "/api/v1/runs/" + pqRunId + "/files/" + pqFile;
            mvc.perform(head(fileUrl)).andExpect(status().isUnauthorized());
            mvc.perform(get(fileUrl).header(HttpHeaders.RANGE, "bytes=0-15")).andExpect(status().isUnauthorized());

            for (Persona persona : Persona.values()) {
                mvc.perform(head(fileUrl)
                                .header(HttpHeaders.AUTHORIZATION, "Bearer " + bearerTokens.get(persona)))
                        .andExpect(status().isOk())
                        .andExpect(header().string(HttpHeaders.ACCEPT_RANGES, "bytes"))
                        .andExpect(header().exists(HttpHeaders.ETAG));
                mvc.perform(get(fileUrl)
                                .header(HttpHeaders.AUTHORIZATION, "Bearer " + bearerTokens.get(persona))
                                .header(HttpHeaders.RANGE, "bytes=0-7"))
                        .andExpect(status().isPartialContent())
                        .andExpect(header().string(HttpHeaders.CONTENT_RANGE, containsString("bytes 0-7/")));
            }

            MvcResult otherStart = mvc.perform(post("/api/v1/projects/ecommerce-postgres/runs")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + bearerTokens.get(Persona.APP_ADMIN))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"formats\":[\"SQL\"]}"))
                    .andExpect(status().isAccepted())
                    .andReturn();
            String otherRunId = MAPPER.readTree(otherStart.getResponse().getContentAsString()).get("runId").asString();
            createdRunIds.add(otherRunId);
            awaitRunTerminal(otherRunId, "Bearer " + bearerTokens.get(Persona.APP_ADMIN));
            String otherRunJson = mvc.perform(get("/api/v1/runs/" + otherRunId)
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + bearerTokens.get(Persona.APP_ADMIN)))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            String otherFile = MAPPER.readTree(otherRunJson).path("exportedFiles").get(0).asString();
            String otherFileUrl = "/api/v1/runs/" + otherRunId + "/files/" + otherFile;

            mvc.perform(head(otherFileUrl)
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + bearerTokens.get(Persona.VIEWER)))
                    .andExpect(status().isForbidden());
            mvc.perform(get(otherFileUrl)
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + bearerTokens.get(Persona.VIEWER))
                            .header(HttpHeaders.RANGE, "bytes=0-7"))
                    .andExpect(status().isForbidden());
        } finally {
            // Clean up created webhooks and wait for async generation runs to settle before @TempDir cleanup
            String adminBearer = "Bearer " + bearerTokens.get(Persona.APP_ADMIN);
            for (String hookId : createdWebhookIds) {
                mvc.perform(delete("/api/v1/projects/" + SEEDED_PROJECT + "/webhooks/" + hookId)
                        .header(HttpHeaders.AUTHORIZATION, adminBearer));
            }
            for (String runId : createdRunIds) {
                awaitRunTerminal(runId, adminBearer);
            }
        }
    }

    private void trackCreatedArtifacts(
            String label, String responseBody, List<String> runIds, List<String> webhookIds, String adminBearer
    ) {
        if (responseBody == null || responseBody.isBlank()) return;
        try {
            JsonNode node = MAPPER.readTree(responseBody);
            if (label.contains("/runs") && node.has("runId")) {
                String runId = node.get("runId").asString();
                runIds.add(runId);
                awaitRunTerminal(runId, adminBearer);
            } else if (label.contains("/webhooks") && node.has("webhookId")) {
                webhookIds.add(node.get("webhookId").asString());
            }
        } catch (Exception ignored) {
            // Best-effort cleanup tracking
        }
    }

    private void awaitRunTerminal(String runId, String adminBearer) throws Exception {
        long deadline = System.currentTimeMillis() + 15_000L;
        while (System.currentTimeMillis() < deadline) {
            MvcResult res = mvc.perform(get("/api/v1/runs/" + runId)
                            .header(HttpHeaders.AUTHORIZATION, adminBearer))
                    .andReturn();
            if (res.getResponse().getStatus() != 200) return;
            String st = MAPPER.readTree(res.getResponse().getContentAsString()).get("status").asString();
            if (!"PENDING".equals(st) && !"RUNNING".equals(st) && !"CANCELLING".equals(st)) {
                return;
            }
            Thread.sleep(40L);
        }
    }

    private static Map<Persona, AccessExpectation> matrix(
            AccessExpectation appAdmin,
            AccessExpectation projectAdmin,
            AccessExpectation editor,
            AccessExpectation runner,
            AccessExpectation viewer
    ) {
        Map<Persona, AccessExpectation> map = new EnumMap<>(Persona.class);
        map.put(Persona.APP_ADMIN, appAdmin);
        map.put(Persona.PROJECT_ADMIN, projectAdmin);
        map.put(Persona.EDITOR, editor);
        map.put(Persona.RUNNER, runner);
        map.put(Persona.VIEWER, viewer);
        return map;
    }

    @SuppressWarnings("unchecked")
    private static AbstractMockHttpServletRequestBuilder<?> buildOperationRequest(
            String httpMethod, String resolvedPath, Map<String, Object> operation
    ) {
        Map<String, Object> requestBody = (Map<String, Object>) operation.get("requestBody");
        Map<String, Object> content = requestBody != null ? (Map<String, Object>) requestBody.get("content") : null;

        if ("POST".equals(httpMethod) && content != null && content.containsKey("multipart/form-data")) {
            MockMultipartFile dummy = new MockMultipartFile(
                    "file", "sample.sql", MediaType.TEXT_PLAIN_VALUE,
                    "CREATE TABLE t (id INT PRIMARY KEY);".getBytes(StandardCharsets.UTF_8)
            );
            return multipart(resolvedPath).file(dummy);
        }

        MockHttpServletRequestBuilder req = request(HttpMethod.valueOf(httpMethod), resolvedPath);
        if (content != null) {
            if (content.containsKey("text/plain")) {
                req.contentType(MediaType.TEXT_PLAIN).content("name: test");
            } else if (content.containsKey("application/json")) {
                req.contentType(MediaType.APPLICATION_JSON).content("{}");
            }
        }
        return req;
    }

    private static String resolvePathTemplate(String template) {
        String resolved = template
                .replace("{project}", SEEDED_PROJECT)
                .replace("{name}", SEEDED_PROJECT)
                .replace("{revNo}", "1")
                .replace("{runId}", "run-00000000")
                .replace("{slug}", "scenario-1")
                .replace("{leaseId}", "lease-1")
                .replace("{webhookId}", "wh-1")
                .replace("{dsId}", "primary")
                .replace("{mappingName}", "map-1")
                .replace("{filename}", "schema.sql")
                .replace("{tokenId}", "tok-1")
                .replace("{membershipId}", "mem-1");
        return UNRESOLVED_PATH_PARAM.matcher(resolved).replaceAll("sample-id");
    }

    private static String signPersonaJwt(Persona persona) {
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("iss", ISSUER_URI);
        claims.put("sub", persona.subject);
        claims.put("email", persona.email);
        claims.put("name", persona.displayName);
        claims.put("groups", persona.groups);
        claims.put("iat", Instant.now().getEpochSecond());
        claims.put("exp", Instant.now().plusSeconds(3600).getEpochSecond());
        return signRs256Jwt(claims);
    }

    private static String signRs256Jwt(Map<String, Object> claims) {
        try {
            String headerJson = "{\"alg\":\"RS256\",\"typ\":\"JWT\",\"kid\":\"" + TEST_KID + "\"}";
            String payloadJson = MAPPER.writeValueAsString(claims);
            Base64.Encoder urlEnc = Base64.getUrlEncoder().withoutPadding();
            String signingInput = urlEnc.encodeToString(headerJson.getBytes(StandardCharsets.UTF_8))
                    + "." + urlEnc.encodeToString(payloadJson.getBytes(StandardCharsets.UTF_8));
            Signature sig = Signature.getInstance("SHA256withRSA");
            sig.initSign(rsaPrivateKey);
            sig.update(signingInput.getBytes(StandardCharsets.US_ASCII));
            return signingInput + "." + urlEnc.encodeToString(sig.sign());
        } catch (Exception e) {
            throw new IllegalStateException("Failed to sign test RS256 JWT", e);
        }
    }

    private static String base64UrlUInt(BigInteger value) {
        byte[] bytes = value.toByteArray();
        if (bytes.length > 1 && bytes[0] == 0) {
            bytes = Arrays.copyOfRange(bytes, 1, bytes.length);
        }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
