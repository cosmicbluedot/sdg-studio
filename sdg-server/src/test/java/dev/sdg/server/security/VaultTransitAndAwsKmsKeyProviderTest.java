package dev.sdg.server.security;

import com.sun.net.httpserver.HttpServer;
import dev.sdg.core.security.AwsSigV4Signer;
import dev.sdg.core.security.KeyProvider;
import dev.sdg.core.security.LocalEd25519KeyProvider;
import dev.sdg.server.SdgProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.*;
import java.security.spec.ECGenParameterSpec;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class VaultTransitAndAwsKmsKeyProviderTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    @TempDir
    Path tempDir;

    private HttpServer mockServer;

    @AfterEach
    void tearDown() {
        if (mockServer != null) mockServer.stop(0);
    }

    @Test
    void vaultTransitSignsVerifiesExportsJwksWrapsDeksAndEnforcesSsrf() throws Exception {
        KeyPair kp1 = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        KeyPair kp2 = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        String pub1B64 = Base64.getEncoder().encodeToString(LocalEd25519KeyProvider.extractRawPublicKey(kp1.getPublic()));
        String pub2B64 = Base64.getEncoder().encodeToString(LocalEd25519KeyProvider.extractRawPublicKey(kp2.getPublic()));
        byte[] mockDek = new byte[32];
        Arrays.fill(mockDek, (byte) 0x33);

        mockServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockServer.createContext("/v1/transit/keys/sdg-key", ex -> {
            assertThat(ex.getRequestHeaders().getFirst("X-Vault-Token")).isEqualTo("hvs.transit-tok");
            assertThat(ex.getRequestHeaders().getFirst("X-Vault-Namespace")).isEqualTo("sec");
            byte[] body = MAPPER.writeValueAsBytes(Map.of("data", Map.of(
                    "type", "ed25519",
                    "latest_version", 2,
                    "min_decryption_version", 1,
                    "keys", Map.of(
                            "1", Map.of("public_key", pub1B64),
                            "2", Map.of("public_key", pub2B64)
                    ))));
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        mockServer.createContext("/v1/transit/sign/sdg-key/2", ex -> {
            try {
                JsonNode req = MAPPER.readTree(ex.getRequestBody().readAllBytes());
                byte[] input = Base64.getDecoder().decode(req.path("input").asText());
                Signature sig = Signature.getInstance("Ed25519");
                sig.initSign(kp2.getPrivate());
                sig.update(input);
                String vaultSig = "vault:v2:" + Base64.getEncoder().encodeToString(sig.sign());
                byte[] body = MAPPER.writeValueAsBytes(Map.of("data", Map.of("signature", vaultSig)));
                ex.sendResponseHeaders(200, body.length);
                ex.getResponseBody().write(body);
                ex.close();
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException(e);
            }
        });
        mockServer.createContext("/v1/transit/verify/sdg-key", ex -> {
            try {
                JsonNode req = MAPPER.readTree(ex.getRequestBody().readAllBytes());
                byte[] input = Base64.getDecoder().decode(req.path("input").asText());
                String sigStr = req.path("signature").asText();
                byte[] sigBytes = Base64.getDecoder().decode(sigStr.substring(sigStr.lastIndexOf(':') + 1));
                KeyPair kp = sigStr.startsWith("vault:v1:") ? kp1 : kp2;
                Signature verifier = Signature.getInstance("Ed25519");
                verifier.initVerify(kp.getPublic());
                verifier.update(input);
                boolean valid = verifier.verify(sigBytes);
                byte[] body = MAPPER.writeValueAsBytes(Map.of("data", Map.of("valid", valid)));
                ex.sendResponseHeaders(200, body.length);
                ex.getResponseBody().write(body);
                ex.close();
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException(e);
            }
        });
        mockServer.createContext("/v1/transit/datakey/plaintext/sdg-key", ex -> {
            JsonNode req = MAPPER.readTree(ex.getRequestBody().readAllBytes());
            String ctx = req.path("context").asText("");
            byte[] body = MAPPER.writeValueAsBytes(Map.of("data", Map.of(
                    "ciphertext", "vault:v2:wrapped:" + ctx,
                    "plaintext", Base64.getEncoder().encodeToString(mockDek),
                    "key_version", 2)));
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        mockServer.createContext("/v1/transit/decrypt/sdg-key", ex -> {
            JsonNode req = MAPPER.readTree(ex.getRequestBody().readAllBytes());
            String ct = req.path("ciphertext").asText();
            String expectedSuffix = ":" + req.path("context").asText("");
            if (!ct.endsWith(expectedSuffix)) {
                ex.sendResponseHeaders(400, -1);
                ex.close();
                return;
            }
            byte[] body = MAPPER.writeValueAsBytes(Map.of("data", Map.of(
                    "plaintext", Base64.getEncoder().encodeToString(mockDek))));
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        mockServer.start();

        String vaultAddr = "http://127.0.0.1:" + mockServer.getAddress().getPort();
        VaultTransitKeyProvider provider = new VaultTransitKeyProvider(
                vaultAddr, "hvs.transit-tok", "sec", "transit", "sdg-key", true);

        KeyProvider.SigningKey active = provider.activeSigningKey("compliance-attestation");
        assertThat(active.alg()).isEqualTo("EdDSA");
        List<KeyProvider.PublicJwk> jwks = provider.verificationKeys();
        assertThat(jwks).hasSize(2);
        assertThat(jwks.get(0).status()).isEqualTo(KeyProvider.STATUS_ACTIVE);
        assertThat(jwks.get(1).status()).isEqualTo(KeyProvider.STATUS_VERIFY_ONLY);

        byte[] payload = "canonical-attestation-json".getBytes(StandardCharsets.UTF_8);
        byte[] sig = provider.sign(active.kid(), payload);
        assertThat(provider.verify(active.kid(), payload, sig)).isTrue();
        assertThat(provider.verify(active.kid(), "tampered".getBytes(StandardCharsets.UTF_8), sig)).isFalse();
        assertThat(provider.verify("unknown-kid", payload, sig)).isFalse();

        byte[] aad = "proj:1".getBytes(StandardCharsets.UTF_8);
        KeyProvider.WrappedDek dek = provider.issueDataKey("secrets", aad);
        assertThat(dek.plaintextDek()).isEqualTo(mockDek);
        assertThat(provider.unwrapDataKey(dek.kid(), dek.encryptedDek(), aad)).isEqualTo(mockDek);

        // SSRF blocks metadata IP and loopback when private networks disallowed
        assertThatThrownBy(() -> new VaultTransitKeyProvider(
                "http://169.254.169.254:8200", "t", "", "transit", "sdg-key", true))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> new VaultTransitKeyProvider(
                vaultAddr, "t", "", "transit", "sdg-key", false))
                .isInstanceOf(SecurityException.class);
    }

    @Test
    void awsKmsSeparatesSigningAndDataKeyCmksWithEncryptionContextAndSsrfValidation() throws Exception {
        KeyPairGenerator ecGen = KeyPairGenerator.getInstance("EC");
        ecGen.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair ecPair = ecGen.generateKeyPair();
        byte[] dekBytes = new byte[32];
        Arrays.fill(dekBytes, (byte) 0x7E);

        mockServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockServer.createContext("/", ex -> {
            String target = ex.getRequestHeaders().getFirst("X-Amz-Target");
            assertThat(ex.getRequestHeaders().getFirst("Authorization"))
                    .startsWith("AWS4-HMAC-SHA256 Credential=AKIAKMS/");
            JsonNode req = MAPPER.readTree(ex.getRequestBody().readAllBytes());
            byte[] respBody;
            switch (target) {
                case "TrentService.GetPublicKey" -> respBody = MAPPER.writeValueAsBytes(Map.of(
                        "KeyId", req.path("KeyId").asText(),
                        "KeySpec", "ECC_NIST_P256",
                        "PublicKey", Base64.getEncoder().encodeToString(ecPair.getPublic().getEncoded())));
                case "TrentService.Sign" -> {
                    try {
                        byte[] msg = Base64.getDecoder().decode(req.path("Message").asText());
                        Signature sig = Signature.getInstance("SHA256withECDSA");
                        sig.initSign(ecPair.getPrivate());
                        sig.update(msg);
                        respBody = MAPPER.writeValueAsBytes(Map.of(
                                "Signature", Base64.getEncoder().encodeToString(sig.sign())));
                    } catch (GeneralSecurityException e) {
                        throw new IllegalStateException(e);
                    }
                }
                case "TrentService.Verify" -> {
                    try {
                        byte[] msg = Base64.getDecoder().decode(req.path("Message").asText());
                        byte[] sigBytes = Base64.getDecoder().decode(req.path("Signature").asText());
                        Signature verifier = Signature.getInstance("SHA256withECDSA");
                        verifier.initVerify(ecPair.getPublic());
                        verifier.update(msg);
                        boolean valid = verifier.verify(sigBytes);
                        respBody = MAPPER.writeValueAsBytes(Map.of("SignatureValid", valid));
                    } catch (GeneralSecurityException e) {
                        throw new IllegalStateException(e);
                    }
                }
                case "TrentService.GenerateDataKey" -> {
                    assertThat(req.path("KeyId").asText()).isEqualTo("arn:aws:kms:us-east-1:111:key/sym-dek");
                    String aadCtx = req.path("EncryptionContext").path("sdg_aad").asText("");
                    byte[] cipherBlob = ("wrapped:" + aadCtx).getBytes(StandardCharsets.UTF_8);
                    respBody = MAPPER.writeValueAsBytes(Map.of(
                            "KeyId", req.path("KeyId").asText(),
                            "CiphertextBlob", Base64.getEncoder().encodeToString(cipherBlob),
                            "Plaintext", Base64.getEncoder().encodeToString(dekBytes)));
                }
                case "TrentService.Decrypt" -> {
                    assertThat(req.path("KeyId").asText()).isEqualTo("arn:aws:kms:us-east-1:111:key/sym-dek");
                    String blob = new String(Base64.getDecoder().decode(req.path("CiphertextBlob").asText()), StandardCharsets.UTF_8);
                    String aadCtx = req.path("EncryptionContext").path("sdg_aad").asText("");
                    if (!("wrapped:" + aadCtx).equals(blob)) {
                        ex.sendResponseHeaders(400, -1);
                        ex.close();
                        return;
                    }
                    respBody = MAPPER.writeValueAsBytes(Map.of(
                            "KeyId", req.path("KeyId").asText(),
                            "Plaintext", Base64.getEncoder().encodeToString(dekBytes)));
                }
                default -> {
                    ex.sendResponseHeaders(400, -1);
                    ex.close();
                    return;
                }
            }
            ex.sendResponseHeaders(200, respBody.length);
            ex.getResponseBody().write(respBody);
            ex.close();
        });
        mockServer.start();

        String endpoint = "http://127.0.0.1:" + mockServer.getAddress().getPort();
        AwsSigV4Signer.Credentials creds = new AwsSigV4Signer.Credentials("AKIAKMS", "SECRETKMS", null);
        AwsKmsKeyProvider kms = new AwsKmsKeyProvider(
                "us-east-1", creds,
                "arn:aws:kms:us-east-1:111:key/asym-sign",
                "arn:aws:kms:us-east-1:111:key/sym-dek",
                endpoint, true);

        KeyProvider.SigningKey active = kms.activeSigningKey("compliance-attestation");
        assertThat(active.alg()).isEqualTo("ES256");
        assertThat(active.publicJwk().kty()).isEqualTo("EC");
        assertThat(active.publicJwk().crv()).isEqualTo("P-256");

        byte[] msg = "kms-attestation-payload".getBytes(StandardCharsets.UTF_8);
        byte[] p1363Sig = kms.sign(active.kid(), msg);
        assertThat(p1363Sig).hasSize(64);
        assertThat(kms.verify(active.kid(), msg, p1363Sig)).isTrue();
        assertThat(kms.verify(active.kid(), "tampered".getBytes(StandardCharsets.UTF_8), p1363Sig)).isFalse();

        byte[] aad = "tenant-a".getBytes(StandardCharsets.UTF_8);
        KeyProvider.WrappedDek dek = kms.issueDataKey("secrets", aad);
        assertThat(dek.plaintextDek()).isEqualTo(dekBytes);
        assertThat(kms.unwrapDataKey(dek.kid(), dek.encryptedDek(), aad)).isEqualTo(dekBytes);
        assertThatThrownBy(() -> kms.unwrapDataKey(dek.kid(), dek.encryptedDek(), "wrong".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(IllegalStateException.class);

        // Signing-only KMS fails closed if symmetric dataKeyId is omitted
        AwsKmsKeyProvider signOnly = new AwsKmsKeyProvider(
                "us-east-1", creds, "arn:aws:kms:us-east-1:111:key/asym-sign", "", endpoint, true);
        assertThatThrownBy(() -> signOnly.issueDataKey("secrets", aad))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("dataKeyId");

        // SSRF endpoint validation
        assertThatThrownBy(() -> new AwsKmsKeyProvider(
                "us-east-1", creds, "k1", "k2", "http://169.254.169.254:443", true))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> new AwsKmsKeyProvider(
                "us-east-1", creds, "k1", "k2", endpoint, false))
                .isInstanceOf(SecurityException.class);
    }

    @Test
    void keyProviderFactoryAndServerSecretServiceSupportKeyringAndDynamicDbCredentials() {
        byte[] k1 = new byte[32];
        Arrays.fill(k1, (byte) 1);
        String keyringSpec = "ring-v2=" + Base64.getEncoder().encodeToString(k1);

        SdgProperties props = new SdgProperties(
                "SDG", tempDir.toString(), tempDir.toString(), tempDir.toString(),
                tempDir.toString(), tempDir.toString(),
                true, false, false, true, List.of(), 4, 120, "filesystem",
                null, null, null, null,
                new SdgProperties.SecretProperties(true, List.of("SDG_"), true, tempDir.toString(),
                        "http://127.0.0.1:8200", "tok", "", "us-east-1", "AKIA", "SEC", "", ""),
                ""
        );
        ServerSecretService secretService = new ServerSecretService(props, keyringSpec, _ -> null, null);
        assertThat(secretService.activeEncryptionKeyId()).isEqualTo("ring-v2");
        assertThat(secretService.keyringIds()).containsExactly("ring-v2");
        assertThat(secretService.describeProviders().examples())
                .anyMatch(e -> e.startsWith("vault-db:"))
                .anyMatch(e -> e.startsWith("rds-iam:"));
        var rdsCreds = secretService.resolveDbCredentials("rds-iam:us-east-1/app@db.example:5432");
        assertThat(rdsCreds.username()).isEqualTo("app");
        assertThat(rdsCreds.password()).startsWith("db.example:5432/?Action=connect&DBUser=app&");

        // Factory selects local and fails closed on missing required properties
        KeyProvider local = KeyProviderFactory.create(
                new KeyProviderFactory.KmsConfig("local", "", "", "", "", "transit", "",
                        "us-east-1", "", "", "", "", "", "", true),
                null, secretService);
        assertThat(local).isInstanceOf(LocalEd25519KeyProvider.class);

        assertThatThrownBy(() -> KeyProviderFactory.create(
                new KeyProviderFactory.KmsConfig("jdbc", "", "", "", "", "transit", "",
                        "us-east-1", "", "", "", "", "", "", true),
                null, secretService))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> KeyProviderFactory.create(
                new KeyProviderFactory.KmsConfig("vault-transit", "", "http://127.0.0.1:8200", "", "", "transit", "k",
                        "us-east-1", "", "", "", "", "", "", true),
                null, secretService))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> KeyProviderFactory.create(
                new KeyProviderFactory.KmsConfig("aws-kms", "", "", "", "", "transit", "",
                        "us-east-1", "AKIA", "SEC", "", "", "", "", true),
                null, secretService))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> KeyProviderFactory.create(
                new KeyProviderFactory.KmsConfig("unknown", "", "", "", "", "transit", "",
                        "us-east-1", "", "", "", "", "", "", true),
                null, secretService))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
