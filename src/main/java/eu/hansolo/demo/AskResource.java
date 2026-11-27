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
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.sse.Sse;
import jakarta.ws.rs.sse.SseEventSink;


/**
 * POST /api/ask with {@code {"question": "..."}} and optionally {@code "image"} (base64) and {@code "mediaType"}.
 * Answers with {@code answer}, {@code rounds}, {@code truncated}, the {@code toolCalls} that were made and the {@code mode} of the agent that answered
 * ({@code spec}: the Jakarta Agentic AI agent, {@code native}: the native tool-calling loop; see {@link AgentRouter}).
 *
 * <p>POST /api/ask/stream takes the same body and answers with server-sent events while the agent works: {@code mode} ({@code mode}, {@code label}),
 * {@code model} ({@code round}), {@code toolcall} ({@code name}, {@code arguments}), {@code toolresult} ({@code name}, {@code result}, {@code isError}),
 * then {@code answer} (the body of /api/ask) or {@code error}. The agent runs on the container's managed executor, not on the request thread.
 */
@Path("/api/ask")
@RequestScoped
public class AskResource {
    private static final int MAX_RESULT_CHARS = 8000;

    @Inject
    @McpConnection("self")
    private McpClient client;

    @Inject
    private AgentRouter router;

    @Resource(lookup = "java:comp/DefaultManagedExecutorService")
    private ManagedExecutorService executor;


    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response ask(final JsonObject body) {
        String question = body.getString("question", "").trim();
        if (question.isEmpty()) { return error(400, "The body needs a non-empty \"question\"."); }
        String image     = body.getString("image", null);
        String mediaType = body.getString("mediaType", null);
        try {
            AgentRouter.Mode   mode   = router.choose(image != null && !image.isBlank());
            AgentRouter.Result result = router.run(mode, client, question, image, mediaType, new AgentLoop.Listener() { });
            return Response.ok(Json.createObjectBuilder(result.answer().toJson()).add("mode", result.mode().name().toLowerCase()).build()).build();
        } catch (IllegalArgumentException e) {
            return error(400, e.getMessage());
        } catch (IllegalStateException e) {
            return error(502, e.getMessage());
        }
    }

    @POST
    @Path("/stream")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.SERVER_SENT_EVENTS)
    public void stream(final JsonObject body, @Context final SseEventSink sink, @Context final Sse sse) {
        final Events events    = new Events(sink, sse);
        final String question  = body.getString("question", "").trim();
        final String image     = body.getString("image", null);
        final String mediaType = body.getString("mediaType", null);
        if (question.isEmpty()) {
            events.send("error", Json.createObjectBuilder().add("error", "The body needs a non-empty \"question\".").build());
            close(sink);
            return;
        }
        final AgentRouter.Mode mode;
        try {
            mode = router.choose(image != null && !image.isBlank());
        } catch (IllegalArgumentException e) {
            events.send("error", Json.createObjectBuilder().add("error", e.getMessage()).build());
            close(sink);
            return;
        }
        events.send("mode", Json.createObjectBuilder().add("mode", mode.name().toLowerCase()).add("label", mode.label()).build());
        // Only references that are safe on another thread are used there; this request-scoped bean is not.
        final McpClient   mcp = client;
        final AgentRouter ar  = router;
        executor.execute(() -> {
            try {
                AgentRouter.Result result = ar.run(mode, mcp, question, image, mediaType, events);
                events.send("answer", Json.createObjectBuilder(result.answer().toJson()).add("mode", result.mode().name().toLowerCase()).build());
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

    private static Response error(final int status, final String message) {
        return Response.status(status).type(MediaType.APPLICATION_JSON).entity(Json.createObjectBuilder().add("error", message).build()).build();
    }


    /** Turns the progress of the agent into server-sent events. Events are sent from the one thread that runs the agent. */
    private static final class Events implements AgentLoop.Listener {
        private final SseEventSink sink;
        private final Sse          sse;
        private volatile boolean   failed;

        Events(final SseEventSink sink, final Sse sse) {
            this.sink = sink;
            this.sse  = sse;
        }

        void send(final String name, final JsonObject data) {
            if (failed || sink.isClosed()) { return; }
            try {
                sink.send(sse.newEventBuilder().name(name).data(String.class, data.toString()).build());
            } catch (RuntimeException e) {
                failed = true;     // the browser went away
            }
        }

        @Override public boolean continueRunning() { return !failed && !sink.isClosed(); }

        @Override public void onFallback(final String reason) {
            send("mode", Json.createObjectBuilder().add("mode", "native").add("label", "Fallback to the native loop. Agentic AI path failed: " + reason).build());
        }

        @Override public void onModelRequest(final int round) {
            send("model", Json.createObjectBuilder().add("round", round).build());
        }

        @Override public void onToolCall(final String name, final JsonObject arguments) {
            send("toolcall", Json.createObjectBuilder().add("name", name).add("arguments", arguments).build());
        }

        @Override public void onToolResult(final AgentLoop.Call call) {
            String result = call.result().length() > MAX_RESULT_CHARS ? call.result().substring(0, MAX_RESULT_CHARS) + "\n[shortened]" : call.result();
            send("toolresult", Json.createObjectBuilder().add("name", call.name()).add("result", result).add("isError", call.isError()).build());
        }
    }
}
