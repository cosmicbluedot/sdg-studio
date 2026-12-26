package dev.sdg.server.compliance;

import dev.sdg.core.config.MaskingConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.DataMasker;
import dev.sdg.core.profiler.StatisticalProfile;
import dev.sdg.core.security.EcdsaP256KeySupport;
import dev.sdg.core.security.KeyProvider;
import dev.sdg.core.security.LocalEd25519KeyProvider;
import dev.sdg.core.stats.ZcdpBudgetLedger;
import dev.sdg.exporters.ExportFormat;
import dev.sdg.server.ApiDtos;
import dev.sdg.server.DriverManagementService;
import dev.sdg.server.GenerationJobService;
import dev.sdg.server.LiveDatabaseService;
import dev.sdg.server.SdgProperties;
import dev.sdg.server.WorkspaceService;
import dev.sdg.server.jobs.CopyMaskOrchestrator;
import dev.sdg.server.jobs.GenerationOrchestrator;
import dev.sdg.server.jobs.RunEventBroadcaster;
import dev.sdg.server.security.AuthorizationService;
import dev.sdg.server.security.InMemorySecurityRepository;
import dev.sdg.server.security.JwksController;
import dev.sdg.server.security.ServerSecretService;
import dev.sdg.server.storage.FilesystemArtifactStore;
import dev.sdg.server.storage.FilesystemIdempotencyStore;
import dev.sdg.server.storage.FilesystemRunStore;
import dev.sdg.server.storage.FilesystemWorkspaceStore;
import dev.sdg.server.storage.LoggingAuditStore;
import dev.sdg.server.storage.RunRecord;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.ResponseEntity;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.PublicKey;
import java.security.Signature;
import java.time.Instant;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ComplianceAttestationVerificationTest {

    @TempDir
    Path tempDir;

    private final JsonMapper canonicalMapper = JsonMapper.builder()
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
            .build();

    private FilesystemRunStore runStore;
    private RunEventBroadcaster broadcaster;
    private WorkspaceService workspaceService;
    private GenerationJobService jobService;
    private LocalEd25519KeyProvider keyProvider;
    private ComplianceAttestationService attestationService;

    @BeforeEach
    void setUp() throws Exception {
        SdgProperties props = new SdgProperties(
                "SDG Studio",
                tempDir.resolve("workspaces").toString(),
                tempDir.resolve("drivers").toString(),
                tempDir.resolve("output").toString(),
                tempDir.resolve("runs").toString(),
                tempDir.resolve("examples").toString(),
                true, true, false, true, List.of(), 4, 120, "filesystem",
                null, new SdgProperties.AuthProperties("none", null), null);
        FilesystemWorkspaceStore wsStore = new FilesystemWorkspaceStore(props);
        FilesystemArtifactStore artifactStore = new FilesystemArtifactStore(props);
        runStore = new FilesystemRunStore(artifactStore);
        LoggingAuditStore auditStore = new LoggingAuditStore();
        InMemorySecurityRepository secRepo = new InMemorySecurityRepository();
        AuthorizationService authz = new AuthorizationService(props, secRepo, auditStore);
        ServerSecretService secrets = new ServerSecretService(props);
        LiveDatabaseService liveDb = new LiveDatabaseService(secrets);
        DriverManagementService driverMgmt = new DriverManagementService(props);
        ApplicationEventPublisher publisher = event -> {};

        workspaceService = new WorkspaceService(props, wsStore, auditStore, secRepo, authz, liveDb, driverMgmt, publisher);
        broadcaster = new RunEventBroadcaster(null, runStore, publisher, props, secrets);
        GenerationOrchestrator genOrch = new GenerationOrchestrator(workspaceService, runStore, broadcaster, props, secrets);
        CopyMaskOrchestrator maskOrch = new CopyMaskOrchestrator(workspaceService, runStore, broadcaster, props, secrets);
        jobService = new GenerationJobService(
                workspaceService, runStore, auditStore, new FilesystemIdempotencyStore(artifactStore), authz,
                broadcaster, genOrch, maskOrch, props, new SimpleMeterRegistry());
        keyProvider = LocalEd25519KeyProvider.ephemeral();
        attestationService = new ComplianceAttestationService(jobService, workspaceService, keyProvider);

        workspaceService.createWorkspace(new ApiDtos.CreateWorkspaceRequest("verify-proj", DialectType.POSTGRESQL, 7L, 5));
    }

    @AfterEach
    void tearDown() {
        if (broadcaster != null) broadcaster.shutdown();
    }

    @Test
    @SuppressWarnings("unchecked")
    void verifiesEd25519SignatureOfflineAndAcrossKeyOrderAndKeyRotation() throws Exception {
        registerSyntheticRun("run-rot-1");
        Map<String, Object> cert1 = attestationService.buildRunAttestation("run-rot-1");
        Map<String, Object> integrity1 = (Map<String, Object>) cert1.get("integrity");
        String kid1 = (String) integrity1.get("kid");

        assertThat(attestationService.verifyAttestation(cert1)).isTrue();

        // Key-order independence: reverse key insertion order still verifies identically
        List<String> reversedKeys = new java.util.ArrayList<>(cert1.keySet());
        Collections.reverse(reversedKeys);
        Map<String, Object> reordered = new LinkedHashMap<>();
        for (String k : reversedKeys) reordered.put(k, cert1.get(k));
        assertThat(attestationService.verifyAttestation(reordered)).isTrue();

        // Independent offline JCA Ed25519 verification using JWK 'x'
        KeyProvider.PublicJwk jwk1 = keyProvider.verificationKeys().stream()
                .filter(k -> kid1.equals(k.kid())).findFirst().orElseThrow();
        Map<String, Object> bodyOnly = new LinkedHashMap<>(cert1);
        bodyOnly.remove("integrity");
        byte[] canonicalBytes = canonicalMapper.writeValueAsString(bodyOnly).getBytes(StandardCharsets.UTF_8);
        byte[] sigBytes = Base64.getUrlDecoder().decode((String) integrity1.get("signature"));

        PublicKey pubKey = LocalEd25519KeyProvider.publicKeyFromBase64UrlX(jwk1.x());
        Signature jcaVerifier = Signature.getInstance("Ed25519");
        jcaVerifier.initVerify(pubKey);
        jcaVerifier.update(canonicalBytes);
        assertThat(jcaVerifier.verify(sigBytes)).isTrue();

        // Rotate signing key: old cert1 STILL verifies via verify-only key, new cert2 uses new kid
        KeyProvider.SigningKey rotatedKey = keyProvider.rotateKey();
        assertThat(rotatedKey.kid()).isNotEqualTo(kid1);
        assertThat(attestationService.verifyAttestation(cert1)).isTrue();

        registerSyntheticRun("run-rot-2");
        Map<String, Object> cert2 = attestationService.buildRunAttestation("run-rot-2");
        Map<String, Object> integrity2 = (Map<String, Object>) cert2.get("integrity");
        assertThat(integrity2.get("kid")).isEqualTo(rotatedKey.kid());
        assertThat(attestationService.verifyAttestation(cert2)).isTrue();
    }

    @Test
    @SuppressWarnings("unchecked")
    void rejectsTamperedPayloadHashSignatureKidAlgorithmOrMissingIntegrity() throws Exception {
        registerSyntheticRun("run-tamper-1");
        Map<String, Object> valid = attestationService.buildRunAttestation("run-tamper-1");
        assertThat(attestationService.verifyAttestation(valid)).isTrue();

        // 1. Mutated body field
        Map<String, Object> tamperedBody = deepCopy(valid);
        tamperedBody.put("rowsEmitted", 999_999L);
        assertThat(attestationService.verifyAttestation(tamperedBody)).isFalse();

        // 2. Mutated canonicalSha256
        Map<String, Object> tamperedSha = deepCopy(valid);
        ((Map<String, Object>) tamperedSha.get("integrity")).put("canonicalSha256", "0".repeat(64));
        assertThat(attestationService.verifyAttestation(tamperedSha)).isFalse();

        // 3. Mutated signature bytes
        Map<String, Object> tamperedSig = deepCopy(valid);
        Map<String, Object> sigInt = (Map<String, Object>) tamperedSig.get("integrity");
        byte[] rawSig = Base64.getUrlDecoder().decode((String) sigInt.get("signature"));
        rawSig[0] ^= (byte) 0xFF;
        sigInt.put("signature", Base64.getUrlEncoder().withoutPadding().encodeToString(rawSig));
        assertThat(attestationService.verifyAttestation(tamperedSig)).isFalse();

        // 4. Malformed Base64URL signature
        Map<String, Object> badB64 = deepCopy(valid);
        ((Map<String, Object>) badB64.get("integrity")).put("signature", "%%%invalid%%%");
        assertThat(attestationService.verifyAttestation(badB64)).isFalse();

        // 5. Unknown kid
        Map<String, Object> unknownKid = deepCopy(valid);
        ((Map<String, Object>) unknownKid.get("integrity")).put("kid", "nonexistent-kid");
        assertThat(attestationService.verifyAttestation(unknownKid)).isFalse();

        // 6. Downgraded algorithm
        Map<String, Object> downgradedAlg = deepCopy(valid);
        ((Map<String, Object>) downgradedAlg.get("integrity")).put("algorithm", "HMAC-SHA256");
        assertThat(attestationService.verifyAttestation(downgradedAlg)).isFalse();

        // 7. Missing integrity / null cert
        Map<String, Object> missingIntegrity = deepCopy(valid);
        missingIntegrity.remove("integrity");
        assertThat(attestationService.verifyAttestation(missingIntegrity)).isFalse();
        assertThat(attestationService.verifyAttestation(null)).isFalse();
    }

    @Test
    void distinguishesReversibleFpePseudonymizationFromHmacSyntheticAndZcdpAnonymization() throws Exception {
        // 1. Reversible FPE Copy & Mask -> PSEUDONYMIZED_REVERSIBLE_FPE (NEVER anonymized!)
        configureMasking(Map.of("customers", Map.of("ssn", DataMasker.MaskStrategy.FPE_SSN)));
        registerCopyMaskRun("run-fpe-1");
        Map<String, Object> fpeCert = attestationService.buildRunAttestation("run-fpe-1");
        assertThat(fpeCert.get("protectionClassification"))
                .isEqualTo(ComplianceAttestationService.CLASSIFICATION_PSEUDONYMIZED_REVERSIBLE_FPE)
                .isNotEqualTo(ComplianceAttestationService.CLASSIFICATION_ANONYMIZED_ZCDP_PROFILE);
        assertThat(String.valueOf(fpeCert.get("protectionPostureNotice")))
                .contains("NOT equivalent to irreversible GDPR/HIPAA anonymization");

        // 2. Non-FPE HMAC Copy & Mask -> PSEUDONYMIZED_HMAC
        configureMasking(Map.of("customers", Map.of("email", DataMasker.MaskStrategy.EMAIL)));
        registerCopyMaskRun("run-hmac-1");
        Map<String, Object> hmacCert = attestationService.buildRunAttestation("run-hmac-1");
        assertThat(hmacCert.get("protectionClassification"))
                .isEqualTo(ComplianceAttestationService.CLASSIFICATION_PSEUDONYMIZED_HMAC);

        // 3. Pure Synthetic Generation -> SYNTHETIC_GENERATED
        registerSyntheticRun("run-synth-cls");
        Map<String, Object> synthCert = attestationService.buildRunAttestation("run-synth-cls");
        assertThat(synthCert.get("protectionClassification"))
                .isEqualTo(ComplianceAttestationService.CLASSIFICATION_SYNTHETIC_GENERATED);

        // 4. Verified DP + k-anonymity + PII-suppressed profile with server receipt -> ANONYMIZED_ZCDP_PROFILE
        StatisticalProfile.PrivacyProfileEnvelope serverEnv =
                StatisticalProfile.PrivacyProfileEnvelope.serverEnforcedZcdp(
                        ZcdpBudgetLedger.fromEpsilon(1.0).receipt());
        StatisticalProfile zcdpProfile = new StatisticalProfile(
                1, Instant.now().toString(), "JDBC", "POSTGRESQL",
                new StatisticalProfile.PrivacySettings(true, 1.0, 10, 20, 5000, true, 42L),
                List.of(), List.of(), List.of(), serverEnv);
        Map<String, Object> zcdpCert = attestationService.buildProfileAttestation("verify-proj", zcdpProfile);
        assertThat(zcdpCert.get("protectionClassification"))
                .isEqualTo(ComplianceAttestationService.CLASSIFICATION_ANONYMIZED_ZCDP_PROFILE);
        assertThat(attestationService.verifyAttestation(zcdpCert)).isTrue();

        // 5. Client self-attested zCDP profile -> CLIENT_SELF_ATTESTED_ZCDP (unsigned)
        StatisticalProfile selfAttested = new StatisticalProfile(
                1, Instant.now().toString(), "BROWSER_WASM", "DUCKDB",
                new StatisticalProfile.PrivacySettings(true, 1.0, 10, 20, 5000, true, 42L),
                List.of(), List.of(), List.of(),
                new StatisticalProfile.PrivacyProfileEnvelope(
                        StatisticalProfile.PrivacyTrustTier.CLIENT_SELF_ATTESTED_ZCDP,
                        ZcdpBudgetLedger.fromEpsilon(1.0).receipt(), null));
        Map<String, Object> selfCert = attestationService.buildProfileAttestation("verify-proj", selfAttested);
        assertThat(selfCert.get("protectionClassification"))
                .isEqualTo(ComplianceAttestationService.CLASSIFICATION_CLIENT_SELF_ATTESTED_ZCDP);
        assertThat(attestationService.verifyAttestation(selfCert)).isFalse();

        // 6. Unverified / non-DP / unsuppressed / client-imported / legacy null-envelope profiles -> UNVERIFIED_CLIENT_IMPORT
        StatisticalProfile noDp = new StatisticalProfile(
                1, Instant.now().toString(), "CSV", "POSTGRESQL",
                StatisticalProfile.PrivacySettings.defaults(), List.of(), List.of(), List.of(),
                StatisticalProfile.PrivacyProfileEnvelope.nonDpSummary());
        StatisticalProfile clientImport = new StatisticalProfile(
                1, Instant.now().toString(), "CLIENT_IMPORT", "POSTGRESQL",
                new StatisticalProfile.PrivacySettings(true, 1.0, 10, 20, 5000, true, 42L),
                List.of(), List.of(), List.of(), serverEnv);
        StatisticalProfile unsuppressed = new StatisticalProfile(
                1, Instant.now().toString(), "JDBC", "POSTGRESQL",
                new StatisticalProfile.PrivacySettings(true, 1.0, 10, 20, 5000, false, 42L),
                List.of(), List.of(), List.of(), serverEnv);
        StatisticalProfile legacyNullEnv = new StatisticalProfile(
                1, Instant.now().toString(), "JDBC", "POSTGRESQL",
                new StatisticalProfile.PrivacySettings(true, 1.0, 10, 20, 5000, true, 42L),
                List.of(), List.of(), List.of());

        for (StatisticalProfile p : List.of(noDp, clientImport, unsuppressed, legacyNullEnv)) {
            Map<String, Object> unverifiedCert = attestationService.buildProfileAttestation("verify-proj", p);
            assertThat(unverifiedCert.get("protectionClassification"))
                    .isEqualTo(ComplianceAttestationService.CLASSIFICATION_UNVERIFIED_CLIENT_IMPORT);
            assertThat(attestationService.verifyAttestation(unverifiedCert)).isFalse();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void signsAndVerifiesEs256AttestationViaJwksAndRejectsAlgorithmConfusion() throws Exception {
        KeyPair p256Pair = EcdsaP256KeySupport.generateKeyPair();
        KeyProvider.PublicJwk es256Jwk = EcdsaP256KeySupport.toPublicJwk(p256Pair.getPublic(), KeyProvider.STATUS_ACTIVE);
        assertThat(es256Jwk.kty()).isEqualTo("EC");
        assertThat(es256Jwk.crv()).isEqualTo("P-256");
        assertThat(es256Jwk.alg()).isEqualTo("ES256");
        assertThat(es256Jwk.kid()).isEqualTo(EcdsaP256KeySupport.computeJwkThumbprint(es256Jwk.x(), es256Jwk.y()));

        KeyProvider es256Provider = new KeyProvider() {
            @Override
            public SigningKey activeSigningKey(String scope) {
                return new SigningKey(es256Jwk.kid(), "ES256", es256Jwk);
            }

            @Override
            public List<PublicJwk> verificationKeys() {
                return List.of(es256Jwk);
            }

            @Override
            public byte[] sign(String kid, byte[] canonicalBytes) {
                if (!es256Jwk.kid().equals(kid)) throw new IllegalArgumentException("Unknown kid: " + kid);
                return EcdsaP256KeySupport.sign(p256Pair.getPrivate(), canonicalBytes);
            }

            @Override
            public boolean verify(String kid, byte[] canonicalBytes, byte[] signature) {
                if (!es256Jwk.kid().equals(kid)) return false;
                return EcdsaP256KeySupport.verify(p256Pair.getPublic(), canonicalBytes, signature);
            }
        };

        ComplianceAttestationService es256Service = new ComplianceAttestationService(jobService, workspaceService, es256Provider);
        registerSyntheticRun("run-es256-1");
        Map<String, Object> es256Cert = es256Service.buildRunAttestation("run-es256-1");
        Map<String, Object> integrity = (Map<String, Object>) es256Cert.get("integrity");
        assertThat(integrity.get("algorithm")).isEqualTo("ES256");
        assertThat(integrity.get("kid")).isEqualTo(es256Jwk.kid());
        assertThat(es256Service.verifyAttestation(es256Cert)).isTrue();

        // JwksController exports EC P-256 JWK with x, y, and ES256 alg; verify offline via JWK coordinates
        ResponseEntity<Map<String, Object>> jwksResp = new JwksController(es256Provider).jwks();
        List<KeyProvider.PublicJwk> keys = (List<KeyProvider.PublicJwk>) jwksResp.getBody().get("keys");
        assertThat(keys).hasSize(1);
        KeyProvider.PublicJwk published = keys.get(0);
        assertThat(published).isEqualTo(es256Jwk);

        Map<String, Object> bodyOnly = new LinkedHashMap<>(es256Cert);
        bodyOnly.remove("integrity");
        byte[] canonicalBytes = canonicalMapper.writeValueAsString(bodyOnly).getBytes(StandardCharsets.UTF_8);
        byte[] sigBytes = Base64.getUrlDecoder().decode((String) integrity.get("signature"));
        assertThat(sigBytes).hasSize(64);

        PublicKey reconstructed = EcdsaP256KeySupport.publicKeyFromBase64Url(published.x(), published.y());
        Signature verifier = Signature.getInstance("SHA256withECDSAinP1363Format");
        verifier.initVerify(reconstructed);
        verifier.update(canonicalBytes);
        assertThat(verifier.verify(sigBytes)).isTrue();

        // Algorithm confusion rejections:
        // 1. ES256 cert claiming EdDSA against EC/P-256 JWK -> rejected
        Map<String, Object> es256ClaimingEdDsa = deepCopy(es256Cert);
        ((Map<String, Object>) es256ClaimingEdDsa.get("integrity")).put("algorithm", "EdDSA");
        assertThat(es256Service.verifyAttestation(es256ClaimingEdDsa)).isFalse();

        // 2. EdDSA cert claiming ES256 against OKP/Ed25519 JWK -> rejected
        Map<String, Object> edCert = attestationService.buildRunAttestation("run-es256-1");
        Map<String, Object> edClaimingEs256 = deepCopy(edCert);
        ((Map<String, Object>) edClaimingEs256.get("integrity")).put("algorithm", "ES256");
        assertThat(attestationService.verifyAttestation(edClaimingEs256)).isFalse();

        // 3. Mismatched JWK kty/crv binding (alg=ES256 with kty=OKP) -> rejected even if provider verify returns true
        KeyProvider mismatchedJwkProvider = new KeyProvider() {
            private final PublicJwk badJwk = new PublicJwk("OKP", "P-256", es256Jwk.kid(), "sig", "ES256", es256Jwk.x(), es256Jwk.y(), STATUS_ACTIVE);

            @Override public SigningKey activeSigningKey(String scope) { return new SigningKey(badJwk.kid(), "ES256", badJwk); }
            @Override public List<PublicJwk> verificationKeys() { return List.of(badJwk); }
            @Override public byte[] sign(String kid, byte[] bytes) { return new byte[64]; }
            @Override public boolean verify(String kid, byte[] bytes, byte[] sig) { return true; }
        };
        assertThat(new ComplianceAttestationService(jobService, workspaceService, mismatchedJwkProvider)
                .verifyAttestation(es256Cert)).isFalse();
    }

    @Test
    void rejectsUnsupportedSigningAlgorithmInSeal() throws Exception {
        registerSyntheticRun("run-bad-alg");
        KeyProvider unsupportedAlgProvider = new KeyProvider() {
            private final PublicJwk jwk = new PublicJwk("RSA", null, "rsa-kid", "sig", "RS256", "n", null, STATUS_ACTIVE);
            @Override public SigningKey activeSigningKey(String scope) { return new SigningKey("rsa-kid", "RS256", jwk); }
            @Override public List<PublicJwk> verificationKeys() { return List.of(jwk); }
            @Override public byte[] sign(String kid, byte[] canonicalBytes) { return new byte[]{1, 2, 3}; }
            @Override public boolean verify(String kid, byte[] canonicalBytes, byte[] signature) { return true; }
        };
        assertThatThrownBy(() -> new ComplianceAttestationService(jobService, workspaceService, unsupportedAlgProvider)
                .buildRunAttestation("run-bad-alg"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("RS256");
    }

    private void configureMasking(Map<String, Map<String, DataMasker.MaskStrategy>> tables) throws Exception {
        ProjectConfig cfg = workspaceService.getConfig("verify-proj");
        MaskingConfig masking = new MaskingConfig();
        masking.setTables(tables);
        cfg.setMasking(masking);
        workspaceService.saveConfig("verify-proj", cfg);
    }

    private void registerSyntheticRun(String runId) throws Exception {
        RunRecord r = new RunRecord(runId, "verify-proj", List.of(ExportFormat.SQL),
                runStore.allocateOutputDir("verify-proj", runId), Instant.parse("2026-06-01T10:00:00Z"));
        r.setStatus("COMPLETED");
        r.rowsEmitted().set(100L);
        runStore.register(r);
    }

    private void registerCopyMaskRun(String runId) throws Exception {
        RunRecord r = new RunRecord(runId, "verify-proj", List.of(ExportFormat.JDBC),
                runStore.allocateOutputDir("verify-proj", runId), Instant.parse("2026-06-01T10:00:00Z"));
        r.setStatus("COMPLETED");
        r.rowsEmitted().set(50L);
        r.setCopyMaskAudit(new ApiDtos.CopyMaskAudit(
                50L, 50L, 0L, 500L, 100.0, 1, MaskingConfig.FkHandlingMode.FK_COHERENT,
                Map.of("customers", 50L), List.of("customers.ssn"), List.of(), null));
        runStore.register(r);
    }

    @Test
    @SuppressWarnings("unchecked")
    void rejectsDeserializedClientSelfAttestedProfilesWithInvalidEpsilonOrKAnonymity() throws Exception {
        List<String> invalidPrivacyJsonPayloads = List.of(
                "{\"differentialPrivacyEnabled\":true,\"epsilon\":0,\"kAnonymityThreshold\":10,\"suppressPiiHistograms\":true}",
                "{\"differentialPrivacyEnabled\":true,\"epsilon\":-1,\"kAnonymityThreshold\":10,\"suppressPiiHistograms\":true}",
                "{\"differentialPrivacyEnabled\":true,\"epsilon\":\"NaN\",\"kAnonymityThreshold\":10,\"suppressPiiHistograms\":true}",
                "{\"differentialPrivacyEnabled\":true,\"epsilon\":\"Infinity\",\"kAnonymityThreshold\":10,\"suppressPiiHistograms\":true}",
                "{\"differentialPrivacyEnabled\":true,\"epsilon\":\"-Infinity\",\"kAnonymityThreshold\":10,\"suppressPiiHistograms\":true}",
                "{\"differentialPrivacyEnabled\":true,\"epsilon\":null,\"kAnonymityThreshold\":10,\"suppressPiiHistograms\":true}",
                "{\"differentialPrivacyEnabled\":true,\"kAnonymityThreshold\":10,\"suppressPiiHistograms\":true}",
                "{\"differentialPrivacyEnabled\":true,\"epsilon\":1.5,\"kAnonymityThreshold\":0,\"suppressPiiHistograms\":true}",
                "{\"differentialPrivacyEnabled\":true,\"epsilon\":1.5,\"kAnonymityThreshold\":-5,\"suppressPiiHistograms\":true}",
                "{\"differentialPrivacyEnabled\":true,\"epsilon\":1.5,\"kAnonymityThreshold\":1,\"suppressPiiHistograms\":true}"
        );
        for (String privacyJson : invalidPrivacyJsonPayloads) {
            String profileJson = """
                    {
                      "schemaVersion": 1,
                      "sourceKind": "BROWSER_WASM",
                      "dialect": "DUCKDB",
                      "privacy": %s,
                      "privacyEnvelope": {
                        "trustTier": "CLIENT_SELF_ATTESTED_ZCDP",
                        "algorithmVersion": "zcdp-cks20-v1"
                      },
                      "tables": [],
                      "piiFindings": []
                    }
                    """.formatted(privacyJson);
            StatisticalProfile parsed = StatisticalProfile.fromJson(profileJson);
            StatisticalProfile clamped = StatisticalProfile.clampUntrustedImport(parsed);
            assertThat(clamped.privacyEnvelope().trustTier())
                    .as("clampUntrustedImport for %s", privacyJson)
                    .isEqualTo(StatisticalProfile.PrivacyTrustTier.UNVERIFIED_CLIENT_IMPORT);

            Map<String, Object> cert = attestationService.buildProfileAttestation("verify-proj", parsed);
            assertThat(cert.get("protectionClassification"))
                    .as("classifyProfileProtection for %s", privacyJson)
                    .isEqualTo(ComplianceAttestationService.CLASSIFICATION_UNVERIFIED_CLIENT_IMPORT);
            assertThat(((Map<String, Object>) cert.get("integrity")).get("signed")).isEqualTo(false);
            assertThat(attestationService.verifyAttestation(cert)).isFalse();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> deepCopy(Map<String, Object> cert) {
        Map<String, Object> copy = new LinkedHashMap<>(cert);
        if (cert.get("integrity") instanceof Map<?, ?> integrity) {
            copy.put("integrity", new LinkedHashMap<>((Map<String, Object>) integrity));
        }
        return copy;
    }
}
