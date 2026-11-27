package eu.hansolo.demo;

import jakarta.json.Json;
import jakarta.json.JsonArray;
import jakarta.json.JsonArrayBuilder;
import jakarta.json.JsonObject;
import jakarta.json.JsonValue;

import java.util.ArrayList;
import java.util.List;


/** The tool-calling loop with the model's native tool use: ask the model, run the tools it asks for, give it the results, repeat until it answers or the round limit is reached. */
public final class AgentLoop {
    private final Llm         llm;
    private final ToolBackend backend;
    private final int         maxRounds;
    private final String      system;


    public AgentLoop(final Llm llm, final ToolBackend backend, final int maxRounds) {
        this(llm, backend, maxRounds, Prompts.SYSTEM);
    }

    /** @param system the system prompt of this agent; the crew gives every role its own */
    public AgentLoop(final Llm llm, final ToolBackend backend, final int maxRounds, final String system) {
        this.llm       = llm;
        this.backend   = backend;
        this.maxRounds = maxRounds;
        this.system    = system;
    }


    /** Called while the loop runs, on the thread that runs it. All methods do nothing by default. */
    public interface Listener {
        /** Checked before every model request; return false to stop (for example because the browser went away). */
        default boolean continueRunning() { return true; }
        default void onModelRequest(final int round) { }
        /** The model asked for this tool; it is about to run. */
        default void onToolCall(final String name, final JsonObject arguments) { }
        /** The tool has run. */
        default void onToolResult(final Call call) { }
        /** The Jakarta Agentic AI path failed and the native loop takes over. */
        default void onFallback(final String reason) { }
    }


    public Answer run(final String question) {
        return run(question, null, null, new Listener() { });
    }

    /** @param imageBase64 optional image (base64, no data: prefix) that is sent together with the question; {@code mediaType} such as {@code image/png} */
    public Answer run(final String question, final String imageBase64, final String mediaType) {
        return run(question, imageBase64, mediaType, new Listener() { });
    }

    public Answer run(final String question, final String imageBase64, final String mediaType, final Listener listener) {
        JsonArray        tools    = backend.tools();
        List<JsonObject> messages = new ArrayList<>();
        List<Call>       calls    = new ArrayList<>();
        if (imageBase64 == null || imageBase64.isBlank()) {
            messages.add(Json.createObjectBuilder().add("role", "user").add("content", question).build());
        } else {
            JsonArray blocks = Json.createArrayBuilder()
                                   .add(Json.createObjectBuilder().add("type", "image").add("source", Json.createObjectBuilder().add("type", "base64").add("media_type", mediaType == null || mediaType.isBlank() ? "image/png" : mediaType).add("data", imageBase64)))
                                   .add(Json.createObjectBuilder().add("type", "text").add("text", question))
                                   .build();
            messages.add(Json.createObjectBuilder().add("role", "user").add("content", blocks).build());
        }
        for (int round = 1; round <= maxRounds; round++) {
            if (!listener.continueRunning()) { return new Answer("Stopped: the client is gone.", round - 1, true, calls, null); }
            listener.onModelRequest(round);
            JsonArray reply = llm.complete(system, tools, Json.createArrayBuilder(messages).build());
            messages.add(Json.createObjectBuilder().add("role", "assistant").add("content", reply).build());
            JsonArrayBuilder results = Json.createArrayBuilder();
            boolean          asked   = false;
            for (JsonValue value : reply) {
                JsonObject block = value.asJsonObject();
                if (!"tool_use".equals(block.getString("type", ""))) { continue; }
                asked = true;
                JsonObject input = block.containsKey("input") ? block.getJsonObject("input") : Json.createObjectBuilder().build();
                listener.onToolCall(block.getString("name"), input);
                ToolBackend.Outcome outcome = backend.call(block.getString("name"), input);
                Call call = new Call(block.getString("name"), input, outcome.text(), outcome.isError());
                calls.add(call);
                listener.onToolResult(call);
                results.add(Json.createObjectBuilder().add("type", "tool_result").add("tool_use_id", block.getString("id")).add("content", outcome.text()).add("is_error", outcome.isError()));
            }
            if (!asked) { return new Answer(text(reply), round, false, calls, null); }
            messages.add(Json.createObjectBuilder().add("role", "user").add("content", results).build());
        }
        return new Answer("Stopped after " + maxRounds + " rounds without a final answer.", maxRounds, true, calls, null);
    }

    private static String text(final JsonArray blocks) {
        StringBuilder text = new StringBuilder();
        for (JsonValue value : blocks) {
            JsonObject block = value.asJsonObject();
            if ("text".equals(block.getString("type", ""))) {
                if (!text.isEmpty()) { text.append('\n'); }
                text.append(block.getString("text", ""));
            }
        }
        return text.toString();
    }


    /** One tool call the model asked for. */
    public record Call(String name, JsonObject arguments, String result, boolean isError) {

        public JsonObject toJson() {
            return Json.createObjectBuilder().add("name", name).add("arguments", arguments).add("result", result).add("isError", isError).build();
        }
    }


    /** The final answer, the number of model requests it took, whether the round limit cut it short, every tool call in order, and an error text if the request failed. */
    public record Answer(String text, int rounds, boolean truncated, List<Call> calls, String error) {

        public static Answer failed(final String error) {
            return new Answer("", 0, false, List.of(), error);
        }

        public JsonObject toJson() {
            JsonArrayBuilder toolCalls = Json.createArrayBuilder();
            for (Call call : calls) { toolCalls.add(call.toJson()); }
            var json = Json.createObjectBuilder().add("answer", text).add("rounds", rounds).add("truncated", truncated).add("toolCalls", toolCalls);
            if (error != null) { json.add("error", error); }
            return json.build();
        }
    }
}
