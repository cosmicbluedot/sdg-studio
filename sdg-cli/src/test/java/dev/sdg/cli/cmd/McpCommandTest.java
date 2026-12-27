package dev.sdg.cli.cmd;

import dev.sdg.cli.CliContext;
import dev.sdg.cli.SdgCli;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;
import tools.jackson.databind.JsonNode;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class McpCommandTest {

    private static final String DDL = """
            CREATE TABLE customers (
                id BIGINT PRIMARY KEY,
                email VARCHAR(120) NOT NULL,
                tier VARCHAR(20) NOT NULL
            );
            CREATE TABLE orders (
                id BIGINT PRIMARY KEY,
                customer_id BIGINT NOT NULL REFERENCES customers(id),
                amount DECIMAL(10, 2) NOT NULL,
                status VARCHAR(20) NOT NULL
            );
            """;

    private static final String YAML = """
            name: mcp-demo
            dialect: POSTGRESQL
            seed: 42
            defaultRows: 3
            ddlFiles:
              - schema.sql
            tables:
              customers:
                rows: 3
              orders:
                rows: 3
            """;

    @Test
    void handlesInitializeNotificationsToolsListAndAllFourToolsWithStdioIsolation(@TempDir Path tempDir) throws Exception {
        Path ws = Files.createDirectories(tempDir.resolve("ws"));
        Files.writeString(ws.resolve("schema.sql"), DDL, StandardCharsets.UTF_8);
        Files.writeString(ws.resolve("sdg-project.yaml"), YAML, StandardCharsets.UTF_8);
        // .env must never be consulted by sdg mcp
        Files.writeString(ws.resolve(".env"), "SDG_URL=http://should-never-be-read.invalid\n", StandardCharsets.UTF_8);

        String reqs = String.join("\n",
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2024-11-05\"}}",
                "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}",
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"ping\"}",
                "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/list\"}",
                "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\",\"params\":{\"name\":\"inspect_schema\",\"arguments\":{\"projectPath\":\"sdg-project.yaml\"}}}",
                "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"tools/call\",\"params\":{\"name\":\"compile_rule\",\"arguments\":{\"projectPath\":\"sdg-project.yaml\",\"prompt\":\"Set orders amount between 10 and 200\"}}}",
                "{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"tools/call\",\"params\":{\"name\":\"validate\",\"arguments\":{\"projectPath\":\"sdg-project.yaml\",\"strict\":true}}}",
                "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\",\"params\":{\"name\":\"vend_slice\",\"arguments\":{\"projectPath\":\"sdg-project.yaml\",\"rowsPerTable\":2,\"seed\":77,\"format\":\"SQL\"}}}"
        ) + "\n";

        PrintStream origInOut = System.out;
        PrintStream origErr = System.err;
        InputStream origIn = System.in;
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        PrintStream captureOut = new PrintStream(outBuf, true, StandardCharsets.UTF_8);
        PrintStream captureErr = new PrintStream(errBuf, true, StandardCharsets.UTF_8);

        try {
            System.setIn(new ByteArrayInputStream(reqs.getBytes(StandardCharsets.UTF_8)));
            System.setOut(captureOut);
            System.setErr(captureErr);

            // While McpCommand runs, System.out is swapped to System.err; verify restoration after execute.
            int rc = new CommandLine(new SdgCli()).execute("mcp", "--workspace-root", ws.toString());
            assertThat(rc).isZero();
            assertThat(System.out).isSameAs(captureOut);
        } finally {
            System.setIn(origIn);
            System.setOut(origInOut);
            System.setErr(origErr);
        }

        String[] lines = outBuf.toString(StandardCharsets.UTF_8).trim().split("\n");
        // 7 requests with ids; notification/initialized produced ZERO response lines
        assertThat(lines).hasSize(7);

        JsonNode init = CliContext.JSON.readTree(lines[0]);
        assertThat(init.get("id").asInt()).isEqualTo(1);
        assertThat(init.get("result").get("serverInfo").get("name").asString()).isEqualTo("sdg-mcp");

        JsonNode ping = CliContext.JSON.readTree(lines[1]);
        assertThat(ping.get("id").asInt()).isEqualTo(2);
        assertThat(ping.get("result").isObject()).isTrue();

        JsonNode toolsList = CliContext.JSON.readTree(lines[2]);
        assertThat(toolsList.get("result").get("tools")).hasSize(4);

        JsonNode inspect = parseToolPayload(lines[3]);
        assertThat(inspect.get("dialect").asString()).isEqualTo("POSTGRESQL");
        assertThat(inspect.get("tableCount").asInt()).isEqualTo(2);
        assertThat(inspect.get("tables").get(0).has("rows")).isFalse();

        JsonNode compiled = parseToolPayload(lines[4]);
        assertThat(compiled.get("matched").asBoolean()).isTrue();
        assertThat(compiled.get("ruleKind").asString()).isEqualTo("ColumnRuleConfig");
        assertThat(compiled.get("patchYaml").asString()).contains("amount");
        // compile_rule must never mutate sdg-project.yaml
        assertThat(Files.readString(ws.resolve("sdg-project.yaml"))).isEqualTo(YAML);

        JsonNode validated = parseToolPayload(lines[5]);
        assertThat(validated.get("valid").asBoolean()).isTrue();
        assertThat(validated.get("errors").asInt()).isZero();

        JsonNode vended = parseToolPayload(lines[6]);
        assertThat(vended.get("seed").asLong()).isEqualTo(77L);
        assertThat(vended.get("format").asString()).isEqualTo("SQL");
        assertThat(vended.get("rowCounts").get("public.customers").asInt()).isEqualTo(2);
        assertThat(vended.get("formattedText").asString()).contains("INSERT INTO");
    }

    @Test
    void enforcesWorkspaceJailSymlinkAndDanglingSymlinkEscapesZeroJdbcAndBounds(@TempDir Path tempDir) throws Exception {
        Path ws = Files.createDirectories(tempDir.resolve("jailed-ws"));
        Path outsideDir = Files.createDirectories(tempDir.resolve("outside"));
        Path outsideSecret = outsideDir.resolve("secret.sql");
        Files.writeString(outsideSecret, DDL, StandardCharsets.UTF_8);
        Path outsideYaml = outsideDir.resolve("outside.yaml");
        Files.writeString(outsideYaml, YAML, StandardCharsets.UTF_8);

        Files.writeString(ws.resolve("schema.sql"), DDL, StandardCharsets.UTF_8);
        Files.writeString(ws.resolve("sdg-project.yaml"), YAML, StandardCharsets.UTF_8);

        // Symlink pointing outside workspace
        Path escapingSymlink = ws.resolve("escape.sql");
        Files.createSymbolicLink(escapingSymlink, outsideSecret);
        // Dangling symlink pointing outside workspace
        Path danglingEscape = ws.resolve("dangling.sql");
        Files.createSymbolicLink(danglingEscape, outsideDir.resolve("does-not-exist.sql"));

        // Project config embedding an escaping ddlFiles path and seedFile path
        Files.writeString(ws.resolve("bad-ddl.yaml"), """
                name: bad-ddl
                dialect: POSTGRESQL
                ddlFiles:
                  - ../outside/secret.sql
                """, StandardCharsets.UTF_8);
        Files.writeString(ws.resolve("bad-seed.yaml"), """
                name: bad-seed
                dialect: POSTGRESQL
                ddlFiles:
                  - schema.sql
                tables:
                  customers:
                    seedFile: ../outside/secret.sql
                """, StandardCharsets.UTF_8);
        Files.writeString(ws.resolve("bad-lookup.yaml"), """
                name: bad-lookup
                dialect: POSTGRESQL
                ddlFiles:
                  - schema.sql
                tables:
                  customers:
                    lookupGroups:
                      - csvFile: escape.sql
                        columnMapping:
                          tier: tier
                """, StandardCharsets.UTF_8);
        Files.writeString(ws.resolve("bad-jdbc.yaml"), """
                name: bad-jdbc
                dialect: POSTGRESQL
                dataSources:
                  - id: main
                    dialect: POSTGRESQL
                    jdbcUrl: jdbc:postgresql://localhost:5432/app
                    ddlFiles:
                      - schema.sql
                """, StandardCharsets.UTF_8);

        String reqs = String.join("\n",
                // 1. ../ traversal on top-level projectPath
                toolCall(1, "validate", "{\"projectPath\":\"../outside/outside.yaml\"}"),
                // 2. external absolute path on ddlPaths
                toolCall(2, "inspect_schema", "{\"ddlPaths\":[\"" + escapeJson(outsideSecret.toString()) + "\"]}"),
                // 3. symlink escaping workspace
                toolCall(3, "inspect_schema", "{\"ddlPaths\":[\"escape.sql\"]}"),
                // 4. dangling symlink escaping workspace
                toolCall(4, "inspect_schema", "{\"ddlPaths\":[\"dangling.sql\"]}"),
                // 5. config-embedded ddlFiles escape
                toolCall(5, "validate", "{\"projectPath\":\"bad-ddl.yaml\"}"),
                // 6. config-embedded seedFile escape
                toolCall(6, "vend_slice", "{\"projectPath\":\"bad-seed.yaml\",\"rowsPerTable\":1}"),
                // 7. config-embedded lookupGroups csvFile symlink escape
                toolCall(7, "vend_slice", "{\"projectPath\":\"bad-lookup.yaml\",\"rowsPerTable\":1}"),
                // 8. JDBC URL embedded in ProjectConfig
                toolCall(8, "validate", "{\"projectPath\":\"bad-jdbc.yaml\"}"),
                // 9. JDBC URL argument on tool
                toolCall(9, "inspect_schema", "{\"ddlPaths\":[\"schema.sql\"],\"jdbcUrl\":\"jdbc:h2:mem:test\"}"),
                // 10. Secret scheme env: in argument
                toolCall(10, "inspect_schema", "{\"ddlPaths\":[\"env:SECRET_DDL\"]}"),
                // 11. rowsPerTable > 100 rejected
                toolCall(11, "vend_slice", "{\"projectPath\":\"sdg-project.yaml\",\"rowsPerTable\":101}"),
                // 12. Unknown tool
                toolCall(12, "exec_shell", "{}"),
                // 13. Unknown JSON-RPC method
                "{\"jsonrpc\":\"2.0\",\"id\":13,\"method\":\"resources/read\"}"
        ) + "\n";

        String[] lines = runMcp(ws, reqs).trim().split("\n");
        assertThat(lines).hasSize(13);

        for (int i = 0; i < 12; i++) {
            JsonNode errNode = CliContext.JSON.readTree(lines[i]);
            assertThat(errNode.get("id").asInt()).isEqualTo(i + 1);
            assertThat(errNode.get("error").get("code").asInt())
                    .as("Request %d should return -32602: %s", i + 1, lines[i])
                    .isEqualTo(-32602);
        }
        JsonNode methodErr = CliContext.JSON.readTree(lines[12]);
        assertThat(methodErr.get("error").get("code").asInt()).isEqualTo(-32601);
    }

    @Test
    void enforcesFourMbLineLimitAndTotalRowsCapOfOneThousand(@TempDir Path tempDir) throws Exception {
        Path ws = Files.createDirectories(tempDir.resolve("cap-ws"));
        StringBuilder manyTablesDdl = new StringBuilder();
        for (int i = 0; i < 12; i++) {
            manyTablesDdl.append("CREATE TABLE t").append(i).append(" (id BIGINT PRIMARY KEY, v INT NOT NULL);\n");
        }
        Files.writeString(ws.resolve("schema.sql"), manyTablesDdl.toString(), StandardCharsets.UTF_8);
        Files.writeString(ws.resolve("sdg-project.yaml"), """
                name: cap-test
                dialect: POSTGRESQL
                ddlFiles:
                  - schema.sql
                """, StandardCharsets.UTF_8);

        // Oversized > 4 MB line followed by valid vend_slice exceeding 1000 total rows (12 tables * 100 = 1200)
        String hugeLine = "{\"jsonrpc\":\"2.0\",\"id\":99,\"method\":\"ping\",\"params\":{\"pad\":\""
                + "a".repeat(McpCommand.MAX_LINE_BYTES + 32) + "\"}}";
        String validAfterHuge = toolCall(2, "vend_slice", "{\"projectPath\":\"sdg-project.yaml\",\"rowsPerTable\":100}");
        String badJson = "{not-valid-json";
        String stream = String.join("\n", hugeLine, badJson, validAfterHuge) + "\n";

        String[] lines = runMcp(ws, stream).trim().split("\n");
        assertThat(lines).hasSize(3);

        assertThat(CliContext.JSON.readTree(lines[0]).get("error").get("code").asInt()).isEqualTo(-32600);
        assertThat(CliContext.JSON.readTree(lines[1]).get("error").get("code").asInt()).isEqualTo(-32700);

        JsonNode vended = parseToolPayload(lines[2]);
        assertThat(vended.get("truncated").asBoolean()).isTrue();
        int totalRows = 0;
        for (JsonNode cnt : vended.get("rowCounts")) {
            totalRows += cnt.asInt();
        }
        assertThat(totalRows).isEqualTo(McpToolExecutor.MCP_MAX_TOTAL_ROWS);
    }

    @Test
    void swapsSystemOutToSystemErrDuringExecution(@TempDir Path tempDir) throws Exception {
        Path ws = Files.createDirectories(tempDir.resolve("iso-ws"));
        Files.writeString(ws.resolve("schema.sql"), DDL, StandardCharsets.UTF_8);

        McpCommand cmd = new McpCommand();
        cmd.workspaceRoot = ws;

        PrintStream origOut = System.out;
        PrintStream origErr = System.err;
        ByteArrayOutputStream rpcBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        PrintStream rpcStream = new PrintStream(rpcBuf, true, StandardCharsets.UTF_8);
        PrintStream errStream = new PrintStream(errBuf, true, StandardCharsets.UTF_8);

        InputStream customIn = new ByteArrayInputStream(
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}\n".getBytes(StandardCharsets.UTF_8)) {
            private boolean emittedNoise;

            @Override
            public int read(byte[] b, int off, int len) {
                if (!emittedNoise) {
                    emittedNoise = true;
                    // Any accidental System.out.println while MCP loop is running MUST go to System.err!
                    System.out.println("accidental-stdout-noise");
                }
                return super.read(b, off, len);
            }
        };

        InputStream prevIn = System.in;
        try {
            System.setIn(customIn);
            System.setOut(rpcStream);
            System.setErr(errStream);
            assertThat(cmd.call()).isZero();
            assertThat(System.out).isSameAs(rpcStream);
        } finally {
            System.setIn(prevIn);
            System.setOut(origOut);
            System.setErr(origErr);
        }

        assertThat(rpcBuf.toString(StandardCharsets.UTF_8)).doesNotContain("accidental-stdout-noise");
        assertThat(errBuf.toString(StandardCharsets.UTF_8)).contains("accidental-stdout-noise");
        JsonNode pong = CliContext.JSON.readTree(rpcBuf.toString(StandardCharsets.UTF_8).trim());
        assertThat(pong.get("id").asInt()).isEqualTo(1);
    }

    @Test
    void coversMultiDataSourceDefaultFallbacksJailEdgeCasesAndJsonRpcValidation(@TempDir Path tempDir) throws Exception {
        Path ws = Files.createDirectories(tempDir.resolve("edge-ws"));
        Path outsideDir = Files.createDirectories(tempDir.resolve("outside-edge"));
        Files.writeString(outsideDir.resolve("ext.sql"), DDL, StandardCharsets.UTF_8);

        // Subdir with valid internal symlink and escaping symlinked directory
        Path sub = Files.createDirectories(ws.resolve("sub"));
        Files.writeString(sub.resolve("ds.sql"), DDL, StandardCharsets.UTF_8);
        Files.writeString(sub.resolve("seed.csv"), "id,email,tier\n1,a@b.com,GOLD\n", StandardCharsets.UTF_8);
        Files.createSymbolicLink(ws.resolve("internal-link.sql"), sub.resolve("ds.sql"));
        Files.createSymbolicLink(ws.resolve("escape-dir"), outsideDir);

        // Empty workspace fallback test + schema.sql-only fallback test
        Path emptyWs = Files.createDirectories(tempDir.resolve("empty-ws"));
        JsonNode emptyErr = CliContext.JSON.readTree(runMcp(emptyWs,
                toolCall(1, "inspect_schema", "{}") + "\n").trim());
        assertThat(emptyErr.get("error").get("code").asInt()).isEqualTo(-32602);

        Path schemaOnlyWs = Files.createDirectories(tempDir.resolve("schema-only-ws"));
        Files.writeString(schemaOnlyWs.resolve("schema.sql"), DDL, StandardCharsets.UTF_8);
        JsonNode schemaOnlyOut = parseToolPayload(runMcp(schemaOnlyWs,
                toolCall(1, "inspect_schema", "{}") + "\n").trim());
        assertThat(schemaOnlyOut.get("tableCount").asInt()).isEqualTo(2);

        // Multi-datasource + seedFile + lookupGroups + default schema.sql project
        Files.writeString(ws.resolve("schema.sql"), DDL, StandardCharsets.UTF_8);
        Files.writeString(ws.resolve("sdg-project.yaml"), YAML, StandardCharsets.UTF_8);
        Files.writeString(ws.resolve("multi-ds.yaml"), """
                name: multi-ds
                dialect: POSTGRESQL
                dataSources:
                  - id: main
                    dialect: POSTGRESQL
                    ddlFiles:
                      - sub/ds.sql
                tables:
                  customers:
                    seedFile: sub/seed.csv
                    lookupGroups:
                      - csvFile: sub/seed.csv
                        columnMapping:
                          tier: tier
                """, StandardCharsets.UTF_8);
        Path noSchemaSub = Files.createDirectories(ws.resolve("no-schema-sub"));
        Files.writeString(noSchemaSub.resolve("no-ddl.yaml"), """
                name: no-ddl
                dialect: POSTGRESQL
                """, StandardCharsets.UTF_8);
        Files.writeString(ws.resolve("warn.yaml"), """
                name: warn-proj
                dialect: POSTGRESQL
                ddlFiles:
                  - schema.sql
                tables:
                  orders:
                    parentTable: customers
                    parentCardinalityRules:
                      - name: r1
                        when: "#parent['tier'] == 'GOLD'"
                        minChildren: 1
                        maxChildren: 2
                      - name: r2
                        when: "#parent['tier'] == 'GOLD'"
                        minChildren: 2
                        maxChildren: 3
                """, StandardCharsets.UTF_8);

        String reqs = String.join("\r\n",
                "",
                "[1,2,3]",
                "{\"jsonrpc\":\"1.0\",\"method\":\"ping\"}",
                "{\"jsonrpc\":\"1.0\",\"id\":\"str-id\",\"method\":\"ping\"}",
                toolCall(10, "inspect_schema", "{}"),
                toolCall(11, "inspect_schema", "{\"projectPath\":\"multi-ds.yaml\",\"dialect\":\"POSTGRESQL\"}"),
                toolCall(12, "inspect_schema", "{\"ddlPaths\":[\"internal-link.sql\"],\"dialect\":\"BAD_DIALECT\"}"),
                toolCall(13, "compile_rule", "{\"ddlPaths\":[\"internal-link.sql\"],\"prompt\":\"Set orders amount between 5 and 50\",\"tableHint\":\"orders\"}"),
                toolCall(14, "compile_rule", "{\"ddlPaths\":[\"schema.sql\"],\"prompt\":\"   \"}"),
                toolCall(15, "validate", "{\"projectPath\":\"warn.yaml\",\"strict\":false}"),
                toolCall(16, "validate", "{\"projectPath\":\"warn.yaml\",\"strict\":true}"),
                toolCall(17, "vend_slice", "{\"format\":\"CSV\",\"subsetTables\":[\"customers\"],\"includeChildTables\":false,\"rowsPerTable\":2}"),
                toolCall(18, "vend_slice", "{\"format\":\"PARQUET\"}"),
                toolCall(19, "vend_slice", "{\"rowsPerTable\":0}"),
                toolCall(20, "vend_slice", "{\"rowsPerTable\":\"bad\"}"),
                toolCall(21, "vend_slice", "{\"seed\":\"bad\"}"),
                toolCall(22, "validate", "{\"strict\":\"yes\"}"),
                toolCall(23, "inspect_schema", "{\"ddlPaths\":\"not-array\"}"),
                toolCall(24, "inspect_schema", "{\"ddlPaths\":[123]}"),
                toolCall(25, "inspect_schema", "{\"projectPath\":123}"),
                toolCall(26, "inspect_schema", "{\"ddlPaths\":[\"sub\"]}"),
                toolCall(27, "inspect_schema", "{\"ddlPaths\":[\"missing.sql\"]}"),
                toolCall(28, "inspect_schema", "{\"ddlPaths\":[\"escape-dir/ext.sql\"]}"),
                toolCall(29, "inspect_schema", "{\"ddlPaths\":[\"bad\\u0000.sql\"]}"),
                toolCall(30, "inspect_schema", "{\"ddlPaths\":[\"file:///etc/passwd\"]}"),
                toolCall(31, "inspect_schema", "{\"ddlPaths\":[\"https://example.com/a.sql\"]}"),
                toolCall(32, "inspect_schema", "{\"ddlPaths\":[\"schema.sql\"],\"password\":\"secret\"}"),
                toolCall(33, "validate", "{\"projectPath\":\"no-schema-sub/no-ddl.yaml\"}"),
                "{\"jsonrpc\":\"2.0\",\"id\":34,\"method\":\"tools/call\"}",
                "{\"jsonrpc\":\"2.0\",\"id\":35,\"method\":\"tools/call\",\"params\":{\"name\":\"ping\",\"arguments\":[]}}",
                "{\"jsonrpc\":\"2.0\",\"id\":36,\"method\":\"ping\"}"
        ); // deliberately omit trailing newline to exercise EOF flush

        String[] lines = runMcp(ws, reqs).trim().split("\n");
        assertThat(lines).hasSize(29);

        assertThat(CliContext.JSON.readTree(lines[0]).get("error").get("code").asInt()).isEqualTo(-32600);
        assertThat(CliContext.JSON.readTree(lines[1]).get("id").asString()).isEqualTo("str-id");
        assertThat(parseToolPayload(lines[2]).get("tableCount").asInt()).isEqualTo(2);
        assertThat(parseToolPayload(lines[3]).get("tableCount").asInt()).isEqualTo(2);
        assertThat(CliContext.JSON.readTree(lines[4]).get("error").get("code").asInt()).isEqualTo(-32602);
        assertThat(parseToolPayload(lines[5]).get("matched").asBoolean()).isTrue();
        assertThat(CliContext.JSON.readTree(lines[6]).get("error").get("code").asInt()).isEqualTo(-32602);
        assertThat(parseToolPayload(lines[7]).get("valid").asBoolean()).isTrue();
        assertThat(parseToolPayload(lines[8]).get("valid").asBoolean()).isFalse();
        JsonNode csvOut = parseToolPayload(lines[9]);
        assertThat(csvOut.get("formattedFiles").has("public.customers.csv")).isTrue();
        assertThat(csvOut.get("formattedFiles").has("public.orders.csv")).isFalse();

        for (int i = 10; i <= 27; i++) {
            assertThat(CliContext.JSON.readTree(lines[i]).get("error").get("code").asInt())
                    .as("Line %d expected -32602: %s", i, lines[i])
                    .isEqualTo(-32602);
        }
        assertThat(CliContext.JSON.readTree(lines[28]).get("id").asInt()).isEqualTo(36);

        // Non-directory workspace root rejected
        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> new McpWorkspaceJail(tempDir.resolve("no-such-ws-dir")))
                .isInstanceOf(IllegalArgumentException.class);

        // Oversized line at EOF without trailing newline
        String eofHuge = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\",\"pad\":\""
                + "x".repeat(McpCommand.MAX_LINE_BYTES + 8) + "\"}";
        JsonNode eofErr = CliContext.JSON.readTree(runMcp(ws, eofHuge).trim());
        assertThat(eofErr.get("error").get("code").asInt()).isEqualTo(-32600);
    }

    private static String runMcp(Path workspaceRoot, String input) throws Exception {
        McpCommand cmd = new McpCommand();
        cmd.workspaceRoot = workspaceRoot;
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        try (PrintStream out = new PrintStream(outBuf, true, StandardCharsets.UTF_8)) {
            int rc = cmd.runLoop(new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)), out);
            assertThat(rc).isZero();
        }
        return outBuf.toString(StandardCharsets.UTF_8);
    }

    private static JsonNode parseToolPayload(String rpcLine) {
        JsonNode root = CliContext.JSON.readTree(rpcLine);
        assertThat(root.has("error")).isFalse();
        JsonNode result = root.get("result");
        assertThat(result.get("isError").asBoolean()).isFalse();
        String text = result.get("content").get(0).get("text").asString();
        return CliContext.JSON.readTree(text);
    }

    private static String toolCall(int id, String name, String argsJson) {
        return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"tools/call\",\"params\":{\"name\":\""
                + name + "\",\"arguments\":" + argsJson + "}}";
    }

    private static String escapeJson(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
