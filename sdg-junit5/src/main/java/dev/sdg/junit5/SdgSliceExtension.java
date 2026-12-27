package dev.sdg.junit5;

import dev.sdg.core.schema.SchemaModel;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.ParameterContext;
import org.junit.jupiter.api.extension.ParameterResolutionException;
import org.junit.jupiter.api.extension.ParameterResolver;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Dual-mode JUnit 5 extension backing {@link SdgSlice}.
 *
 * <p>Uses HTTP checkout/vend against an SDG Studio server when {@code serverUrl},
 * {@code -Dsdg.server.url}, or {@code SDG_URL} is set, and falls back to in-process
 * {@code LocalSliceVendor} generation otherwise.</p>
 */
public class SdgSliceExtension implements BeforeEachCallback, AfterEachCallback, ParameterResolver {

    private static final ExtensionContext.Namespace NAMESPACE = ExtensionContext.Namespace.create(SdgSliceExtension.class);
    private static final String SLICE_KEY = "sdg.junit5.slice";
    private static final TypeReference<Map<String, List<String>>> COLUMNS_TYPE = new TypeReference<>() {};
    private static final TypeReference<Map<String, List<Map<String, Object>>>> TABLES_TYPE = new TypeReference<>() {};
    private static final TypeReference<Map<String, Integer>> COUNTS_TYPE = new TypeReference<>() {};
    private static final TypeReference<Map<String, String>> FILES_TYPE = new TypeReference<>() {};

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final JsonMapper mapper = JsonMapper.builder()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            .build();
    private final LocalProjectResolver localResolver = new LocalProjectResolver();

    @Override
    public void beforeEach(ExtensionContext context) throws Exception {
        SdgSlice ann = findAnnotation(context);
        if (ann == null) {
            return;
        }
        String baseUrl = resolveSetting(ann.serverUrl(), "sdg.server.url", "SDG_URL");
        if (!baseUrl.isBlank()) {
            String apiKey = resolveSetting(ann.apiKey(), "sdg.api.key", "SDG_API_KEY");
            VendingLease lease = executeHttp(context, ann, baseUrl, apiKey);
            context.getStore(NAMESPACE).put(SLICE_KEY, new StoredSliceRef(baseUrl, apiKey, ann, lease, null));
            return;
        }

        LocalProjectResolver.LocalOutcome local = localResolver.vend(ann);
        context.getStore(NAMESPACE).put(SLICE_KEY, new StoredSliceRef("", "", ann, local.lease(), local.schema()));
    }

