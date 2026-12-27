package dev.sdg.cli.cmd;

import dev.sdg.cli.CliContext;
import dev.sdg.cli.DialectIdConverter;
import dev.sdg.cli.SdgCli;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.packs.DomainPack;
import dev.sdg.core.packs.DomainPackApplier;
import dev.sdg.core.packs.DomainPackId;
import dev.sdg.core.packs.DomainPackRegistry;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.schema.SchemaModel;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.ParentCommand;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Callable;

@Command(name = "init", description = "Scaffold a new SDG project directory with sdg-project.yaml and starter schema.sql.")
public final class InitCommand implements Callable<Integer> {

    @ParentCommand SdgCli parent;

    @Parameters(index = "0", arity = "0..1", defaultValue = ".", description = "Target directory (default: current directory)")
    Path directory;

    @Option(names = {"-n", "--name"}, description = "Project name (defaults to directory name)")
    String name;

    @Option(names = "--dialect", defaultValue = "POSTGRESQL", converter = DialectIdConverter.class,
            description = "SQL dialect (built-in, Tier-A, or plugin DialectId)")
    DialectId dialect;

    @Option(names = "--pack", description = "Optional built-in domain pack ID or slug (e.g. BANKING_LEDGER, healthcare-claims)")
    String packId;

    @Option(names = "--force", description = "Overwrite existing sdg-project.yaml and schema.sql")
    boolean force;

    @Override
    public Integer call() throws Exception {
        CliContext ctx = parent.ctx;
        ctx.ensurePluginsLoaded();
        Path dir = directory.toAbsolutePath().normalize();
        Files.createDirectories(dir);
        Path dirName = dir.getFileName();
        String projName = (name != null && !name.isBlank())
                ? name.trim()
                : (dirName != null ? dirName.toString().replaceAll("[^a-zA-Z0-9._-]", "-") : "");
        if (projName.isBlank()) projName = "sdg-project";

        Path yamlPath = dir.resolve("sdg-project.yaml");
        Path ddlPath = dir.resolve("schema.sql");
        if (!force && (Files.exists(yamlPath) || Files.exists(ddlPath))) {
            throw new IllegalArgumentException("sdg-project.yaml or schema.sql already exists in " + dir + " (pass --force to overwrite).");
        }

        String ddl;
        String yaml;
        String resolvedPackId = null;
        if (packId != null && !packId.isBlank()) {
            DomainPack pack = DomainPackRegistry.getRequired(packId);
            DomainPackId enumId = DomainPackId.fromString(pack.getId()).orElseThrow();
            resolvedPackId = pack.getId();
            ddl = InitPackSchemaCatalog.starterDdl(enumId);
            SchemaModel schema = new DdlSchemaParser().parse(ddl, dialect);
            ProjectConfig base = new ProjectConfig();
            base.setSchemaVersion(ProjectConfig.CURRENT_SCHEMA_VERSION);
            base.setName(projName);
            base.setDialectId(dialect);
            base.setSeed(2026L);
            base.setDefaultRows(25);
            base.setChunkCommitSize(2000);
            base.setDdlFiles(java.util.List.of("schema.sql"));
            DomainPackApplier.ApplyResult applied = DomainPackApplier.apply(schema, base, pack, true);
            yaml = "# yaml-language-server: $schema=./sdg-project.schema.json\n"
                    + new ProjectConfigLoader().toYaml(applied.config());
        } else {
            ddl = """
                CREATE TABLE customers (
                    customer_id INT PRIMARY KEY,
                    email VARCHAR(120) NOT NULL UNIQUE,
                    full_name VARCHAR(80) NOT NULL,
                    plan_tier VARCHAR(16) NOT NULL CHECK (plan_tier IN ('FREE', 'PRO', 'ENTERPRISE')),
                    created_at DATE NOT NULL
                );

                CREATE TABLE orders (
                    order_id INT PRIMARY KEY,
                    customer_id INT NOT NULL REFERENCES customers(customer_id),
                    status VARCHAR(16) NOT NULL CHECK (status IN ('PENDING', 'PAID', 'REFUNDED')),
                    total_cents INT NOT NULL CHECK (total_cents >= 0),
                    ordered_at DATE NOT NULL
                );
                """;
            yaml = """
                # yaml-language-server: $schema=./sdg-project.schema.json
                name: %s
                dialect: %s
                seed: 2026
                defaultRows: 25
                chunkCommitSize: 2000
                ddlFiles:
                  - schema.sql
                tables:
                  customers:
                    rows: 20
                    columns:
                      email:
                        type: FAKER
                        provider: internet.safeEmailAddress
                      full_name:
                        type: FAKER
                        provider: name.fullName
                  orders:
                    rows: 60
                    columns:
                      status:
                        type: CODE_SET
                        values:
                          - { value: "PAID", weight: 75 }
                          - { value: "PENDING", weight: 15 }
                          - { value: "REFUNDED", weight: 10 }
                """.formatted(projName, dialect.id());
        }

        Files.writeString(ddlPath, ddl, StandardCharsets.UTF_8);
        Files.writeString(yamlPath, yaml, StandardCharsets.UTF_8);

        if (ctx.json) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("project", projName);
            out.put("dialect", dialect.id());
            if (resolvedPackId != null) {
                out.put("pack", resolvedPackId);
            }
            out.put("directory", dir.toString());
            out.put("files", java.util.List.of(yamlPath.toString(), ddlPath.toString()));
            ctx.printJson(out);
        } else {
            ctx.info(ctx.okTag("Initialized") + " project " + ctx.bold(projName) + " (" + dialect
                    + (resolvedPackId != null ? ", pack=" + resolvedPackId : "") + ") in " + dir);
            ctx.info("  " + ctx.dim("created") + " schema.sql");
            ctx.info("  " + ctx.dim("created") + " sdg-project.yaml");
            ctx.info("Next: " + ctx.cyan("sdg validate -p " + yamlPath.getFileName())
                    + " && " + ctx.cyan("sdg generate -p " + yamlPath.getFileName() + " -f SQL,CSV"));
        }
        return 0;
    }
}
