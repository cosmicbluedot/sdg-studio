package dev.sdg.cli.cmd;

import dev.sdg.cli.CliContext;
import dev.sdg.cli.SdgCli;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.schema.SchemaModel;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.Callable;

@Command(name = "plan", description = "Display topological insert order, delete order, and deferred cycle updates.")
public final class PlanCommand implements Callable<Integer> {

    @ParentCommand SdgCli parent;
    @Option(names = {"-p", "--project"}, required = true) Path projectFile;
    @Option(names = {"-d", "--ddl"}) List<Path> ddlFiles;

    @Override
    public Integer call() throws Exception {
        CliContext ctx = parent.ctx;
        ctx.ensurePluginsLoaded();
        ProjectConfig cfg = new ProjectConfigLoader().load(projectFile);
        SchemaModel schema = CliContext.loadSchemaForDialect(projectFile, ddlFiles, cfg.getDialectId(), null, null, null, null, null);
        GenerationPlan plan = new DependencyPlanner().plan(schema, cfg);
        if (ctx.json) {
            ctx.printJson(Map.of(
                    "insertOrder", plan.insertOrder().stream().map(tp -> Map.of(
                            "table", tp.table().id().qualifiedName(),
                            "mode", tp.mode().name(),
                            "targetRows", tp.targetRows(),
                            "activeFks", tp.activeForeignKeys().size(),
                            "selfFks", tp.selfReferencingForeignKeys().size(),
                            "deferredFks", tp.deferredForeignKeys().size()
                    )).toList(),
                    "deleteOrder", plan.deleteOrder().stream().map(Object::toString).toList()
            ));
            return 0;
        }
        ctx.info("Insert order:");
        int idx = 1;
        for (TablePlan tp : plan.insertOrder()) {
            ctx.info(String.format("  %d. %s [mode=%s, targetRows=%d, activeFKs=%d, selfFKs=%d, deferredFKs=%d]",
                    idx++, tp.table().id().qualifiedName(), tp.mode(), tp.targetRows(),
                    tp.activeForeignKeys().size(), tp.selfReferencingForeignKeys().size(), tp.deferredForeignKeys().size()));
        }
        ctx.info("Delete order: " + plan.deleteOrder());
        return 0;
    }
}
