package dev.sdg.core.security;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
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
}
