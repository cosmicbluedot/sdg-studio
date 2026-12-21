package dev.sdg.it;

import dev.sdg.server.SdgServerApplication;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end Keycloak 26.8.2 OIDC + Spring Boot {@code sdg-server} integration test verifying real
 * RS256-signed JWT validation, group-to-APP_ADMIN mapping, anonymous/tampered JWT rejection, and RBAC enforcement.
 */
@Testcontainers
@SpringBootTest(classes = SdgServerApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class KeycloakOidcIT {

    private static final String REALM = "sdg-dev";
    private static final String CLIENT_ID = "sdg-studio";
    private static final String CLIENT_SECRET = "sdg-dev-secret";
    private static final String DEMO_PASSWORD = "sdg123";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static Path tempRoot;

    @Container
    static final GenericContainer<?> keycloak = new GenericContainer<>("quay.io/keycloak/keycloak:26.8.2")
            .withExposedPorts(8080)
            .withEnv("KC_BOOTSTRAP_ADMIN_USERNAME", "admin")
            .withEnv("KC_BOOTSTRAP_ADMIN_PASSWORD", "admin")
            .withCopyFileToContainer(
                    MountableFile.forHostPath(resolveRepoPath("docker/keycloak/sdg-dev-realm.json")),
                    "/opt/keycloak/data/import/sdg-dev-realm.json"
            )
            .withCommand("start-dev", "--import-realm")
            .waitingFor(Wait.forHttp("/realms/" + REALM + "/.well-known/openid-configuration")
                    .forPort(8080)
                    .forStatusCode(200)
                    .withStartupTimeout(Duration.ofMinutes(3)));

    @DynamicPropertySource
    static void registerOidcProperties(DynamicPropertyRegistry registry) {
        if (!keycloak.isRunning()) {
            keycloak.start();
        }
        Path root = ensureTempRoot();
        String issuerUri = keycloakIssuerUri();

        registry.add("sdg.auth.mode", () -> "oidc");
        registry.add("sdg.auth.oidc.provider-name", () -> "Keycloak 26 IT");
        registry.add("sdg.auth.oidc.issuer-uri", () -> issuerUri);
        registry.add("sdg.auth.oidc.client-id", () -> CLIENT_ID);
        registry.add("sdg.auth.oidc.client-secret", () -> CLIENT_SECRET);
        registry.add("sdg.storage-mode", () -> "filesystem");
        registry.add("sdg.workspaces-dir", () -> root.resolve("workspaces").toString());
        registry.add("sdg.output-dir", () -> root.resolve("output").toString());
        registry.add("sdg.runs-dir", () -> root.resolve("runs").toString());
        registry.add("sdg.drivers-dir", () -> root.resolve("drivers").toString());
        registry.add("sdg.examples-dir", () -> resolveRepoPath("examples").toString());
    }

    @AfterAll
    static void cleanupTempRoot() {
        if (tempRoot == null || !Files.exists(tempRoot)) return;
        try (Stream<Path> walk = Files.walk(tempRoot)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {}
    }

    @LocalServerPort
    int port;

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    @Test
    void enforcesRealKeycloakRs256JwtValidationAndRoleBasedAccessControl() throws Exception {
        // 1. Anonymous request to /api/v1/projects -> 401 Unauthorized
        HttpResponse<String> anonResp = send("GET", "/api/v1/projects", null, null, null);
        assertThat(anonResp.statusCode()).isEqualTo(401);

        // Fetch real RS256-signed access tokens from Keycloak 26.8.2 via password grant
        String adminJwt = fetchKeycloakAccessToken("admin@sdg.local", DEMO_PASSWORD);
        String devJwt = fetchKeycloakAccessToken("dev@sdg.local", DEMO_PASSWORD);
        String qaJwt = fetchKeycloakAccessToken("qa@sdg.local", DEMO_PASSWORD);
        String auditorJwt = fetchKeycloakAccessToken("auditor@sdg.local", DEMO_PASSWORD);

        // 2. Forged / tampered JWT -> 401 Unauthorized
        String tamperedJwt = tamperJwtSignature(adminJwt);
        HttpResponse<String> tamperedResp = send("GET", "/api/v1/projects", tamperedJwt, null, null);
        assertThat(tamperedResp.statusCode()).isEqualTo(401);

        HttpResponse<String> forgedResp = send("GET", "/api/v1/projects",
                "eyJhbGciOiJSUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiJhdHRhY2tlciIsImdyb3VwcyI6WyIvc2RnLWFkbWlucyJdfQ.invalid_sig",
                null, null);
        assertThat(forgedResp.statusCode()).isEqualTo(401);

        // 3. Real admin@sdg.local JWT -> 200 on /api/auth/me & /api/admin/overview (APP_ADMIN mapped from /sdg-admins)
        HttpResponse<String> adminMe = send("GET", "/api/auth/me", adminJwt, null, null);
        assertThat(adminMe.statusCode()).isEqualTo(200);
        JsonNode adminMeJson = JSON.readTree(adminMe.body());
        assertThat(adminMeJson.get("authenticated").asBoolean()).isTrue();
        assertThat(adminMeJson.get("user").get("email").asString()).isEqualTo("admin@sdg.local");
        assertThat(adminMeJson.get("user").get("appAdmin").asBoolean()).isTrue();
        assertThat(adminMeJson.get("user").get("authMethod").asString()).isEqualTo("BEARER_JWT");

        HttpResponse<String> adminOverview = send("GET", "/api/admin/overview", adminJwt, null, null);
        assertThat(adminOverview.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(adminOverview.body()).get("isAppAdmin").asBoolean()).isTrue();

        // 4. Real auditor@sdg.local JWT -> 200 on GET /api/v1/projects, 403 on POST /api/v1/projects & /api/admin/overview
        HttpResponse<String> auditorProjects = send("GET", "/api/v1/projects", auditorJwt, null, null);
        assertThat(auditorProjects.statusCode()).isEqualTo(200);
        assertThat(auditorProjects.body()).contains("banking-db2-zos");

        HttpResponse<String> auditorCreateProject = send(
                "POST", "/api/v1/projects", auditorJwt, "application/json",
                "{\"name\":\"auditor-blocked-proj\",\"dialect\":\"POSTGRESQL\",\"defaultRows\":5}");
        assertThat(auditorCreateProject.statusCode()).isEqualTo(403);

        HttpResponse<String> auditorAdmin = send("GET", "/api/admin/overview", auditorJwt, null, null);
        assertThat(auditorAdmin.statusCode()).isEqualTo(403);

        // 5. Real qa@sdg.local JWT (RUNNER on ecommerce-postgres) -> 200 on read, 403 on config edit
        HttpResponse<String> qaReadYaml = send("GET", "/api/v1/projects/ecommerce-postgres/config/yaml", qaJwt, null, null);
        assertThat(qaReadYaml.statusCode()).isEqualTo(200);
        String ecommerceYaml = qaReadYaml.body();
        assertThat(ecommerceYaml).contains("ecommerce-postgres");

        HttpResponse<String> qaEditYaml = send(
                "PUT", "/api/v1/projects/ecommerce-postgres/config/yaml", qaJwt, "text/plain", ecommerceYaml);
        assertThat(qaEditYaml.statusCode()).isEqualTo(403);

        HttpResponse<String> qaReadConfig = send("GET", "/api/v1/projects/ecommerce-postgres/config", qaJwt, null, null);
        assertThat(qaReadConfig.statusCode()).isEqualTo(200);

        HttpResponse<String> qaEditConfig = send(
                "PUT", "/api/v1/projects/ecommerce-postgres/config", qaJwt, "application/json", qaReadConfig.body());
        assertThat(qaEditConfig.statusCode()).isEqualTo(403);

        // 6. Real dev@sdg.local JWT (EDITOR on ecommerce-postgres) -> 200 on config edit, 403 on /api/admin/overview
        HttpResponse<String> devEditYaml = send(
                "PUT", "/api/v1/projects/ecommerce-postgres/config/yaml", devJwt, "text/plain", ecommerceYaml);
        assertThat(devEditYaml.statusCode()).isEqualTo(200);

        HttpResponse<String> devAdmin = send("GET", "/api/admin/overview", devJwt, null, null);
        assertThat(devAdmin.statusCode()).isEqualTo(403);
    }

    private String fetchKeycloakAccessToken(String username, String password) throws Exception {
        String form = "grant_type=password"
                + "&client_id=" + urlEncode(CLIENT_ID)
                + "&client_secret=" + urlEncode(CLIENT_SECRET)
                + "&username=" + urlEncode(username)
                + "&password=" + urlEncode(password)
                + "&scope=" + urlEncode("openid profile email");

        HttpRequest req = HttpRequest.newBuilder(URI.create(keycloakIssuerUri() + "/protocol/openid-connect/token"))
                .timeout(Duration.ofSeconds(15))
                .header(HttpHeaders.CONTENT_TYPE, "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form, StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(resp.statusCode())
                .as("Keycloak password grant failed for %s: %s", username, resp.body())
                .isEqualTo(200);
        String accessToken = JSON.readTree(resp.body()).get("access_token").asString();
        assertThat(accessToken).isNotBlank();
        return accessToken;
    }

    private HttpResponse<String> send(
            String method,
            String path,
            String bearerToken,
            String contentType,
            String body
    ) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(15));
        if (bearerToken != null) {
            builder.header(HttpHeaders.AUTHORIZATION, "Bearer " + bearerToken);
        }
        if (contentType != null) {
            builder.header(HttpHeaders.CONTENT_TYPE, contentType);
        }
        HttpRequest.BodyPublisher publisher = (body != null)
                ? HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)
                : HttpRequest.BodyPublishers.noBody();
        builder.method(method, publisher);
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static String tamperJwtSignature(String jwt) {
        int lastDot = jwt.lastIndexOf('.');
        assertThat(lastDot).isPositive();
        String sig = jwt.substring(lastDot + 1);
        char flipped = sig.charAt(0) == 'A' ? 'B' : 'A';
        return jwt.substring(0, lastDot + 1) + flipped + sig.substring(1);
    }

    private static String keycloakIssuerUri() {
        return "http://" + keycloak.getHost() + ":" + keycloak.getMappedPort(8080) + "/realms/" + REALM;
    }

    private static synchronized Path ensureTempRoot() {
        if (tempRoot == null) {
            try {
                tempRoot = Files.createTempDirectory("sdg-keycloak-oidc-it-");
            } catch (IOException e) {
                throw new IllegalStateException("Failed creating temp dir for KeycloakOidcIT", e);
            }
        }
        return tempRoot;
    }

    private static String urlEncode(String v) {
        return URLEncoder.encode(v, StandardCharsets.UTF_8);
    }

    private static Path resolveRepoPath(String relative) {
        Path direct = Path.of(relative).toAbsolutePath().normalize();
        if (Files.exists(direct)) {
            return direct;
        }
        Path parent = Path.of("..").resolve(relative).toAbsolutePath().normalize();
        if (Files.exists(parent)) {
            return parent;
        }
        throw new IllegalStateException("Could not locate repository path: " + relative);
    }
}
