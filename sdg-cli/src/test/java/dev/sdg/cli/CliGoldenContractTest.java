package dev.sdg.cli;

import dev.sdg.core.config.ParentCardinalityRuleConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.dialect.DialectType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;
import tools.jackson.databind.JsonNode;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Golden help-output, exit-code, and JSON-schema contract tests for the SDG Studio CLI.
 * Prevents unintended breaking changes to CLI subcommands, flags, exit codes, and {@code --json} shapes.
 */
class CliGoldenContractTest {

    private record ExecResult(int exitCode, String stdout, String stderr) {}

    private static final String BASELINE_DDL = """
            CREATE TABLE customers (
                id INT PRIMARY KEY,
                email VARCHAR(120) NOT NULL UNIQUE,
                status VARCHAR(20) NOT NULL CHECK (status IN ('ACTIVE', 'INACTIVE'))
            );
            CREATE TABLE orders (
                order_id INT PRIMARY KEY,
                customer_id INT NOT NULL REFERENCES customers(id),
                amount DECIMAL(10, 2) NOT NULL
            );
            """;

    private static final String DRIFTED_BREAKING_DDL = """
            CREATE TABLE customers (
                id INT PRIMARY KEY,
                email VARCHAR(60) NOT NULL UNIQUE
            );
            CREATE TABLE orders (
                order_id INT PRIMARY KEY,
                customer_id INT NOT NULL REFERENCES customers(id),
                amount DECIMAL(10, 2) NOT NULL,
                currency CHAR(3) NOT NULL
            );
            CREATE TABLE audit_events (
                event_id INT PRIMARY KEY,
                created_at DATE NOT NULL
            );
            """;

    @Test
    void rootAndSubcommandHelpPreserveCanonicalCommandsAndFlags() {
        ExecResult rootHelp = execCli("--help");
        assertThat(rootHelp.exitCode()).isZero();
        assertThat(rootHelp.stdout())
                .contains("Usage: sdg")
                .contains("--json", "-q, --quiet", "-v, --verbose", "--no-color", "-h, --help", "-V, --version")
                .contains("init", "doctor", "inspect", "validate", "migrate-config", "diff", "plan", "profile", "apply-profile", "apply-pack")
                .contains("generate", "copy-mask", "rollback", "vend", "checkout", "release", "benchmark", "generate-completion");

        // Subcommand --help contracts
        assertSubcommandHelp("validate", "-p, --project", "-d, --ddl", "--jdbc-url", "--strict", "--fix", "--json");
        assertSubcommandHelp("migrate-config", "-p, --project", "--write", "--json");
        assertSubcommandHelp("plan", "-p, --project", "-d, --ddl", "--json");
        assertSubcommandHelp("diff", "--baseline", "--current", "-p, --project", "--dialect", "--fail-on-breaking", "--json");
        assertSubcommandHelp("doctor", "--drivers-dir", "--server-url", "--json");
        assertSubcommandHelp("generate", "-p, --project", "-f, --format", "-o, --output", "--seed", "--bulk-mode", "--report-json", "--report-md", "--json");
        assertSubcommandHelp("inspect", "-p, --project", "-d, --ddl", "--dialect", "--jdbc-url", "--json");
        assertSubcommandHelp("init", "--pack", "--dialect", "--force", "--json");
        assertSubcommandHelp("apply-pack", "-p, --project", "--pack", "--write", "--overwrite", "--json");
    }

