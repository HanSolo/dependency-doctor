package eu.hansolo.demo;

import jakarta.json.JsonArray;


/** One request to a language model. Messages and content blocks use the shape of the Anthropic Messages API. */
public interface Llm {

    /**
     * @param tools    the tool definitions ({@code name}, {@code description}, {@code input_schema}); may be empty
     * @param messages the conversation so far: {@code role} and {@code content} (a string or an array of blocks)
     * @return the content blocks of the model's reply: {@code text} and {@code tool_use} blocks
     */
    default JsonArray complete(final JsonArray tools, final JsonArray messages) {
        return complete(Prompts.SYSTEM, tools, messages);
    }

    /** The same request with its own system prompt, so that agents with different roles can share one model. */
    JsonArray complete(String system, JsonArray tools, JsonArray messages);
}
