package dev.sdg.cli.cmd;

import dev.sdg.cli.CliContext;
import dev.sdg.cli.SdgCli;
import dev.sdg.core.parser.DriverLoader;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.Callable;

@Command(name = "doctor", description = "Inspect runtime environment, JDBC drivers, and optional SDG Studio server health.")
public final class DoctorCommand implements Callable<Integer> {

    @ParentCommand SdgCli parent;

    @Option(names = "--drivers-dir", description = "Directory containing external JDBC driver JARs")
    Path driversDir;

    @Option(names = "--server-url", description = "Optional SDG Studio server URL to probe /actuator/health/readiness")
    String serverUrl;

    private static final Map<String, String> DRIVERS = Map.of(
            "PostgreSQL", "org.postgresql.Driver",
            "MySQL", "com.mysql.cj.jdbc.Driver",
            "SQL Server", "com.microsoft.sqlserver.jdbc.SQLServerDriver",
            "IBM DB2", "com.ibm.db2.jcc.DB2Driver",
            "Oracle", "oracle.jdbc.OracleDriver"
    );

    @Override
    public Integer call() throws Exception {
        CliContext ctx = parent.ctx;
        ctx.ensurePluginsLoaded();
        if (driversDir != null && Files.isDirectory(driversDir)) {
            DriverLoader.loadDriversFromDirectory(driversDir);
        }

        List<Map<String, Object>> checks = new ArrayList<>();
        checks.add(check("java.version", true, System.getProperty("java.version") + " (" + System.getProperty("java.vendor") + ")"));
        checks.add(check("os", true, System.getProperty("os.name") + " " + System.getProperty("os.arch")));
        long maxMb = Runtime.getRuntime().maxMemory() / (1024 * 1024);
        checks.add(check("heap.maxMb", maxMb >= 256, maxMb + " MiB"));

        Map<String, Boolean> driverStatus = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : DRIVERS.entrySet().stream().sorted(Map.Entry.comparingByKey()).toList()) {
            boolean present = isClassAvailable(entry.getValue());
            driverStatus.put(entry.getKey(), present);
            checks.add(check("driver." + entry.getKey().toLowerCase(Locale.ROOT).replace(" ", "_"),
                    present, present ? "available (" + entry.getValue() + ")" : "not found (optional for file exports)"));
        }

        boolean healthy = true;
        if (serverUrl != null && !serverUrl.isBlank()) {
            String probe = serverUrl.replaceAll("/+$", "") + "/actuator/health/readiness";
            try {
                HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
                HttpResponse<String> resp = client.send(
                        HttpRequest.newBuilder(URI.create(probe)).timeout(Duration.ofSeconds(5)).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                boolean ok = resp.statusCode() == 200;
                if (!ok) healthy = false;
                checks.add(check("server.readiness", ok, "HTTP " + resp.statusCode() + " at " + probe));
            } catch (Exception e) {
                healthy = false;
                checks.add(check("server.readiness", false, probe + " — " + e.getMessage()));
            }
        }

        if (ctx.json) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", healthy);
            out.put("javaVersion", System.getProperty("java.version"));
            out.put("maxHeapMb", maxMb);
            out.put("drivers", driverStatus);
            out.put("checks", checks);
            ctx.printJson(out);
        } else {
            ctx.info(ctx.bold("SDG Doctor"));
            for (Map<String, Object> c : checks) {
                boolean ok = Boolean.TRUE.equals(c.get("ok"));
                String tag = ok ? ctx.okTag("  ✓") : ctx.warnTag("  !");
                ctx.info(String.format("%s %-24s %s", tag, c.get("name"), ctx.dim(String.valueOf(c.get("detail")))));
            }
        }
        return healthy ? 0 : 1;
    }

    private static Map<String, Object> check(String name, boolean ok, String detail) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("ok", ok);
        m.put("detail", detail);
        return m;
    }

    private static boolean isClassAvailable(String className) {
        try {
            Class.forName(className, false, Thread.currentThread().getContextClassLoader());
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }
}