    @Test
    void enforcesCanonicalExitCodesAcrossSuccessAndErrorPaths(@TempDir Path tempDir) throws Exception {
        Path projectYaml = createValidProject(tempDir);
        Path outDir = tempDir.resolve("gen-out");

        // Exit 0 on valid validate, plan, doctor, inspect, generate
        assertThat(execCli("validate", "-p", projectYaml.toString(), "--no-color").exitCode()).isZero();
        assertThat(execCli("plan", "-p", projectYaml.toString(), "--no-color").exitCode()).isZero();
        assertThat(execCli("doctor", "--no-color").exitCode()).isZero();
        assertThat(execCli("inspect", "-p", projectYaml.toString(), "--no-color").exitCode()).isZero();
        assertThat(execCli("generate", "-p", projectYaml.toString(), "-f", "SQL,CSV", "-o", outDir.toString(), "--no-color").exitCode()).isZero();

        // Non-zero exit (1) on missing project file
        Path missingYaml = tempDir.resolve("does-not-exist.yaml");
        assertThat(execCli("validate", "-p", missingYaml.toString()).exitCode()).isEqualTo(1);
        assertThat(execCli("plan", "-p", missingYaml.toString()).exitCode()).isEqualTo(1);
        assertThat(execCli("generate", "-p", missingYaml.toString(), "-o", outDir.toString()).exitCode()).isEqualTo(1);

        // Non-zero exit (1) on invalid / malformed YAML
        Path badYaml = tempDir.resolve("invalid.yaml");
        Files.writeString(badYaml, "name: [unclosed\n  invalid: : yaml:\n", StandardCharsets.UTF_8);
        assertThat(execCli("validate", "-p", badYaml.toString()).exitCode()).isEqualTo(1);

        // Picocli usage error exit code (2) on unknown flag or missing required option
        assertThat(execCli("--definitely-unknown-flag").exitCode()).isEqualTo(2);
        assertThat(execCli("validate", "--not-a-real-flag").exitCode()).isEqualTo(2);
        assertThat(execCli("validate").exitCode()).isEqualTo(2);

        // Exit 1 on validate --strict when advisory warning exists (exit 0 without --strict)
        Path warnYaml = createProjectWithWarning(tempDir);
        assertThat(execCli("validate", "-p", warnYaml.toString(), "--no-color").exitCode()).isZero();
        assertThat(execCli("validate", "-p", warnYaml.toString(), "--strict", "--no-color").exitCode()).isEqualTo(1);

        // Exit 2 on diff --fail-on-breaking when breaking schema drift exists
        Path baseDdl = tempDir.resolve("base.sql");
        Path driftedDdl = tempDir.resolve("drifted.sql");
        Files.writeString(baseDdl, BASELINE_DDL, StandardCharsets.UTF_8);
        Files.writeString(driftedDdl, DRIFTED_BREAKING_DDL, StandardCharsets.UTF_8);
        assertThat(execCli("diff", "--baseline", baseDdl.toString(), "--current", driftedDdl.toString(), "--fail-on-breaking").exitCode())
                .isEqualTo(2);
    }

