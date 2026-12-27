package dev.sdg.junit5;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.vending.LocalSliceVendor;
import dev.sdg.core.vending.LocalSliceVendor.ProjectSnapshot;
import dev.sdg.core.vending.LocalSliceVendor.VendSliceResult;
import dev.sdg.exporters.LocalSliceFormatter;
import dev.sdg.exporters.LocalSliceFormatter.FormattedSlice;
import dev.sdg.exporters.LocalSliceFormatter.SliceFormat;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/**
 * Resolves filesystem and {@code classpath:...} SDG project configurations and vends slices
 * in-process via {@link LocalSliceVendor} and {@link LocalSliceFormatter}.
 */
final class LocalProjectResolver {

    private static final String CLASSPATH_PREFIX = "classpath:";

    private final LocalSliceVendor vendor = new LocalSliceVendor();
    private final DdlSchemaParser ddlParser = new DdlSchemaParser();

    record LocalOutcome(VendingLease lease, SchemaModel schema) {}

    LocalOutcome vend(SdgSlice ann) throws IOException {
        String rawLocation = ann.projectFile() == null || ann.projectFile().isBlank()
                ? "sdg-project.yaml"
                : ann.projectFile().trim();
        ProjectSnapshot snap = resolveSnapshot(rawLocation);

        long seed = ann.seed() == Long.MIN_VALUE ? snap.defaultSeed() : ann.seed();
        int rowsPerTable = Math.max(1, ann.rows());
        List<String> subset = Arrays.stream(ann.tables())
                .filter(s -> s != null && !s.isBlank())
                .map(String::trim)
                .toList();
        SliceFormat fmt = SliceFormat.parseOrDefault(ann.format(), SliceFormat.JSON);

        ProjectConfig vendCfg = vendor.prepareVendingConfig(
                snap, seed, rowsPerTable, subset, ann.includeChildren());
        GenerationPlan plan = vendor.resolvePlan(snap, vendCfg, !subset.isEmpty());
        VendSliceResult payload = vendor.generatePayload(
                snap.schema(), vendCfg, snap.workspaceDir(), seed);
        FormattedSlice formatted = LocalSliceFormatter.format(snap.schema(), vendCfg, plan, payload, fmt);

        String projectName = !ann.project().isBlank() ? ann.project().trim() : vendCfg.getName();
        VendingLease lease = new VendingLease(
                "local-" + UUID.randomUUID().toString().substring(0, 8),
                projectName,
                ann.scenario(),
                payload.seed(),
                false,
                fmt.name(),
                payload.qualityPassed(),
                payload.truncated(),
                payload.columns(),
                payload.tables(),
                payload.rowCounts(),
                formatted.formattedText(),
                formatted.formattedFiles()
        );
        return new LocalOutcome(lease, snap.schema());
    }

    ProjectSnapshot resolveSnapshot(String location) throws IOException {
        if (location.startsWith(CLASSPATH_PREFIX)) {
            return resolveClasspathSnapshot(location.substring(CLASSPATH_PREFIX.length()));
        }
        if (location.startsWith("file:")) {
            try {
                return vendor.resolveSnapshot(Path.of(URI.create(location)));
            } catch (IllegalArgumentException e) {
                throw new IOException("Invalid file URI for projectFile: " + location, e);
            }
        }
        Path candidate = Path.of(location);
        if (Files.exists(candidate)) {
            return vendor.resolveSnapshot(candidate);
        }
        ClassLoader cl = Thread.currentThread().getContextClassLoader();
        String normalizedCp = location.startsWith("/") ? location.substring(1) : location;
        if (cl != null && cl.getResource(normalizedCp) != null) {
            return resolveClasspathSnapshot(normalizedCp);
        }
        throw new IllegalArgumentException("SDG project YAML not found: " + location);
    }

    private ProjectSnapshot resolveClasspathSnapshot(String resourcePath) throws IOException {
        String normalized = resourcePath.startsWith("/") ? resourcePath.substring(1) : resourcePath;
        ClassLoader cl = Thread.currentThread().getContextClassLoader();
        if (cl == null) {
            cl = LocalProjectResolver.class.getClassLoader();
        }
        URL url = cl.getResource(normalized);
        if (url == null) {
            throw new IllegalArgumentException("SDG classpath project YAML not found: " + CLASSPATH_PREFIX + normalized);
        }
        if ("file".equalsIgnoreCase(url.getProtocol())) {
            try {
                return vendor.resolveSnapshot(Path.of(url.toURI()));
            } catch (URISyntaxException ignored) {
                // Fall back to stream loading below.
            }
        }
        String rawYaml = readClasspathString(cl, normalized);
        ProjectConfig cfg = vendor.parseConfig(rawYaml);
        DialectType dialect = cfg.getDialect() != null ? cfg.getDialect() : DialectType.GENERIC;
        SchemaModel rawSchema = parseClasspathDdls(cl, normalized, cfg.getDdlFiles(), dialect);
        SchemaModel enriched = DependencyPlanner.enrichWithLogicalForeignKeys(rawSchema, cfg);
        return vendor.resolveSnapshot(null, rawYaml, enriched);
    }

    private SchemaModel parseClasspathDdls(
            ClassLoader cl,
            String yamlResourcePath,
            List<String> ddlFiles,
            DialectType dialect
    ) throws IOException {
        int slash = yamlResourcePath.lastIndexOf('/');
        String baseDir = slash >= 0 ? yamlResourcePath.substring(0, slash + 1) : "";
        if (ddlFiles == null || ddlFiles.isEmpty()) {
            String defaultSchema = baseDir + "schema.sql";
            if (cl.getResource(defaultSchema) == null) {
                return new SchemaModel(dialect, List.of());
            }
            return ddlParser.parse(readClasspathString(cl, defaultSchema), dialect);
        }
        StringBuilder combined = new StringBuilder();
        for (String rel : ddlFiles) {
            if (rel == null || rel.isBlank()) {
                continue;
            }
            String relTrim = rel.trim();
            String resolved = relTrim.startsWith("/") ? relTrim.substring(1) : baseDir + relTrim;
            if (cl.getResource(resolved) == null) {
                throw new IllegalArgumentException("DDL classpath resource not found: " + resolved);
            }
            combined.append(readClasspathString(cl, resolved)).append("\n;\n");
        }
        return ddlParser.parse(combined.toString(), dialect);
    }

    private static String readClasspathString(ClassLoader cl, String resourcePath) throws IOException {
        try (InputStream in = cl.getResourceAsStream(resourcePath)) {
            if (in == null) {
                throw new IllegalArgumentException("Classpath resource not found: " + resourcePath);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
