package dev.sdg.cli.cmd;

import dev.sdg.cli.CliContext;
import dev.sdg.cli.SdgCli;
import dev.sdg.cli.SecretResolver;
import dev.sdg.core.parser.DriverLoader;
import dev.sdg.core.security.JdbcSecurityValidator;
import dev.sdg.exporters.JdbcRunRollback;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.concurrent.Callable;

@Command(name = "rollback", description = "Surgically delete rows inserted by a previous JDBC run using its Run Manifest.")
public final class RollbackCommand implements Callable<Integer> {

    @ParentCommand SdgCli parent;
    @Option(names = "--manifest", required = true, description = "Path to *.manifest.jsonl.gz") Path manifestPath;
    @Option(names = "--jdbc-url", required = true) String jdbcUrl;
    @Option(names = "--user") String user;
    @Option(names = "--password", description = "DB password (or env:VAR)") String password;
    @Option(names = "--password-env") String passwordEnv;
    @Option(names = "--password-stdin") boolean passwordStdin;
    @Option(names = "--chunk-size", defaultValue = "2000") int chunkSize;
    @Option(names = "--drivers-dir") Path driversDir;

    @Override
    public Integer call() throws Exception {
        CliContext ctx = parent.ctx;
        if (driversDir != null) DriverLoader.loadDriversFromDirectory(driversDir);
        JdbcSecurityValidator.validateJdbcUrl(jdbcUrl);
        String resolvedPass = SecretResolver.resolve(password, passwordEnv, passwordStdin, null);
        try (Connection conn = DriverManager.getConnection(jdbcUrl, user, resolvedPass)) {
            JdbcRunRollback.RollbackResult result = new JdbcRunRollback().rollback(conn, manifestPath, chunkSize);
            if (ctx.json) {
                ctx.printJson(result);
            } else {
                ctx.info(String.format("%s run %s: deleted %d rows %s",
                        ctx.okTag("Rolled back"), result.runId(), result.totalDeleted(), result.deletedByTable()));
            }
        }
        return 0;
    }
}
