package dev.sdg.cli.cmd;

import dev.sdg.cli.CliContext;
import dev.sdg.cli.DialectIdConverter;
import dev.sdg.cli.SdgCli;
import dev.sdg.cli.SecretResolver;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.Callable;

@Command(name = "inspect", description = "Inspect DDL files or a live DB schema and summarize tables & constraints.")
public final class InspectCommand implements Callable<Integer> {

    @ParentCommand SdgCli parent;
    @Option(names = {"-p", "--project"}, description = "Path to sdg-project.yaml") Path projectFile;
    @Option(names = {"-d", "--ddl"}, description = "DDL file(s) to parse") List<Path> ddlFiles;
    @Option(names = "--dialect", converter = DialectIdConverter.class,
            description = "SQL dialect (built-in, Tier-A, or plugin DialectId)") DialectId dialect;
    @Option(names = "--jdbc-url", description = "Live JDBC URL to introspect") String jdbcUrl;
    @Option(names = "--user", description = "DB username") String user;
    @Option(names = "--password", description = "DB password (or env:VAR)") String password;
    @Option(names = "--password-env", description = "Read DB password from env var") String passwordEnv;
    @Option(names = "--password-stdin", description = "Read DB password from stdin") boolean passwordStdin;
    @Option(names = "--schema", description = "Schema filter(s) for live introspection") List<String> schemas;
    @Option(names = "--drivers-dir", description = "Directory with external JDBC JARs") Path driversDir;

    @Override
    public Integer call() throws Exception {
        CliContext ctx = parent.ctx;
        ctx.ensurePluginsLoaded();
        Path baseDir = projectFile != null ? projectFile.toAbsolutePath().getParent() : null;
        String pass = SecretResolver.resolve(password, passwordEnv, passwordStdin, baseDir);
        SchemaModel schema = CliContext.loadSchemaForDialect(projectFile, ddlFiles, dialect, jdbcUrl, user, pass, schemas, driversDir);
        if (ctx.json) {
            List<Map<String, Object>> tables = schema.allTables().stream().map(t -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("table", t.id().qualifiedName());
                m.put("columns", t.columns().size());
                m.put("primaryKey", t.primaryKeyColumns());
                m.put("foreignKeys", t.foreignKeys().size());
                m.put("checks", t.checkConstraints().size());
                return m;
            }).toList();
            ctx.printJson(Map.of("dialect", schema.dialectId().id(), "tableCount", schema.tableCount(), "tables", tables));
            return 0;
        }
        ctx.info(String.format("Schema (%s): %d tables", schema.dialectId(), schema.tableCount()));
        for (TableDef t : schema.allTables()) {
            ctx.info(String.format("  - %s (%d cols, PK=%s, FKs=%d, Checks=%d)",
                    t.id().qualifiedName(), t.columns().size(), t.primaryKeyColumns(),
                    t.foreignKeys().size(), t.checkConstraints().size()));
        }
        return 0;
    }
}
