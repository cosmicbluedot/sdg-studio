package dev.sdg.cli.cmd;

import dev.sdg.cli.CliContext;
import dev.sdg.cli.SdgCli;
import dev.sdg.cli.SecretResolver;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.config.RuleConflictFixer;
import dev.sdg.core.config.ValidationIssue;
import dev.sdg.core.masking.PiiPolicyGateEvaluator;
import dev.sdg.core.masking.PolicyGateFormatter;
import dev.sdg.core.schema.SchemaModel;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.Callable;

@Command(name = "validate", description = "Validate sdg-project.yaml rules against DDL or live DB schema (CI/CD gate).")
public final class ValidateCommand implements Callable<Integer> {

    @ParentCommand SdgCli parent;

    @Option(names = {"-p", "--project"}, required = true, description = "Path to sdg-project.yaml") Path projectFile;
    @Option(names = {"-d", "--ddl"}, description = "Override DDL file(s)") List<Path> ddlFiles;
    @Option(names = "--jdbc-url", description = "Validate against live JDBC DB instead of DDLs") String jdbcUrl;
    @Option(names = "--user") String user;
    @Option(names = "--password") String password;
    @Option(names = "--password-env", description = "Read DB password from environment variable") String passwordEnv;
    @Option(names = "--password-stdin", description = "Read DB password from stdin") boolean passwordStdin;
    @Option(names = "--schema") List<String> schemas;
    @Option(names = "--drivers-dir") Path driversDir;
    @Option(names = "--strict", description = "Also fail (exit 1) when advisory WARNINGs are present") boolean strict;
    @Option(names = "--fix", description = "Automatically apply deterministic quick-fixes and save updated YAML") boolean fix;
    @Option(names = "--policy-gate", description = "Evaluate fail-closed PII masking policy gate against schema and masking config") boolean policyGate;
    @Option(names = "--policy-format", defaultValue = "text", description = "PII policy gate output format: text, json, sarif, junit (default: ${DEFAULT-VALUE})") String policyFormat;
    @Option(names = "--policy-out", description = "Optional output file path to write SARIF 2.1.0, JUnit XML, JSON, or text policy report") Path policyOut;

    @Override
    public Integer call() throws Exception {
        CliContext ctx = parent.ctx;
        ctx.ensurePluginsLoaded();
        Path projectDir = projectFile.toAbsolutePath().getParent();
        String resolvedPass = SecretResolver.resolve(password, passwordEnv, passwordStdin, projectDir);

        ProjectConfigLoader loader = new ProjectConfigLoader();
        ProjectConfig cfg = loader.load(projectFile);
        SchemaModel schema = CliContext.loadSchemaForDialect(projectFile, ddlFiles, cfg.getDialectId(), jdbcUrl, user, resolvedPass, schemas, driversDir);

        List<String> appliedFixes = new ArrayList<>();
        if (fix) {
            for (int round = 0; round < 10; round++) {
                List<ValidationIssue> current = loader.validateDetailed(schema, cfg);
                ValidationIssue fixable = current.stream()
                        .filter(i -> i.quickFix() != null)
                        .findFirst()
                        .orElse(null);
                if (fixable == null) break;
                cfg = RuleConflictFixer.applyFix(schema, cfg, fixable.quickFix());
                appliedFixes.add(fixable.code() + ": " + fixable.quickFix().label());
            }
            if (!appliedFixes.isEmpty()) {
                loader.save(cfg, projectFile);
            }
        }

        List<ValidationIssue> detailed = loader.validateDetailed(schema, cfg);
        List<ValidationIssue> errors = detailed.stream()
                .filter(i -> i.severity() == ValidationIssue.Severity.ERROR).toList();
        List<ValidationIssue> warnings = detailed.stream()
                .filter(i -> i.severity() == ValidationIssue.Severity.WARNING).toList();
        boolean failed = !errors.isEmpty() || (strict && !warnings.isEmpty());

        PiiPolicyGateEvaluator.PiiPolicyReport policyReport = null;
        String normalizedFormat = normalizePolicyFormat(policyFormat);
        String artifactUri = fileNameOrDefault(projectFile, "sdg-project.yaml");
        if (policyGate) {
            policyReport = PiiPolicyGateEvaluator.evaluate(schema, cfg.getMasking());
            boolean policyFailed = policyReport.unmaskedBlockers() > 0
                    || (strict && policyReport.fkDriftWarnings() > 0);
            failed = failed || policyFailed;

            if (policyOut != null) {
                String fileFmt = resolveOutputFormat(normalizedFormat, policyOut);
                String rendered = renderPolicyReport(policyReport, fileFmt, artifactUri, strict);
                Path absOut = policyOut.toAbsolutePath().normalize();
                Path parentDir = absOut.getParent();
                if (parentDir != null) {
                    Files.createDirectories(parentDir);
                }
                Files.writeString(absOut, rendered, StandardCharsets.UTF_8);
            }

            if (("sarif".equals(normalizedFormat) || "junit".equals(normalizedFormat)) && policyOut == null) {
                System.out.print(renderPolicyReport(policyReport, normalizedFormat, artifactUri, strict));
                return failed ? 1 : 0;
            }
            if ("json".equals(normalizedFormat) && !ctx.json && policyOut == null) {
                System.out.print(PolicyGateFormatter.toJson(policyReport));
                return failed ? 1 : 0;
            }
        }

        if (ctx.json) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("valid", !failed);
            out.put("tables", schema.tableCount());
            out.put("errors", errors.size());
            out.put("warnings", warnings.size());
            out.put("appliedFixes", appliedFixes);
            out.put("issues", detailed);
            if (policyReport != null) {
                out.put("policyGate", policyReport);
            }
            ctx.printJson(out);
            return failed ? 1 : 0;
        }

