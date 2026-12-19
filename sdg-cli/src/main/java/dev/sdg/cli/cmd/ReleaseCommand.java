package dev.sdg.cli.cmd;

import dev.sdg.cli.SdgCli;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Callable;

@Command(name = "release", description = "Release a checked-out vending lease (optionally burning it or skipping rollback).")
public final class ReleaseCommand implements Callable<Integer> {

    @ParentCommand SdgCli parent;
    @Option(names = {"-p", "--project"}, required = true) String project;
    @Option(names = {"-l", "--lease-id"}, required = true) String leaseId;
    @Option(names = "--burn") boolean burn;
    @Option(names = "--skip-rollback") boolean skipRollback;
    @Option(names = "--server-url") String serverUrl;
    @Option(names = "--api-key") String apiKey;

    @Override
    public Integer call() throws Exception {
        String base = VendingHttpHelper.resolveServerUrl(serverUrl);
        String key = VendingHttpHelper.resolveApiKey(apiKey);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("burn", burn);
        body.put("skipRollback", skipRollback);
        String raw = VendingHttpHelper.postJson(
                base + "/api/v1/projects/" + VendingHttpHelper.enc(project)
                        + "/leases/" + VendingHttpHelper.enc(leaseId) + "/release",
                key, null, body);
        System.out.println(raw);
        return 0;
    }
}
