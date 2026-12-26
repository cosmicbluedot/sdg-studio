package dev.sdg.cli.cmd;

import dev.sdg.cli.SdgCli;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Adversarial CLI probes for invalid pack names and path-traversal attempts on
 * {@code sdg init --pack} and {@code sdg apply-pack --pack}.
 */
class V08CliAdversarialTest {

    private record ExecResult(int exitCode, String stdout, String stderr) {}

    @Test
    void initAndApplyPackRejectPathTraversalAndUnknownPackNamesCleanly(@TempDir Path tempDir) {
        Path validDir = tempDir.resolve("valid");
        assertThat(execCli("init", validDir.toString(), "--no-color").exitCode()).isZero();
        Path yamlPath = validDir.resolve("sdg-project.yaml");

        for (String malicious : new String[]{
                "../../etc/passwd",
                "../packs/banking-ledger",
                "..\\..\\secret.yaml",
                "banking-ledger.yaml",
                "/packs/banking-ledger.yaml",
                "UNKNOWN_PACK"
        }) {
            Path initTarget = tempDir.resolve("bad-" + Math.abs(malicious.hashCode()));
            ExecResult initRes = execCli("init", initTarget.toString(), "--pack", malicious, "--no-color");
            assertThat(initRes.exitCode())
                    .as("init --pack '%s' must reject non-zero", malicious)
                    .isNotZero();
            assertThat(initTarget.resolve("sdg-project.yaml")).doesNotExist();

            ExecResult applyRes = execCli("apply-pack", "-p", yamlPath.toString(), "--pack", malicious, "--no-color");
            assertThat(applyRes.exitCode())
                    .as("apply-pack --pack '%s' must reject non-zero", malicious)
                    .isNotZero();
        }
        ExecResult blankApplyRes = execCli("apply-pack", "-p", yamlPath.toString(), "--pack", "   ", "--no-color");
        assertThat(blankApplyRes.exitCode()).isNotZero();
    }

    private static ExecResult execCli(String... args) {
        PrintStream origOut = System.out;
        PrintStream origErr = System.err;
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        StringWriter picoOut = new StringWriter();
        StringWriter picoErr = new StringWriter();
        System.setOut(new PrintStream(outBuf, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(errBuf, true, StandardCharsets.UTF_8));
        int exitCode;
        try {
            CommandLine cli = new CommandLine(new SdgCli());
            cli.setOut(new PrintWriter(picoOut, true));
            cli.setErr(new PrintWriter(picoErr, true));
            exitCode = cli.execute(args);
        } finally {
            System.setOut(origOut);
            System.setErr(origErr);
        }
        return new ExecResult(
                exitCode,
                outBuf.toString(StandardCharsets.UTF_8) + picoOut,
                errBuf.toString(StandardCharsets.UTF_8) + picoErr
        );
    }
}
