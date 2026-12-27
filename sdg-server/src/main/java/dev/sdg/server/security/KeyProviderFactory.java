package dev.sdg.server.security;

import dev.sdg.core.security.AwsSigV4Signer;
import dev.sdg.core.security.KeyProvider;
import dev.sdg.core.security.LocalEd25519KeyProvider;
import dev.sdg.server.storage.StorageConfiguration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.util.Locale;

/**
 * Factory selecting the active {@link KeyProvider} backend ({@code local}, {@code jdbc},
 * {@code vault-transit}, or {@code aws-kms}) with fail-closed required-property validation.
 */
public final class KeyProviderFactory {

    private static final Logger log = LoggerFactory.getLogger(KeyProviderFactory.class);

    public record KmsConfig(
            String provider,
            String attestationKeyPath,
            String vaultAddr,
            String vaultToken,
            String vaultNamespace,
            String vaultTransitMount,
            String vaultTransitKeyName,
            String awsRegion,
            String awsAccessKey,
            String awsSecretKey,
            String awsSessionToken,
            String awsSigningKeyId,
            String awsDataKeyId,
            String awsEndpointOverride,
            boolean allowPrivateNetworks
    ) {
        public KmsConfig {
            provider = (provider == null || provider.isBlank()) ? "auto" : provider.trim().toLowerCase(Locale.ROOT);
            attestationKeyPath = attestationKeyPath == null ? "" : attestationKeyPath.trim();
            vaultAddr = vaultAddr == null ? "" : vaultAddr.trim();
            vaultToken = vaultToken == null ? "" : vaultToken.trim();
            vaultNamespace = vaultNamespace == null ? "" : vaultNamespace.trim();
            vaultTransitMount = (vaultTransitMount == null || vaultTransitMount.isBlank())
                    ? "transit" : vaultTransitMount.trim();
            vaultTransitKeyName = vaultTransitKeyName == null ? "" : vaultTransitKeyName.trim();
            awsRegion = (awsRegion == null || awsRegion.isBlank()) ? "us-east-1" : awsRegion.trim();
            awsAccessKey = awsAccessKey == null ? "" : awsAccessKey.trim();
            awsSecretKey = awsSecretKey == null ? "" : awsSecretKey.trim();
            awsSessionToken = awsSessionToken == null ? "" : awsSessionToken.trim();
            awsSigningKeyId = awsSigningKeyId == null ? "" : awsSigningKeyId.trim();
            awsDataKeyId = awsDataKeyId == null ? "" : awsDataKeyId.trim();
            awsEndpointOverride = awsEndpointOverride == null ? "" : awsEndpointOverride.trim();
        }
    }

    private KeyProviderFactory() {}

    public static KeyProvider create(
            KmsConfig config,
            StorageConfiguration.StorageBackend storageBackend,
            ServerSecretService secrets
    ) {
        KmsConfig cfg = config != null ? config
                : new KmsConfig("auto", "", "", "", "", "transit", "", "us-east-1", "", "", "", "", "", "", true);
        String selected = cfg.provider();
        if ("auto".equals(selected)) {
            selected = (storageBackend != null && storageBackend.managedDataSource() != null) ? "jdbc" : "local";
        }
        return switch (selected) {
            case "local" -> createLocal(cfg);
            case "jdbc" -> createJdbc(cfg, storageBackend, secrets);
            case "vault-transit" -> createVaultTransit(cfg, secrets);
            case "aws-kms" -> createAwsKms(cfg, secrets);
            default -> throw new IllegalArgumentException(
                    "Unsupported sdg.kms.provider='" + cfg.provider()
                            + "'. Expected: auto, local, jdbc, vault-transit, or aws-kms.");
        };
    }

