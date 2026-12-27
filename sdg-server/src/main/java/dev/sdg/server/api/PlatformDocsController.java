package dev.sdg.server.api;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.HtmlUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Exposes the unified OpenAPI 3.1.0 specification and a server-rendered, zero-JS, CSP-strict
 * ({@code script-src 'self'}), air-gap-safe HTML explorer at {@code /api/v1/openapi.json} and
 * {@code /api/v1/docs}.
 */
@RestController
@RequestMapping("/api/v1")
public class PlatformDocsController {

    private static final String RENDERED_DOCS = renderHtml(PlatformOpenApiBuilder.buildSpec());

    @GetMapping(value = "/openapi.json", produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> openApi() {
        return PlatformOpenApiBuilder.buildSpec();
    }

    @GetMapping(value = "/docs", produces = MediaType.TEXT_HTML_VALUE)
    public String docs() {
        return RENDERED_DOCS;
    }

    @SuppressWarnings("unchecked")
    private static String renderHtml(Map<String, Object> spec) {
        Map<String, Object> info = (Map<String, Object>) spec.getOrDefault("info", Map.of());
        String apiVersion = HtmlUtils.htmlEscape(String.valueOf(info.getOrDefault("version", "0.10.0")));
        Map<String, List<String>> byTag = new LinkedHashMap<>();
        Map<String, Object> paths = (Map<String, Object>) spec.getOrDefault("paths", Map.of());
        for (Map.Entry<String, Object> pathEntry : paths.entrySet()) {
            String path = pathEntry.getKey();
            Map<String, Object> methods = (Map<String, Object>) pathEntry.getValue();
            for (Map.Entry<String, Object> methodEntry : methods.entrySet()) {
                String method = methodEntry.getKey().toUpperCase(Locale.ROOT);
                Map<String, Object> op = (Map<String, Object>) methodEntry.getValue();
                List<String> tags = (List<String>) op.getOrDefault("tags", List.of("General"));
                String tag = tags.isEmpty() ? "General" : tags.getFirst();
                String summary = String.valueOf(op.getOrDefault("summary", ""));
                Map<String, Object> responses = (Map<String, Object>) op.getOrDefault("responses", Map.of());
                String codes = String.join(" · ", responses.keySet().stream().sorted().toList());
                String row = "<div class=\"ep\">"
                        + "<span class=\"m " + HtmlUtils.htmlEscape(method) + "\">" + HtmlUtils.htmlEscape(method) + "</span>"
                        + "<code>" + HtmlUtils.htmlEscape(path) + "</code>"
                        + "<span class=\"desc\">" + HtmlUtils.htmlEscape(summary) + "</span>"
                        + "<span class=\"codes\">" + HtmlUtils.htmlEscape(codes) + "</span>"
                        + "</div>\n";
                byTag.computeIfAbsent(tag, _ -> new ArrayList<>()).add(row);
            }
        }

        StringBuilder sections = new StringBuilder();
        for (Map.Entry<String, List<String>> entry : byTag.entrySet()) {
            sections.append("<section class=\"group\"><h2>")
                    .append(HtmlUtils.htmlEscape(entry.getKey()))
                    .append("</h2>\n");
            for (String row : entry.getValue()) {
                sections.append(row);
            }
            sections.append("</section>\n");
        }

        return ("""
                <!doctype html>
                <html lang="en">
                <head>
                  <meta charset="utf-8" />
                  <meta name="viewport" content="width=device-width, initial-scale=1" />
                  <meta name="color-scheme" content="light dark" />
                  <title>SDG Studio API v1 Docs</title>
                  <style>
                    :root { --bg:#fafafa; --card:#fff; --ink:#09090b; --muted:#52525b; --border:#e4e4e7; --accent:#4f46e5; }
                    @media (prefers-color-scheme: dark) {
                      :root { --bg:#0a0b0e; --card:#111318; --ink:#f4f4f5; --muted:#a1a1aa; --border:#23262f; --accent:#818cf8; }
                    }
                    * { box-sizing: border-box; }
                    body { margin:0; font: 14px/1.55 system-ui, -apple-system, sans-serif; background:var(--bg); color:var(--ink); }
                    header { padding:24px 32px; border-bottom:1px solid var(--border); background:var(--card); display:flex; justify-content:space-between; align-items:center; gap:16px; flex-wrap:wrap; }
                    h1 { margin:0; font-size:20px; letter-spacing:-0.02em; }
                    .sub { color:var(--muted); font-size:13px; margin-top:4px; }
                    a.btn { color:#fff; background:var(--accent); text-decoration:none; padding:8px 14px; border-radius:6px; font-weight:600; font-size:13px; }
                    main { max-width:980px; margin:24px auto; padding:0 24px 48px; }
                    .group { margin-top:24px; }
                    .group h2 { font-size:13px; text-transform:uppercase; letter-spacing:0.04em; color:var(--muted); margin:0 0 10px; }
                    .ep { background:var(--card); border:1px solid var(--border); border-radius:8px; padding:11px 14px; margin-bottom:8px; display:flex; gap:12px; align-items:baseline; flex-wrap:wrap; }
                    .m { font:700 11px/1 ui-monospace, SFMono-Regular, monospace; padding:4px 7px; border-radius:4px; min-width:58px; text-align:center; border:1px solid var(--border); }
                    .GET { color:#059669; } .POST { color:var(--accent); } .PUT, .PATCH { color:#d97706; } .DELETE { color:#e11d48; }
                    code { font: 13px ui-monospace, SFMono-Regular, monospace; font-weight:600; }
                    .desc { color:var(--muted); font-size:13px; flex:1; min-width:240px; }
                    .codes { font: 11px ui-monospace, monospace; color:var(--muted); font-variant-numeric: tabular-nums; }
                  </style>
                </head>
                <body>
                  <header>
                    <div>
                      <h1>SDG Studio Platform API <span style="color:var(--muted);font-weight:500">v{{API_VERSION}} · OpenAPI 3.1</span></h1>
                      <div class="sub">Authenticate with <code>X-SDG-API-Key</code>, <code>Authorization: Bearer &lt;token&gt;</code>, or OIDC session cookie. Errors follow RFC 9457 (<code>application/problem+json</code>).</div>
                    </div>
                    <a class="btn" href="/api/v1/openapi.json" target="_blank" rel="noopener">Download OpenAPI 3.1 JSON</a>
                  </header>
                  <main>
                """ + sections + """
                  </main>
                </body>
                </html>
                """).replace("{{API_VERSION}}", apiVersion);
    }
}
