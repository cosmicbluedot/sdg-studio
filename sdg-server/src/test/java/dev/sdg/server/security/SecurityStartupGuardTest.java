package dev.sdg.server.security;

import dev.sdg.server.SdgProperties;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SecurityStartupGuardTest {

    @Test
    void blocksNoneAuthModeOnWildcardBlankOrNonLoopbackAddressesByDefault() {
        SdgProperties noneProps = props("none", null, null);
        for (String addr : List.of("0.0.0.0", "", "   ", "::", "0:0:0:0:0:0:0:0", "*", "[::]", "[]", "192.168.1.10", "[::")) {
            SecurityStartupGuard guard = new SecurityStartupGuard(noneProps, addr);
            assertThatThrownBy(guard::afterPropertiesSet)
                    .as("address=%s", addr)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("SDG_AUTH_MODE=none")
                    .hasMessageContaining("SDG_AUTH_MODE=oidc")
                    .hasMessageContaining("SERVER_ADDRESS=127.0.0.1")
                    .hasMessageContaining("SDG_ALLOW_INSECURE=true");
        }

        SecurityStartupGuard nullAddrGuard = new SecurityStartupGuard(noneProps, null);
        assertThatThrownBy(nullAddrGuard::afterPropertiesSet)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("<wildcard>");
    }

    @Test
    void blocksDevAuthModeOnNonLoopbackAddressesByDefault() {
        SdgProperties devProps = props("dev", null, Boolean.FALSE);
        for (String addr : List.of("0.0.0.0", "", "10.0.0.5")) {
            SecurityStartupGuard guard = new SecurityStartupGuard(devProps, addr);
            assertThatThrownBy(guard::afterPropertiesSet)
                    .as("dev address=%s", addr)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("SDG_AUTH_MODE=dev")
                    .hasMessageContaining("SDG_ALLOW_INSECURE=true");
        }
    }

    @Test
    void allowsUnauthenticatedModesOnLoopbackAddresses() {
        SdgProperties noneProps = props("none", null, Boolean.FALSE);
        for (String addr : List.of("127.0.0.1", "localhost", "LOCALHOST", "::1", "[::1]", "0:0:0:0:0:0:0:1", "127.0.0.2")) {
            SecurityStartupGuard guard = new SecurityStartupGuard(noneProps, addr);
            assertThatCode(guard::afterPropertiesSet)
                    .as("loopback address=%s", addr)
                    .doesNotThrowAnyException();
        }

        SdgProperties devProps = props("dev", null, Boolean.FALSE);
        assertThatCode(() -> new SecurityStartupGuard(devProps, "127.0.0.1").afterPropertiesSet())
                .doesNotThrowAnyException();
    }

    @Test
    void allowsUnauthenticatedModesOnNonLoopbackWhenAllowInsecureIsExplicitlyEnabled() {
        SdgProperties noneInsecure = props("none", null, Boolean.TRUE);
        assertThat(noneInsecure.isInsecureAllowed()).isTrue();
        assertThatCode(() -> new SecurityStartupGuard(noneInsecure, "0.0.0.0").afterPropertiesSet())
                .doesNotThrowAnyException();
        assertThatCode(() -> new SecurityStartupGuard(noneInsecure, "127.0.0.1").afterPropertiesSet())
                .doesNotThrowAnyException();

        SdgProperties devInsecure = props("dev", null, Boolean.TRUE);
        assertThatCode(() -> new SecurityStartupGuard(devInsecure, "").afterPropertiesSet())
                .doesNotThrowAnyException();
    }

    @Test
    void allowsOidcModeOnAnyBindAddressWithoutAllowInsecure() {
        SdgProperties oidcProps = props("oidc", null, Boolean.FALSE);
        assertThat(oidcProps.isInsecureAllowed()).isFalse();
        assertThatCode(() -> new SecurityStartupGuard(oidcProps, "0.0.0.0").afterPropertiesSet())
                .doesNotThrowAnyException();
        assertThatCode(() -> new SecurityStartupGuard(oidcProps, "").afterPropertiesSet())
                .doesNotThrowAnyException();
    }

    @Test
    void isLoopbackAddressClassifiesLoopbackWildcardAndExternalAddressesAccurately() {
        assertThat(SecurityStartupGuard.isLoopbackAddress("127.0.0.1")).isTrue();
        assertThat(SecurityStartupGuard.isLoopbackAddress("localhost")).isTrue();
        assertThat(SecurityStartupGuard.isLoopbackAddress("::1")).isTrue();
        assertThat(SecurityStartupGuard.isLoopbackAddress("[::1]")).isTrue();
        assertThat(SecurityStartupGuard.isLoopbackAddress("0:0:0:0:0:0:0:1")).isTrue();
        assertThat(SecurityStartupGuard.isLoopbackAddress("127.0.0.2")).isTrue();

        assertThat(SecurityStartupGuard.isLoopbackAddress(null)).isFalse();
        assertThat(SecurityStartupGuard.isLoopbackAddress("")).isFalse();
        assertThat(SecurityStartupGuard.isLoopbackAddress("   ")).isFalse();
        assertThat(SecurityStartupGuard.isLoopbackAddress("[]")).isFalse();
        assertThat(SecurityStartupGuard.isLoopbackAddress("0.0.0.0")).isFalse();
        assertThat(SecurityStartupGuard.isLoopbackAddress("::")).isFalse();
        assertThat(SecurityStartupGuard.isLoopbackAddress("0:0:0:0:0:0:0:0")).isFalse();
        assertThat(SecurityStartupGuard.isLoopbackAddress("*")).isFalse();
        assertThat(SecurityStartupGuard.isLoopbackAddress("192.168.1.10")).isFalse();
        assertThat(SecurityStartupGuard.isLoopbackAddress("[::")).isFalse();
    }

    @Test
    void driverUploadIsDisabledByDefaultAcrossAllAuthModesAndRequiresExplicitTrue() {
        for (String mode : List.of("none", "dev", "oidc")) {
            assertThat(props(mode, null, null).isDriverUploadAllowed())
                    .as("default null in authMode=%s", mode)
                    .isFalse();
            assertThat(props(mode, Boolean.FALSE, null).isDriverUploadAllowed())
                    .as("explicit false in authMode=%s", mode)
                    .isFalse();
            assertThat(props(mode, Boolean.TRUE, null).isDriverUploadAllowed())
                    .as("explicit true in authMode=%s", mode)
                    .isTrue();
        }

        // Backwards-compatible 20-arg and 17-arg constructors default allowInsecure=false and allowDriverUpload=false when null
        SdgProperties legacy20 = new SdgProperties(
                null, null, null, null, null, null,
                true, null, false, true, List.of(), null, null, "auto",
                null, new SdgProperties.AuthProperties("none", null), null,
                null, null, ""
        );
        assertThat(legacy20.isDriverUploadAllowed()).isFalse();
        assertThat(legacy20.isInsecureAllowed()).isFalse();

        SdgProperties legacy17 = new SdgProperties(
                null, null, null, null, null, null,
                true, null, false, true, List.of(), null, null, "auto",
                null, new SdgProperties.AuthProperties("dev", null), null
        );
        assertThat(legacy17.isDriverUploadAllowed()).isFalse();
        assertThat(legacy17.isInsecureAllowed()).isFalse();
    }

    private static SdgProperties props(String authMode, Boolean allowDriverUpload, Boolean allowInsecure) {
        return new SdgProperties(
                "SDG Studio", null, null, null, null, null,
                true, allowDriverUpload, false, true, List.of(), 4, 120, "filesystem",
                null, new SdgProperties.AuthProperties(authMode, null), null,
                null, null, "", allowInsecure
        );
    }
}
