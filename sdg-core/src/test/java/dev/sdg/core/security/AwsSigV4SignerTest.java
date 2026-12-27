package dev.sdg.core.security;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AwsSigV4SignerTest {

    @Test
    void producesDeterministicAwsSigV4HeadersWithSortedQueryAndPayloadHash() {
        Clock fixedClock = Clock.fixed(Instant.parse("2026-06-15T12:30:45Z"), ZoneOffset.UTC);
        AwsSigV4Signer.Credentials creds = new AwsSigV4Signer.Credentials("AKIAEXAMPLEKEY", "secret-key-example", null);
        URI uri = URI.create("https://s3.us-east-1.amazonaws.com/sdg-bucket/?prefix=sdg%2Fproj%2F&list-type=2");

        Map<String, String> headers = AwsSigV4Signer.signHeaders(
                "GET", uri, "us-east-1", "s3", creds, new byte[0], Map.of(), fixedClock
        );

        assertThat(headers.get("x-amz-date")).isEqualTo("20260615T123045Z");
        assertThat(headers.get("x-amz-content-sha256"))
                .isEqualTo("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");
        assertThat(headers.get("Authorization"))
                .startsWith("AWS4-HMAC-SHA256 Credential=AKIAEXAMPLEKEY/20260615/us-east-1/s3/aws4_request, ")
                .contains("SignedHeaders=host;x-amz-content-sha256;x-amz-date, Signature=");
        assertThat(headers).doesNotContainKey("x-amz-security-token");

        // Identical request produces bit-exact signature
        Map<String, String> repeat = AwsSigV4Signer.signHeaders(
                "GET", uri, "us-east-1", "s3", creds, new byte[0], Map.of(), fixedClock
        );
        assertThat(repeat.get("Authorization")).isEqualTo(headers.get("Authorization"));
    }

    @Test
    void includesSessionTokenAndCustomExtraHeadersInSignature() {
        Clock fixedClock = Clock.fixed(Instant.parse("2026-06-15T12:30:45Z"), ZoneOffset.UTC);
        AwsSigV4Signer.Credentials creds = new AwsSigV4Signer.Credentials("AKIASTS", "secret", "FwoGZXIvYXdz...");
        byte[] payload = "{\"SecretId\":\"qa/db\"}".getBytes(StandardCharsets.UTF_8);

        Map<String, String> headers = AwsSigV4Signer.signHeaders(
                "POST",
                URI.create("https://secretsmanager.us-west-2.amazonaws.com/"),
                "us-west-2",
                "secretsmanager",
                creds,
                payload,
                Map.of(
                        "Content-Type", "application/x-amz-json-1.1",
                        "X-Amz-Target", "secretsmanager.GetSecretValue"
                ),
                fixedClock
        );

        assertThat(headers.get("x-amz-security-token")).isEqualTo("FwoGZXIvYXdz...");
        assertThat(headers.get("X-Amz-Target")).isEqualTo("secretsmanager.GetSecretValue");
        assertThat(headers.get("Authorization"))
                .contains("SignedHeaders=content-type;host;x-amz-content-sha256;x-amz-date;x-amz-security-token;x-amz-target");
    }

    @Test
    void rejectsMissingCredentials() {
        assertThatThrownBy(() -> AwsSigV4Signer.signHeaders(
                "GET",
                URI.create("https://s3.us-east-1.amazonaws.com/b/k"),
                "us-east-1",
                "s3",
                new AwsSigV4Signer.Credentials("", "", null),
                new byte[0],
                Map.of()
        )).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void signsWithPrecomputedPayloadHashAndUnsignedPayload() {
        Clock fixedClock = Clock.fixed(Instant.parse("2026-06-15T12:30:45Z"), ZoneOffset.UTC);
        AwsSigV4Signer.Credentials creds = new AwsSigV4Signer.Credentials("AKIAEXAMPLEKEY", "secret-key-example", null);
        URI uri = URI.create("https://s3.us-east-1.amazonaws.com/sdg-bucket/part.parquet");
        byte[] part = "parquet-part-bytes".getBytes(StandardCharsets.UTF_8);

        Map<String, String> fromBytes = AwsSigV4Signer.signHeaders(
                "PUT", uri, "us-east-1", "s3", creds, part, Map.of(), fixedClock);
        Map<String, String> fromHash = AwsSigV4Signer.sign(
                "PUT", uri, "us-east-1", "s3", creds, AwsSigV4Signer.sha256Hex(part), Map.of(), fixedClock);
        assertThat(fromHash).isEqualTo(fromBytes);

        Map<String, String> unsigned = AwsSigV4Signer.sign(
                "PUT", uri, "us-east-1", "s3", creds, AwsSigV4Signer.UNSIGNED_PAYLOAD, Map.of());
        assertThat(unsigned.get("x-amz-content-sha256")).isEqualTo("UNSIGNED-PAYLOAD");
        assertThat(unsigned.get("Authorization")).startsWith("AWS4-HMAC-SHA256 ");
    }

    @Test
    void presignQueryGeneratesRdsIamTokenAndRejectsNonRdsService() {
        Clock fixedClock = Clock.fixed(Instant.parse("2026-06-15T12:30:45Z"), ZoneOffset.UTC);
        AwsSigV4Signer.Credentials stsCreds = new AwsSigV4Signer.Credentials("ASIATEST", "secret", "sts-tok+1/2=");

        String token = AwsSigV4Signer.presignQuery(
                "mydb.abc123.us-east-1.rds.amazonaws.com",
                5432,
                "us-east-1",
                "sdg_user",
                stsCreds,
                Duration.ofMinutes(15),
                fixedClock
        );
        assertThat(token)
                .doesNotStartWith("https://")
                .startsWith("mydb.abc123.us-east-1.rds.amazonaws.com:5432/?Action=connect&DBUser=sdg_user&")
                .contains("X-Amz-Algorithm=AWS4-HMAC-SHA256")
                .contains("X-Amz-Credential=ASIATEST%2F20260615%2Fus-east-1%2Frds-db%2Faws4_request")
                .contains("X-Amz-Date=20260615T123045Z")
                .contains("X-Amz-Expires=900")
                .contains("X-Amz-Security-Token=sts-tok%2B1%2F2%3D")
                .contains("X-Amz-SignedHeaders=host")
                .contains("&X-Amz-Signature=");

        // Presign is strictly scoped to rds-db (never S3)
        assertThatThrownBy(() -> AwsSigV4Signer.presignQuery(
                URI.create("https://s3.us-east-1.amazonaws.com/bucket/key"),
                "us-east-1", "s3", stsCreds, Duration.ofMinutes(5)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("rds-db");

        // Validation branches for presignQuery and blank payloadSha256Hex
        assertThatThrownBy(() -> AwsSigV4Signer.presignQuery("", 5432, "us-east-1", "u", stsCreds, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AwsSigV4Signer.presignQuery("db.example", 0, "us-east-1", "u", stsCreds, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AwsSigV4Signer.presignQuery("db.example", 5432, "us-east-1", " ", stsCreds, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AwsSigV4Signer.presignQuery(
                URI.create("https://db.example:5432/?Action=other&DBUser=u"),
                "us-east-1", "rds-db", stsCreds, Duration.ofSeconds(60)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AwsSigV4Signer.presignQuery(
                URI.create("https://db.example:5432/?Action=connect"),
                "us-east-1", "rds-db", stsCreds, Duration.ofSeconds(60)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AwsSigV4Signer.presignQuery(
                "db.example", 5432, "us-east-1", "u", stsCreds, Duration.ofSeconds(901)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AwsSigV4Signer.presignQuery(
                "db.example", 5432, "us-east-1", "u", new AwsSigV4Signer.Credentials("", "", null), null))
                .isInstanceOf(IllegalStateException.class);

        Map<String, String> blankHash = AwsSigV4Signer.sign(
                "GET", URI.create("https://s3.us-east-1.amazonaws.com/b/k"),
                "us-east-1", "s3", stsCreds, "   ", Map.of());
        assertThat(blankHash.get("x-amz-content-sha256"))
                .isEqualTo("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");
    }
}
