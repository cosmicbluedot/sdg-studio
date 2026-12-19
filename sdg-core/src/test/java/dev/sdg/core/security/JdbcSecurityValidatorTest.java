package dev.sdg.core.security;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcSecurityValidatorTest {

    @Test
    void blocksSingleDoubleAndTriplePercentEncodedParams() {
        // Single-encoded allowLoadLocalInfile
        assertThatThrownBy(() -> JdbcSecurityValidator.validateJdbcUrl(
                "jdbc:mysql://db.example:3306/app?%61llowLoadLocalInfile=true"))
                .isInstanceOf(SecurityException.class);
        // Double-encoded autoDeserialize
        assertThatThrownBy(() -> JdbcSecurityValidator.validateJdbcUrl(
                "jdbc:mysql://db.example:3306/app?%2561utoDeserialize=true"))
                .isInstanceOf(SecurityException.class);
        // Triple-encoded socketFactory
        assertThatThrownBy(() -> JdbcSecurityValidator.validateJdbcUrl(
                "jdbc:postgresql://db.example:5432/app?%252573ocketFactory=com.evil.X"))
                .isInstanceOf(SecurityException.class);
        // Encoded control chars (CRLF / NUL smuggling)
        assertThatThrownBy(() -> JdbcSecurityValidator.validateJdbcUrl(
                "jdbc:postgresql://db.example:5432/app?user=a%0d%0ab"))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> JdbcSecurityValidator.validateJdbcUrl(
                "jdbc:postgresql://db.example:5432/app?user=a%00b"))
                .isInstanceOf(SecurityException.class);
    }

    @Test
    void preservesPlusSignsInLegitimateUrls() {
        assertThatCode(() -> JdbcSecurityValidator.validateJdbcUrl(
                "jdbc:postgresql://sdg-postgres:5432/app?applicationName=a+b&sslmode=require"))
                .doesNotThrowAnyException();
    }

    @Test
    void blocksExpandedRceAndFileReadTokens() {
        String[] badUrls = {
                "jdbc:mysql://db.example:3306/app?allowLoadLocalInfileInPath=/etc",
                "jdbc:postgresql://db.example:5432/app?sslPasswordCallback=com.evil.Cb",
                "jdbc:postgresql://db.example:5432/app?authenticationPluginClassName=com.evil.Auth",
                "jdbc:mysql://db.example:3306/app?customSocketFactory=com.evil.Sock",
                "jdbc:mysql://db.example:3306/app?allowMultiQueries=true",
                "jdbc:mysql://db.example:3306/app?connectionLifecycleInterceptors=com.evil.I",
                "jdbc:mysql://db.example:3306/app?exceptionInterceptors=com.evil.E",
                "jdbc:postgresql://db.example:5432/app?sslkey=/etc/shadow",
                "jdbc:postgresql://db.example:5432/app?sslcert=/tmp/c",
                "jdbc:postgresql://db.example:5432/app?sslrootcert=/tmp/ca",
                "jdbc:postgresql://db.example:5432/app?factory=javax.naming.InitialContext",
                "jdbc:oracle:thin:@gopher://attacker:70/_x",
                "jdbc:mysql://db.example:3306/app?x=jar:http://attacker/a.jar!/x"
        };
        for (String url : badUrls) {
            assertThatThrownBy(() -> JdbcSecurityValidator.validateJdbcUrl(url, true))
                    .as("Expected blocked URL: %s", url)
                    .isInstanceOf(SecurityException.class);
        }
    }

    @Test
    void unconditionallyBlocksCloudMetadataEndpointsEvenWhenPrivateAllowed() {
        String[] metadataUrls = {
                "jdbc:postgresql://169.254.169.254:5432/db",
                "jdbc:mysql://169.254.170.2:3306/db",
                "jdbc:postgresql://0xa9fea9fe:5432/db",
                "jdbc:postgresql://2852039166:5432/db",
                "jdbc:postgresql://[::ffff:169.254.169.254]:5432/db",
                "jdbc:postgresql://[fd00:ec2::254]:5432/db",
                "jdbc:mysql://metadata.google.internal:3306/db",
                "jdbc:mysql://metadata.goog:3306/db",
                "jdbc:postgresql://primary.example:5432,169.254.169.254:5432/db",
                "jdbc:oracle:thin:@(DESCRIPTION=(ADDRESS=(PROTOCOL=TCP)(HOST=169.254.169.254)(PORT=1521)))"
        };
        for (String url : metadataUrls) {
            assertThatThrownBy(() -> JdbcSecurityValidator.validateJdbcUrl(url, true))
                    .as("Expected metadata URL blocked: %s", url)
                    .isInstanceOf(SecurityException.class);
        }
    }

    @Test
    void enforcesPrivateNetworkToggleWhenDisabled() {
        String[] privateUrls = {
                "jdbc:postgresql://127.0.0.1:5432/db",
                "jdbc:postgresql://localhost:5432/db",
                "jdbc:postgresql://10.0.0.5:5432/db",
                "jdbc:postgresql://172.16.0.1:5432/db",
                "jdbc:postgresql://192.168.1.10:5432/db",
                "jdbc:postgresql://100.64.0.1:5432/db",
                "jdbc:postgresql://0.0.0.0:5432/db",
                "jdbc:postgresql://[::1]:5432/db",
                "jdbc:postgresql://[fc00::1]:5432/db",
                "jdbc:postgresql://[fd12:3456::1]:5432/db",
                "jdbc:sqlserver://10.1.2.3\\SQLEXPRESS;databaseName=app"
        };
        for (String url : privateUrls) {
            assertThatCode(() -> JdbcSecurityValidator.validateJdbcUrl(url, true))
                    .as("Expected private URL allowed when toggle=true: %s", url)
                    .doesNotThrowAnyException();
            assertThatThrownBy(() -> JdbcSecurityValidator.validateJdbcUrl(url, false))
                    .as("Expected private URL blocked when toggle=false: %s", url)
                    .isInstanceOf(SecurityException.class);
        }

        assertThatCode(() -> JdbcSecurityValidator.validateJdbcUrl("jdbc:postgresql://8.8.8.8:5432/db", false))
                .doesNotThrowAnyException();
    }

    @Test
    void extractsHostsAcrossMultiHostIpv6AndOracleFormats() {
        assertThat(JdbcSecurityValidator.extractHosts("jdbc:postgresql://u:p@h1.example:5432,h2.example:5433/db"))
                .containsExactly("h1.example", "h2.example");
        assertThat(JdbcSecurityValidator.extractHosts("jdbc:mysql://[::1]:3306/db"))
                .containsExactly("::1");
        assertThat(JdbcSecurityValidator.extractHosts("jdbc:oracle:thin:@//ora.example:1521/ORCL"))
                .containsExactly("ora.example");
        assertThat(JdbcSecurityValidator.extractHosts("jdbc:oracle:thin:@ora2.example:1521:XE"))
                .containsExactly("ora2.example");
    }
}
