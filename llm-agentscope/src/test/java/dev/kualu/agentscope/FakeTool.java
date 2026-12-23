package dev.kualu.agentscope;

import dev.kualu.llm.AgentTool;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.UnaryOperator;

/** A tool that records its calls and answers with {@code body}. */
final class FakeTool implements AgentTool {

    final List<String> calls = new CopyOnWriteArrayList<>();
    private final String name;
    private final String schema;
    private final UnaryOperator<String> body;

    FakeTool(String name, UnaryOperator<String> body) {
        this(name, "{\"type\":\"object\",\"properties\":{}}", body);
    }

    FakeTool(String name, String schema, UnaryOperator<String> body) {
        this.name = name;
        this.schema = schema;
        this.body = body;
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public String description() {
        return "runs " + name;
    }

    @Override
    public String parametersJson() {
        return schema;
    }

    @Override
    public String execute(String argumentsJson) {
        calls.add(argumentsJson);
        return body.apply(argumentsJson);
    }
}