    @Override
    public void afterEach(ExtensionContext context) throws Exception {
        StoredSliceRef ref = context.getStore(NAMESPACE).remove(SLICE_KEY, StoredSliceRef.class);
        if (ref == null || ref.lease().isLocal() || ref.baseUrl().isBlank()) {
            return;
        }
        if (ref.ann().scenario().isBlank()) {
            return;
        }
        String leaseId = ref.lease().leaseId();
        if (leaseId == null || leaseId.isBlank()) {
            return;
        }
        String url = trimTrailingSlashes(ref.baseUrl())
                + "/api/v1/projects/" + enc(ref.ann().project())
                + "/leases/" + enc(leaseId) + "/release";
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("burn", ref.ann().burnAfterUse());
        body.put("skipRollback", ref.ann().skipRollback());
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body), StandardCharsets.UTF_8));
        if (!ref.apiKey().isBlank()) {
            req.header("X-SDG-API-Key", ref.apiKey());
        }
        http.send(req.build(), HttpResponse.BodyHandlers.discarding());
    }

    @Override
    public boolean supportsParameter(ParameterContext parameterContext, ExtensionContext extensionContext) {
        Class<?> type = parameterContext.getParameter().getType();
        return type.equals(SdgSliceData.class)
                || type.equals(VendingLease.class)
                || type.equals(SchemaModel.class);
    }

    @Override
    public Object resolveParameter(ParameterContext parameterContext, ExtensionContext extensionContext) {
        StoredSliceRef ref = extensionContext.getStore(NAMESPACE).get(SLICE_KEY, StoredSliceRef.class);
        if (ref == null) {
            throw new ParameterResolutionException("No active @SdgSlice dataset for test method.");
        }
        Class<?> type = parameterContext.getParameter().getType();
        if (type.equals(SdgSliceData.class)) {
            return ref.lease().toSliceData();
        }
        if (type.equals(VendingLease.class)) {
            return ref.lease();
        }
        if (type.equals(SchemaModel.class)) {
            if (ref.schema() == null) {
                throw new ParameterResolutionException(
                        "SchemaModel parameter resolution is available only in local @SdgSlice mode.");
            }
            return ref.schema();
        }
        throw new ParameterResolutionException("Unsupported @SdgSlice parameter type: " + type.getName());
    }

    private VendingLease executeHttp(
            ExtensionContext context,
            SdgSlice ann,
            String baseUrl,
            String apiKey
    ) throws Exception {
        if (ann.project() == null || ann.project().isBlank()) {
            throw new IllegalStateException("@SdgSlice requires project() when serverUrl or SDG_URL is configured.");
        }
        String cleanBase = trimTrailingSlashes(baseUrl);
        String fmt = (ann.format() == null || ann.format().isBlank())
                ? "JSON"
                : ann.format().trim().toUpperCase(Locale.ROOT);
        if (ann.scenario() != null && !ann.scenario().isBlank()) {
            return checkoutScenario(context, ann, cleanBase, apiKey, fmt);
        }
        return vendStateless(ann, cleanBase, apiKey, fmt);
    }

    private VendingLease checkoutScenario(
            ExtensionContext context,
            SdgSlice ann,
            String cleanBase,
            String apiKey,
            String fmt
    ) throws Exception {
        String url = cleanBase + "/api/v1/projects/" + enc(ann.project())
                + "/scenarios/" + enc(ann.scenario()) + "/checkout";
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("holder", "junit5:" + context.getUniqueId());
        body.put("format", fmt);
        if (ann.ttlSeconds() > 0) {
            body.put("ttlSeconds", ann.ttlSeconds());
        }
        JsonNode root = postJson(url, apiKey, body);
        JsonNode leaseNode = root.path("lease");
        Map<String, List<String>> columns = readTypedOrEmpty(root, "columns", COLUMNS_TYPE);
        Map<String, List<Map<String, Object>>> tables = readTypedOrEmpty(root, "tables", TABLES_TYPE);
        Map<String, Integer> counts = readTypedOrEmpty(leaseNode, "rowCounts", COUNTS_TYPE);
        Map<String, String> files = readTypedOrEmpty(root, "formattedFiles", FILES_TYPE);
        return new VendingLease(
                leaseNode.path("leaseId").asString(""),
                ann.project(),
                ann.scenario(),
                leaseNode.path("seed").asLong(0L),
                root.path("servedFromPool").asBoolean(false),
                root.hasNonNull("format") ? root.get("format").asString(fmt) : fmt,
                root.path("qualityPassed").asBoolean(true),
                root.path("truncated").asBoolean(false),
                columns,
                tables,
                counts,
                root.hasNonNull("formattedText") ? root.get("formattedText").asString() : null,
                files
        );
    }

    private VendingLease vendStateless(
            SdgSlice ann,
            String cleanBase,
            String apiKey,
            String fmt
    ) throws Exception {
        String url = cleanBase + "/api/v1/projects/" + enc(ann.project()) + "/vend";
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("rowsPerTable", Math.max(1, ann.rows()));
        body.put("format", fmt);
        if (ann.seed() != Long.MIN_VALUE) {
            body.put("seed", ann.seed());
        }
        List<String> subset = Arrays.stream(ann.tables())
                .filter(s -> s != null && !s.isBlank())
                .map(String::trim)
                .toList();
        if (!subset.isEmpty()) {
            body.put("subsetTables", subset);
            body.put("includeChildTables", ann.includeChildren());
        }
        JsonNode root = postJson(url, apiKey, body);
        Map<String, List<String>> columns = readTypedOrEmpty(root, "columns", COLUMNS_TYPE);
        Map<String, List<Map<String, Object>>> tables = readTypedOrEmpty(root, "tables", TABLES_TYPE);
        Map<String, Integer> counts = readTypedOrEmpty(root, "rowCounts", COUNTS_TYPE);
        Map<String, String> files = readTypedOrEmpty(root, "formattedFiles", FILES_TYPE);
        return new VendingLease(
                root.path("vendId").asString(""),
                ann.project(),
                "",
                root.path("seed").asLong(0L),
                false,
                root.hasNonNull("format") ? root.get("format").asString(fmt) : fmt,
                root.path("qualityPassed").asBoolean(true),
                root.path("truncated").asBoolean(false),
                columns,
                tables,
                counts,
                root.hasNonNull("formattedText") ? root.get("formattedText").asString() : null,
                files
        );
    }

    private JsonNode postJson(String url, String apiKey, Map<String, Object> body) throws Exception {
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body), StandardCharsets.UTF_8));
        if (!apiKey.isBlank()) {
            req.header("X-SDG-API-Key", apiKey);
        }
        HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IllegalStateException("@SdgSlice HTTP call failed (" + resp.statusCode() + "): " + resp.body());
        }
        return mapper.readTree(resp.body());
    }

    private <T> Map<String, T> readTypedOrEmpty(JsonNode parent, String field, TypeReference<Map<String, T>> ref) {
        if (parent != null && parent.hasNonNull(field)) {
            return mapper.convertValue(parent.get(field), ref);
        }
        return Map.of();
    }

    private static SdgSlice findAnnotation(ExtensionContext ctx) {
        return ctx.getTestMethod()
                .map(m -> m.getAnnotation(SdgSlice.class))
                .orElseGet(() -> ctx.getRequiredTestClass().getAnnotation(SdgSlice.class));
    }

    private static String resolveSetting(String explicit, String sysProp, String envVar) {
        if (explicit != null && !explicit.isBlank()) {
            return explicit.trim();
        }
        String sp = System.getProperty(sysProp);
        if (sp != null && !sp.isBlank()) {
            return sp.trim();
        }
        String ev = System.getenv(envVar);
        return ev != null ? ev.trim() : "";
    }

    private static String trimTrailingSlashes(String url) {
        int end = url.length();
        while (end > 0 && url.charAt(end - 1) == '/') {
            end--;
        }
        return url.substring(0, end);
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private record StoredSliceRef(
            String baseUrl,
            String apiKey,
            SdgSlice ann,
            VendingLease lease,
            SchemaModel schema
    ) {}
}
