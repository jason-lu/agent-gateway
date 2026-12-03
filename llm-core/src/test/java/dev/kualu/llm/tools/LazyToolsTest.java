package dev.kualu.llm.tools;

import dev.kualu.llm.AgentTool;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LazyToolsTest {

    /** Minimal AgentTool with controllable name/schema size. */
    private static final class FakeTool implements AgentTool {

        private final String name;
        private final String schema;
        String lastArgs;

        FakeTool(String name, int schemaChars) {
            this.name = name;
            this.schema = "{\"type\":\"object\",\"data\":\"" + "x".repeat(schemaChars) + "\"}";
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public String description() {
            return "a tool";
        }

        @Override
        public String parametersJson() {
            return schema;
        }

        @Override
        public String execute(String argumentsJson) {
            lastArgs = argumentsJson;
            return "ok";
        }
    }

    @Test
    void bulkyMcpSchemasBecomeStubsAndTheLoaderIsAppended() {
        FakeTool bulky = new FakeTool("mcp_office_build_pptx_from_outline", 4000);
        FakeTool small = new FakeTool("mcp_office_merge_cells", 100);

        List<AgentTool> wrapped = LazyTools.wrap(List.of(bulky, small));

        assertEquals(3, wrapped.size());
        AgentTool stub = wrapped.get(0);
        assertEquals("mcp_office_build_pptx_from_outline", stub.name());
        assertEquals(LazyTools.STUB_SCHEMA, stub.parametersJson());
        assertTrue(stub.description().contains(LazyTools.LOADER_NAME));
        // The small schema stays inline and fully callable.
        assertEquals(small.schema, wrapped.get(1).parametersJson());
        assertEquals(LazyTools.LOADER_NAME, wrapped.get(2).name());
    }

    @Test
    void builtInToolsAreNeverDeferred() {
        FakeTool bigExec = new FakeTool("exec", 9000);
        List<AgentTool> wrapped = LazyTools.wrap(List.of(bigExec));
        assertEquals(1, wrapped.size());
        assertEquals(bigExec.schema, wrapped.get(0).parametersJson());
    }

    @Test
    void nothingIsDeferredNoLoaderIsAdded() {
        FakeTool small = new FakeTool("mcp_office_merge_cells", 100);
        List<AgentTool> wrapped = LazyTools.wrap(List.of(small));
        assertEquals(1, wrapped.size());
    }

    @Test
    void loaderServesFullSchemaByNameAndReportsUnknownNames() {
        FakeTool bulky = new FakeTool("mcp_office_build_pptx_from_outline", 4000);
        List<AgentTool> wrapped = LazyTools.wrap(List.of(bulky));
        AgentTool loader = wrapped.get(wrapped.size() - 1);

        String served = loader.execute("{\"names\":[\"mcp_office_build_pptx_from_outline\",\"nope\"]}");
        assertTrue(served.contains(bulky.schema));
        assertTrue(served.contains("error: unknown tool 'nope'"));
    }

    @Test
    void loaderRejectsMalformedArguments() {
        FakeTool bulky = new FakeTool("mcp_x_y", 600);
        AgentTool loader = LazyTools.wrap(List.of(bulky)).get(1);
        assertTrue(loader.execute("not json").startsWith("error:"));
        assertTrue(loader.execute("{\"names\":\"x\"}").startsWith("error:"));
        assertTrue(loader.execute("{\"names\":[]}").startsWith("error:"));
    }

    @Test
    void stubStillExecutesTheRealTool() {
        FakeTool bulky = new FakeTool("mcp_x_y", 600);
        AgentTool stub = LazyTools.wrap(List.of(bulky)).get(0);
        assertEquals("ok", stub.execute("{\"a\":1}"));
        assertEquals("{\"a\":1}", bulky.lastArgs);
    }

    @Test
    void anExistingLoaderNameIsNotDuplicated() {
        FakeTool bulky = new FakeTool("mcp_x_y", 600);
        FakeTool ownLoader = new FakeTool(LazyTools.LOADER_NAME, 10);
        List<AgentTool> wrapped = LazyTools.wrap(List.of(bulky, ownLoader));
        long loaders = wrapped.stream().filter(t -> LazyTools.LOADER_NAME.equals(t.name())).count();
        assertEquals(1, loaders);
    }

    @Test
    void deferralOnlyTriggersOverTheSchemaLimit() {
        assertTrue(LazyTools.isDeferred(new FakeTool("mcp_x_y", 600)));
        assertFalse(LazyTools.isDeferred(new FakeTool("mcp_x_y", 100)));
        assertFalse(LazyTools.isDeferred(new FakeTool("exec", 99999)));
    }
}
