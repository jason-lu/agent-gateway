package dev.kualu.llm.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.kualu.llm.AgentTool;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Progressive tool discovery: a tool whose parameter schema is bulky is offered
 * with a stub schema and a pointer to {@link #LOADER_NAME}; the model fetches the
 * full schema on demand instead of carrying every schema on every request.
 *
 * <p>Only MCP-provided tools ({@code mcp_} wire names, see
 * {@link dev.kualu.mcp.McpToolAdapter}) are deferred — the built-in exec,
 * web_search and memory tools stay fully inlined because every round trip to
 * {@code load_tool_schema} costs one extra model call. The tool's name and
 * full description stay visible so the model can still pick the right tool;
 * only the JSON Schema moves behind the loader.
 */
public final class LazyTools {

    /** Wire name of the meta tool that serves deferred parameter schemas. */
    public static final String LOADER_NAME = "load_tool_schema";

    /** MCP tool schemas longer than this (chars) are deferred behind {@link #LOADER_NAME}. */
    static final int SCHEMA_INLINE_LIMIT = 500;

    /** Wire-name prefix of every MCP tool ({@code mcp_<server>_<tool>}). */
    static final String MCP_PREFIX = "mcp_";

    static final String STUB_SCHEMA = "{\"type\":\"object\"}";

    static final String DEFERRED_NOTE =
            "(Parameter schema not inlined: call " + LOADER_NAME + " with this tool name before first use.)";

    private LazyTools() {
    }

    /**
     * Returns the wire view of {@code tools}: bulky MCP schemas become stubs and,
     * when anything was deferred, one {@link #LOADER_NAME} tool is appended.
     * The returned tools still execute against the originals.
     */
    public static List<AgentTool> wrap(List<AgentTool> tools) {
        Objects.requireNonNull(tools, "tools");
        List<AgentTool> out = new ArrayList<>(tools.size() + 1);
        Map<String, AgentTool> index = new LinkedHashMap<>();
        boolean deferred = false;
        boolean loaderTaken = false;
        for (AgentTool tool : tools) {
            if (tool == null) {
                continue;
            }
            index.putIfAbsent(tool.name(), tool);
            if (LOADER_NAME.equals(tool.name())) {
                loaderTaken = true;
            }
            if (isDeferred(tool)) {
                out.add(new DeferredSchemaTool(tool));
                deferred = true;
            } else {
                out.add(tool);
            }
        }
        if (deferred && !loaderTaken) {
            out.add(new LoadSchemaTool(index));
        }
        return List.copyOf(out);
    }

    static boolean isDeferred(AgentTool tool) {
        return tool.name().startsWith(MCP_PREFIX)
                && tool.parametersJson().length() > SCHEMA_INLINE_LIMIT;
    }

    /** Wire stand-in for a tool whose full schema is served by {@link LoadSchemaTool}. */
    record DeferredSchemaTool(AgentTool delegate) implements AgentTool {

        @Override
        public String name() {
            return delegate.name();
        }

        @Override
        public String description() {
            return delegate.description() + "\n" + DEFERRED_NOTE;
        }

        @Override
        public String parametersJson() {
            return STUB_SCHEMA;
        }

        @Override
        public String execute(String argumentsJson) {
            return delegate.execute(argumentsJson);
        }

        @Override
        public AgentTool forUser(String owner) {
            return new DeferredSchemaTool(delegate.forUser(owner));
        }
    }

    /** Serves the full name/description/parameters schema of named tools on demand. */
    static final class LoadSchemaTool implements AgentTool {

        private final Map<String, AgentTool> tools;

        LoadSchemaTool(Map<String, AgentTool> tools) {
            this.tools = Map.copyOf(tools);
        }

        @Override
        public String name() {
            return LOADER_NAME;
        }

        @Override
        public String description() {
            return "Fetch the full parameter schema for tools whose schema is not inlined "
                    + "(their description says so). Pass exact tool names; returns each tool's "
                    + "description and JSON Schema. Before first use of such a tool, load its "
                    + "schema and follow it when building arguments.";
        }

        @Override
        public String parametersJson() {
            return "{\"type\":\"object\",\"properties\":{"
                    + "\"names\":{\"type\":\"array\",\"items\":{\"type\":\"string\"},"
                    + "\"description\":\"Exact tool names as shown in the tool list.\"}},"
                    + "\"required\":[\"names\"]}";
        }

        @Override
        public String execute(String argumentsJson) {
            List<String> names = parseNames(argumentsJson);
            if (names == null) {
                return "error: expected {\"names\": [\"tool_name\", ...]}";
            }
            if (names.isEmpty()) {
                return "error: names must not be empty";
            }
            StringBuilder out = new StringBuilder();
            for (String name : names) {
                AgentTool tool = tools.get(name);
                if (tool == null) {
                    out.append("error: unknown tool '").append(name).append("'\n");
                    continue;
                }
                out.append("tool: ").append(tool.name()).append('\n')
                        .append(tool.description()).append('\n')
                        .append("parameters: ").append(tool.parametersJson()).append('\n');
            }
            return out.toString().strip();
        }

        private static List<String> parseNames(String argumentsJson) {
            try {
                JsonElement parsed = argumentsJson == null || argumentsJson.isBlank()
                        ? null
                        : JsonParser.parseString(argumentsJson);
                if (parsed == null || !parsed.isJsonObject()) {
                    return null;
                }
                JsonElement names = parsed.getAsJsonObject().get("names");
                if (names == null || !names.isJsonArray()) {
                    return null;
                }
                List<String> out = new ArrayList<>();
                for (JsonElement name : names.getAsJsonArray()) {
                    if (!name.isJsonPrimitive()) {
                        return null;
                    }
                    out.add(name.getAsString());
                }
                return out;
            } catch (RuntimeException ex) {
                return null;
            }
        }
    }
}