        if (!appliedFixes.isEmpty()) {
            ctx.info(ctx.okTag("Fixed") + " " + appliedFixes.size() + " issue(s) in " + projectFile + ":");
            for (String f : appliedFixes) ctx.info("  ✓ " + f);
        }

        if (detailed.isEmpty() && policyReport == null) {
            ctx.info(ctx.okTag("VALID") + ": No configuration issues found (" + schema.tableCount() + " tables).");
            return 0;
        }

        for (ValidationIssue e : errors) {
            printDiagnostic(ctx, e, true);
        }
        for (ValidationIssue w : warnings) {
            printDiagnostic(ctx, w, false);
        }

        if (policyReport != null) {
            ctx.info(PolicyGateFormatter.toText(policyReport, strict).stripTrailing());
            if (policyOut != null) {
                ctx.info("Wrote PII policy gate report (" + resolveOutputFormat(normalizedFormat, policyOut) + ") to " + policyOut);
            }
        }

        if (failed) {
            ctx.error(String.format("%s: %d error(s), %d warning(s)%s.",
                    ctx.errTag("INVALID"), errors.size(), warnings.size(),
                    policyReport != null
                            ? String.format(", %d PII blocker(s), %d FK drift warning(s)",
                                    policyReport.unmaskedBlockers(), policyReport.fkDriftWarnings())
                            : ""));
            return 1;
        }
        if (warnings.isEmpty() && (policyReport == null || policyReport.fkDriftWarnings() == 0)) {
            ctx.info(ctx.okTag("VALID") + ": No configuration issues found (" + schema.tableCount() + " tables).");
            return 0;
        }
        ctx.info(String.format("%s: 0 error(s), %d warning(s) (%d tables).",
                ctx.warnTag("VALID WITH WARNINGS"), warnings.size(), schema.tableCount()));
        return 0;
    }

    private static String normalizePolicyFormat(String raw) {
        if (raw == null || raw.isBlank()) return "text";
        String fmt = raw.trim().toLowerCase(Locale.ROOT);
        return switch (fmt) {
            case "text", "json", "sarif", "junit" -> fmt;
            default -> throw new IllegalArgumentException(
                    "Unsupported --policy-format '" + raw + "'. Supported values: text, json, sarif, junit.");
        };
    }

    private static String resolveOutputFormat(String normalizedFormat, Path outPath) {
        if (!"text".equals(normalizedFormat)) {
            return normalizedFormat;
        }
        String name = fileNameOrDefault(outPath, "").toLowerCase(Locale.ROOT);
        if (name.endsWith(".sarif") || name.endsWith(".sarif.json")) return "sarif";
        if (name.endsWith(".xml")) return "junit";
        if (name.endsWith(".json")) return "json";
        return "text";
    }

    private static String fileNameOrDefault(Path path, String fallback) {
        Path fn = path != null ? path.getFileName() : null;
        return fn != null ? fn.toString() : fallback;
    }

    private static String renderPolicyReport(
            PiiPolicyGateEvaluator.PiiPolicyReport report,
            String format,
            String artifactUri,
            boolean strict
    ) {
        return switch (format) {
            case "sarif" -> PolicyGateFormatter.toSarif(report, artifactUri);
            case "junit" -> PolicyGateFormatter.toJunitXml(report, strict);
            case "json" -> PolicyGateFormatter.toJson(report);
            default -> PolicyGateFormatter.toText(report, strict);
        };
    }

    private static void printDiagnostic(CliContext ctx, ValidationIssue issue, boolean isError) {
        String tag = isError ? ctx.errTag("error[" + issue.code() + "]") : ctx.warnTag("warning[" + issue.code() + "]");
        String loc = issue.table() != null
                ? issue.table() + (issue.column() != null ? "." + issue.column() : "")
                : "project";
        StringBuilder sb = new StringBuilder();
        sb.append(tag).append(": ").append(issue.message()).append("\n");
        sb.append("  ").append(ctx.dim("-->")).append(" ").append(loc);
        if (issue.ruleType() != null) sb.append(" ").append(ctx.dim("(" + issue.ruleType() + ")"));
        if (issue.precedenceNote() != null) {
            sb.append("\n  ").append(ctx.dim("= note:")).append(" ").append(issue.precedenceNote());
        }
        if (issue.quickFix() != null) {
            sb.append("\n  ").append(ctx.cyan("= help:")).append(" ").append(issue.quickFix().label())
                    .append(ctx.dim(" (run with --fix)"));
        }
        if (isError) ctx.error(sb.toString());
        else ctx.info(sb.toString());
    }
}
