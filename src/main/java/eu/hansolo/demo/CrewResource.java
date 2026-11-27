package eu.hansolo.demo;

import eu.hansolo.mcp.client.McpClient;
import eu.hansolo.mcp.client.cdi.McpConnection;
import jakarta.annotation.Resource;
import jakarta.enterprise.concurrent.ManagedExecutorService;
import jakarta.enterprise.context.RequestScoped;
import jakarta.inject.Inject;
import jakarta.json.Json;
import jakarta.json.JsonObject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.sse.Sse;
import jakarta.ws.rs.sse.SseEventSink;


/**
 * POST /api/crew/stream with {@code {"question": "..."}} (the same body as /api/ask/stream; an image is ignored) runs the multi-agent crew ({@link CrewOrchestrator})
 * and answers with server-sent events while the agents work. Every event carries the {@code agent} it belongs to, because several agents run at the same time:
 * {@code phase} ({@code id}, {@code title}), {@code agentstart} ({@code agent}, {@code role}, {@code task}), {@code model} ({@code agent}, {@code round}),
 * {@code toolcall} ({@code agent}, {@code name}, {@code arguments}), {@code toolresult} ({@code agent}, {@code name}, {@code result}, {@code isError}),
 * {@code note} ({@code agent}, {@code kind}, {@code text}), {@code agentdone} ({@code agent}, {@code output}, {@code millis}), {@code agentfailed} ({@code agent}, {@code error}),
 * then {@code answer} (the body of /api/ask plus {@code "mode": "crew"}) or {@code error}.
 */
@Path("/api/crew")
@RequestScoped
public class CrewResource {
    private static final int MAX_RESULT_CHARS = 8000;

    @Inject
    @McpConnection("self")
    private McpClient client;

    @Inject
    private CrewOrchestrator crew;

    @Resource(lookup = "java:comp/DefaultManagedExecutorService")
    private ManagedExecutorService executor;


    @POST
    @Path("/stream")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.SERVER_SENT_EVENTS)
    public void stream(final JsonObject body, @Context final SseEventSink sink, @Context final Sse sse) {
        final Events   events   = new Events(sink, sse);
        final String   question = body.getString("question", "").trim();
        if (question.isEmpty()) {
            events.send("error", Json.createObjectBuilder().add("error", "The body needs a non-empty \"question\".").build());
            close(sink);
            return;
        }
        // Only references that are safe on another thread are used there; this request-scoped bean is not.
        final McpClient          mcp          = client;
        final CrewOrchestrator   orchestrator = crew;
        final ManagedExecutorService pool     = executor;
        pool.execute(() -> {
            try {
                CrewOrchestrator.Report report = orchestrator.run(mcp, pool, question, events);
                events.send("answer", report.toJson());
            } catch (RuntimeException e) {
                events.send("error", Json.createObjectBuilder().add("error", String.valueOf(e.getMessage())).build());
            } finally {
                close(sink);
            }
        });
    }

    /** SseEventSink.close() declares a checked exception in the API that the server provides. */
    private static void close(final SseEventSink sink) {
        try {
            sink.close();
        } catch (Exception ignored) {
            // nothing to do: the connection is gone or already closed
        }
    }


    /** Turns the progress of the crew into server-sent events. Agents run on several threads, but an event sink is not safe for that, so every send is serialised. */
    private static final class Events implements CrewListener {
        private final SseEventSink sink;
        private final Sse          sse;
        private volatile boolean   failed;

        Events(final SseEventSink sink, final Sse sse) {
            this.sink = sink;
            this.sse  = sse;
        }

        synchronized void send(final String name, final JsonObject data) {
            if (failed || sink.isClosed()) { return; }
            try {
                sink.send(sse.newEventBuilder().name(name).data(String.class, data.toString()).build());
            } catch (RuntimeException e) {
                failed = true;     // the browser went away
            }
        }

        @Override public boolean continueRunning() { return !failed && !sink.isClosed(); }

        @Override public void phase(final String id, final String title) {
            send("phase", Json.createObjectBuilder().add("id", id).add("title", title).build());
        }

        @Override public void agentStart(final String agent, final String role, final String task) {
            send("agentstart", Json.createObjectBuilder().add("agent", agent).add("role", role).add("task", shorten(task)).build());
        }

        @Override public void agentModel(final String agent, final int round) {
            send("model", Json.createObjectBuilder().add("agent", agent).add("round", round).build());
        }

        @Override public void agentToolCall(final String agent, final String tool, final JsonObject arguments) {
            send("toolcall", Json.createObjectBuilder().add("agent", agent).add("name", tool).add("arguments", arguments).build());
        }

        @Override public void agentToolResult(final String agent, final AgentLoop.Call call) {
            send("toolresult", Json.createObjectBuilder().add("agent", agent).add("name", call.name()).add("result", shorten(call.result())).add("isError", call.isError()).build());
        }

        @Override public void agentDone(final String agent, final String output, final long millis) {
            send("agentdone", Json.createObjectBuilder().add("agent", agent).add("output", shorten(output)).add("millis", millis).build());
        }

        @Override public void agentFailed(final String agent, final String error) {
            send("agentfailed", Json.createObjectBuilder().add("agent", agent).add("error", error).build());
        }

        @Override public void note(final String agent, final String kind, final String text) {
            send("note", Json.createObjectBuilder().add("agent", agent).add("kind", kind).add("text", text).build());
        }

        private static String shorten(final String text) {
            return text.length() > MAX_RESULT_CHARS ? text.substring(0, MAX_RESULT_CHARS) + "\n[shortened]" : text;
        }
    }
}
