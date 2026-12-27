package dev.sdg.spring.test;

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
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.ParameterContext;
import org.junit.jupiter.api.extension.ParameterResolutionException;
import org.junit.jupiter.api.extension.ParameterResolver;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * JUnit 5 extension backing {@link SdgVend}. Uses the JDK {@link HttpClient} against
 * {@code /api/v1/projects/{project}/scenarios/{slug}/checkout} when {@code serverUrl}/{@code SDG_URL}
 * is configured, or falls back to in-process {@link LocalSliceVendor} when {@code projectFile} is set.
 */
public class SdgVendExtension implements BeforeEachCallback, AfterEachCallback, ParameterResolver {

    private static final ExtensionContext.Namespace NAMESPACE = ExtensionContext.Namespace.create(SdgVendExtension.class);
    private static final String LEASE_KEY = "sdg.vend.lease";
    private static final TypeReference<Map<String, List<Map<String, Object>>>> TABLES_TYPE = new TypeReference<>() {};
    private static final TypeReference<Map<String, Integer>> COUNTS_TYPE = new TypeReference<>() {};

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final JsonMapper mapper = JsonMapper.builder()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            .build();
    private final LocalSliceVendor localVendor = new LocalSliceVendor();
    private final DdlSchemaParser ddlParser = new DdlSchemaParser();
    private final ResourceLoader resourceLoader;

    public SdgVendExtension() {
        this(new DefaultResourceLoader());
    }

    SdgVendExtension(ResourceLoader resourceLoader) {
        this.resourceLoader = resourceLoader;
    }