    @Test
    void jsonOutputsConformStrictlyToPublishedSchemas(@TempDir Path tempDir) throws Exception {
        Path projectYaml = createValidProject(tempDir);
        Path warnYaml = createProjectWithWarning(tempDir);
        Path outDir = tempDir.resolve("json-gen-out");

        // 1. validate --json (clean + warning/--strict)
        ExecResult valOk = execCli("--json", "validate", "-p", projectYaml.toString());
        assertThat(valOk.exitCode()).as("stderr=%s", valOk.stderr()).isZero();
        JsonNode valOkJson = parseStrictJson(valOk.stdout());
        assertMatchesSchema(valOkJson, loadSchema("validate.schema.json"));
        assertThat(valOkJson.get("valid").asBoolean()).isTrue();
        assertThat(valOkJson.get("tables").asInt()).isEqualTo(2);
        assertThat(valOkJson.get("errors").asInt()).isZero();

        ExecResult valStrict = execCli("--json", "validate", "-p", warnYaml.toString(), "--strict");
        assertThat(valStrict.exitCode()).isEqualTo(1);
        JsonNode valStrictJson = parseStrictJson(valStrict.stdout());
        assertMatchesSchema(valStrictJson, loadSchema("validate.schema.json"));
        assertThat(valStrictJson.get("valid").asBoolean()).isFalse();
        assertThat(valStrictJson.get("warnings").asInt()).isGreaterThanOrEqualTo(1);

        // 2. plan --json
        ExecResult planRes = execCli("--json", "plan", "-p", projectYaml.toString());
        assertThat(planRes.exitCode()).as("stderr=%s", planRes.stderr()).isZero();
        JsonNode planJson = parseStrictJson(planRes.stdout());
        assertMatchesSchema(planJson, loadSchema("plan.schema.json"));
        assertThat(planJson.get("insertOrder")).hasSize(2);
        assertThat(planJson.get("deleteOrder")).hasSize(2);

        // 3. doctor --json
        ExecResult doctorRes = execCli("--json", "doctor");
        assertThat(doctorRes.exitCode()).as("stderr=%s", doctorRes.stderr()).isZero();
        JsonNode doctorJson = parseStrictJson(doctorRes.stdout());
        assertMatchesSchema(doctorJson, loadSchema("doctor.schema.json"));
        assertThat(doctorJson.get("ok").asBoolean()).isTrue();
        assertThat(doctorJson.get("checks")).isNotEmpty();

        // 4. diff --json (with breaking changes & impacted rules)
        Path baseDdl = tempDir.resolve("schema.sql");
        Path driftedDdl = tempDir.resolve("schema-v2.sql");
        Files.writeString(driftedDdl, DRIFTED_BREAKING_DDL, StandardCharsets.UTF_8);
        ExecResult diffRes = execCli(
                "--json", "diff",
                "--baseline", baseDdl.toString(),
                "--current", driftedDdl.toString(),
                "-p", projectYaml.toString(),
                "--dialect", "POSTGRESQL"
        );
        assertThat(diffRes.exitCode()).as("stderr=%s", diffRes.stderr()).isZero();
        JsonNode diffJson = parseStrictJson(diffRes.stdout());
        assertMatchesSchema(diffJson, loadSchema("diff.schema.json"));
        assertThat(diffJson.get("hasChanges").asBoolean()).isTrue();
        assertThat(diffJson.get("hasBreakingChanges").asBoolean()).isTrue();

        // 5. generate --json
        ExecResult genRes = execCli(
                "--json", "generate",
                "-p", projectYaml.toString(),
                "-f", "SQL,CSV",
                "-o", outDir.toString(),
                "--seed", "2026"
        );
        assertThat(genRes.exitCode()).as("stderr=%s", genRes.stderr()).isZero();
        JsonNode genJson = parseStrictJson(genRes.stdout());
        assertMatchesSchema(genJson, loadSchema("generate.schema.json"));
        assertThat(genJson.get("rowsGenerated").asLong()).isEqualTo(15L);
        assertThat(genJson.get("seed").asLong()).isEqualTo(2026L);
        assertThat(genJson.get("allAssertionsPassed").asBoolean()).isTrue();

        // 6. inspect --json
        ExecResult inspRes = execCli("--json", "inspect", "-p", projectYaml.toString());
        assertThat(inspRes.exitCode()).as("stderr=%s", inspRes.stderr()).isZero();
        JsonNode inspJson = parseStrictJson(inspRes.stdout());
        assertMatchesSchema(inspJson, loadSchema("inspect.schema.json"));
        assertThat(inspJson.get("dialect").asString()).isEqualTo("POSTGRESQL");
        assertThat(inspJson.get("tableCount").asInt()).isEqualTo(2);
    }

    private static void assertSubcommandHelp(String subcommand, String... expectedTokens) {
        CommandLine root = new CommandLine(new SdgCli());
        CommandLine sub = root.getSubcommands().get(subcommand);
        assertThat(sub).as("Subcommand '%s' must be registered on SdgCli", subcommand).isNotNull();
        StringWriter sw = new StringWriter();
        sub.usage(new PrintWriter(sw, true));
        String helpText = sw.toString();
        assertThat(helpText).contains("Usage: sdg " + subcommand);
        for (String token : expectedTokens) {
            assertThat(helpText)
                    .as("%s usage help must contain '%s'", subcommand, token)
                    .contains(token);
        }
    }

    private static Path createValidProject(Path dir) throws Exception {
        Files.writeString(dir.resolve("schema.sql"), BASELINE_DDL, StandardCharsets.UTF_8);
        ProjectConfig cfg = new ProjectConfig();
        cfg.setName("contract-proj");
        cfg.setDialect(DialectType.POSTGRESQL);
        cfg.setSeed(42L);
        cfg.setDdlFiles(List.of("schema.sql"));

        TableConfig cust = new TableConfig();
        cust.setRows(5);
        TableConfig ord = new TableConfig();
        ord.setRows(10);
        cfg.getTables().put("customers", cust);
        cfg.getTables().put("orders", ord);

        Path yaml = dir.resolve("sdg-project.yaml");
        new ProjectConfigLoader().save(cfg, yaml);
        return yaml;
    }

