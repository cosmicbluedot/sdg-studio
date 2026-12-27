package dev.sdg.core.parser;

import dev.sdg.core.api.PublicApi;
import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.schema.SchemaModel;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Parses Flyway versioned SQL migration files ({@code V<version>__<description>.sql}) sorted
 * numerically by version segments and applies DDL evolution sequentially to produce a {@link SchemaModel}.
 */
@PublicApi
public final class FlywayMigrationSchemaParser {

    static final Pattern VERSIONED_FILE = Pattern.compile(
            "^V([0-9]+(?:[._][0-9]+)*)__(.+)\\.sql$", Pattern.CASE_INSENSITIVE);

    public SchemaModel parseDirectory(Path migrationDir, DialectType dialectType) throws IOException {
        return parseDirectory(migrationDir, DialectId.from(dialectType));
    }

    public SchemaModel parseDirectory(Path migrationDir, DialectId dialectId) throws IOException {
        Objects.requireNonNull(migrationDir, "migrationDir must not be null");
        if (!Files.isDirectory(migrationDir)) {
            throw new IllegalArgumentException("Flyway migration path is not a directory: " + migrationDir);
        }
        List<Path> files;
        try (Stream<Path> walk = Files.walk(migrationDir, 8)) {
            files = walk.filter(Files::isRegularFile)
                    .filter(FlywayMigrationSchemaParser::isFlywayMigrationFile)
                    .toList();
        }
        return parseFiles(files, dialectId);
    }

    public SchemaModel parseFiles(List<Path> migrationFiles, DialectType dialectType) throws IOException {
        return parseFiles(migrationFiles, DialectId.from(dialectType));
    }

    public SchemaModel parseFiles(List<Path> migrationFiles, DialectId dialectId) throws IOException {
        DialectId resolvedId = dialectId == null ? DialectId.GENERIC : dialectId;
        DatabaseDialect dialect = DialectRegistry.get(resolvedId);
        SchemaMutationState state = new SchemaMutationState(resolvedId, dialect);

        List<Path> sorted = new ArrayList<>(migrationFiles == null ? List.of() : migrationFiles);
        sorted.sort(Comparator.comparing(FlywayMigrationSchemaParser::extractVersionSegments,
                FlywayMigrationSchemaParser::compareSegments)
                .thenComparing(FlywayMigrationSchemaParser::fileName));

        for (Path file : sorted) {
            if (file == null || !Files.isRegularFile(file)) continue;
            String sql = Files.readString(file);
            state.applySql(sql);
        }
        return state.toSchemaModel();
    }

    static boolean isFlywayMigrationFile(Path path) {
        return path != null && VERSIONED_FILE.matcher(fileName(path)).matches();
    }

    private static List<BigInteger> extractVersionSegments(Path path) {
        Matcher m = VERSIONED_FILE.matcher(fileName(path));
        if (!m.matches()) {
            return List.of(BigInteger.ZERO);
        }
        String[] parts = m.group(1).split("[._]");
        List<BigInteger> segments = new ArrayList<>(parts.length);
        for (String p : parts) {
            segments.add(new BigInteger(p));
        }
        return segments;
    }

    private static String fileName(Path path) {
        Path fn = path == null ? null : path.getFileName();
        return fn == null ? "" : fn.toString();
    }

    private static int compareSegments(List<BigInteger> a, List<BigInteger> b) {
        int max = Math.max(a.size(), b.size());
        for (int i = 0; i < max; i++) {
            BigInteger av = i < a.size() ? a.get(i) : BigInteger.ZERO;
            BigInteger bv = i < b.size() ? b.get(i) : BigInteger.ZERO;
            int cmp = av.compareTo(bv);
            if (cmp != 0) return cmp;
        }
        return 0;
    }
}
