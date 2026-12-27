package dev.sdg.cli.cmd;

import dev.sdg.cli.CliContext;
import dev.sdg.cli.DialectIdConverter;
import dev.sdg.cli.SdgCli;
import dev.sdg.cli.SecretResolver;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.parser.SchemaInputDetector;
import dev.sdg.core.schema.SchemaDiff;
import dev.sdg.core.schema.SchemaDriftAnalyzer;
import dev.sdg.core.schema.SchemaDriftHealer;
import dev.sdg.core.schema.SchemaDriftHealer.HealWithPatchResult;
import dev.sdg.core.schema.SchemaModel;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.Callable;

@Command(name = "diff", aliases = "drift", description = "Compare baseline DDL against an updated DDL or live DB for schema drift and rule impact.")
public final class DiffCommand implements Callable<Integer> {

    @ParentCommand SdgCli parent;
    @Option(names = "--baseline", required = true, description = "Baseline DDL file(s)") List<Path> baselineDdls;
    @Option(names = "--current", description = "Updated DDL file(s)") List<Path> currentDdls;
    @Option(names = {"-p", "--project"}, description = "Optional sdg-project.yaml to list impacted rules or heal drift") Path projectFile;
    @Option(names = "--dialect", defaultValue = "GENERIC", converter = DialectIdConverter.class) DialectId dialect;
    @Option(names = "--jdbc-url", description = "Compare baseline DDL against live DB") String jdbcUrl;
    @Option(names = "--user") String user;
    @Option(names = "--password") String password;
    @Option(names = "--password-env") String passwordEnv;
    @Option(names = "--password-stdin") boolean passwordStdin;
    @Option(names = "--schema") List<String> schemas;
    @Option(names = "--drivers-dir") Path driversDir;
    @Option(names = "--fail-on-breaking", description = "Exit with code 2 if breaking drift is detected") boolean failOnBreaking;
    @Option(names = "--fix", description = "Auto-heal orphaned or incompatible project rules against the current schema") boolean fix;
    @Option(names = "--write", description = "Persist healed YAML back to -p/--project (implies --fix)") boolean write;
    @Option(names = "--patch-out", description = "Optional path to write a unified diff patch of healed YAML changes") Path patchOut;

    @Override
    public Integer call() throws Exception {
        CliContext ctx = parent.ctx;
        ctx.ensurePluginsLoaded();
        boolean runFix = fix || write || patchOut != null;
        if (runFix && projectFile == null) {
            throw new IllegalArgumentException(
                    "Option -p/--project is required when using --fix, --write, or --patch-out.");
        }
        if (runFix && !Files.isRegularFile(projectFile)) {
            throw new IllegalArgumentException("Project file not found: " + projectFile);
        }

        String pass = SecretResolver.resolve(password, passwordEnv, passwordStdin,
                projectFile != null ? projectFile.toAbsolutePath().getParent() : null);
        SchemaModel base = SchemaInputDetector.parse(baselineDdls, dialect);
        SchemaModel cur = CliContext.loadSchemaForDialect(null, currentDdls, dialect, jdbcUrl, user, pass, schemas, driversDir);
        SchemaDiff diff = SchemaDiff.compare(base, cur);

        List<SchemaDriftAnalyzer.ImpactedRule> impacts = List.of();
        HealWithPatchResult heal = null;
        boolean wroteFile = false;

        if (projectFile != null && Files.exists(projectFile)) {
            String originalYaml = Files.readString(projectFile, StandardCharsets.UTF_8);
            ProjectConfig cfg = new ProjectConfigLoader().parseYaml(originalYaml);
            impacts = SchemaDriftAnalyzer.analyzeImpact(cur, diff, cfg);

            if (runFix) {
                Path fileName = projectFile.getFileName();
                String label = fileName != null ? fileName.toString() : "sdg-project.yaml";
                heal = SchemaDriftHealer.autoHealWithPatch(cur, cfg, originalYaml, label);
                boolean changed = !heal.healResult().actionsTaken().isEmpty();
                if (write && changed) {
                    Files.writeString(projectFile, heal.healedYaml(), StandardCharsets.UTF_8);
                    wroteFile = true;
                }
                if (patchOut != null) {
                    Path absPatch = patchOut.toAbsolutePath().normalize();
                    Path patchParent = absPatch.getParent();
                    if (patchParent != null) {
                        Files.createDirectories(patchParent);
                    }
                    Files.writeString(absPatch, heal.diffPatch(), StandardCharsets.UTF_8);
                }
            }
        }

        if (ctx.json) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("hasChanges", diff.hasChanges());
            out.put("hasBreakingChanges", diff.hasBreakingChanges());
            out.put("diff", diff);
            out.put("impactedRules", impacts);
            if (heal != null) {
                out.put("healedActions", heal.healResult().actionsTaken());
                out.put("healedYaml", heal.healedYaml());
                out.put("diffPatch", heal.diffPatch());
                out.put("wroteFile", wroteFile);
            }
            ctx.printJson(out);
            return (failOnBreaking && diff.hasBreakingChanges()) ? 2 : 0;
        }

        if (!diff.hasChanges()) {
            ctx.info(ctx.okTag("No schema drift detected."));
        } else {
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
        }

        if (heal != null) {
            List<String> actions = heal.healResult().actionsTaken();
            if (actions.isEmpty()) {
                ctx.info("No project rule fixes needed.");
            } else {
                ctx.info("Healed project rules (" + actions.size() + " action(s)):");
                for (String a : actions) {
                    ctx.info("  - " + a);
                }
                if (wroteFile) {
                    ctx.info(ctx.okTag("Wrote") + " healed configuration to " + projectFile);
                } else {
                    ctx.info("Dry-run: pass --write to persist healed configuration.");
                }
            }
            if (patchOut != null) {
                ctx.info("Wrote unified diff patch to " + patchOut);
            }
        }

        return (failOnBreaking && diff.hasBreakingChanges()) ? 2 : 0;
    }
}
