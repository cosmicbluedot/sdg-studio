package dev.sdg.cli;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;
import tools.jackson.databind.JsonNode;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class CliErgonomicsTest {

    @Test
    void initializesValidatesWithAutoFixRunsDoctorJsonAndGeneratesCompletion(@TempDir Path dir) throws Exception {
        Path projDir = dir.resolve("demo-app");
        CommandLine cli = new CommandLine(new SdgCli());

        assertThat(cli.execute("init", projDir.toString(), "--name", "demo-app", "--dialect", "POSTGRESQL", "--no-color"))
                .isEqualTo(0);
        Path yaml = projDir.resolve("sdg-project.yaml");
        assertThat(yaml).exists();
        assertThat(projDir.resolve("schema.sql")).exists();
        assertThat(cli.execute("validate", "-p", yaml.toString(), "--json")).isEqualTo(0);

        // Introduce a fixable NOT NULL column with nullRate > 0 and run --fix
        String patched = Files.readString(yaml).replace(
                "      full_name:\n        type: FAKER\n        provider: name.fullName\n",
                "      full_name:\n        type: FAKER\n        provider: name.fullName\n        nullRate: 0.5\n");
        Files.writeString(yaml, patched);
        assertThat(patched).contains("nullRate: 0.5");
        assertThat(cli.execute("validate", "-p", yaml.toString(), "--no-color")).isEqualTo(1);
        assertThat(cli.execute("validate", "-p", yaml.toString(), "--fix", "--no-color")).isEqualTo(0);

        // Doctor JSON output
        String doctorOut = captureStdout(() -> assertThat(new CommandLine(new SdgCli()).execute("doctor", "--json")).isEqualTo(0));
        JsonNode doc = CliContext.JSON.readTree(doctorOut);
        assertThat(doc.get("ok").asBoolean()).isTrue();
        assertThat(doc.get("drivers").get("PostgreSQL").asBoolean()).isTrue();

        // Shell completion script
        String compOut = captureStdout(() -> assertThat(new CommandLine(new SdgCli()).execute("generate-completion")).isEqualTo(0));
        assertThat(compOut).contains("_complete_sdg");
    }

    @Test
    void resolvesSecretsFromStdinDotEnvAndInlineEnvRef(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve(".env"), "MY_DB_PASS=\"from-dotenv-secret\"\n# comment\n");
        assertThat(SecretResolver.resolve(null, "MY_DB_PASS", false, dir)).isEqualTo("from-dotenv-secret");
        assertThat(SecretResolver.resolve("env:MY_DB_PASS", null, false, dir)).isEqualTo("from-dotenv-secret");
        assertThat(SecretResolver.resolve("plain", null, false, dir)).isEqualTo("plain");
        assertThat(SecretResolver.resolve(null, null, true, dir,
                new ByteArrayInputStream("stdin-secret\r\n".getBytes(StandardCharsets.UTF_8))))
                .isEqualTo("stdin-secret");
    }

    @Test
    void supportsVendCheckoutAndReleaseAgainstServerApi() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/projects/demo/vend", ex -> respond(ex, "{\"vendId\":\"v1\",\"format\":\"SQL\",\"formattedText\":\"INSERT INTO t VALUES (1);\"}"));
        server.createContext("/api/v1/projects/demo/scenarios/s1/checkout", ex -> respond(ex, "{\"lease\":{\"leaseId\":\"L-9\"}}"));
        server.createContext("/api/v1/projects/demo/leases/L-9/release", ex -> respond(ex, "{\"rolledBackRows\":0}"));
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        try {
            String vOut = captureStdout(() -> assertThat(new CommandLine(new SdgCli())
                    .execute("vend", "-p", "demo", "--format", "SQL", "--server-url", base)).isEqualTo(0));
            assertThat(vOut).contains("INSERT INTO t VALUES (1);");

            String cOut = captureStdout(() -> assertThat(new CommandLine(new SdgCli())
                    .execute("checkout", "-p", "demo", "-s", "s1", "--server-url", base)).isEqualTo(0));
            assertThat(cOut).contains("L-9");

            String rOut = captureStdout(() -> assertThat(new CommandLine(new SdgCli())
                    .execute("release", "-p", "demo", "-l", "L-9", "--server-url", base)).isEqualTo(0));
            assertThat(rOut).contains("rolledBackRows");
        } finally {
            server.stop(0);
        }
    }

    private static void respond(com.sun.net.httpserver.HttpExchange ex, String json) throws java.io.IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(200, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    private static String captureStdout(Runnable fn) {
        PrintStream orig = System.out;
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        System.setOut(new PrintStream(buf, true, StandardCharsets.UTF_8));
        try {
            fn.run();
        } finally {
            System.setOut(orig);
        }
        return buf.toString(StandardCharsets.UTF_8);
    }
}
