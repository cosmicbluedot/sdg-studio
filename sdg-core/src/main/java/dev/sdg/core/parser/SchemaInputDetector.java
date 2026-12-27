package dev.sdg.core.parser;

import dev.sdg.core.api.PublicApi;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.schema.SchemaModel;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.stream.Stream;

/**
 * Detects whether schema inputs represent raw SQL DDL, a dbt Core {@code manifest.json},
 * Flyway versioned migrations ({@code V*__*.sql}), or a Liquibase XML/YAML changelog, and
 * dispatches to the matching parser.
 */
@PublicApi
public final class SchemaInputDetector {

    @PublicApi
    public enum InputFormat {
        SQL_DDL,
        DBT_MANIFEST,
        FLYWAY_SQL,
        LIQUIBASE_CHANGELOG
    }

    private SchemaInputDetector() {}

    public static InputFormat detect(Path path) throws IOException {
        Objects.requireNonNull(path, "path must not be null");
        if (Files.isDirectory(path)) {
            try (Stream<Path> s = Files.walk(path, 4)) {
                List<Path> children = s.filter(Files::isRegularFile).toList();
                if (children.stream().anyMatch(FlywayMigrationSchemaParser::isFlywayMigrationFile)) {
                    return InputFormat.FLYWAY_SQL;
                }
                for (Path c : children) {
                    String name = fileName(c).toLowerCase(Locale.ROOT);
                    if (name.equals("manifest.json")) {
                        return InputFormat.DBT_MANIFEST;
                    }
                    if (name.contains("changelog") && (name.endsWith(".xml") || name.endsWith(".yaml") || name.endsWith(".yml"))) {
                        return InputFormat.LIQUIBASE_CHANGELOG;
                    }
                }
            }
            return InputFormat.SQL_DDL;
        }
        String fileName = fileName(path);
        String head = Files.isRegularFile(path) ? readPrefix(path, 4096) : "";
        return detectContent(fileName, head);
    }

    public static InputFormat detect(List<Path> paths) throws IOException {
        if (paths == null || paths.isEmpty()) {
            return InputFormat.SQL_DDL;
        }
        if (paths.size() == 1) {
            return detect(paths.getFirst());
        }
        if (paths.stream().anyMatch(FlywayMigrationSchemaParser::isFlywayMigrationFile)) {
            return InputFormat.FLYWAY_SQL;
        }
        for (Path p : paths) {
            InputFormat detected = detect(p);
            if (detected != InputFormat.SQL_DDL) {
                return detected;
            }
        }
        return InputFormat.SQL_DDL;
    }

    public static InputFormat detectContent(String filename, String content) {
        String nameLower = filename == null ? "" : filename.toLowerCase(Locale.ROOT);
        String text = content == null ? "" : content;
        if (nameLower.endsWith(".json") || text.trim().startsWith("{")) {
            if (nameLower.endsWith("manifest.json")
                    || (text.contains("\"nodes\"") && (text.contains("dbt_schema_version") || text.contains("\"resource_type\"")))) {
                return InputFormat.DBT_MANIFEST;
            }
        }
        if (FlywayMigrationSchemaParser.VERSIONED_FILE.matcher(filename == null ? "" : filename).matches()) {
            return InputFormat.FLYWAY_SQL;
        }
        if (nameLower.endsWith(".xml") && text.contains("<databaseChangeLog")) {
            return InputFormat.LIQUIBASE_CHANGELOG;
        }
        if ((nameLower.endsWith(".yml") || nameLower.endsWith(".yaml")) && text.contains("databaseChangeLog")) {
            return InputFormat.LIQUIBASE_CHANGELOG;
        }
        return InputFormat.SQL_DDL;
    }

    public static SchemaModel parse(Path path, DialectType dialectType) throws IOException {
        return parse(path, DialectId.from(dialectType));
    }

    public static SchemaModel parse(Path path, DialectId dialectId) throws IOException {
        DialectId resolved = dialectId == null ? DialectId.GENERIC : dialectId;
        InputFormat fmt = detect(path);
        return switch (fmt) {
            case DBT_MANIFEST -> new DbtManifestSchemaParser().parse(path, resolved);
            case FLYWAY_SQL -> Files.isDirectory(path)
                    ? new FlywayMigrationSchemaParser().parseDirectory(path, resolved)
                    : new FlywayMigrationSchemaParser().parseFiles(List.of(path), resolved);
            case LIQUIBASE_CHANGELOG -> new LiquibaseChangelogSchemaParser().parse(path, resolved);
            case SQL_DDL -> {
                if (Files.isDirectory(path)) {
                    try (Stream<Path> s = Files.walk(path, 4)) {
                        List<Path> sqlFiles = s.filter(Files::isRegularFile)
                                .filter(p -> fileName(p).toLowerCase(Locale.ROOT).endsWith(".sql"))
                                .sorted()
                                .toList();
                        yield new DdlSchemaParser().parseFiles(sqlFiles, resolved);
                    }
                }
                yield new DdlSchemaParser().parseFiles(List.of(path), resolved);
            }
        };
    }

    public static SchemaModel parse(List<Path> paths, DialectType dialectType) throws IOException {
        return parse(paths, DialectId.from(dialectType));
    }

    public static SchemaModel parse(List<Path> paths, DialectId dialectId) throws IOException {
        if (paths == null || paths.isEmpty()) {
            return new SchemaModel(dialectId == null ? DialectId.GENERIC : dialectId, List.of());
        }
        if (paths.size() == 1) {
            return parse(paths.getFirst(), dialectId);
        }
        DialectId resolved = dialectId == null ? DialectId.GENERIC : dialectId;
        InputFormat fmt = detect(paths);
        return switch (fmt) {
            case FLYWAY_SQL -> new FlywayMigrationSchemaParser().parseFiles(paths, resolved);
            case DBT_MANIFEST -> new DbtManifestSchemaParser().parse(paths.getFirst(), resolved);
            case LIQUIBASE_CHANGELOG -> new LiquibaseChangelogSchemaParser().parse(paths.getFirst(), resolved);
            case SQL_DDL -> new DdlSchemaParser().parseFiles(paths, resolved);
        };
    }

    private static String fileName(Path path) {
        Path fn = path == null ? null : path.getFileName();
        return fn == null ? "" : fn.toString();
    }

    private static String readPrefix(Path path, int maxChars) throws IOException {
        String full = Files.readString(path);
        return full.length() <= maxChars ? full : full.substring(0, maxChars);
    }
}
