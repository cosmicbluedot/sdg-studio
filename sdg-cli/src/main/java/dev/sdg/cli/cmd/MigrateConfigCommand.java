package dev.sdg.cli.cmd;

import dev.sdg.cli.CliContext;
import dev.sdg.cli.SdgCli;
import dev.sdg.core.config.ProjectConfigMigrator;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Callable;

/**
 * Upgrades {@code sdg-project.yaml} to the current {@code schemaVersion} while preserving YAML
 * comments and formatting. Defaults to dry-run unless {@code --write} is specified.
 */
@Command(
        name = "migrate-config",
        description = "Upgrade sdg-project.yaml to the current schemaVersion while preserving comments and formatting."
)
public final class MigrateConfigCommand implements Callable<Integer> {

    @ParentCommand SdgCli parent;

    @Option(names = {"-p", "--project"}, required = true, description = "Path to sdg-project.yaml")
    Path projectFile;

    @Option(names = "--write", description = "Write upgraded YAML back to disk (default: dry-run)")
    boolean write;

    @Override
    public Integer call() throws Exception {
        CliContext ctx = parent.ctx;
        ProjectConfigMigrator migrator = new ProjectConfigMigrator();
        ProjectConfigMigrator.MigrationResult result = migrator.migrateFile(projectFile, write);
        boolean written = write && result.changed();

        if (ctx.json) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("projectFile", projectFile.toString());
            payload.put("fromVersion", result.fromVersion());
            payload.put("toVersion", result.toVersion());
            payload.put("changed", result.changed());
            payload.put("written", written);
            payload.put("dryRun", !write);
            payload.put("notes", result.notes());
            payload.put("updatedYaml", result.updatedYaml());
            ctx.printJson(payload);
            return 0;
        }

        if (!result.changed()) {
            ctx.info(ctx.okTag("UP TO DATE") + ": " + projectFile
                    + " is already at schemaVersion " + result.toVersion() + ".");
            return 0;
        }

        if (written) {
            ctx.info(ctx.okTag("MIGRATED") + ": " + projectFile
                    + " (" + result.fromVersion() + " -> " + result.toVersion() + ")");
            for (String note : result.notes()) {
                ctx.info("  - " + note);
            }
            return 0;
        }

        ctx.info(ctx.warnTag("DRY RUN") + ": " + projectFile
                + " would be upgraded from schemaVersion " + result.fromVersion()
                + " to " + result.toVersion() + " (pass --write to apply):");
        for (String note : result.notes()) {
            ctx.info("  - " + note);
        }
        return 0;
    }
}
