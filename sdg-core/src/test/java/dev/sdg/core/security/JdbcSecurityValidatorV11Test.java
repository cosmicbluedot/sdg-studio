package dev.sdg.core.security;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcSecurityValidatorV11Test {

    @AfterEach
    void resetPolicy() {
        JdbcSecurityValidator.setServerMode(false);
        JdbcSecurityValidator.clearPluginPrefixes();
    }

    @Test
    void allowsTierAPrefixesAndEnforcesDenylistAndPluginPrefixes() {
        assertThatCode(() -> JdbcSecurityValidator.validateJdbcUrl("jdbc:mariadb://db.example:3306/app", false))
                .doesNotThrowAnyException();
        assertThatCode(() -> JdbcSecurityValidator.validateJdbcUrl("jdbc:cockroachdb://db.example:26257/app", false))
                .doesNotThrowAnyException();
        assertThatCode(() -> JdbcSecurityValidator.validateJdbcUrl("jdbc:clickhouse://db.example:8123/default", false))
                .doesNotThrowAnyException();
        assertThatCode(() -> JdbcSecurityValidator.validateJdbcUrl("jdbc:ch://db.example:8123/default", false))
                .doesNotThrowAnyException();

        for (String denied : new String[]{
                "jdbc:h2:mem:test",
                "jdbc:sqlite:/tmp/test.db",
                "jdbc:derby:memory:test;create=true",
                "jdbc:jndi:ldap://evil/x",
                "file:///etc/passwd",
                "jdbc%3Ah2%3Amem%3Atest"
        }) {
            assertThatThrownBy(() -> JdbcSecurityValidator.validateJdbcUrl(denied, true))
                    .as("Expected denied URL: %s", denied)
                    .isInstanceOf(SecurityException.class);
        }

        assertThatThrownBy(() -> JdbcSecurityValidator.validateJdbcUrl("jdbc:snowflake://acct.snowflakecomputing.com/db", true))
                .isInstanceOf(SecurityException.class);

        JdbcSecurityValidator.registerPluginPrefix("jdbc:snowflake:");
        assertThatCode(() -> JdbcSecurityValidator.validateJdbcUrl("jdbc:snowflake://acct.snowflakecomputing.com/db", false))
                .doesNotThrowAnyException();

        assertThatThrownBy(() -> JdbcSecurityValidator.registerPluginPrefix("jdbc:h2:"))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> JdbcSecurityValidator.registerPluginPrefix("not-a-jdbc-prefix"))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> JdbcSecurityValidator.registerPluginPrefix(" "))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void enforcesDuckDbServerVsCliLocalFileSafety() {
        assertThatCode(() -> JdbcSecurityValidator.validateJdbcUrl("jdbc:duckdb:", true))
                .doesNotThrowAnyException();
        assertThatCode(() -> JdbcSecurityValidator.validateJdbcUrl("jdbc:duckdb::memory:", false))
                .doesNotThrowAnyException();
        assertThatCode(() -> JdbcSecurityValidator.validateJdbcUrl("jdbc:duckdb:target/analytics.duckdb?access_mode=READ_ONLY", true))
                .doesNotThrowAnyException();
        assertThatCode(() -> JdbcSecurityValidator.validateJdbcUrl("jdbc:duckdb:target/analytics.duckdb;threads=1", true))
                .doesNotThrowAnyException();

        // Reject unsafe CLI paths & extension-bypass tokens
        for (String badDuck : new String[]{
                "jdbc:duckdb:../secret.duckdb",
                "jdbc:duckdb:/tmp/abs.duckdb",
                "jdbc:duckdb:~/home.duckdb",
                "jdbc:duckdb:C:\\win.duckdb",
                "jdbc:duckdb:C:win.duckdb",
                "jdbc:duckdb:s3://bucket/a.duckdb",
                "jdbc:duckdb:https://evil.example/a.duckdb",
                "jdbc:duckdb:file:///etc/passwd",
                "jdbc:duckdb:data/not_duckdb.txt",
                "jdbc:duckdb::memory:?allow_unsigned_extensions=true",
                "jdbc:duckdb::memory:?%65nable_external_access=true",
                "jdbc:duckdb::memory:?autoinstall_known_extensions=true",
                "jdbc:duckdb::memory:?autoload_known_extensions=true"
        }) {
            assertThatThrownBy(() -> JdbcSecurityValidator.validateJdbcUrl(badDuck, true))
                    .as("Expected unsafe DuckDB URL blocked: %s", badDuck)
                    .isInstanceOf(SecurityException.class);
        }
        assertThatThrownBy(() -> JdbcSecurityValidator.registerPluginPrefix(null))
                .isInstanceOf(IllegalArgumentException.class);

        // Server mode blocks ALL file-backed DuckDB paths
        JdbcSecurityValidator.setServerMode(true);
        assertThat(JdbcSecurityValidator.isServerMode()).isTrue();
        assertThatCode(() -> JdbcSecurityValidator.validateJdbcUrl("jdbc:duckdb::memory:", true))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> JdbcSecurityValidator.validateJdbcUrl("jdbc:duckdb:target/analytics.duckdb", true))
                .isInstanceOf(SecurityException.class);
    }
}