    private static KeyProvider createLocal(KmsConfig cfg) {
        if (!cfg.attestationKeyPath().isBlank()) {
            Path keyPath = Path.of(cfg.attestationKeyPath());
            log.info("Initializing persistent local Ed25519 KeyProvider at {}", keyPath);
            return LocalEd25519KeyProvider.loadOrGenerate(keyPath);
        }
        log.info("Initializing ephemeral in-memory Ed25519 KeyProvider");
        return LocalEd25519KeyProvider.ephemeral();
    }

    private static KeyProvider createJdbc(
            KmsConfig cfg,
            StorageConfiguration.StorageBackend storageBackend,
            ServerSecretService secrets
    ) {
        if (storageBackend == null || storageBackend.managedDataSource() == null) {
            throw new IllegalStateException(
                    "sdg.kms.provider=jdbc requires a configured metadata database (sdg.meta-db.url).");
        }
        if (secrets != null && !secrets.secretCipher().isEnabled()) {
            log.warn("SDG_ENCRYPTION_KEY is not configured; sdg_crypto_keys.private_key_enc will NOT be "
                    + "encrypted at rest.");
        }
        TransactionTemplate txTemplate = storageBackend.transactionTemplate() != null
                ? storageBackend.transactionTemplate()
                : new TransactionTemplate(new DataSourceTransactionManager(storageBackend.managedDataSource()));
        log.info("Initializing DB-backed multi-replica JdbcKeyProvider (engine={})", storageBackend.engineLabel());
        return new JdbcKeyProvider(
                JdbcClient.create(storageBackend.managedDataSource()),
                txTemplate,
                storageBackend.distributedLockStore(),
                secrets != null ? secrets.secretCipher() : dev.sdg.core.security.SecretCipher.noop(),
                cfg.attestationKeyPath()
        );
    }

    private static KeyProvider createVaultTransit(KmsConfig cfg, ServerSecretService secrets) {
        String addr = requireNonBlank(resolve(secrets, cfg.vaultAddr()), "sdg.kms.vault.addr / vaultAddr");
        String token = requireNonBlank(resolve(secrets, cfg.vaultToken()), "sdg.kms.vault.token / vaultToken");
        String keyName = requireNonBlank(cfg.vaultTransitKeyName(), "sdg.kms.vault.key-name / vaultTransitKeyName");
        log.info("Initializing VaultTransitKeyProvider (mount='{}', key='{}')", cfg.vaultTransitMount(), keyName);
        return new VaultTransitKeyProvider(
                addr, token, cfg.vaultNamespace(), cfg.vaultTransitMount(), keyName, cfg.allowPrivateNetworks());
    }

    private static KeyProvider createAwsKms(KmsConfig cfg, ServerSecretService secrets) {
        String accessKey = requireNonBlank(resolve(secrets, cfg.awsAccessKey()), "sdg.kms.aws.access-key");
        String secretKey = requireNonBlank(resolve(secrets, cfg.awsSecretKey()), "sdg.kms.aws.secret-key");
        String sessionToken = resolve(secrets, cfg.awsSessionToken());
        if (cfg.awsSigningKeyId().isBlank() && cfg.awsDataKeyId().isBlank()) {
            throw new IllegalStateException(
                    "sdg.kms.provider=aws-kms requires at least one of signingKeyId or dataKeyId.");
        }
        log.info("Initializing AwsKmsKeyProvider (region='{}')", cfg.awsRegion());
        return new AwsKmsKeyProvider(
                cfg.awsRegion(),
                new AwsSigV4Signer.Credentials(accessKey, secretKey, sessionToken),
                cfg.awsSigningKeyId(),
                cfg.awsDataKeyId(),
                cfg.awsEndpointOverride(),
                cfg.allowPrivateNetworks()
        );
    }

    private static String resolve(ServerSecretService secrets, String raw) {
        if (raw == null || raw.isBlank() || secrets == null) {
            return raw == null ? "" : raw;
        }
        return secrets.resolve(raw);
    }

    private static String requireNonBlank(String value, String propertyName) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Missing required KMS configuration property: " + propertyName);
        }
        return value.trim();
    }
}
