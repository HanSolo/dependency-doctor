package eu.hansolo.demo;

import jakarta.json.Json;
import jakarta.json.JsonArray;
import jakarta.json.JsonArrayBuilder;
import jakarta.json.JsonObject;
import jakarta.json.JsonValue;

import java.util.Set;


/**
 * The tools of one crew agent: a subset of what the MCP server offers. An agent only sees the tools of its role, and a call to any other tool is refused.
 * All agents of a run share one lock, because the MCP client is used from several threads and is not known to be safe for that; tool calls are short compared with a model request.
 */
final class FilteredToolBackend implements ToolBackend {
    private final ToolBackend delegate;
    private final Set<String> allowed;
    private final Object      lock;


    FilteredToolBackend(final ToolBackend delegate, final Set<String> allowed, final Object lock) {
        this.delegate = delegate;
        this.allowed  = allowed;
        this.lock     = lock;
    }


    @Override public JsonArray tools() {
        if (allowed.isEmpty()) { return Json.createArrayBuilder().build(); }
        JsonArray all;
        synchronized (lock) { all = delegate.tools(); }
        JsonArrayBuilder filtered = Json.createArrayBuilder();
        for (JsonValue value : all) {
            JsonObject tool = value.asJsonObject();
            if (allowed.contains(tool.getString("name", ""))) { filtered.add(tool); }
        }
        return filtered.build();
    }

    @Override public Outcome call(final String name, final JsonObject arguments) {
        if (!allowed.contains(name)) { return new Outcome("This agent may not use the tool " + name + ". Its tools are: " + String.join(", ", allowed) + ".", true); }
        synchronized (lock) { return delegate.call(name, arguments); }
    }
}
