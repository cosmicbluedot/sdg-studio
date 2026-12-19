package dev.sdg.spring.test;

import org.junit.jupiter.api.extension.*;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * JUnit 5 extension backing {@link SdgVend}. Uses the JDK {@link HttpClient} against
 * {@code /api/v1/projects/{project}/scenarios/{slug}/checkout} and releases the lease on teardown.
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

    @Override
    public void beforeEach(ExtensionContext context) throws Exception {
        SdgVend ann = findAnnotation(context);
        if (ann == null) return;
        String baseUrl = resolveSetting(ann.serverUrl(), "sdg.server.url", "SDG_URL");
        if (baseUrl.isBlank()) {
            throw new IllegalStateException("@SdgVend requires serverUrl, -Dsdg.server.url, or SDG_URL.");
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
        if (ref == null || ref.lease().leaseId() == null || ref.lease().leaseId().isBlank()) return;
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
