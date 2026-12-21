package dev.sdg.server.security;

import dev.sdg.server.SdgProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Locale;

/**
 * Startup fail-closed security guardrail preventing unauthenticated ({@code SDG_AUTH_MODE=none} or {@code dev})
 * instances from binding to non-loopback or wildcard network addresses unless explicitly acknowledged via
 * {@code SDG_ALLOW_INSECURE=true}.
 */
@Component
public class SecurityStartupGuard implements InitializingBean {

    private static final Logger log = LoggerFactory.getLogger(SecurityStartupGuard.class);

    private final SdgProperties props;
    private final String serverAddress;

    public SecurityStartupGuard(
            SdgProperties props,
            @Value("${server.address:}") String serverAddress
    ) {
        this.props = props;
        this.serverAddress = serverAddress;
    }

    @Override
    public void afterPropertiesSet() {
        validate();
    }

    public void validate() {
        if (props.auth().isOidc()) {
            return;
        }
        boolean loopback = isLoopbackAddress(serverAddress);
        if (props.isInsecureAllowed()) {
            if (!loopback) {
                log.warn("""
                        ========================================================================
                        SECURITY WARNING: SDG Studio is starting with SDG_AUTH_MODE={} bound to
                        non-loopback address '{}' because SDG_ALLOW_INSECURE=true is enabled.
                        Do NOT expose unauthenticated instances to shared networks or the
                        internet; configure SDG_AUTH_MODE=oidc for production deployments.
                        ========================================================================""",
                        props.auth().mode(), describeAddress(serverAddress));
            }
            return;
        }
        if (loopback) {
            return;
        }
        throw new IllegalStateException(
                "Refusing to start SDG Studio with unauthenticated SDG_AUTH_MODE=" + props.auth().mode()
                        + " bound to non-loopback address '" + describeAddress(serverAddress) + "'. "
                        + "Choose one of these safe options: "
                        + "(1) Enable OIDC authentication via SDG_AUTH_MODE=oidc (recommended for shared/container deployments), "
                        + "(2) Bind strictly to loopback via SERVER_ADDRESS=127.0.0.1, or "
                        + "(3) Explicitly opt in for isolated local containers only via SDG_ALLOW_INSECURE=true."
        );
    }

    static boolean isLoopbackAddress(String address) {
        if (address == null) {
            return false;
        }
        String host = address.trim();
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1).trim();
        }
        if (host.isEmpty()) {
            return false;
        }
        String lower = host.toLowerCase(Locale.ROOT);
        if ("0.0.0.0".equals(lower) || "::".equals(lower) || "0:0:0:0:0:0:0:0".equals(lower) || "*".equals(lower)) {
            return false;
        }
        if ("127.0.0.1".equals(lower) || "localhost".equals(lower)
                || "::1".equals(lower) || "0:0:0:0:0:0:0:1".equals(lower)) {
            return true;
        }
        try {
            return InetAddress.getByName(host).isLoopbackAddress();
        } catch (UnknownHostException ex) {
            return false;
        }
    }

    private static String describeAddress(String address) {
        return (address == null || address.isBlank()) ? "<wildcard>" : address.trim();
    }
}
