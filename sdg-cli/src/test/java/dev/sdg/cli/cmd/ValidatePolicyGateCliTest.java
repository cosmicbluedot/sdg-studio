package dev.sdg.cli.cmd;

import dev.sdg.cli.CliContext;
import dev.sdg.cli.SdgCli;
import dev.sdg.core.config.MaskingConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.DataMasker.MaskStrategy;
import dev.sdg.core.masking.PolicyGateFormatter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.w3c.dom.Document;
import org.xml.sax.InputSource;
import picocli.CommandLine;
import tools.jackson.databind.JsonNode;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ValidatePolicyGateCliTest {

    private record ExecResult(int exitCode, String stdout, String stderr) {}

    private static final String PII_DDL = """
            CREATE TABLE customers (
                id INT PRIMARY KEY,
                email VARCHAR(120) NOT NULL,
                ssn VARCHAR(20) NOT NULL,
                phone VARCHAR(30) NULL
            );
            CREATE TABLE orders (
                order_id INT PRIMARY KEY,
                customer_id INT NOT NULL REFERENCES customers(id),
                amount DECIMAL(10, 2) NOT NULL
            );
            """;

    @Test
    void policyGateFailsOnUnmaskedPiiAndEmitsValidSarifAndJunitToStdoutAndFiles(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("schema.sql"), PII_DDL, StandardCharsets.UTF_8);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setName("policy-cli-test");
        cfg.setDialect(DialectType.POSTGRESQL);
        cfg.setDdlFiles(List.of("schema.sql"));
        MaskingConfig masking = new MaskingConfig();
        // email masked, phone exempted, ssn UNMASKED -> blocker; customers.id masked with FPE_INTEGER while orders.customer_id unmasked -> FK drift
        masking.setTables(Map.of(
                "customers", Map.of(
                        "id", MaskStrategy.FPE_INTEGER,
                        "email", MaskStrategy.EMAIL
                )
        ));
        masking.setExemptions(Map.of(
                "customers", Map.of("phone", "DPO-2026-07: Support hotline numbers only")
        ));
        cfg.setMasking(masking);
        Path yaml = tempDir.resolve("sdg-project.yaml");
        new ProjectConfigLoader().save(cfg, yaml);

        // 1. Default text mode fails with exit 1 and lists UNMASKED_BLOCKER + FK_DRIFT_WARNING
        ExecResult textRes = execCli("--no-color", "validate", "-p", yaml.toString(), "--policy-gate");
        assertThat(textRes.exitCode()).isEqualTo(1);
        assertThat(textRes.stdout())
                .contains("PII Policy Gate: FAIL")
                .contains("UNMASKED_BLOCKER")
                .contains("customers.ssn")
                .contains("EXEMPTED")
                .contains("FK_DRIFT_WARNING");

        // 2. SARIF 2.1.0 emitted directly to stdout
        ExecResult sarifStdout = execCli(
                "validate", "-p", yaml.toString(),
                "--policy-gate", "--policy-format", "sarif"
        );
        assertThat(sarifStdout.exitCode()).isEqualTo(1);
        JsonNode sarifNode = CliContext.JSON.readTree(sarifStdout.stdout());
        assertThat(sarifNode.get("version").asString()).isEqualTo("2.1.0");
        assertThat(sarifNode.get("runs").get(0).get("results")).hasSize(2);
        assertThat(sarifStdout.stdout()).contains(PolicyGateFormatter.RULE_UNMASKED_PII);
        assertThat(sarifStdout.stdout()).contains(PolicyGateFormatter.RULE_FK_DRIFT);

        // 3. SARIF written to --policy-out file
        Path sarifFile = tempDir.resolve("reports/pii-gate.sarif");
        ExecResult sarifOutRes = execCli(
                "--no-color", "validate", "-p", yaml.toString(),
                "--policy-gate", "--policy-format", "sarif",
                "--policy-out", sarifFile.toString()
        );
        assertThat(sarifOutRes.exitCode()).isEqualTo(1);
        assertThat(sarifFile).exists();
        JsonNode fileSarif = CliContext.JSON.readTree(Files.readString(sarifFile, StandardCharsets.UTF_8));
        assertThat(fileSarif.get("version").asString()).isEqualTo("2.1.0");
        assertThat(fileSarif.get("runs").get(0).get("results")).hasSize(2);

        // 4. JUnit XML emitted to stdout and written to file (--strict promotes FK drift to failure)
        ExecResult junitStdout = execCli(
                "validate", "-p", yaml.toString(),
                "--policy-gate", "--policy-format", "junit"
        );
        assertThat(junitStdout.exitCode()).isEqualTo(1);
        Document nonStrictDoc = parseXml(junitStdout.stdout());
        assertThat(nonStrictDoc.getDocumentElement().getAttribute("failures")).isEqualTo("1");

        Path junitFile = tempDir.resolve("reports/pii-gate.junit.xml");
        ExecResult junitStrictOut = execCli(
                "--no-color", "validate", "-p", yaml.toString(),
                "--policy-gate", "--strict",
                "--policy-format", "junit",
                "--policy-out", junitFile.toString()
        );
        assertThat(junitStrictOut.exitCode()).isEqualTo(1);
        assertThat(junitFile).exists();
        Document strictDoc = parseXml(Files.readString(junitFile, StandardCharsets.UTF_8));
        assertThat(strictDoc.getDocumentElement().getAttribute("failures")).isEqualTo("2");
    }

    @Test
    void policyGatePassesWhenAllPiiCoveredAndFailsOnFkDriftOnlyUnderStrict(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("schema.sql"), PII_DDL, StandardCharsets.UTF_8);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setName("policy-pass-test");
        cfg.setDialect(DialectType.POSTGRESQL);
        cfg.setDdlFiles(List.of("schema.sql"));
        MaskingConfig masking = new MaskingConfig();
        masking.setTables(Map.of(
                "customers", Map.of(
                        "id", MaskStrategy.FPE_INTEGER,
                        "email", MaskStrategy.EMAIL,
                        "ssn", MaskStrategy.FPE_SSN
                )
        ));
        masking.setExemptions(Map.of(
                "customers", Map.of("phone", "DPO-2026-08: Approved exemption")
        ));
        cfg.setMasking(masking);
        Path yaml = tempDir.resolve("sdg-project.yaml");
        new ProjectConfigLoader().save(cfg, yaml);

        // Without --strict: 0 blockers + 1 FK drift warning -> exit 0
        ExecResult nonStrict = execCli("--no-color", "validate", "-p", yaml.toString(), "--policy-gate");
        assertThat(nonStrict.exitCode()).as("stderr=%s", nonStrict.stderr()).isZero();
        assertThat(nonStrict.stdout()).contains("PII Policy Gate: PASS").contains("FK_DRIFT_WARNING");

        // With --strict: FK drift warning causes exit 1
        ExecResult strict = execCli("--no-color", "validate", "-p", yaml.toString(), "--policy-gate", "--strict");
        assertThat(strict.exitCode()).isEqualTo(1);

        // Fix FK drift by aligning orders.customer_id -> FPE_INTEGER; now --strict exits 0
        masking.setTables(Map.of(
                "customers", Map.of(
                        "id", MaskStrategy.FPE_INTEGER,
                        "email", MaskStrategy.EMAIL,
                        "ssn", MaskStrategy.FPE_SSN
                ),
                "orders", Map.of(
                        "customer_id", MaskStrategy.FPE_INTEGER
                )
        ));
        new ProjectConfigLoader().save(cfg, yaml);

        ExecResult cleanStrict = execCli(
                "validate", "-p", yaml.toString(),
                "--policy-gate", "--strict", "--policy-format", "json"
        );
        assertThat(cleanStrict.exitCode()).as("stderr=%s", cleanStrict.stderr()).isZero();
        JsonNode json = CliContext.JSON.readTree(cleanStrict.stdout());
        assertThat(json.get("passed").asBoolean()).isTrue();
        assertThat(json.get("passedStrict").asBoolean()).isTrue();
        assertThat(json.get("unmaskedBlockers").asInt()).isZero();
        assertThat(json.get("fkDriftWarnings").asInt()).isZero();
    }

    private static Document parseXml(String xml) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        return factory.newDocumentBuilder().parse(new InputSource(new StringReader(xml)));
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
        String stdout = outBuf.toString(StandardCharsets.UTF_8) + picoOut;
        String stderr = errBuf.toString(StandardCharsets.UTF_8) + picoErr;
        return new ExecResult(exitCode, stdout, stderr);
    }
}
