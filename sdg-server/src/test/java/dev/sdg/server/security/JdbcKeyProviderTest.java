package dev.sdg.server.security;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import dev.sdg.core.security.KeyProvider;
import dev.sdg.core.security.LocalEd25519KeyProvider;
import dev.sdg.core.security.SecretCipher;
import dev.sdg.server.storage.DistributedLockStore;
import dev.sdg.server.storage.JdbcDistributedLockStore;
import dev.sdg.server.storage.MetaSchemaDdlExporter;
import liquibase.integration.spring.SpringLiquibase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECPoint;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcKeyProviderTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    @Test
    void liquibaseExportsPortableCryptoKeysDdlAcrossAllDialects() throws Exception {
        assertThat(MetaSchemaDdlExporter.REQUIRED_TABLES)
                .hasSize(18)
                .contains("sdg_crypto_keys", "sdg_copy_checkpoints");

        for (String dialect : List.of("postgresql", "mysql", "mssql", "db2", "oracle", "h2")) {
            String ddl = MetaSchemaDdlExporter.exportSql(dialect, null);
            assertThat(ddl)
                    .as("DDL for dialect %s must include sdg_crypto_keys and idx_sdg_ckeys_scope_stat", dialect)
                    .containsIgnoringCase("sdg_crypto_keys")
                    .containsIgnoringCase("idx_sdg_ckeys_scope_stat");
        }
    }

    @Test
    void sharesKeyRingAcrossReplicasEncryptsPrivateKeyAndSyncsRotation() throws Exception {
        try (HikariDataSource ds = createH2WithLiquibase("ckeys_sync")) {
            JdbcClient jdbc = JdbcClient.create(ds);
            TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
            DistributedLockStore lockStore = new JdbcDistributedLockStore(jdbc);
            SecretCipher cipher = SecretCipher.fromKeyMaterial("super-secret-master-key-for-tests");
            MutableClock clock = new MutableClock(1_700_000_000_000L);

            JdbcKeyProvider replica1 = new JdbcKeyProvider(
                    jdbc, tx, lockStore, cipher, JdbcKeyProvider.DEFAULT_SCOPE, null, Duration.ofSeconds(30), clock);
            JdbcKeyProvider replica2 = new JdbcKeyProvider(
                    jdbc, tx, lockStore, cipher, JdbcKeyProvider.DEFAULT_SCOPE, null, Duration.ofSeconds(30), clock);

            String kid1 = replica1.activeSigningKey("compliance-attestation").kid();
            assertThat(replica2.activeSigningKey("compliance-attestation").kid()).isEqualTo(kid1);

            String storedEnc = jdbc.sql("SELECT private_key_enc FROM sdg_crypto_keys WHERE key_id = :kid")
                    .param("kid", kid1)
                    .query(String.class)
                    .single();
            assertThat(storedEnc).startsWith(SecretCipher.PREFIX_V2);

            byte[] payload1 = "replica1-signed-attestation".getBytes(StandardCharsets.UTF_8);
            byte[] sig1 = replica1.sign(kid1, payload1);
            assertThat(replica2.verify(kid1, payload1, sig1)).isTrue();

            // Replica 1 rotates key; Replica 2 still holds 30s cached snapshot
            clock.advanceSeconds(5);
            KeyProvider.SigningKey rotated = replica1.rotateKey();
            String kid2 = rotated.kid();
            assertThat(kid2).isNotEqualTo(kid1);

            // DB clears retired private_key_enc and marks rotated_at
            String retiredPriv = jdbc.sql("SELECT private_key_enc FROM sdg_crypto_keys WHERE key_id = :kid")
                    .param("kid", kid1)
                    .query((rs, _) -> java.util.Optional.ofNullable(rs.getString(1)))
                    .single()
                    .orElse(null);
            Long rotatedAt = jdbc.sql("SELECT rotated_at FROM sdg_crypto_keys WHERE key_id = :kid")
                    .param("kid", kid1)
                    .query(Long.class)
                    .single();
            assertThat(retiredPriv).isNull();
            assertThat(rotatedAt).isNotNull();

            // Unknown-kid verification on Replica 2 forces immediate DB refresh even before TTL expires
            byte[] payload2 = "post-rotation-attestation".getBytes(StandardCharsets.UTF_8);
            byte[] sig2 = replica1.sign(kid2, payload2);
            assertThat(replica2.verify(kid2, payload2, sig2)).isTrue();
            assertThat(replica2.verify(kid1, payload1, sig1)).isTrue();

            List<KeyProvider.PublicJwk> ring2 = replica2.verificationKeys();
            assertThat(ring2).hasSize(2);
            assertThat(ring2.get(0).kid()).isEqualTo(kid2);
            assertThat(ring2.get(0).status()).isEqualTo(KeyProvider.STATUS_ACTIVE);
            assertThat(ring2.get(1).kid()).isEqualTo(kid1);
            assertThat(ring2.get(1).status()).isEqualTo(KeyProvider.STATUS_VERIFY_ONLY);

            // Signing with retired verify-only key fails
            assertThatThrownBy(() -> replica2.sign(kid1, payload1))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("verify-only");

            // Wrong encryption key cannot decrypt active private key from DB
            SecretCipher wrongCipher = SecretCipher.fromKeyMaterial("wrong-master-key");
            assertThatThrownBy(() -> new JdbcKeyProvider(
                    jdbc, tx, lockStore, wrongCipher, JdbcKeyProvider.DEFAULT_SCOPE, null, Duration.ofSeconds(30), clock))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void seedsInitialRingFromMultiKeyPemBundleAndSupportsEcdsaP256Rows(@TempDir Path tempDir) throws Exception {
        Path seedPem = tempDir.resolve("seed-ring.pem");
        LocalEd25519KeyProvider local = LocalEd25519KeyProvider.loadOrGenerate(seedPem);
        String retiredKid = local.activeSigningKey("attestation").kid();
        String activeKid = local.rotateKey().kid();
        byte[] retiredSig = Base64.getDecoder().decode(
                Base64.getEncoder().encodeToString(new byte[64]));
        assertThat(retiredSig).hasSize(64);

        try (HikariDataSource ds = createH2WithLiquibase("ckeys_seed")) {
            JdbcClient jdbc = JdbcClient.create(ds);
            TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
            DistributedLockStore lockStore = new JdbcDistributedLockStore(jdbc);
            SecretCipher cipher = SecretCipher.fromKeyMaterial("seed-encryption-key");

            JdbcKeyProvider seeded = new JdbcKeyProvider(
                    jdbc, tx, lockStore, cipher, JdbcKeyProvider.DEFAULT_SCOPE, seedPem, Duration.ofSeconds(30));

            List<KeyProvider.PublicJwk> keys = seeded.verificationKeys();
            assertThat(keys).hasSize(2);
            assertThat(keys.get(0).kid()).isEqualTo(activeKid);
            assertThat(keys.get(0).status()).isEqualTo(KeyProvider.STATUS_ACTIVE);
            assertThat(keys.get(1).kid()).isEqualTo(retiredKid);
            assertThat(keys.get(1).status()).isEqualTo(KeyProvider.STATUS_VERIFY_ONLY);

            // Also verify ES256 (ECDSA P-256) rows stored in sdg_crypto_keys sign and verify cleanly
            KeyPairGenerator ecGen = KeyPairGenerator.getInstance("EC");
            ecGen.initialize(new ECGenParameterSpec("secp256r1"));
            KeyPair ecPair = ecGen.generateKeyPair();
            ECPublicKey ecPub = (ECPublicKey) ecPair.getPublic();
            ECPoint w = ecPub.getW();
            String x = Base64.getUrlEncoder().withoutPadding().encodeToString(toUnsigned32(w.getAffineX()));
            String y = Base64.getUrlEncoder().withoutPadding().encodeToString(toUnsigned32(w.getAffineY()));
            String canonicalEc = "{\"crv\":\"P-256\",\"kty\":\"EC\",\"x\":\"" + x + "\",\"y\":\"" + y + "\"}";
            String ecKid = Base64.getUrlEncoder().withoutPadding().encodeToString(
                    MessageDigest.getInstance("SHA-256").digest(canonicalEc.getBytes(StandardCharsets.UTF_8)));
            KeyProvider.PublicJwk ecJwk = new KeyProvider.PublicJwk(
                    "EC", "P-256", ecKid, "sig", "ES256", x, y, KeyProvider.STATUS_ACTIVE);
            String ecPrivEnc = cipher.encrypt(
                    Base64.getEncoder().encodeToString(ecPair.getPrivate().getEncoded()),
                    "sdg_crypto_keys:es256-scope:" + ecKid);
            jdbc.sql("""
                    INSERT INTO sdg_crypto_keys
                      (key_id, key_scope, algorithm, key_status, public_jwk_json, private_key_enc, created_at, rotated_at)
                    VALUES
                      (:kid, 'es256-scope', 'ES256', 'active', :jwk, :priv, :createdAt, NULL)
                    """)
                    .param("kid", ecKid)
                    .param("jwk", MAPPER.writeValueAsString(ecJwk))
                    .param("priv", ecPrivEnc)
                    .param("createdAt", System.currentTimeMillis())
                    .update();

            JdbcKeyProvider es256Provider = new JdbcKeyProvider(
                    jdbc, tx, lockStore, cipher, "es256-scope", null, Duration.ofSeconds(30));
            byte[] payload = "es256-attestation-body".getBytes(StandardCharsets.UTF_8);
            byte[] sig = es256Provider.sign(ecKid, payload);
            assertThat(sig).hasSize(64);
            assertThat(es256Provider.verify(ecKid, payload, sig)).isTrue();
            assertThat(es256Provider.verificationKeys()).hasSize(1);
            assertThat(es256Provider.verificationKeys().get(0).alg()).isEqualTo("ES256");
        }
    }

    @Test
    void bootstrapFailsFastWhenLockCannotBeAcquiredAndDatabaseRemainsEmpty() throws Exception {
        try (HikariDataSource ds = createH2WithLiquibase("ckeys_lock")) {
            JdbcClient jdbc = JdbcClient.create(ds);
            TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
            DistributedLockStore deniedLockStore = new DistributedLockStore() {
                @Override
                public boolean tryAcquire(String lockKey, String ownerId, Duration ttl) {
                    return false;
                }

                @Override
                public void release(String lockKey, String ownerId) {}
            };
            Clock fastTimeoutClock = new Clock() {
                private final AtomicLong calls = new AtomicLong();

                @Override
                public ZoneOffset getZone() {
                    return ZoneOffset.UTC;
                }

                @Override
                public Clock withZone(java.time.ZoneId zone) {
                    return this;
                }

                @Override
                public Instant instant() {
                    return Instant.ofEpochMilli(millis());
                }

                @Override
                public long millis() {
                    return calls.getAndIncrement() == 0 ? 1_000L : 10_000L;
                }
            };

            assertThatThrownBy(() -> new JdbcKeyProvider(
                    jdbc, tx, deniedLockStore, SecretCipher.noop(),
                    JdbcKeyProvider.DEFAULT_SCOPE, null, Duration.ofSeconds(30), fastTimeoutClock))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("bootstrap lock");

            Integer rowCount = jdbc.sql("SELECT COUNT(*) FROM sdg_crypto_keys")
                    .query(Integer.class)
                    .single();
            assertThat(rowCount).isZero();
        }
    }

    @Test
    void issuesAndUnwrapsDataKeysWithKeyringRotationAndFailsClosedWhenSecretCipherDisabled() throws Exception {
        try (HikariDataSource ds = createH2WithLiquibase("ckeys_dek")) {
            JdbcClient jdbc = JdbcClient.create(ds);
            TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
            DistributedLockStore lockStore = new JdbcDistributedLockStore(jdbc);

            byte[] key1 = new byte[32];
            byte[] key2 = new byte[32];
            for (int i = 0; i < 32; i++) {
                key1[i] = (byte) (i + 11);
                key2[i] = (byte) (i + 71);
            }
            SecretCipher ring1 = SecretCipher.fromKeyring("dek-v1", java.util.Map.of("dek-v1", key1));
            JdbcKeyProvider kp1 = new JdbcKeyProvider(jdbc, tx, lockStore, ring1, null);

            byte[] aad = "proj-a:run-1".getBytes(StandardCharsets.UTF_8);
            KeyProvider.WrappedDek wrapped = kp1.issueDataKey("secrets", aad);
            assertThat(wrapped.kid()).isEqualTo("dek-v1");
            assertThat(wrapped.plaintextDek()).hasSize(32);
            assertThat(kp1.unwrapDataKey(wrapped.kid(), wrapped.encryptedDek(), aad))
                    .isEqualTo(wrapped.plaintextDek());

            // Keyring rotation retains old key for unwrap while issuing new DEKs under dek-v2
            SecretCipher ring2 = SecretCipher.fromKeyring("dek-v2", java.util.Map.of("dek-v1", key1, "dek-v2", key2));
            JdbcKeyProvider kp2 = new JdbcKeyProvider(jdbc, tx, lockStore, ring2, null);
            assertThat(kp2.unwrapDataKey("dek-v1", wrapped.encryptedDek(), aad))
                    .isEqualTo(wrapped.plaintextDek());
            assertThat(kp2.issueDataKey("secrets", aad).kid()).isEqualTo("dek-v2");

            // Wrong AAD or mismatched kid rejected
            assertThatThrownBy(() -> kp2.unwrapDataKey("dek-v1", wrapped.encryptedDek(), "bad".getBytes(StandardCharsets.UTF_8)))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> kp2.unwrapDataKey("dek-v2", wrapped.encryptedDek(), aad))
                    .isInstanceOf(IllegalArgumentException.class);

            // Fail closed when SecretCipher is noop()
            try (HikariDataSource noopDs = createH2WithLiquibase("ckeys_dek_noop")) {
                JdbcClient noopJdbc = JdbcClient.create(noopDs);
                TransactionTemplate noopTx = new TransactionTemplate(new DataSourceTransactionManager(noopDs));
                DistributedLockStore noopLocks = new JdbcDistributedLockStore(noopJdbc);
                JdbcKeyProvider noopProvider = new JdbcKeyProvider(noopJdbc, noopTx, noopLocks, SecretCipher.noop(), null);
                assertThatThrownBy(() -> noopProvider.issueDataKey("secrets", aad))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("SDG_ENCRYPTION_KEY");
                assertThatThrownBy(() -> noopProvider.unwrapDataKey("dek-v1", wrapped.encryptedDek(), aad))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("SDG_ENCRYPTION_KEY");
            }
        }
    }

    private static byte[] toUnsigned32(BigInteger value) {
        byte[] raw = value.toByteArray();
        if (raw.length == 32) {
            return raw;
        }
        byte[] out = new byte[32];
        if (raw.length > 32) {
            System.arraycopy(raw, raw.length - 32, out, 0, 32);
        } else {
            System.arraycopy(raw, 0, out, 32 - raw.length, raw.length);
        }
        return out;
    }

    private static HikariDataSource createH2WithLiquibase(String name) throws Exception {
        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl("jdbc:h2:mem:" + name + "_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        hc.setUsername("sa");
        hc.setPassword("");
        HikariDataSource ds = new HikariDataSource(hc);
        try {
            SpringLiquibase liquibase = new SpringLiquibase();
            liquibase.setDataSource(ds);
            liquibase.setResourceLoader(new DefaultResourceLoader());
            liquibase.setChangeLog("classpath:db/changelog/db.changelog-master.yaml");
            liquibase.setShouldRun(true);
            liquibase.afterPropertiesSet();
            return ds;
        } catch (Exception e) {
            ds.close();
            throw e;
        }
    }

    private static final class MutableClock extends Clock {
        private final AtomicLong millis;

        private MutableClock(long initialMillis) {
            this.millis = new AtomicLong(initialMillis);
        }

        void advanceSeconds(long seconds) {
            millis.addAndGet(seconds * 1_000L);
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis.get());
        }

        @Override
        public long millis() {
            return millis.get();
        }
    }
}
