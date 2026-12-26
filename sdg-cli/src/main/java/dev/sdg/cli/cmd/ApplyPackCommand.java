package dev.sdg.cli.cmd;

import dev.sdg.cli.CliContext;
import dev.sdg.cli.SdgCli;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.packs.DomainPack;
import dev.sdg.core.packs.DomainPackApplier;
import dev.sdg.core.packs.DomainPackRegistry;
import dev.sdg.core.schema.SchemaModel;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;

/**
 * Applies a built-in composable domain YAML pack onto an existing {@code sdg-project.yaml}.
 * Defaults to dry-run preview unless {@code --write} (or {@code --output}) is specified.
 */
@Command(
        name = "apply-pack",
        description = "Apply a built-in domain YAML pack onto an existing sdg-project.yaml."
)
public final class ApplyPackCommand implements Callable<Integer> {

    @ParentCommand SdgCli parent;

    @Option(names = {"-p", "--project"}, required = true, description = "Path to sdg-project.yaml")
    Path projectFile;

    @Option(names = "--pack", required = true, description = "Domain pack ID or slug (e.g. BANKING_LEDGER, healthcare-claims)")
    String packId;

    @Option(names = {"-d", "--ddl"}, description = "Override DDL file(s)")
    List<Path> ddlFiles;

    @Option(names = {"-o", "--output"}, description = "Write updated YAML to a target path (implies writing)")
    Path outputYaml;

    @Option(names = "--write", description = "Write updated YAML back to disk (default: dry-run)")
    boolean write;

    @Option(names = "--overwrite", description = "Overwrite existing table/column rules on collision")
    boolean overwrite;

    @Override
    public Integer call() throws Exception {
        CliContext ctx = parent.ctx;
        ProjectConfigLoader loader = new ProjectConfigLoader();
        ProjectConfig cfg = loader.load(projectFile);
        DomainPack pack = DomainPackRegistry.getRequired(packId);

        SchemaModel schema = null;
        boolean hasDdl = (ddlFiles != null && !ddlFiles.isEmpty())
                || !cfg.getDdlFiles().isEmpty()
                || !cfg.getDataSources().isEmpty();
        if (hasDdl) {
            schema = CliContext.loadSchema(
                    projectFile, ddlFiles, cfg.getDialect(), null, null, null, null, null);
        }

        DomainPackApplier.ApplyResult result = DomainPackApplier.apply(schema, cfg, pack, overwrite);
        boolean shouldWrite = write || outputYaml != null;
        Path target = outputYaml != null ? outputYaml : projectFile;
        if (shouldWrite) {
            loader.save(result.config(), target);
        }

        if (ctx.json) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("pack", pack.getId());
            out.put("packName", pack.getName());
            out.put("target", target.toString());
            out.put("written", shouldWrite);
            out.put("dryRun", !shouldWrite);
            out.put("tablesUpdated", result.tablesUpdated());
            out.put("rulesAdded", result.rulesAdded());
            out.put("rulesOverwritten", result.rulesOverwritten());
            out.put("appliedSummaries", result.appliedSummaries());
            ctx.printJson(out);
            return 0;
        }

        String tag = shouldWrite ? ctx.okTag("APPLIED") : ctx.warnTag("DRY RUN");
        ctx.info(String.format("%s pack %s onto %s (tablesUpdated=%d, rulesAdded=%d, rulesOverwritten=%d)",
                tag, pack.getId(), target, result.tablesUpdated(), result.rulesAdded(), result.rulesOverwritten()));
        for (String summary : result.appliedSummaries()) {
            ctx.info("  - " + summary);
        }
        if (!shouldWrite) {
            ctx.info("Pass --write to persist these changes to " + projectFile + ".");
        }
        return 0;
    }
}