    private static Path createProjectWithWarning(Path dir) throws Exception {
        Files.writeString(dir.resolve("schema.sql"), BASELINE_DDL, StandardCharsets.UTF_8);
        ProjectConfig cfg = new ProjectConfig();
        cfg.setName("warn-contract-proj");
        cfg.setDialect(DialectType.POSTGRESQL);
        cfg.setDdlFiles(List.of("schema.sql"));

        TableConfig cust = new TableConfig();
        cust.setRows(5);
        TableConfig ord = new TableConfig();
        ord.setParentTable("customers");
        ord.getParentCardinalityRules().add(ParentCardinalityRuleConfig.of("r1", "#parent['status'] == 'ACTIVE'", 1, 2));
        ord.getParentCardinalityRules().add(ParentCardinalityRuleConfig.of("r2", "#parent['status'] == 'ACTIVE'", 2, 3));
        cfg.getTables().put("customers", cust);
        cfg.getTables().put("orders", ord);

        Path yaml = dir.resolve("warn-project.yaml");
        new ProjectConfigLoader().save(cfg, yaml);
        return yaml;
    }

    private static JsonNode parseStrictJson(String stdout) {
        assertThat(stdout).as("CLI --json stdout must not be blank").isNotBlank();
        String trimmed = stdout.trim();
        assertThat(trimmed).as("CLI --json output must be pure JSON without extra prose").startsWith("{").endsWith("}");
        return CliContext.JSON.readTree(trimmed);
    }

    private static JsonNode loadSchema(String schemaFile) throws Exception {
        try (InputStream is = CliGoldenContractTest.class.getResourceAsStream("/schemas/" + schemaFile)) {
            assertThat(is).as("Schema resource /schemas/%s must exist", schemaFile).isNotNull();
            return CliContext.JSON.readTree(is.readAllBytes());
        }
    }

    private static void assertMatchesSchema(JsonNode actual, JsonNode schema) {
        List<String> violations = new ArrayList<>();
        validateNode("$", actual, schema, violations);
        assertThat(violations)
                .as("JSON contract schema violations for %s", schema.path("title").asString())
                .isEmpty();
    }

    private static void validateNode(String path, JsonNode node, JsonNode schema, List<String> violations) {
        if (schema.has("type")) {
            String expectedType = schema.get("type").asString();
            boolean typeOk = switch (expectedType) {
                case "object" -> node.isObject();
                case "array" -> node.isArray();
                case "string" -> node.isString();
                case "boolean" -> node.isBoolean();
                case "integer" -> node.isIntegralNumber();
                case "number" -> node.isNumber();
                case "null" -> node.isNull();
                default -> false;
            };
            if (!typeOk) {
                violations.add(path + ": expected type '" + expectedType + "' but got " + node.getNodeType() + " (" + node + ")");
                return;
            }
        }

        if (schema.has("enum")) {
            boolean matched = false;
            for (JsonNode allowed : schema.get("enum")) {
                if (allowed.equals(node)) {
                    matched = true;
                    break;
                }
            }
            if (!matched) {
                violations.add(path + ": value " + node + " not in enum " + schema.get("enum"));
            }
        }

        if (schema.has("minimum") && node.isNumber()) {
            double min = schema.get("minimum").asDouble();
            if (node.asDouble() < min) {
                violations.add(path + ": value " + node.asDouble() + " < minimum " + min);
            }
        }

        if (node.isObject()) {
            if (schema.has("required")) {
                for (JsonNode req : schema.get("required")) {
                    String field = req.asString();
                    if (!node.has(field) || node.get(field).isNull()) {
                        violations.add(path + ": missing required property '" + field + "'");
                    }
                }
            }
            Set<String> declared = new HashSet<>();
            JsonNode props = schema.get("properties");
            if (props != null && props.isObject()) {
                for (Map.Entry<String, JsonNode> entry : props.properties()) {
                    declared.add(entry.getKey());
                    if (node.has(entry.getKey())) {
                        validateNode(path + "." + entry.getKey(), node.get(entry.getKey()), entry.getValue(), violations);
                    }
                }
            }
            if (schema.has("additionalProperties")) {
                JsonNode addl = schema.get("additionalProperties");
                for (Map.Entry<String, JsonNode> entry : node.properties()) {
                    if (declared.contains(entry.getKey())) continue;
                    if (addl.isBoolean() && !addl.asBoolean()) {
                        violations.add(path + ": unexpected additional property '" + entry.getKey() + "'");
                    } else if (addl.isObject()) {
                        validateNode(path + "." + entry.getKey(), entry.getValue(), addl, violations);
                    }
                }
            }
        } else if (node.isArray() && schema.has("items")) {
            JsonNode itemSchema = schema.get("items");
            for (int i = 0; i < node.size(); i++) {
                validateNode(path + "[" + i + "]", node.get(i), itemSchema, violations);
            }
        }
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
