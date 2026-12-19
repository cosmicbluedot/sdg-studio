package dev.sdg.cli.cmd;

import dev.sdg.cli.CliContext;
import dev.sdg.cli.SdgCli;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.config.ValidationIssue;
import dev.sdg.core.profiler.ProfileApplier;
import dev.sdg.core.profiler.StatisticalProfile;
import dev.sdg.core.schema.SchemaModel;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;

@Command(name = "apply-profile", description = "Apply an air-gapped zero-PII profile.json onto sdg-project.yaml.")
public final class ApplyProfileCommand implements Callable<Integer> {

    @ParentCommand SdgCli parent;
    @Option(names = {"-p", "--project"}, required = true) Path projectFile;
    @Option(names = "--profile", required = true) Path profileFile;
    @Option(names = {"-d", "--ddl"}) List<Path> ddlFiles;
    @Option(names = {"-o", "--output"}) Path outputYaml;
    @Option(names = "--overwrite") boolean overwrite;
    @Option(names = "--no-pii") boolean noPii;
    @Option(names = "--apply-masking") boolean applyMasking;

    @Override
    public Integer call() throws Exception {
        CliContext ctx = parent.ctx;
        ProjectConfigLoader loader = new ProjectConfigLoader();
        ProjectConfig cfg = loader.load(projectFile);
        SchemaModel schema = CliContext.loadSchema(projectFile, ddlFiles, cfg.getDialect(), null, null, null, null, null);
        StatisticalProfile profile = StatisticalProfile.fromJson(Files.readString(profileFile));
        ProfileApplier.ApplyOptions opts = new ProfileApplier.ApplyOptions(
                true, true, true, true, true, true, true, true, true, !noPii, applyMasking, overwrite);
        ProfileApplier.ApplyProfileResult res = ProfileApplier.apply(cfg, schema, profile, opts);
        Path target = outputYaml != null ? outputYaml : projectFile;
        loader.save(res.updatedConfig(), target);
        long errors = res.remainingIssues().stream()
                .filter(i -> i.severity() == ValidationIssue.Severity.ERROR).count();
        if (ctx.json) {
            ctx.printJson(Map.of("target", target.toString(), "countsByKind", res.countsByKind(), "remainingErrors", errors));
            return 0;
        }
        ctx.info("Applied profile.json to " + target + ": " + res.countsByKind());
        if (errors > 0) {
            ctx.error("Note: " + errors + " validation error(s) remain — run `sdg validate` for details.");
        }
        return 0;
    }
}
