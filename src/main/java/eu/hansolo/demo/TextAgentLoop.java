package eu.hansolo.demo;

import jakarta.json.Json;
import jakarta.json.JsonArray;
import jakarta.json.JsonException;
import jakarta.json.JsonObject;
import jakarta.json.JsonReader;
import jakarta.json.JsonString;
import jakarta.json.JsonValue;

import java.io.StringReader;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;


/**
 * The tool-calling loop on top of a model that only takes and returns text, which is all the Jakarta Agentic AI 1.0.0-M1 facade ({@code LargeLanguageModel}) offers.
 * The model is asked to reply with one JSON object: {@code {"tool": name, "arguments": {...}}} to call a tool, {@code {"answer": text}} to finish. The tool's result goes
 * back as the next message. The conversation is kept by the runtime behind the {@code model} function (one workflow, one conversation), so each call sends only the new message.
 * Adapted from the {@code agent-agentic} example of mcp-jakarta-client; it reports progress to an {@link AgentLoop.Listener}.
 */
public final class TextAgentLoop {
    static final String RESULT_PREFIX = "Tool result for ";
    static final String CONTINUE      = "Continue: call another tool or give the final answer, as one JSON object.";
    private static final String PROTOCOL = """
            %s

            You can use tools. The available tools, as JSON with their input schemas:
            %s

            Reply with one JSON object and nothing else, no markdown. To call a tool: {"tool": "<name>", "arguments": {<arguments>}}. To call several independent tools at once: {"tools": [{"tool": "<name>", "arguments": {...}}, ...]}. To give the final answer: {"answer": "<text>"}.
            After a tool call the next message holds the tool's result. Call a tool only when it helps. Prefer one call that covers everything over many small calls.

            Question: %s
            """;
    private final Function<String, String> model;
    private final ToolBackend              backend;
    private final int                      maxRounds;


    public TextAgentLoop(final Function<String, String> model, final ToolBackend backend, final int maxRounds) {
        this.model     = model;
        this.backend   = backend;
        this.maxRounds = maxRounds;
    }


    public AgentLoop.Answer run(final String question, final AgentLoop.Listener listener) {
        List<AgentLoop.Call> calls = new ArrayList<>();
        String               reply = ask(listener, 1, PROTOCOL.formatted(Prompts.SYSTEM, backend.tools(), question));
        for (int round = 1; round <= maxRounds; round++) {
            Step step = parse(reply);
            if (step.requests().isEmpty()) { return new AgentLoop.Answer(step.answer(), round, false, calls, null); }
            StringBuilder results = new StringBuilder();
            for (Request request : step.requests()) {
                listener.onToolCall(request.tool(), request.arguments());
                ToolBackend.Outcome outcome = backend.call(request.tool(), request.arguments());
                AgentLoop.Call      call    = new AgentLoop.Call(request.tool(), request.arguments(), outcome.text(), outcome.isError());
                calls.add(call);
                listener.onToolResult(call);
                results.append(RESULT_PREFIX).append(request.tool()).append(outcome.isError() ? " (the tool reported an error)" : "").append(":\n").append(outcome.text()).append("\n\n");
            }
            if (round == maxRounds) { break; }
            if (!listener.continueRunning()) { return new AgentLoop.Answer("Stopped: the client is gone.", round, true, calls, null); }
            reply = ask(listener, round + 1, results + CONTINUE);
        }
        return new AgentLoop.Answer("Stopped after " + maxRounds + " rounds without a final answer.", maxRounds, true, calls, null);
    }

    private String ask(final AgentLoop.Listener listener, final int round, final String prompt) {
        listener.onModelRequest(round);
        return model.apply(prompt);
    }

    /** A reply that is not a tool call or an answer in the agreed shape is taken as the answer itself: models often just answer in prose. */
    private static Step parse(final String reply) {
        int start = reply.indexOf('{');
        int end   = reply.lastIndexOf('}');
        if (start >= 0 && end > start) {
            try (JsonReader reader = Json.createReader(new StringReader(reply.substring(start, end + 1)))) {
                JsonObject object = reader.readObject();
                List<Request> requests = new ArrayList<>();
                if (object.get("tools") instanceof JsonArray array) {
                    for (JsonValue value : array) { if (value instanceof JsonObject entry && entry.get("tool") instanceof JsonString) { requests.add(request(entry)); } }
                } else if (object.get("tool") instanceof JsonString) {
                    requests.add(request(object));
                }
                if (!requests.isEmpty()) { return new Step(requests, null); }
                if (object.get("answer") instanceof JsonString answer) { return new Step(List.of(), answer.getString()); }
            } catch (JsonException e) {
                // not JSON after all: fall through to the plain reply
            }
        }
        return new Step(List.of(), reply.strip());
    }

    private static Request request(final JsonObject object) {
        return new Request(object.getString("tool"), object.get("arguments") instanceof JsonObject arguments ? arguments : Json.createObjectBuilder().build());
    }


    private record Request(String tool, JsonObject arguments) {}

    private record Step(List<Request> requests, String answer) {}
}
