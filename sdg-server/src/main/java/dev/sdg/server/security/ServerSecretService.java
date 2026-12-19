package dev.sdg.server.security;

import dev.sdg.core.security.SecretCipher;
import dev.sdg.core.security.SecretReferenceResolver;
import dev.sdg.server.SdgProperties;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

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

    public ServerSecretService(SdgProperties props) {
        this.secretProps = props.secrets();
        this.resolver = new SecretReferenceResolver(new SecretReferenceResolver.Config(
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
                secretProps.awsEndpoint()
        ));
        String resolvedKey = secretProps.hasEncryptionKey() ? resolver.resolve(secretProps.encryptionKey()) : "";
        this.secretCipher = SecretCipher.fromKeyMaterial(resolvedKey);
    }

    public String resolve(String rawValue) {
        return resolver.resolve(rawValue);
    }

    public SecretCipher secretCipher() {
        return secretCipher;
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
        }
        if (secretProps.isAwsSecretsConfigured()) {
            examples.add("aws-sm:sdg/qa-db#password");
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
