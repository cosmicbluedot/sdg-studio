package dev.sdg.cli.cmd;

import dev.sdg.cli.CliContext;
import dev.sdg.cli.SdgCli;
import dev.sdg.cli.SecretResolver;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.vending.LocalSliceVendor;
import dev.sdg.core.vending.LocalSliceVendor.ProjectSnapshot;
import dev.sdg.core.vending.LocalSliceVendor.VendSliceResult;
import dev.sdg.exporters.LocalSliceFormatter;
import dev.sdg.exporters.LocalSliceFormatter.FormattedSlice;
import dev.sdg.exporters.LocalSliceFormatter.SliceFormat;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.Callable;

final class VendingHttpHelper {
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    private VendingHttpHelper() {}

    static String resolveOptionalServerUrl(String explicit) {
        if (explicit != null && !explicit.isBlank()) return explicit.trim().replaceAll("/+$", "");
        String env = SecretResolver.lookupVar("SDG_URL", null);
        if (env != null && !env.isBlank()) return env.trim().replaceAll("/+$", "");
        return null;
    }

    static String resolveServerUrl(String explicit) {
        String url = resolveOptionalServerUrl(explicit);
        if (url != null) return url;
        throw new IllegalArgumentException("Specify --server-url or set SDG_URL.");
    }

    static String resolveApiKey(String explicit) {
        if (explicit != null && !explicit.isBlank()) return explicit.trim();
        return SecretResolver.lookupVar("SDG_API_KEY", null);
    }

    static String postJson(String url, String apiKey, String idempotencyKey, Map<String, Object> body) throws Exception {
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(60))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, application/problem+json")
                .POST(HttpRequest.BodyPublishers.ofString(CliContext.JSON.writeValueAsString(body), StandardCharsets.UTF_8));
        if (apiKey != null && !apiKey.isBlank()) req.header("X-SDG-API-Key", apiKey);
        if (idempotencyKey != null && !idempotencyKey.isBlank()) req.header("Idempotency-Key", idempotencyKey);
        HttpResponse<String> resp = HTTP.send(req.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IllegalStateException("HTTP " + resp.statusCode() + " from " + url + ": " + resp.body());
        }
        return resp.body();
    }

    static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }
}

@Command(
        name = "vend",
        description = "Vend a stateless synthetic mini-graph offline via LocalSliceVendor or from an SDG Studio server."
)
public final class VendCommand implements Callable<Integer> {

    private static final LocalSliceVendor LOCAL_VENDOR = new LocalSliceVendor();

    @ParentCommand SdgCli parent;
    @Option(names = {"-p", "--project"}, description = "Project name (HTTP mode) or path to sdg-project.yaml (local mode; defaults to ./sdg-project.yaml)")
    String project;
    @Option(names = "--rows", defaultValue = "1") int rowsPerTable;
    @Option(names = "--format", defaultValue = "JSON", description = "JSON, SQL, or CSV") String format;
    @Option(names = "--seed") Long seed;
    @Option(names = "--tables", split = ",") List<String> subsetTables;
    @Option(names = "--no-include-children", defaultValue = "false", description = "Exclude child tables when --tables subset is specified")
    boolean noIncludeChildren;
    @Option(names = "--local", description = "Force offline local vending even if SDG_URL is set")
    boolean local;
    @Option(names = "--server-url") String serverUrl;
    @Option(names = "--api-key") String apiKey;
    @Option(names = "--idempotency-key") String idempotencyKey;

    @Override
    public Integer call() throws Exception {
        if (parent != null && parent.ctx != null) {
            parent.ctx.ensurePluginsLoaded();
        }
        if (rowsPerTable < 1) {
            throw new IllegalArgumentException("--rows must be >= 1.");
        }
        String resolvedUrl = local ? null : VendingHttpHelper.resolveOptionalServerUrl(serverUrl);
        if (resolvedUrl != null) {
            return executeHttp(resolvedUrl);
        }
        return executeLocal();
    }

    private Integer executeHttp(String base) throws Exception {
        if (project == null || project.isBlank()) {
            throw new IllegalArgumentException("Option -p/--project is required when using --server-url or SDG_URL.");
        }
        String key = VendingHttpHelper.resolveApiKey(apiKey);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("rowsPerTable", rowsPerTable);
        body.put("format", format.toUpperCase(Locale.ROOT));
        if (seed != null) body.put("seed", seed);
        if (subsetTables != null && !subsetTables.isEmpty()) body.put("subsetTables", subsetTables);
        String raw = VendingHttpHelper.postJson(
                base + "/api/v1/projects/" + VendingHttpHelper.enc(project) + "/vend", key, idempotencyKey, body);
        if ("SQL".equalsIgnoreCase(format) && !parent.ctx.json) {
            var node = CliContext.JSON.readTree(raw);
            System.out.println(node.path("formattedText").asString(""));
        } else {
            System.out.println(raw);
        }
        return 0;
    }

    private Integer executeLocal() throws Exception {
        Path projectPath = (project == null || project.isBlank())
                ? Path.of("sdg-project.yaml")
                : Path.of(project);
        SliceFormat fmt = SliceFormat.parseOrDefault(format, SliceFormat.JSON);
        List<String> subset = subsetTables != null ? subsetTables : List.of();

        ProjectSnapshot snap = LOCAL_VENDOR.resolveSnapshot(projectPath);
        long effectiveSeed = seed != null ? seed : snap.defaultSeed();
        ProjectConfig vendCfg = LOCAL_VENDOR.prepareVendingConfig(
                snap, effectiveSeed, rowsPerTable, subset, !noIncludeChildren);
        GenerationPlan plan = LOCAL_VENDOR.resolvePlan(snap, vendCfg, !subset.isEmpty());
        VendSliceResult payload = LOCAL_VENDOR.generatePayload(
                snap.schema(), vendCfg, snap.workspaceDir(), effectiveSeed);
        FormattedSlice formatted = LocalSliceFormatter.format(snap.schema(), vendCfg, plan, payload, fmt);

        if (parent.ctx.json || fmt == SliceFormat.JSON) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("vendId", "local-" + UUID.randomUUID().toString().substring(0, 8));
            out.put("seed", payload.seed());
            out.put("durationMs", payload.durationMs());
            out.put("format", fmt.name());
            out.put("qualityPassed", payload.qualityPassed());
            out.put("truncated", payload.truncated());
            out.put("rowCounts", payload.rowCounts());
            out.put("columns", payload.columns());
            out.put("tables", payload.tables());
            out.put("formattedText", formatted.formattedText());
            out.put("formattedFiles", formatted.formattedFiles());
            parent.ctx.printJson(out);
            return 0;
        }

        if (fmt == SliceFormat.SQL) {
            System.out.println(formatted.formattedText() != null ? formatted.formattedText() : "");
            return 0;
        }

        Map<String, String> files = formatted.formattedFiles();
        if (files.size() == 1) {
            System.out.print(files.values().iterator().next());
        } else {
            for (Map.Entry<String, String> entry : files.entrySet()) {
                System.out.println("-- " + entry.getKey());
                System.out.print(entry.getValue());
            }
        }
        return 0;
    }

    static void clearLocalSnapshotCache() {
        LOCAL_VENDOR.clearSnapshots();
    }
}
