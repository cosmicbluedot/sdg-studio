package dev.sdg.server;

import dev.sdg.core.security.KeyProvider;
import dev.sdg.core.security.LocalEd25519KeyProvider;
import dev.sdg.core.security.SecretCipher;
import dev.sdg.server.security.JdbcKeyProvider;
import dev.sdg.server.storage.AuditChainHasher;
import dev.sdg.server.storage.AuditSiemFormatter;
import dev.sdg.server.storage.AuditStore;
import dev.sdg.server.storage.JdbcAuditStore;
import dev.sdg.server.storage.JdbcDistributedLockStore;
import dev.sdg.server.storage.LoggingAuditStore;
import dev.sdg.server.storage.MetaSchemaDdlExporter;
import liquibase.integration.spring.SpringLiquibase;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AuditChainAndSiemTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    @Test
    void jdbcAuditChainAppendsContiguouslySignsCheckpointsDetectsTamperingAndExportsSiem() throws Exception {
        String url = "jdbc:h2:mem:audit_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
        DriverManagerDataSource ds = new DriverManagerDataSource(url, "sa", "");
        SpringLiquibase lb = new SpringLiquibase();
        lb.setDataSource(ds);
        lb.setResourceLoader(new DefaultResourceLoader());
        lb.setChangeLog("classpath:" + MetaSchemaDdlExporter.MASTER_CHANGELOG);
        lb.afterPropertiesSet();

        JdbcClient jdbc = JdbcClient.create(ds);
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        JdbcDistributedLockStore locks = new JdbcDistributedLockStore(jdbc);
        JdbcKeyProvider kp = new JdbcKeyProvider(jdbc, tx, locks, SecretCipher.noop(), "");

        JdbcAuditStore replicaA = new JdbcAuditStore(jdbc, tx, locks, false, true, 2);
        JdbcAuditStore replicaB = new JdbcAuditStore(jdbc, tx, locks, false, true, 2);
        replicaA.attachKeyProvider(kp);
        replicaB.attachKeyProvider(kp);

        replicaA.record("u1", "alice@corp.io", "PROJECT_CREATE", "p1", null, Map.of("v", 1));
        replicaB.record("u2", "bob@corp.io", "ACCESS_DENIED", "p1", "prod", Map.of("perm", "DELETE"));
        replicaA.record("u3", "carol@corp.io", "RUN_GENERATE_COMPLETED", "p1", null, Map.of("rows", 50));
        replicaB.record("u4", "dave@corp.io", "RUN_REJECTED", "p1", null, Map.of("reason", "window"));

        List<AuditStore.AuditChainEntry> entries = replicaA.listChainEntries(null, 100);
        assertThat(entries).hasSize(4);
        assertThat(entries).extracting(AuditStore.AuditChainEntry::seqNo).containsExactly(1L, 2L, 3L, 4L);
        assertThat(entries.get(0).prevHash()).isEqualTo(AuditChainHasher.GENESIS_PREV_HASH);
        assertThat(entries.get(1).prevHash()).isEqualTo(entries.get(0).entryHash());
        assertThat(entries.get(1).checkpointSig()).isNotBlank();
        assertThat(entries.get(3).checkpointSig()).isNotBlank();

        // Key rotation preserves verification of older checkpoints
        kp.rotateKey();
        AuditStore.AuditVerificationResult verified = replicaA.verifyChain();
        assertThat(verified.valid()).isTrue();
        assertThat(verified.entriesChecked()).isEqualTo(4L);
        assertThat(verified.checkpointsVerified()).isEqualTo(2);
        assertThat(verified.latestSeqNo()).isEqualTo(4L);

        // OCSF v1.1 & ArcSight CEF exports
        String ocsfJson = AuditSiemFormatter.formatExport("ocsf", entries, MAPPER);
        JsonNode ocsfArr = MAPPER.readTree(ocsfJson);
        assertThat(ocsfArr.isArray()).isTrue();
        assertThat(ocsfArr.get(1).get("class_uid").asInt()).isEqualTo(AuditSiemFormatter.OCSF_AUTHENTICATION);
        assertThat(ocsfArr.get(1).get("severity_id").asInt()).isEqualTo(AuditSiemFormatter.SEV_HIGH);
        assertThat(ocsfArr.get(1).path("unmapped").path("seq_no").asLong()).isEqualTo(2L);

        String cef = AuditSiemFormatter.formatExport("cef", entries, MAPPER);
        assertThat(cef).contains("CEF:0|SDG Studio|sdg-server|0.11.0|ACCESS_DENIED|");
        assertThat(cef).contains("cs1Label=seqNo cs1=2");

        // Tamper detection: corrupt checkpoint signature -> invalid at seq 2
        String origSig = entries.get(1).checkpointSig();
        jdbc.sql("UPDATE sdg_audit_log SET checkpoint_sig = 'bad:AAAA' WHERE seq_no = 2").update();
        AuditStore.AuditVerificationResult badSig = replicaA.verifyChain();
        assertThat(badSig.valid()).isFalse();
        assertThat(badSig.firstBrokenSeqNo()).isEqualTo(2L);
        jdbc.sql("UPDATE sdg_audit_log SET checkpoint_sig = :sig WHERE seq_no = 2")
                .param("sig", origSig).update();

        // Tamper detection: alter action payload -> hash mismatch at seq 3
        jdbc.sql("UPDATE sdg_audit_log SET action = 'TAMPERED_ACTION' WHERE seq_no = 3").update();
        AuditStore.AuditVerificationResult tampered = replicaA.verifyChain();
        assertThat(tampered.valid()).isFalse();
        assertThat(tampered.firstBrokenSeqNo()).isEqualTo(3L);
        jdbc.sql("UPDATE sdg_audit_log SET action = 'RUN_GENERATE_COMPLETED' WHERE seq_no = 3").update();

        // Tamper detection: delete middle row -> sequence gap
        jdbc.sql("DELETE FROM sdg_audit_log WHERE seq_no = 2").update();
        AuditStore.AuditVerificationResult gap = replicaA.verifyChain();
        assertThat(gap.valid()).isFalse();
        assertThat(gap.firstBrokenSeqNo()).isEqualTo(3L);

        // Fail-closed AuditPersistenceException when DB write fails
        jdbc.sql("DROP TABLE sdg_audit_log").update();
        assertThatThrownBy(() -> replicaA.record("u1", "a@b.c", "TEST_FAIL_CLOSED", "p1", null, Map.of()))
                .isInstanceOf(AuditStore.AuditPersistenceException.class);

        JdbcAuditStore failOpen = new JdbcAuditStore(jdbc, tx, locks, false, false, 100);
        failOpen.record("u1", "a@b.c", "TEST_FAIL_OPEN", "p1", null, Map.of());
    }

    @Test
    void loggingAuditStoreMaintainsHashChainCheckpointsAndExports() {
        KeyProvider kp = LocalEd25519KeyProvider.ephemeral();
        LoggingAuditStore store = new LoggingAuditStore(2);
        store.attachKeyProvider(kp);

        store.record("u1", "a@sdg.studio", "PROJECT_CREATE", "demo", null, Map.of("k", "v"));
        store.record("u2", "b@sdg.studio", "PII_POLICY_VIOLATION_BLOCKED", "demo", null, Map.of());

        AuditStore.AuditVerificationResult res = store.verifyChain();
        assertThat(res.valid()).isTrue();
        assertThat(res.entriesChecked()).isEqualTo(2L);
        assertThat(res.checkpointsVerified()).isEqualTo(1);
        assertThat(store.listChainEntries(null, 10)).hasSize(2);
    }
}
