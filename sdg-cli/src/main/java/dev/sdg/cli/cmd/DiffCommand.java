package dev.sdg.cli.cmd;

import dev.sdg.cli.CliContext;
import dev.sdg.cli.SdgCli;
import dev.sdg.cli.SecretResolver;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.schema.SchemaDiff;
import dev.sdg.core.schema.SchemaDriftAnalyzer;
import dev.sdg.core.schema.SchemaModel;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.Callable;

@Command(name = "diff", aliases = "drift", description = "Compare baseline DDL against an updated DDL or live DB for schema drift and rule impact.")
public final class DiffCommand implements Callable<Integer> {

    @ParentCommand SdgCli parent;
    @Option(names = "--baseline", required = true, description = "Baseline DDL file(s)") List<Path> baselineDdls;
    @Option(names = "--current", description = "Updated DDL file(s)") List<Path> currentDdls;
    @Option(names = {"-p", "--project"}, description = "Optional sdg-project.yaml to list impacted rules") Path projectFile;
    @Option(names = "--dialect", defaultValue = "GENERIC") DialectType dialect;
    @Option(names = "--jdbc-url", description = "Compare baseline DDL against live DB") String jdbcUrl;
    @Option(names = "--user") String user;
    @Option(names = "--password") String password;
    @Option(names = "--password-env") String passwordEnv;
    @Option(names = "--password-stdin") boolean passwordStdin;
    @Option(names = "--schema") List<String> schemas;
    @Option(names = "--drivers-dir") Path driversDir;
    @Option(names = "--fail-on-breaking", description = "Exit with code 2 if breaking drift is detected") boolean failOnBreaking;

    @Override
    public Integer call() throws Exception {
        CliContext ctx = parent.ctx;
        String pass = SecretResolver.resolve(password, passwordEnv, passwordStdin,
                projectFile != null ? projectFile.toAbsolutePath().getParent() : null);
        SchemaModel base = new DdlSchemaParser().parseFiles(baselineDdls, dialect);
        SchemaModel cur = CliContext.loadSchema(null, currentDdls, dialect, jdbcUrl, user, pass, schemas, driversDir);
        SchemaDiff diff = SchemaDiff.compare(base, cur);

        List<SchemaDriftAnalyzer.ImpactedRule> impacts = List.of();
        if (projectFile != null && Files.exists(projectFile)) {
            ProjectConfig cfg = new ProjectConfigLoader().load(projectFile);
            impacts = SchemaDriftAnalyzer.analyzeImpact(cur, diff, cfg);
        }

        if (ctx.json) {
            ctx.printJson(Map.of(
                    "hasChanges", diff.hasChanges(),
                    "hasBreakingChanges", diff.hasBreakingChanges(),
                    "diff", diff,
                    "impactedRules", impacts
            ));
            return (failOnBreaking && diff.hasBreakingChanges()) ? 2 : 0;
        }

        if (!diff.hasChanges()) {
            ctx.info(ctx.okTag("No schema drift detected."));
            return 0;
        }
        ctx.info("Added tables: " + diff.addedTables());
        ctx.info("Removed tables: " + diff.removedTables());
        for (SchemaDiff.ColumnChange cc : diff.columnChanges()) {
            ctx.info(String.format("  [%s%s] %s.%s: %s",
                    cc.breaking() ? "BREAKING:" : "", cc.kind(), cc.tableId(), cc.columnName(), cc.details()));
        }
        for (SchemaDiff.ConstraintChange cc : diff.constraintChanges()) {
            ctx.info(String.format("  [%s%s] %s (%s): %s",
                    cc.breaking() ? "BREAKING:" : "", cc.kind(), cc.tableId(), cc.name(), cc.details()));
        }
        if (!impacts.isEmpty()) {
            ctx.info("Impacted project rules (" + impacts.size() + "):");
            for (var imp : impacts) {
                ctx.info(String.format("  [%s] %s (%s): %s", imp.severity(), imp.table(), imp.ruleKind(), imp.reason()));
            }
        }
        return (failOnBreaking && diff.hasBreakingChanges()) ? 2 : 0;
    }
}
