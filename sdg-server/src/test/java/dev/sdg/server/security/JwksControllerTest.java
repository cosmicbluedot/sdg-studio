package dev.sdg.server.security;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import dev.sdg.core.security.KeyProvider;
import dev.sdg.core.security.LocalEd25519KeyProvider;
import dev.sdg.server.SdgProperties;
import dev.sdg.server.storage.JdbcDistributedLockStore;
import dev.sdg.server.storage.StorageConfiguration;
import liquibase.integration.spring.SpringLiquibase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Controller;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.PublicKey;
import java.security.Signature;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class JwksControllerTest {

    @TempDir
    static Path tempRoot;

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("sdg.storage-mode", () -> "filesystem");
        r.add("sdg.auth.mode", () -> "oidc");
        r.add("sdg.auth.oidc.issuer-uri", () -> "https://idp.example.com/realms/sdg");
        r.add("sdg.auth.oidc.backchannel-uri", () -> "http://127.0.0.1:9/realms/sdg");
        r.add("sdg.auth.oidc.client-id", () -> "sdg-studio");
        r.add("sdg.workspaces-dir", () -> tempRoot.resolve("ws").toString());
        r.add("sdg.runs-dir", () -> tempRoot.resolve("runs").toString());
        r.add("sdg.output-dir", () -> tempRoot.resolve("out").toString());
        r.add("sdg.drivers-dir", () -> tempRoot.resolve("drivers").toString());
        r.add("sdg.examples-dir", () -> tempRoot.resolve("examples").toString());
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    KeyProvider keyProvider;

    private final JsonMapper mapper = JsonMapper.builder().build();

    @Test
    void jwksControllerUsesControllerNotRestControllerAnnotation() {
        assertThat(JwksController.class.isAnnotationPresent(Controller.class)).isTrue();
        assertThat(JwksController.class.isAnnotationPresent(RestController.class)).isFalse();
    }

    @Test
    void servesPublicJwksInOidcModeWithCacheHeadersAndVerifiesSignaturesOffline() throws Exception {
        // Unauthenticated API calls are still blocked in OIDC mode
        mvc.perform(get("/api/v1/projects"))
                .andExpect(status().isUnauthorized());

        // /.well-known/jwks.json is publicly accessible without authentication
        MvcResult res = mvc.perform(get("/.well-known/jwks.json"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("application/jwk-set+json"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "public, max-age=300"))
                .andExpect(jsonPath("$.keys").isArray())
                .andExpect(jsonPath("$.keys[0].kty").value("OKP"))
                .andExpect(jsonPath("$.keys[0].crv").value("Ed25519"))
                .andExpect(jsonPath("$.keys[0].use").value("sig"))
                .andExpect(jsonPath("$.keys[0].alg").value("EdDSA"))
                .andExpect(jsonPath("$.keys[0].status").value("active"))
                .andExpect(jsonPath("$.keys[0].kid").isNotEmpty())
                .andExpect(jsonPath("$.keys[0].x").isNotEmpty())
                .andReturn();

        JsonNode jwks = mapper.readTree(res.getResponse().getContentAsString());
        JsonNode firstKey = jwks.get("keys").get(0);
        assertThat(firstKey.has("y")).isFalse();
        assertThat(firstKey.has("d")).isFalse();

        // Sign a payload via KeyProvider and verify offline purely from the published JWKS x
        String kid = firstKey.get("kid").asString();
        byte[] payload = "public-jwks-offline-verification".getBytes(StandardCharsets.UTF_8);
        byte[] sig = keyProvider.sign(kid, payload);

        PublicKey pubKey = LocalEd25519KeyProvider.publicKeyFromBase64UrlX(firstKey.get("x").asString());
        Signature verifier = Signature.getInstance("Ed25519");
        verifier.initVerify(pubKey);
        verifier.update(payload);
        assertThat(verifier.verify(sig)).isTrue();

        // After key rotation, JWKS publishes both the new active key and the retired verify-only key
        assertThat(keyProvider).isInstanceOf(LocalEd25519KeyProvider.class);
        ((LocalEd25519KeyProvider) keyProvider).rotateKey();

        mvc.perform(get("/.well-known/jwks.json"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.keys.length()").value(2))
                .andExpect(jsonPath("$.keys[0].status").value("active"))
                .andExpect(jsonPath("$.keys[1].kid").value(kid))
                .andExpect(jsonPath("$.keys[1].status").value("verify-only"));
    }

    @Test
    void securityConfigSelectsJdbcKeyProviderInDatabaseModeAndServesSharedJwksRing() throws Exception {
        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl("jdbc:h2:mem:jwks_db_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        hc.setUsername("sa");
        hc.setPassword("");

        try (HikariDataSource ds = new HikariDataSource(hc)) {
            SpringLiquibase liquibase = new SpringLiquibase();
            liquibase.setDataSource(ds);
            liquibase.setResourceLoader(new DefaultResourceLoader());
            liquibase.setChangeLog("classpath:db/changelog/db.changelog-master.yaml");
            liquibase.setShouldRun(true);
            liquibase.afterPropertiesSet();

            JdbcClient jdbc = JdbcClient.create(ds);
            StorageConfiguration.StorageBackend dbBackend = new StorageConfiguration.StorageBackend(
                    null, null, null, null, null, null,
                    new JdbcDistributedLockStore(jdbc), null, "H2", ds);

            SdgProperties.SecretProperties secretProps = new SdgProperties.SecretProperties(
                    false, null, false, "/run/secrets", "", "", "", "", "", "",
                    "jwks-test-encryption-key", "us-east-1", "", "", "", "");
            SdgProperties sdgProps = new SdgProperties(
                    "SDG Studio", tempRoot.toString(), tempRoot.toString(), tempRoot.toString(),
                    tempRoot.toString(), tempRoot.toString(), true, false, false, true,
                    null, 2, 120, "database", null, null, null, null, secretProps, "");
            ServerSecretService secretService = new ServerSecretService(sdgProps);

            SecurityConfig config = new SecurityConfig();
            KeyProvider replica1 = config.keyProvider(dbBackend, secretService, "");
            KeyProvider replica2 = config.keyProvider(dbBackend, secretService, "");

            assertThat(replica1).isInstanceOf(JdbcKeyProvider.class);
            assertThat(replica2).isInstanceOf(JdbcKeyProvider.class);

            String kid1 = replica1.activeSigningKey("compliance-attestation").kid();
            assertThat(replica2.activeSigningKey("compliance-attestation").kid()).isEqualTo(kid1);

            MockMvc replica2Mvc = MockMvcBuilders.standaloneSetup(new JwksController(replica2)).build();
            replica2Mvc.perform(get("/.well-known/jwks.json"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.keys.length()").value(1))
                    .andExpect(jsonPath("$.keys[0].kid").value(kid1))
                    .andExpect(jsonPath("$.keys[0].status").value("active"));

            String kid2 = ((JdbcKeyProvider) replica1).rotateKey().kid();
            ((JdbcKeyProvider) replica2).refresh();

            replica2Mvc.perform(get("/.well-known/jwks.json"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.keys.length()").value(2))
                    .andExpect(jsonPath("$.keys[0].kid").value(kid2))
                    .andExpect(jsonPath("$.keys[0].status").value("active"))
                    .andExpect(jsonPath("$.keys[1].kid").value(kid1))
                    .andExpect(jsonPath("$.keys[1].status").value("verify-only"));
        }
    }
}
