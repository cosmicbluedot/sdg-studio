package dev.sdg.cli.cmd;

import dev.sdg.cli.SdgCli;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Callable;

@Command(name = "checkout", description = "Atomically check out an exclusive TTL-leased slice from a vending scenario pool.")
public final class CheckoutCommand implements Callable<Integer> {

    @ParentCommand SdgCli parent;
    @Option(names = {"-p", "--project"}, required = true) String project;
    @Option(names = {"-s", "--scenario"}, required = true) String scenario;
    @Option(names = "--holder") String holder;
    @Option(names = "--ttl") Integer ttlSeconds;
    @Option(names = "--format", defaultValue = "JSON") String format;
    @Option(names = "--server-url") String serverUrl;
    @Option(names = "--api-key") String apiKey;
    @Option(names = "--idempotency-key") String idempotencyKey;

    @Override
    public Integer call() throws Exception {
        String base = VendingHttpHelper.resolveServerUrl(serverUrl);
        String key = VendingHttpHelper.resolveApiKey(apiKey);
        Map<String, Object> body = new LinkedHashMap<>();
        if (holder != null) body.put("holder", holder);
        if (ttlSeconds != null) body.put("ttlSeconds", ttlSeconds);
        body.put("format", format);
        String raw = VendingHttpHelper.postJson(
                base + "/api/v1/projects/" + VendingHttpHelper.enc(project)
                        + "/scenarios/" + VendingHttpHelper.enc(scenario) + "/checkout",
                key, idempotencyKey, body);
        System.out.println(raw);
        return 0;
    }
}
