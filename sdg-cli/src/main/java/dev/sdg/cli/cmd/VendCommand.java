package dev.sdg.cli.cmd;

import dev.sdg.cli.CliContext;
import dev.sdg.cli.SdgCli;
import dev.sdg.cli.SecretResolver;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.Callable;

final class VendingHttpHelper {
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    private VendingHttpHelper() {}

    static String resolveServerUrl(String explicit) {
        if (explicit != null && !explicit.isBlank()) return explicit.trim().replaceAll("/+$", "");
        String env = SecretResolver.lookupVar("SDG_URL", null);
        if (env != null && !env.isBlank()) return env.trim().replaceAll("/+$", "");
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

@Command(name = "vend", description = "Vend a stateless synthetic mini-graph from an SDG Studio server.")
public final class VendCommand implements Callable<Integer> {

    @ParentCommand SdgCli parent;
    @Option(names = {"-p", "--project"}, required = true) String project;
    @Option(names = "--rows", defaultValue = "1") int rowsPerTable;
    @Option(names = "--format", defaultValue = "JSON", description = "JSON, SQL, or CSV") String format;
    @Option(names = "--seed") Long seed;
    @Option(names = "--tables", split = ",") List<String> subsetTables;
    @Option(names = "--server-url") String serverUrl;
    @Option(names = "--api-key") String apiKey;
    @Option(names = "--idempotency-key") String idempotencyKey;

    @Override
    public Integer call() throws Exception {
        String base = VendingHttpHelper.resolveServerUrl(serverUrl);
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
}
