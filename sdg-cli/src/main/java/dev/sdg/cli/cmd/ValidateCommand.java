package dev.sdg.cli.cmd;

import dev.sdg.cli.CliContext;
import dev.sdg.cli.SdgCli;
import dev.sdg.cli.SecretResolver;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.config.RuleConflictFixer;
import dev.sdg.core.config.ValidationIssue;
import dev.sdg.core.schema.SchemaModel;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;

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

    @Override
    public Integer call() throws Exception {
        CliContext ctx = parent.ctx;
        Path projectDir = projectFile.toAbsolutePath().getParent();
        String resolvedPass = SecretResolver.resolve(password, passwordEnv, passwordStdin, projectDir);

        ProjectConfigLoader loader = new ProjectConfigLoader();
        ProjectConfig cfg = loader.load(projectFile);
        SchemaModel schema = CliContext.loadSchema(projectFile, ddlFiles, cfg.getDialect(), jdbcUrl, user, resolvedPass, schemas, driversDir);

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

        if (ctx.json) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("valid", !failed);
            out.put("tables", schema.tableCount());
            out.put("errors", errors.size());
            out.put("warnings", warnings.size());
            out.put("appliedFixes", appliedFixes);
            out.put("issues", detailed);
            ctx.printJson(out);
            return failed ? 1 : 0;
        }

        if (!appliedFixes.isEmpty()) {
            ctx.info(ctx.okTag("Fixed") + " " + appliedFixes.size() + " issue(s) in " + projectFile + ":");
            for (String f : appliedFixes) ctx.info("  ✓ " + f);
        }

        if (detailed.isEmpty()) {
            ctx.info(ctx.okTag("VALID") + ": No configuration issues found (" + schema.tableCount() + " tables).");
            return 0;
        }

        for (ValidationIssue e : errors) {
            printDiagnostic(ctx, e, true);
        }
        for (ValidationIssue w : warnings) {
            printDiagnostic(ctx, w, false);
        }

        if (failed) {
            ctx.error(String.format("%s: %d error(s), %d warning(s).", ctx.errTag("INVALID"), errors.size(), warnings.size()));
            return 1;
        }
        ctx.info(String.format("%s: 0 error(s), %d warning(s) (%d tables).",
                ctx.warnTag("VALID WITH WARNINGS"), warnings.size(), schema.tableCount()));
        return 0;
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
