package dev.sdg.cli.cmd;

import dev.sdg.cli.CliContext;
import dev.sdg.cli.SdgCli;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;
import tools.jackson.databind.JsonNode;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class MigrateConfigCommandTest {

    @Test
    void dryRunWriteIdempotentAndJsonOutputPreserveComments(@TempDir Path tempDir) throws Exception {
        Path projectYaml = tempDir.resolve("sdg-project.yaml");
        String original = """
                # yaml-language-server: $schema=sdg-project.schema.json
                # Custom header comment
                name: cli-migrate-demo
                dialect: POSTGRESQL
                seed: 7 # lucky seed
                """;
        Files.writeString(projectYaml, original, StandardCharsets.UTF_8);

        // 1. Default dry-run in --json mode does not touch file on disk
        ExecResult dryJson = exec("--json", "migrate-config", "-p", projectYaml.toString());
        assertThat(dryJson.exitCode()).isZero();
        JsonNode dryNode = CliContext.JSON.readTree(dryJson.stdout().trim());
        assertThat(dryNode.get("fromVersion").asString()).isEqualTo("0.5");
        assertThat(dryNode.get("toVersion").asString()).isEqualTo("0.6");
        assertThat(dryNode.get("changed").asBoolean()).isTrue();
        assertThat(dryNode.get("written").asBoolean()).isFalse();
        assertThat(dryNode.get("dryRun").asBoolean()).isTrue();
        assertThat(dryNode.get("notes")).isNotEmpty();
        assertThat(dryNode.get("updatedYaml").asString())
                .contains("# Custom header comment")
                .contains("schemaVersion: \"0.6\"")
                .contains("seed: 7 # lucky seed");
        assertThat(Files.readString(projectYaml, StandardCharsets.UTF_8)).isEqualTo(original);

        // 2. Human dry-run text output
        ExecResult dryText = exec("migrate-config", "-p", projectYaml.toString(), "--no-color");
        assertThat(dryText.exitCode()).isZero();
        assertThat(dryText.stdout()).contains("DRY RUN").contains("--write");
        assertThat(Files.readString(projectYaml, StandardCharsets.UTF_8)).isEqualTo(original);

        // 3. --write upgrades file on disk and preserves all comments
        ExecResult writeText = exec("migrate-config", "-p", projectYaml.toString(), "--write", "--no-color");
        assertThat(writeText.exitCode()).isZero();
        assertThat(writeText.stdout()).contains("MIGRATED").contains("0.5 -> 0.6");
        String afterWrite = Files.readString(projectYaml, StandardCharsets.UTF_8);
        assertThat(afterWrite).isEqualTo("""
                # yaml-language-server: $schema=sdg-project.schema.json
                # Custom header comment
                schemaVersion: "0.6"
                name: cli-migrate-demo
                dialect: POSTGRESQL
                seed: 7 # lucky seed
                """);

        // 4. Subsequent run is idempotent (UP TO DATE / changed=false)
        ExecResult upToDateText = exec("migrate-config", "-p", projectYaml.toString(), "--write", "--no-color");
        assertThat(upToDateText.exitCode()).isZero();
        assertThat(upToDateText.stdout()).contains("UP TO DATE");

        ExecResult upToDateJson = exec("--json", "migrate-config", "-p", projectYaml.toString(), "--write");
        assertThat(upToDateJson.exitCode()).isZero();
        JsonNode upToDateNode = CliContext.JSON.readTree(upToDateJson.stdout().trim());
        assertThat(upToDateNode.get("changed").asBoolean()).isFalse();
        assertThat(upToDateNode.get("written").asBoolean()).isFalse();
    }

    @Test
    void rejectsFutureSchemaVersionAndMissingFile(@TempDir Path tempDir) throws Exception {
        Path futureYaml = tempDir.resolve("future.yaml");
        Files.writeString(futureYaml, "schemaVersion: \"0.9\"\nname: future-proj\n", StandardCharsets.UTF_8);

        ExecResult futureRes = exec("migrate-config", "-p", futureYaml.toString());
        assertThat(futureRes.exitCode()).isEqualTo(1);

        ExecResult missingRes = exec("migrate-config", "-p", tempDir.resolve("missing.yaml").toString());
        assertThat(missingRes.exitCode()).isEqualTo(1);
    }

    private record ExecResult(int exitCode, String stdout, String stderr) {}

    private static ExecResult exec(String... args) {
        PrintStream origOut = System.out;
        PrintStream origErr = System.err;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
        int code;
        try {
            code = new CommandLine(new SdgCli()).execute(args);
        } finally {
            System.setOut(origOut);
            System.setErr(origErr);
        }
        return new ExecResult(
                code,
                out.toString(StandardCharsets.UTF_8),
                err.toString(StandardCharsets.UTF_8)
        );
    }
}