    @Override
    public void beforeEach(ExtensionContext context) throws Exception {
        SdgVend ann = findAnnotation(context);
        if (ann == null) return;
        String baseUrl = resolveSetting(ann.serverUrl(), "sdg.server.url", "SDG_URL");
        if (baseUrl.isBlank()) {
            String projectFile = ann.projectFile() != null ? ann.projectFile().trim() : "";
            if (projectFile.isEmpty()) {
                throw new IllegalStateException(
                        "@SdgVend requires serverUrl, -Dsdg.server.url, SDG_URL, or projectFile.");
            }
            VendingLease localLease = vendLocal(ann, projectFile);
            context.getStore(NAMESPACE).put(LEASE_KEY, new StoredLeaseRef("", "", ann, localLease));
            return;
        }
        String apiKey = resolveSetting(ann.apiKey(), "sdg.api.key", "SDG_API_KEY");
        String url = baseUrl.replaceAll("/+$", "") + "/api/v1/projects/" + enc(ann.project())
                + "/scenarios/" + enc(ann.scenario()) + "/checkout";

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("holder", "junit:" + context.getUniqueId());
        if (ann.ttlSeconds() > 0) body.put("ttlSeconds", ann.ttlSeconds());

        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body), StandardCharsets.UTF_8));
        if (!apiKey.isBlank()) req.header("X-SDG-API-Key", apiKey);

        HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IllegalStateException("@SdgVend checkout failed (HTTP " + resp.statusCode() + "): " + resp.body());
        }
        JsonNode root = mapper.readTree(resp.body());
        JsonNode leaseNode = root.path("lease");
        Map<String, List<Map<String, Object>>> tables = root.hasNonNull("tables")
                ? mapper.convertValue(root.get("tables"), TABLES_TYPE)
                : Map.of();
        Map<String, Integer> counts = leaseNode.hasNonNull("rowCounts")
                ? mapper.convertValue(leaseNode.get("rowCounts"), COUNTS_TYPE)
                : Map.of();
        VendingLease lease = new VendingLease(
                leaseNode.path("leaseId").asString(),
                ann.project(),
                ann.scenario(),
                leaseNode.path("seed").asLong(0L),
                root.path("servedFromPool").asBoolean(false),
                tables,
                counts,
                root.hasNonNull("formattedText") ? root.get("formattedText").asString() : null
        );
        context.getStore(NAMESPACE).put(LEASE_KEY, new StoredLeaseRef(baseUrl, apiKey, ann, lease));
    }

    @Override
    public void afterEach(ExtensionContext context) throws Exception {
        StoredLeaseRef ref = context.getStore(NAMESPACE).remove(LEASE_KEY, StoredLeaseRef.class);
        if (ref == null || ref.baseUrl().isBlank() || ref.lease().leaseId() == null || ref.lease().leaseId().isBlank()) {
            return;
        }
        String url = ref.baseUrl().replaceAll("/+$", "") + "/api/v1/projects/" + enc(ref.ann().project())
                + "/leases/" + enc(ref.lease().leaseId()) + "/release";
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("burn", ref.ann().burnAfterUse());
        body.put("skipRollback", ref.ann().skipRollback());
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body), StandardCharsets.UTF_8));
        if (!ref.apiKey().isBlank()) req.header("X-SDG-API-Key", ref.apiKey());
        http.send(req.build(), HttpResponse.BodyHandlers.discarding());
    }

    @Override
    public boolean supportsParameter(ParameterContext parameterContext, ExtensionContext extensionContext) {
        return parameterContext.getParameter().getType().equals(VendingLease.class);
    }

    @Override
    public Object resolveParameter(ParameterContext parameterContext, ExtensionContext extensionContext) {
        StoredLeaseRef ref = extensionContext.getStore(NAMESPACE).get(LEASE_KEY, StoredLeaseRef.class);
        if (ref == null) {
            throw new ParameterResolutionException("No active @SdgVend lease for test method.");
        }
        return ref.lease();
    }

    VendingLease vendLocal(SdgVend ann, String projectLocation) throws IOException {
        ProjectSnapshot snap = resolveLocalSnapshot(projectLocation);
        long seed = ann.seed() == Long.MIN_VALUE ? snap.defaultSeed() : ann.seed();
        int rowsPerTable = Math.max(1, ann.rows());
        List<String> subset = Arrays.stream(ann.tables())
                .filter(s -> s != null && !s.isBlank())
                .map(String::trim)
                .toList();
        SliceFormat fmt = SliceFormat.parseOrDefault(ann.format(), SliceFormat.JSON);

        ProjectConfig vendCfg = localVendor.prepareVendingConfig(
                snap, seed, rowsPerTable, subset, ann.includeChildren());
        GenerationPlan plan = localVendor.resolvePlan(snap, vendCfg, !subset.isEmpty());
        VendSliceResult payload = localVendor.generatePayload(
                snap.schema(), vendCfg, snap.workspaceDir(), seed);
        FormattedSlice formatted = LocalSliceFormatter.format(snap.schema(), vendCfg, plan, payload, fmt);
        String projectName = !ann.project().isBlank() ? ann.project().trim() : vendCfg.getName();
        return new VendingLease(
                "local-" + UUID.randomUUID().toString().substring(0, 8),
                projectName,
                ann.scenario(),
                payload.seed(),
                false,
                payload.tables(),
                payload.rowCounts(),
                formatted.formattedText()
        );
    }

    private ProjectSnapshot resolveLocalSnapshot(String location) throws IOException {
        Resource yamlRes = resolveResource(location);
        if (!yamlRes.exists()) {
            throw new IllegalArgumentException("SDG project YAML not found: " + location);
        }
        if (yamlRes.isFile()) {
            return localVendor.resolveSnapshot(yamlRes.getFile().toPath());
        }
        String rawYaml = yamlRes.getContentAsString(StandardCharsets.UTF_8);
        ProjectConfig cfg = localVendor.parseConfig(rawYaml);
        DialectType dialect = cfg.getDialect() != null ? cfg.getDialect() : DialectType.GENERIC;
        SchemaModel rawSchema = parseRelativeDdls(yamlRes, cfg.getDdlFiles(), dialect);
        SchemaModel enriched = DependencyPlanner.enrichWithLogicalForeignKeys(rawSchema, cfg);
        return localVendor.resolveSnapshot(null, rawYaml, enriched);
    }

    private Resource resolveResource(String location) {
        if (location.startsWith("classpath:") || location.startsWith("file:")) {
            return resourceLoader.getResource(location);
        }
        Path asPath = Path.of(location);
        if (Files.exists(asPath)) {
            return resourceLoader.getResource(asPath.toUri().toString());
        }
        return resourceLoader.getResource("classpath:" + location);
    }

    private SchemaModel parseRelativeDdls(Resource yamlRes, List<String> ddlFiles, DialectType dialect) throws IOException {
        if (ddlFiles == null || ddlFiles.isEmpty()) {
            return new SchemaModel(dialect, List.of());
        }
        StringBuilder combined = new StringBuilder();
        for (String rel : ddlFiles) {
            Resource ddlRes = yamlRes.createRelative(rel);
            if (!ddlRes.exists()) {
                throw new IllegalArgumentException("DDL file '" + rel + "' not found relative to " + yamlRes.getDescription());
            }
            combined.append(ddlRes.getContentAsString(StandardCharsets.UTF_8)).append("\n;\n");
        }
        return ddlParser.parse(combined.toString(), dialect);
    }

    private static SdgVend findAnnotation(ExtensionContext ctx) {
        return ctx.getTestMethod()
                .map(m -> m.getAnnotation(SdgVend.class))
                .orElseGet(() -> ctx.getRequiredTestClass().getAnnotation(SdgVend.class));
    }

    private static String resolveSetting(String explicit, String sysProp, String envVar) {
        if (explicit != null && !explicit.isBlank()) return explicit.trim();
        String sp = System.getProperty(sysProp);
        if (sp != null && !sp.isBlank()) return sp.trim();
        String ev = System.getenv(envVar);
        return ev != null ? ev.trim() : "";
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private record StoredLeaseRef(String baseUrl, String apiKey, SdgVend ann, VendingLease lease) {}
}
