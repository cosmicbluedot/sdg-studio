package dev.sdg.cli.cmd;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;
import java.util.Map;

/**
 * Public JSON-RPC 2.0 and Model Context Protocol (MCP) DTOs serialized by Jackson inside {@code sdg mcp}.
 */
public final class McpModels {

    private McpModels() {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record JsonRpcResponse(
            String jsonrpc,
            Object id,
            Object result,
            JsonRpcError error
    ) {
        public static JsonRpcResponse ok(Object id, Object result) {
            return new JsonRpcResponse("2.0", id, result, null);
        }

        public static JsonRpcResponse err(Object id, int code, String message) {
            return new JsonRpcResponse("2.0", id, null, new JsonRpcError(code, message));
        }
    }

    public record JsonRpcError(int code, String message) {}

    public record ServerInfo(String name, String version) {}

    public record ToolsCapability(boolean listChanged) {}

    public record ServerCapabilities(ToolsCapability tools) {}

    public record InitializeResult(
            String protocolVersion,
            ServerCapabilities capabilities,
            ServerInfo serverInfo
    ) {}

    public record ToolDefinition(
            String name,
            String description,
            Map<String, Object> inputSchema
    ) {}

    public record ToolsListResult(List<ToolDefinition> tools) {}

    public record TextContent(String type, String text) {
        public static TextContent ofText(String text) {
            return new TextContent("text", text);
        }
    }

    public record CallToolResult(
            List<TextContent> content,
            boolean isError
    ) {}

    public record SchemaColumnInfo(
            String name,
            String sqlType,
            String logicalType,
            boolean nullable,
            Integer length,
            Integer precision,
            Integer scale,
            boolean identity,
            boolean computed
    ) {}

    public record SchemaForeignKeyInfo(
            String name,
            List<String> sourceColumns,
            String targetTable,
            List<String> targetColumns,
            boolean logical
    ) {}

    public record SchemaTableInfo(
            String name,
            String schema,
            String tableName,
            List<String> primaryKey,
            List<SchemaColumnInfo> columns,
            List<SchemaForeignKeyInfo> foreignKeys
    ) {}

    public record InspectSchemaOutput(
            String dialect,
            int tableCount,
            List<SchemaTableInfo> tables
    ) {}

    public record CompileRuleOutput(
            boolean matched,
            String summary,
            String ruleKind,
            String targetTable,
            List<String> targetColumns,
            String patchYaml,
            double confidence,
            List<dev.sdg.core.config.ValidationIssue> issues,
            List<String> warnings
    ) {}

    public record ValidateOutput(
            boolean valid,
            int tables,
            int errors,
            int warnings,
            List<dev.sdg.core.config.ValidationIssue> issues
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record VendSliceOutput(
            long seed,
            long durationMs,
            String format,
            boolean qualityPassed,
            boolean truncated,
            Map<String, Integer> rowCounts,
            Map<String, List<String>> columns,
            Map<String, List<Map<String, Object>>> tables,
            String formattedText,
            Map<String, String> formattedFiles
    ) {}
}
