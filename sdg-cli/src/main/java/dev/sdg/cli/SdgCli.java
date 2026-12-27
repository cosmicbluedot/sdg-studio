package dev.sdg.cli;

import dev.sdg.cli.cmd.*;
import picocli.AutoComplete;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;

/**
 * Picocli entry point for the SDG Studio CLI (local terminal &amp; CI/CD pipelines).
 */
@Command(
        name = "sdg",
        mixinStandardHelpOptions = true,
        version = "sdg 0.11.0",
        description = "Constraint-aware synthetic data generator for enterprise relational databases.",
        subcommands = {
                InitCommand.class,
                DoctorCommand.class,
                InspectCommand.class,
                ValidateCommand.class,
                MigrateConfigCommand.class,
                DiffCommand.class,
                PlanCommand.class,
                ProfileCommand.class,
                ApplyProfileCommand.class,
                ApplyPackCommand.class,
                GenerateCommand.class,
                ReduceShardsCommand.class,
                CopyMaskCommand.class,
                RollbackCommand.class,
                VendCommand.class,
                CheckoutCommand.class,
                ReleaseCommand.class,
                McpCommand.class,
                BenchmarkCommand.class,
                SupportBundleCommand.class,
                AutoComplete.GenerateCompletion.class
        }
)
public final class SdgCli implements Runnable {

    @Mixin
    public CliContext ctx = new CliContext();

    public static void main(String[] args) {
        SdgCli root = new SdgCli();
        CommandLine cmd = new CommandLine(root);
        cmd.setExecutionExceptionHandler((ex, commandLine, parseResult) -> {
            if (root.ctx.json) {
                root.ctx.printJson(java.util.Map.of(
                        "error", ex.getClass().getSimpleName(),
                        "message", ex.getMessage() != null ? ex.getMessage() : "Command failed"
                ));
            } else {
                commandLine.getErr().println(root.ctx.errTag("error") + ": "
                        + (ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName()));
                if (root.ctx.verbose) {
                    ex.printStackTrace(commandLine.getErr());
                }
            }
            return commandLine.getCommandSpec().exitCodeOnExecutionException();
        });
        int exitCode = cmd.execute(args);
        System.exit(exitCode);
    }

    @Override
    public void run() {
        CommandLine.usage(this, System.out);
    }
}
