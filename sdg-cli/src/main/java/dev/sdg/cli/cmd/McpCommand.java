package dev.sdg.cli.cmd;

import dev.sdg.cli.CliContext;
import dev.sdg.cli.SdgCli;
import dev.sdg.cli.cmd.McpModels.*;
import dev.sdg.cli.cmd.McpWorkspaceJail.McpJailException;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.Callable;

/**
 * {@code stdio}-jailed Model Context Protocol (MCP) JSON-RPC 2.0 server exposing schema inspection,
 * deterministic rule compilation, validation, and bounded offline slice vending within
 * {@code --workspace-root}.
 */
@Command(
        name = "mcp",
        description = "Run a stdio-jailed MCP JSON-RPC 2.0 server over local workspace files."
)
public final class McpCommand implements Callable<Integer> {

    static final int MAX_LINE_BYTES = 4 * 1024 * 1024;
    private static final String PROTOCOL_VERSION = "2024-11-05";
    private static final int ERR_PARSE = -32700;
    private static final int ERR_INVALID_REQUEST = -32600;
    private static final int ERR_METHOD_NOT_FOUND = -32601;
    private static final int ERR_INVALID_PARAMS = -32602;
    private static final int ERR_INTERNAL = -32603;

    @ParentCommand SdgCli parent;

    @Option(names = "--workspace-root", defaultValue = ".",
            description = "Root directory jailing all MCP file access (default: current directory)")
    Path workspaceRoot;

    @Override
    public Integer call() throws Exception {
        if (parent != null && parent.ctx != null) {
            parent.ctx.ensurePluginsLoaded();
        }
        PrintStream rpcOut = System.out;
        PrintStream origErr = System.err;
        System.setOut(origErr);
        try {
            return runLoop(System.in, rpcOut);
        } finally {
            System.setOut(rpcOut);
        }
    }

    int runLoop(InputStream stdin, PrintStream rpcOut) throws IOException {
        McpWorkspaceJail jail = new McpWorkspaceJail(workspaceRoot);
        McpToolExecutor executor = new McpToolExecutor(jail);
        BufferedInputStream bufferedIn = new BufferedInputStream(stdin, 8192);

        while (true) {
            LineRead line = readBoundedLine(bufferedIn, MAX_LINE_BYTES);
            if (line.eof()) {
                break;
            }
            if (line.oversized()) {
                writeFrame(rpcOut, JsonRpcResponse.err(null, ERR_INVALID_REQUEST,
                        "JSON-RPC request line exceeds 4 MB limit."));
                continue;
            }
            if (line.text().isBlank()) {
                continue;
            }
            JsonRpcResponse response = handleLine(line.text(), executor);
            if (response != null) {
                writeFrame(rpcOut, response);
            }
        }
        return 0;
    }

    private JsonRpcResponse handleLine(String line, McpToolExecutor executor) {
        JsonNode root;
        try {
            root = CliContext.JSON.readTree(line);
        } catch (Exception ex) {
            return JsonRpcResponse.err(null, ERR_PARSE, "Parse error: invalid JSON.");
        }

        if (root == null || !root.isObject()) {
            return JsonRpcResponse.err(null, ERR_INVALID_REQUEST, "Invalid Request: expected JSON object.");
        }

        boolean hasId = root.has("id");
        Object id = hasId ? extractId(root.get("id")) : null;

        if (!"2.0".equals(root.path("jsonrpc").asString(null)) || !root.has("method") || !root.get("method").isString()) {
            if (!hasId) {
                return null;
            }
            return JsonRpcResponse.err(id, ERR_INVALID_REQUEST, "Invalid Request: require jsonrpc='2.0' and string method.");
        }

        String method = root.get("method").asString();
        if (!hasId) {
            // JSON-RPC 2.0 notification (e.g., notifications/initialized): MUST NOT emit any response.
            return null;
        }

        JsonNode params = root.get("params");
        try {
            Object result = dispatch(method, params, executor);
            return JsonRpcResponse.ok(id, result);
        } catch (McpJailException ex) {
            return JsonRpcResponse.err(id, ex.rpcCode(), ex.getMessage());
        } catch (IllegalArgumentException ex) {
            return JsonRpcResponse.err(id, ERR_INVALID_PARAMS, ex.getMessage());
        } catch (Exception ex) {
            return JsonRpcResponse.err(id, ERR_INTERNAL,
                    ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName());
        }
    }

