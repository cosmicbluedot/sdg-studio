package dev.sdg.server.security;

import dev.sdg.core.security.DynamicDbCredentialClient;
import dev.sdg.core.security.SecretCipher;
import dev.sdg.core.security.SecretReferenceResolver;
import dev.sdg.server.SdgProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

/**
 * Spring-managed server-side secret reference resolver and envelope cipher used across all live
 * JDBC, Copy &amp; Mask, Vending, webhook storage, and metadata DB connection paths.
 */
@Service
public class ServerSecretService {

    public record SecretProvidersResponse(
            boolean envEnabled,
            List<String> allowedEnvPrefixes,
            boolean fileEnabled,
            String filesBaseDir,
            boolean vaultEnabled,
            boolean awsSecretsEnabled,
            List<String> examples
    ) {}

    private final SdgProperties.SecretProperties secretProps;
    private final SecretReferenceResolver resolver;
    private final SecretCipher secretCipher;

    @Autowired
    public ServerSecretService(SdgProperties props) {
        this(props, null, System::getenv, HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(8))
                .build());
    }

    public ServerSecretService(
            SdgProperties props,
            String keyringSpec,
            Function<String, String> envLookup,
            HttpClient http
    ) {
        this.secretProps = props.secrets();
        this.resolver = new SecretReferenceResolver(
                new SecretReferenceResolver.Config(
                        secretProps.isEnvRefsAllowed(),
                        secretProps.allowedEnvPrefixes(),
                        secretProps.isFileRefsAllowed(),
                        Path.of(secretProps.filesBaseDir()),
                        secretProps.vaultAddr(),
                        secretProps.vaultToken(),
                        secretProps.vaultNamespace(),
                        secretProps.vaultK8sRole(),
                        secretProps.vaultK8sAuthMount(),
                        Path.of(secretProps.vaultK8sTokenPath()),
                        secretProps.awsRegion(),
                        secretProps.awsAccessKey(),
                        secretProps.awsSecretKey(),
                        secretProps.awsSessionToken(),
                        secretProps.awsEndpoint(),
                        props.isPrivateJdbcHostsAllowed()
                ),
                envLookup != null ? envLookup : System::getenv,
                http != null ? http : HttpClient.newHttpClient(),
                Clock.systemUTC()
        );
        String resolvedKey = secretProps.hasEncryptionKey() ? resolver.resolve(secretProps.encryptionKey()) : "";
        String effectiveKeyring = (keyringSpec != null && !keyringSpec.isBlank())
                ? keyringSpec
                : (envLookup != null ? envLookup.apply(SecretCipher.ENV_SECRET_KEYRING) : null);
        this.secretCipher = SecretCipher.fromConfigOrEnv(resolvedKey, effectiveKeyring);
    }

    public String resolve(String rawValue) {
        return resolver.resolve(rawValue);
    }

    public DynamicDbCredentialClient.DbCredentials resolveDbCredentials(String rawRef) {
        return resolver.resolveDbCredentials(rawRef);
    }

    public SecretCipher secretCipher() {
        return secretCipher;
    }

    public String activeEncryptionKeyId() {
        return secretCipher.keyId();
    }

    public Set<String> keyringIds() {
        return secretCipher.keyIds();
    }

    public SecretProvidersResponse describeProviders() {
        List<String> examples = new ArrayList<>();
        if (secretProps.isEnvRefsAllowed()) {
            String prefix = secretProps.allowedEnvPrefixes().isEmpty()
                    ? "SDG_DB_" : secretProps.allowedEnvPrefixes().get(0);
            examples.add("env:" + prefix + "QA_PASSWORD");
        }
        if (secretProps.isFileRefsAllowed()) {
            examples.add("file:qa_db_password");
        }
        if (secretProps.isVaultConfigured()) {
            examples.add("vault:secret/sdg/qa-db#password");
            examples.add("vault-db:database/creds/readonly");
        }
        if (secretProps.isAwsSecretsConfigured()) {
            examples.add("aws-sm:sdg/qa-db#password");
            examples.add("rds-iam:" + secretProps.awsRegion() + "/dbuser@db.example.rds.amazonaws.com:5432");
        }
        return new SecretProvidersResponse(
                secretProps.isEnvRefsAllowed(),
                secretProps.allowedEnvPrefixes(),
                secretProps.isFileRefsAllowed(),
                secretProps.filesBaseDir(),
                secretProps.isVaultConfigured(),
                secretProps.isAwsSecretsConfigured(),
                List.copyOf(examples)
        );
    }
}
