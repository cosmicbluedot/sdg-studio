package dev.sdg.server.security;

import dev.sdg.core.security.SecretReferenceResolver;
import dev.sdg.server.SdgProperties;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Spring-managed server-side secret reference resolver used across all live JDBC,
 * Copy &amp; Mask, Vending, and metadata DB connection paths.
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
                secretProps.awsRegion(),
                secretProps.awsAccessKey(),
                secretProps.awsSecretKey(),
                secretProps.awsSessionToken(),
                secretProps.awsEndpoint()
        ));
    }

    public String resolve(String rawValue) {
        return resolver.resolve(rawValue);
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