    private Object dispatch(String method, JsonNode params, McpToolExecutor executor) throws IOException {
        return switch (method) {
            case "initialize" -> new InitializeResult(
                    PROTOCOL_VERSION,
                    new ServerCapabilities(new ToolsCapability(false)),
                    new ServerInfo("sdg-mcp", resolveCliVersion()));
            case "ping" -> Map.of();
            case "tools/list" -> new ToolsListResult(McpToolExecutor.toolDefinitions());
            case "tools/call" -> callTool(params, executor);
            default -> throw new McpJailException(ERR_METHOD_NOT_FOUND, "Method not found: " + method);
        };
    }

    private CallToolResult callTool(JsonNode params, McpToolExecutor executor) throws IOException {
        if (params == null || !params.isObject() || !params.has("name") || !params.get("name").isString()) {
            throw new McpJailException(ERR_INVALID_PARAMS, "tools/call requires params.name.");
        }
        String name = params.get("name").asString();
        Map<String, Object> args = Map.of();
        JsonNode argsNode = params.get("arguments");
        if (argsNode != null && !argsNode.isNull()) {
            if (!argsNode.isObject()) {
                throw new McpJailException(ERR_INVALID_PARAMS, "tools/call params.arguments must be an object.");
            }
            args = CliContext.JSON.convertValue(argsNode, new TypeReference<>() {});
        }
        Object output = executor.execute(name, args);
        String jsonText = CliContext.JSON.writeValueAsString(output);
        return new CallToolResult(java.util.List.of(TextContent.ofText(jsonText)), false);
    }

    private static String resolveCliVersion() {
        Command cmd = SdgCli.class.getAnnotation(Command.class);
        if (cmd != null && cmd.version().length > 0 && cmd.version()[0] != null) {
            return cmd.version()[0].replace("sdg ", "").trim();
        }
        return "0.8.0";
    }

    private static Object extractId(JsonNode idNode) {
        if (idNode == null || idNode.isNull()) return null;
        if (idNode.isString()) return idNode.asString();
        if (idNode.isIntegralNumber()) return idNode.asLong();
        if (idNode.isNumber()) return idNode.asDouble();
        return idNode.toString();
    }

    private static void writeFrame(PrintStream rpcOut, JsonRpcResponse resp) {
        rpcOut.println(CliContext.JSON.writeValueAsString(resp));
        rpcOut.flush();
    }

    private record LineRead(String text, boolean oversized, boolean eof) {}

    private static LineRead readBoundedLine(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(256);
        boolean oversized = false;
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') {
                if (oversized) {
                    return new LineRead(null, true, false);
                }
                byte[] bytes = buf.toByteArray();
                int len = (bytes.length > 0 && bytes[bytes.length - 1] == '\r') ? bytes.length - 1 : bytes.length;
                return new LineRead(new String(bytes, 0, len, StandardCharsets.UTF_8), false, false);
            }
            if (!oversized) {
                if (buf.size() >= maxBytes) {
                    oversized = true;
                    buf.reset();
                } else {
                    buf.write(b);
                }
            }
        }
        if (oversized) {
            return new LineRead(null, true, false);
        }
        if (buf.size() == 0) {
            return new LineRead(null, false, true);
        }
        byte[] bytes = buf.toByteArray();
        int len = (bytes.length > 0 && bytes[bytes.length - 1] == '\r') ? bytes.length - 1 : bytes.length;
        return new LineRead(new String(bytes, 0, len, StandardCharsets.UTF_8), false, false);
    }
}
