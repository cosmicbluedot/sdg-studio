package dev.sdg.server.security;

import com.sun.net.httpserver.HttpServer;
import dev.sdg.server.SdgProperties;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class SecurityConfigOidcModeTest {

    private static final String ISSUER_URI = "https://idp.example.com/realms/sdg";
    private static final String CLIENT_ID = "sdg-studio";
    private static final String TEST_KID = "sdg-oidc-test-kid";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    @TempDir
    static Path tempRoot;

    private static HttpServer mockIdpServer;
    private static RSAPublicKey rsaPublicKey;
    private static RSAPrivateKey rsaPrivateKey;
    private static final AtomicReference<String> pendingNonce = new AtomicReference<>();
    private static final AtomicReference<String> lastIssuedIdToken = new AtomicReference<>();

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

            // JWKS endpoint used by both NimbusJwtDecoder (resource server) and OidcIdTokenDecoderFactory (oauth2Login)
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

            // Token endpoint used during OAuth2 authorization code exchange
            mockIdpServer.createContext("/realms/sdg/protocol/openid-connect/token", exchange -> {
                exchange.getRequestBody().readAllBytes();
                Map<String, Object> idClaims = new LinkedHashMap<>();
                idClaims.put("iss", ISSUER_URI);
                idClaims.put("sub", "bff-user-1");
                idClaims.put("aud", List.of(CLIENT_ID));
                idClaims.put("azp", CLIENT_ID);
                idClaims.put("iat", Instant.now().getEpochSecond());
                idClaims.put("exp", Instant.now().plusSeconds(3600).getEpochSecond());
                idClaims.put("email", "bff.admin@corp.example");
                idClaims.put("name", "BFF Admin");
                idClaims.put("groups", List.of("/sdg-admins"));
                String nonce = pendingNonce.get();
                if (nonce != null && !nonce.isBlank()) {
                    idClaims.put("nonce", nonce);
                }
                String idToken = signRs256Jwt(idClaims);
                lastIssuedIdToken.set(idToken);

                String tokenJson = MAPPER.writeValueAsString(Map.of(
                        "access_token", "mock-oidc-access-token",
                        "token_type", "Bearer",
                        "expires_in", 3600,
                        "scope", "openid profile email",
                        "id_token", idToken
                ));
                byte[] body = tokenJson.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });

            // UserInfo endpoint providing group claims merged inside SecurityConfig oauth2Login successHandler
            mockIdpServer.createContext("/realms/sdg/protocol/openid-connect/userinfo", exchange -> {
                String userInfoJson = MAPPER.writeValueAsString(Map.of(
                        "sub", "bff-user-1",
                        "email", "bff.admin@corp.example",
                        "name", "BFF Admin",
                        "groups", List.of("/sdg-admins")
                ));
                byte[] body = userInfoJson.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });

            mockIdpServer.start();
            return mockIdpServer.getAddress().getPort();
        } catch (Exception e) {
            throw new IllegalStateException("Failed to start mock OIDC IdP server", e);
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
        registry.add("sdg.auth.oidc.provider-name", () -> "Corp Keycloak SSO");
        registry.add("sdg.auth.oidc.issuer-uri", () -> ISSUER_URI);
        registry.add("sdg.auth.oidc.backchannel-uri", () -> "http://127.0.0.1:" + idpPort + "/realms/sdg");
        registry.add("sdg.auth.oidc.client-id", () -> CLIENT_ID);
        registry.add("sdg.auth.oidc.client-secret", () -> "test-oidc-secret");
        registry.add("sdg.auth.oidc.admin-emails", () -> "breakglass@corp.example");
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

    @Test
    void allowsPublicEndpointsWithoutAuthAndRejectsUnauthenticatedApiCallsWith401Json() throws Exception {
        // Public health, OpenAPI docs, and unauthenticated /api/auth/me metadata
        mvc.perform(get("/actuator/health/readiness"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));

        mvc.perform(get("/api/v1/openapi.json"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.openapi").value("3.1.0"));

        mvc.perform(get("/api/v1/docs"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_HTML));

        mvc.perform(get("/api/auth/me"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authenticated").value(false))
                .andExpect(jsonPath("$.authMode").value("oidc"))
                .andExpect(jsonPath("$.providerName").value("Corp Keycloak SSO"))
                .andExpect(jsonPath("$.loginUrl").value("/oauth2/authorization/sdg"))
                .andExpect(jsonPath("$.logoutUrl").value("/api/auth/logout"))
                .andExpect(jsonPath("$.devPersonas.length()").value(0));

        // /oauth2/authorization/sdg initiates OIDC redirect to public authorizationUri
        mvc.perform(get("/oauth2/authorization/sdg"))
                .andExpect(status().is3xxRedirection())
                .andExpect(header().string(HttpHeaders.LOCATION,
                        containsString(ISSUER_URI + "/protocol/openid-connect/auth")));

        // /login is permitted without 401/403
        int loginStatus = mvc.perform(get("/login")).andReturn().getResponse().getStatus();
        assertThat(loginStatus).isNotIn(401, 403);

        // Protected API routes return 401 Unauthorized JSON (and ignore DevPersonaFilter header!)
        mvc.perform(get("/api/v1/projects"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(401))
                .andExpect(jsonPath("$.error").value("Unauthorized"))
                .andExpect(jsonPath("$.loginUrl").value("/oauth2/authorization/sdg"));

        mvc.perform(get("/api/v1/projects")
                        .header(DevPersonaFilter.HEADER_NAME, "admin@sdg.local"))
                .andExpect(status().isUnauthorized());

        mvc.perform(get("/api/admin/overview"))
                .andExpect(status().isUnauthorized());

        mvc.perform(get("/actuator/prometheus"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void authenticatesScopedApiKeysInOidcModeEnforcesRbacAndBypassesCsrf() throws Exception {
        SecurityRepository.CreatedApiToken viewerTok = securityRepo.createApiToken(
                "oidc-viewer", "u-1", "banking-db2-zos", ProjectRole.VIEWER, Instant.now().plus(7, ChronoUnit.DAYS));
        SecurityRepository.CreatedApiToken editorTok = securityRepo.createApiToken(
                "oidc-editor", "u-2", "ecommerce-postgres", ProjectRole.EDITOR, Instant.now().plus(7, ChronoUnit.DAYS));
        SecurityRepository.CreatedApiToken globalAdminTok = securityRepo.createApiToken(
                "oidc-global-admin", "u-3", null, ProjectRole.PROJECT_ADMIN, Instant.now().plus(7, ChronoUnit.DAYS));
        SecurityRepository.CreatedApiToken expiredTok = securityRepo.createApiToken(
                "oidc-expired", "u-4", "banking-db2-zos", ProjectRole.VIEWER, Instant.now().minus(1, ChronoUnit.HOURS));
        SecurityRepository.CreatedApiToken revokedTok = securityRepo.createApiToken(
                "oidc-revoked", "u-5", "banking-db2-zos", ProjectRole.VIEWER, Instant.now().plus(7, ChronoUnit.DAYS));
        securityRepo.revokeApiToken(revokedTok.token().tokenId());

        // VIEWER token via X-SDG-API-Key: can read scoped project, blocked on other project, blocked on runs/admin
        mvc.perform(get("/api/v1/projects/banking-db2-zos/schema")
                        .header(ApiTokenAuthenticationFilter.API_KEY_HEADER, viewerTok.plaintextSecret()))
                .andExpect(status().isOk());

        mvc.perform(get("/api/v1/projects/ecommerce-postgres/schema")
                        .header(ApiTokenAuthenticationFilter.API_KEY_HEADER, viewerTok.plaintextSecret()))
                .andExpect(status().isForbidden());

        mvc.perform(post("/api/v1/projects/banking-db2-zos/runs")
                        .header(ApiTokenAuthenticationFilter.API_KEY_HEADER, viewerTok.plaintextSecret())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"formats\":[\"SQL\"]}"))
                .andExpect(status().isForbidden());

        mvc.perform(get("/api/admin/overview")
                        .header(ApiTokenAuthenticationFilter.API_KEY_HEADER, viewerTok.plaintextSecret()))
                .andExpect(status().isForbidden());

        // EDITOR token via X-SDG-API-Key: reads & edits YAML without CSRF token, blocked on other project
        String ecomYaml = mvc.perform(get("/api/v1/projects/ecommerce-postgres/config/yaml")
                        .header(ApiTokenAuthenticationFilter.API_KEY_HEADER, editorTok.plaintextSecret()))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        mvc.perform(put("/api/v1/projects/ecommerce-postgres/config/yaml")
                        .header(ApiTokenAuthenticationFilter.API_KEY_HEADER, editorTok.plaintextSecret())
                        .contentType(MediaType.TEXT_PLAIN)
                        .content(ecomYaml))
                .andExpect(status().isOk());

        mvc.perform(get("/api/v1/projects/banking-db2-zos/schema")
                        .header(ApiTokenAuthenticationFilter.API_KEY_HEADER, editorTok.plaintextSecret()))
                .andExpect(status().isForbidden());

        // Global PROJECT_ADMIN token can create & delete a project without CSRF, but lacks ROLE_APP_ADMIN for prometheus
        mvc.perform(post("/api/v1/projects")
                        .header(ApiTokenAuthenticationFilter.API_KEY_HEADER, globalAdminTok.plaintextSecret())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"oidc-pat-proj\",\"dialect\":\"POSTGRESQL\",\"defaultRows\":2}"))
                .andExpect(status().isCreated());

        mvc.perform(delete("/api/v1/projects/oidc-pat-proj")
                        .header(ApiTokenAuthenticationFilter.API_KEY_HEADER, globalAdminTok.plaintextSecret()))
                .andExpect(status().isNoContent());

        mvc.perform(get("/actuator/prometheus")
                        .header(ApiTokenAuthenticationFilter.API_KEY_HEADER, globalAdminTok.plaintextSecret()))
                .andExpect(status().isForbidden());

        // Expired, revoked, and unknown tokens rejected with 401
        mvc.perform(get("/api/v1/projects")
                        .header(ApiTokenAuthenticationFilter.API_KEY_HEADER, expiredTok.plaintextSecret()))
                .andExpect(status().isUnauthorized());

        mvc.perform(get("/api/v1/projects")
                        .header(ApiTokenAuthenticationFilter.API_KEY_HEADER, revokedTok.plaintextSecret()))
                .andExpect(status().isUnauthorized());

        mvc.perform(get("/api/v1/projects")
                        .header(ApiTokenAuthenticationFilter.API_KEY_HEADER, "sdg_pat_invalid_token_value"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void authenticatesBearerJwtViaResourceServerAndEnforcesRoleAccess() throws Exception {
        String adminJwt = signRs256Jwt(Map.of(
                "iss", ISSUER_URI,
                "sub", "jwt-admin-sub",
                "email", "jwt.admin@corp.example",
                "name", "JWT Platform Admin",
                "groups", List.of("/sdg-admins"),
                "iat", Instant.now().getEpochSecond(),
                "exp", Instant.now().plusSeconds(3600).getEpochSecond()
        ));

        String viewerJwt = signRs256Jwt(Map.of(
                "iss", ISSUER_URI,
                "sub", "jwt-viewer-sub",
                "email", "jwt.viewer@corp.example",
                "name", "JWT Auditor",
                "groups", List.of("sdg-auditors"),
                "iat", Instant.now().getEpochSecond(),
                "exp", Instant.now().plusSeconds(3600).getEpochSecond()
        ));

        // Admin Bearer JWT -> authenticated as BEARER_JWT APP_ADMIN, accesses /api/admin/overview and /actuator/prometheus
        mvc.perform(get("/api/auth/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authenticated").value(true))
                .andExpect(jsonPath("$.user.email").value("jwt.admin@corp.example"))
                .andExpect(jsonPath("$.user.appAdmin").value(true))
                .andExpect(jsonPath("$.user.authMethod").value("BEARER_JWT"));

        mvc.perform(get("/api/admin/overview")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.isAppAdmin").value(true));

        mvc.perform(get("/actuator/prometheus")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminJwt))
                .andExpect(status().isOk());

        // Stateless Bearer JWT bypasses CSRF on state-changing requests
        mvc.perform(post("/api/v1/projects")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"oidc-jwt-proj\",\"dialect\":\"POSTGRESQL\",\"defaultRows\":2}"))
                .andExpect(status().isCreated());
        mvc.perform(delete("/api/v1/projects/oidc-jwt-proj")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminJwt))
                .andExpect(status().isNoContent());

        // Viewer Bearer JWT -> sees banking-db2-zos only, forbidden on admin overview and prometheus
        mvc.perform(get("/api/v1/projects")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + viewerJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[*].name", hasItem("banking-db2-zos")))
                .andExpect(jsonPath("$.data[*].name", not(hasItem("ecommerce-postgres"))));

        mvc.perform(get("/api/admin/overview")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + viewerJwt))
                .andExpect(status().isForbidden());

        mvc.perform(get("/actuator/prometheus")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + viewerJwt))
                .andExpect(status().isForbidden());

        // Wrong issuer JWT rejected with 401
        String wrongIssuerJwt = signRs256Jwt(Map.of(
                "iss", "https://rogue.example.com/realms/evil",
                "sub", "evil-1",
                "iat", Instant.now().getEpochSecond(),
                "exp", Instant.now().plusSeconds(3600).getEpochSecond()
        ));
        mvc.perform(get("/api/v1/projects")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + wrongIssuerJwt))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void completesOidcBffLoginEnforcesCsrfAndBuildsEndSessionLogoutRedirect() throws Exception {
        // 1. Complete full OAuth2/OIDC BFF authorization code login flow against mock local IdP
        MvcResult authRedirect = mvc.perform(get("/oauth2/authorization/sdg"))
                .andExpect(status().is3xxRedirection())
                .andReturn();

        MockHttpSession session = (MockHttpSession) authRedirect.getRequest().getSession(false);
        assertThat(session).isNotNull();
        String location = authRedirect.getResponse().getHeader(HttpHeaders.LOCATION);
        assertThat(location).isNotBlank();
        Map<String, String> queryParams = parseQueryParams(location);
        String state = queryParams.get("state");
        String nonce = queryParams.get("nonce");
        assertThat(state).isNotBlank();
        pendingNonce.set(nonce);

        MvcResult callbackRes = mvc.perform(get("/login/oauth2/code/sdg")
                        .param("code", "auth-code-123")
                        .param("state", state)
                        .session(session))
                .andExpect(status().is3xxRedirection())
                .andExpect(header().string(HttpHeaders.LOCATION, "/"))
                .andReturn();

        MockHttpSession authedSession = (MockHttpSession) callbackRes.getRequest().getSession(false);
        assertThat(authedSession).isNotNull();
        assertThat(authedSession.getAttribute("SDG_OIDC_ID_TOKEN")).isEqualTo(lastIssuedIdToken.get());

        // 2. /api/auth/me reflects OIDC_SESSION principal and sets XSRF-TOKEN cookie
        MvcResult meRes = mvc.perform(get("/api/auth/me").session(authedSession))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authenticated").value(true))
                .andExpect(jsonPath("$.user.email").value("bff.admin@corp.example"))
                .andExpect(jsonPath("$.user.appAdmin").value(true))
                .andExpect(jsonPath("$.user.authMethod").value("OIDC_SESSION"))
                .andReturn();
        String xsrfToken = extractXsrfCookieValue(meRes);
        assertThat(xsrfToken).isNotBlank();

        // 3. Session-authenticated POST without CSRF token is rejected with 403
        mvc.perform(post("/api/v1/projects")
                        .session(authedSession)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"csrf-blocked\",\"dialect\":\"POSTGRESQL\"}"))
                .andExpect(status().isForbidden());

        // 4. Session-authenticated POST/DELETE WITH XSRF-TOKEN cookie + X-XSRF-TOKEN header succeeds
        mvc.perform(post("/api/v1/projects")
                        .session(authedSession)
                        .cookie(new Cookie("XSRF-TOKEN", xsrfToken))
                        .header("X-XSRF-TOKEN", xsrfToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"oidc-bff-proj\",\"dialect\":\"POSTGRESQL\",\"defaultRows\":2}"))
                .andExpect(status().isCreated());

        mvc.perform(delete("/api/v1/projects/oidc-bff-proj")
                        .session(authedSession)
                        .cookie(new Cookie("XSRF-TOKEN", xsrfToken))
                        .header("X-XSRF-TOKEN", xsrfToken))
                .andExpect(status().isNoContent());

        // Dev role switcher is forbidden in OIDC mode even for APP_ADMIN
        mvc.perform(post("/api/auth/dev-switch")
                        .session(authedSession)
                        .cookie(new Cookie("XSRF-TOKEN", xsrfToken))
                        .header("X-XSRF-TOKEN", xsrfToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"persona\":\"admin\"}"))
                .andExpect(status().isForbidden());

        // 5. Logout with X-Forwarded headers returns endSessionUrl with id_token_hint & invalidates session
        String logoutBody = mvc.perform(post("/api/auth/logout")
                        .session(authedSession)
                        .cookie(new Cookie("XSRF-TOKEN", xsrfToken))
                        .header("X-XSRF-TOKEN", xsrfToken)
                        .header("X-Forwarded-Proto", "https")
                        .header("X-Forwarded-Host", "studio.corp.example"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.loggedOut").value(true))
                .andReturn().getResponse().getContentAsString();
        JsonNode logoutJson = MAPPER.readTree(logoutBody);
        String endSessionUrl = logoutJson.get("endSessionUrl").asString();
        assertThat(endSessionUrl)
                .startsWith(ISSUER_URI + "/protocol/openid-connect/logout?")
                .contains("post_logout_redirect_uri=https%3A%2F%2Fstudio.corp.example%2F")
                .contains("client_id=" + CLIENT_ID)
                .contains("id_token_hint=");
        assertThat(authedSession.isInvalid()).isTrue();

        // 6. Logout fallback without forwarded headers or ID token uses server scheme/host/port
        MockHttpSession plainSession = new MockHttpSession();
        SecurityContext ctx = SecurityContextHolder.createEmptyContext();
        ctx.setAuthentication(new SdgPrincipalAuthenticationToken(new SdgPrincipal(
                "u-plain", ISSUER_URI, "sub-plain", "plain@corp.example", "Plain",
                false, Set.of(), SdgPrincipal.AuthMethod.OIDC_SESSION, null, null
        )));
        plainSession.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, ctx);

        String plainCsrf = "plain-csrf-token-value";
        String plainLogout = mvc.perform(post("/api/auth/logout")
                        .session(plainSession)
                        .cookie(new Cookie("XSRF-TOKEN", plainCsrf))
                        .header("X-XSRF-TOKEN", plainCsrf)
                        .with(req -> {
                            req.setScheme("https");
                            req.setServerName("internal.local");
                            req.setServerPort(8443);
                            return req;
                        }))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.loggedOut").value(true))
                .andReturn().getResponse().getContentAsString();
        String plainEndUrl = MAPPER.readTree(plainLogout).get("endSessionUrl").asString();
        assertThat(plainEndUrl)
                .contains("post_logout_redirect_uri=https%3A%2F%2Finternal.local%3A8443%2F")
                .doesNotContain("id_token_hint=");

        // 7. Logout omits default ports (443 for https, 80 for http) and includes non-default http port
        String defaultHttpsLogout = mvc.perform(post("/api/auth/logout")
                        .cookie(new Cookie("XSRF-TOKEN", plainCsrf))
                        .header("X-XSRF-TOKEN", plainCsrf)
                        .with(req -> {
                            req.setScheme("https");
                            req.setServerName("studio.internal");
                            req.setServerPort(443);
                            return req;
                        }))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(MAPPER.readTree(defaultHttpsLogout).get("endSessionUrl").asString())
                .contains("post_logout_redirect_uri=https%3A%2F%2Fstudio.internal%2F");

        String defaultHttpLogout = mvc.perform(post("/api/auth/logout")
                        .cookie(new Cookie("XSRF-TOKEN", plainCsrf))
                        .header("X-XSRF-TOKEN", plainCsrf)
                        .with(req -> {
                            req.setScheme("http");
                            req.setServerName("localhost");
                            req.setServerPort(80);
                            return req;
                        }))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(MAPPER.readTree(defaultHttpLogout).get("endSessionUrl").asString())
                .contains("post_logout_redirect_uri=http%3A%2F%2Flocalhost%2F");

        String nonDefaultHttpLogout = mvc.perform(post("/api/auth/logout")
                        .cookie(new Cookie("XSRF-TOKEN", plainCsrf))
                        .header("X-XSRF-TOKEN", plainCsrf)
                        .with(req -> {
                            req.setScheme("http");
                            req.setServerName("localhost");
                            req.setServerPort(8080);
                            return req;
                        }))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(MAPPER.readTree(nonDefaultHttpLogout).get("endSessionUrl").asString())
                .contains("post_logout_redirect_uri=http%3A%2F%2Flocalhost%3A8080%2F");
    }

    @Test
    void unitTestsOidcPrincipalMapperApiTokenFilterAndOidcConfigValidation() throws Exception {
        // 1. OidcPrincipalMapper unit coverage (admin email, groups, roles, realm_access, claim fallbacks)
        InMemorySecurityRepository repo = new InMemorySecurityRepository();
        SdgProperties.OidcProperties oidcProps = new SdgProperties.OidcProperties(
                "Test IdP", ISSUER_URI, "", CLIENT_ID, "",
                "groups", "roles",
                List.of("APP_ADMIN", "SDG_ADMIN"),
                List.of("sdg-admins", "/platform-admins"),
                List.of("breakglass@corp.example")
        );
        SdgProperties props = new SdgProperties(
                "SDG Studio", null, null, null, null, null,
                true, null, false, true, List.of(), 4, 120, "filesystem",
                null, new SdgProperties.AuthProperties("oidc", oidcProps), null
        );
        OidcPrincipalMapper mapper = new OidcPrincipalMapper(props, repo);

        // Admin via adminEmails + given_name/family_name fallback
        SdgPrincipal byEmail = mapper.mapClaims(Map.of(
                "iss", ISSUER_URI,
                "oid", "entra-oid-1",
                "upn", "BreakGlass@Corp.Example",
                "given_name", "Break",
                "family_name", "Glass"
        ), SdgPrincipal.AuthMethod.OIDC_SESSION);
        assertThat(byEmail.appAdmin()).isTrue();
        assertThat(byEmail.email()).isEqualTo("breakglass@corp.example");
        assertThat(byEmail.displayName()).isEqualTo("Break Glass");
        assertThat(byEmail.subject()).isEqualTo("entra-oid-1");

        // Admin via Keycloak nested realm_access.roles + comma-separated groups string
        SdgPrincipal byRealmRole = mapper.mapClaims(Map.of(
                "sub", "kc-sub-1",
                "preferred_username", "kc.admin@corp.example",
                "given_name", "Keycloak",
                "groups", "team-a, team-b",
                "realm_access", Map.of("roles", List.of("user", "SDG_ADMIN"))
        ), SdgPrincipal.AuthMethod.BEARER_JWT);
        assertThat(byRealmRole.appAdmin()).isTrue();
        assertThat(byRealmRole.displayName()).isEqualTo("Keycloak");
        assertThat(byRealmRole.groups()).containsExactlyInAnyOrder("team-a", "team-b");

        // Admin via bare adminGroup matching slash-prefixed config
        SdgPrincipal byGroup = mapper.mapClaims(Map.of(
                "sub", "grp-sub-1",
                "email", "grp@corp.example",
                "groups", List.of("platform-admins")
        ), SdgPrincipal.AuthMethod.OIDC_SESSION);
        assertThat(byGroup.appAdmin()).isTrue();

        // Non-admin with completely missing claims falls back cleanly
        SdgPrincipal fallback = mapper.mapClaims(Map.of(), SdgPrincipal.AuthMethod.OIDC_SESSION);
        assertThat(fallback.appAdmin()).isFalse();
        assertThat(fallback.issuer()).isEqualTo(ISSUER_URI);
        assertThat(fallback.subject()).isEqualTo("unknown");
        assertThat(fallback.email()).isEqualTo("unknown");

        // 2. ApiTokenAuthenticationFilter directly handles BOTH Authorization: Bearer sdg_pat_... and X-SDG-API-Key
        SecurityRepository.CreatedApiToken pat = repo.createApiToken(
                "filter-test", "owner-1", "demo-proj", ProjectRole.EDITOR, Instant.now().plus(1, ChronoUnit.DAYS));
        ApiTokenAuthenticationFilter filter = new ApiTokenAuthenticationFilter(repo);

        try {
            SecurityContextHolder.clearContext();
            MockHttpServletRequest bearerReq = new MockHttpServletRequest("GET", "/api/v1/projects");
            bearerReq.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + pat.plaintextSecret());
            filter.doFilter(bearerReq, new MockHttpServletResponse(), new MockFilterChain());
            assertThat(SecurityContextHolder.getContext().getAuthentication()).isInstanceOf(SdgPrincipalAuthenticationToken.class);
            SdgPrincipal bearerPrincipal = (SdgPrincipal) SecurityContextHolder.getContext().getAuthentication().getPrincipal();
            assertThat(bearerPrincipal.authMethod()).isEqualTo(SdgPrincipal.AuthMethod.API_TOKEN);
            assertThat(bearerPrincipal.tokenProjectScope()).isEqualTo("demo-proj");
            assertThat(bearerPrincipal.tokenRole()).isEqualTo(ProjectRole.EDITOR);

            // Non-PAT Bearer header is ignored by ApiTokenAuthenticationFilter
            SecurityContextHolder.clearContext();
            MockHttpServletRequest jwtReq = new MockHttpServletRequest("GET", "/api/v1/projects");
            jwtReq.addHeader(HttpHeaders.AUTHORIZATION, "Bearer eyJhbGciOiJSUzI1NiJ9.payload.sig");
            filter.doFilter(jwtReq, new MockHttpServletResponse(), new MockFilterChain());
            assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        } finally {
            SecurityContextHolder.clearContext();
        }

        // 3. SecurityConfig fails fast when OIDC mode is missing issuerUri or clientId
        SdgProperties missingOidc = new SdgProperties(
                "SDG Studio", null, null, null, null, null,
                true, null, false, true, List.of(), 4, 120, "filesystem",
                null, new SdgProperties.AuthProperties("oidc", null), null
        );
        SecurityConfig cfg = new SecurityConfig();
        assertThatThrownBy(() -> cfg.securityFilterChain(null, missingOidc, repo, mapper))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("SDG_OIDC_ISSUER_URI");

        SdgProperties missingClientId = new SdgProperties(
                "SDG Studio", null, null, null, null, null,
                true, null, false, true, List.of(), 4, 120, "filesystem",
                null, new SdgProperties.AuthProperties("oidc", new SdgProperties.OidcProperties(
                        "Test", ISSUER_URI, "", "", "", "groups", "roles", List.of(), List.of(), List.of())), null
        );
        assertThatThrownBy(() -> cfg.securityFilterChain(null, missingClientId, repo, mapper))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("SDG_OIDC_CLIENT_ID");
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

    private static Map<String, String> parseQueryParams(String url) {
        Map<String, String> out = new LinkedHashMap<>();
        String rawQuery = URI.create(url).getRawQuery();
        if (rawQuery == null || rawQuery.isBlank()) return out;
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                String k = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8);
                String v = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                out.put(k, v);
            }
        }
        return out;
    }

    private static String extractXsrfCookieValue(MvcResult result) {
        Cookie cookie = result.getResponse().getCookie("XSRF-TOKEN");
        if (cookie != null && cookie.getValue() != null && !cookie.getValue().isBlank()) {
            return cookie.getValue();
        }
        for (String setCookie : result.getResponse().getHeaders(HttpHeaders.SET_COOKIE)) {
            if (setCookie.startsWith("XSRF-TOKEN=")) {
                int semi = setCookie.indexOf(';');
                String val = semi > 0 ? setCookie.substring("XSRF-TOKEN=".length(), semi)
                        : setCookie.substring("XSRF-TOKEN=".length());
                if (!val.isBlank()) return val;
            }
        }
        return null;
    }
}
