package eu.hansolo.demo;

import jakarta.json.JsonObject;


/**
 * Progress of a crew run, tagged with the agent that caused it. Several agents run at the same time, so implementations must be safe to call from more than one thread.
 * All methods do nothing by default.
 */
public interface CrewListener {

    /** Checked between the steps; return false to stop (for example because the browser went away). */
    default boolean continueRunning() { return true; }

    /** A new stage of the workflow starts. */
    default void phase(final String id, final String title) { }

    default void agentStart(final String agent, final String role, final String task) { }

    default void agentModel(final String agent, final int round) { }

    default void agentToolCall(final String agent, final String tool, final JsonObject arguments) { }

    default void agentToolResult(final String agent, final AgentLoop.Call call) { }

    default void agentDone(final String agent, final String output, final long millis) { }

    default void agentFailed(final String agent, final String error) { }

    /** Something worth showing next to an agent. {@code kind} is {@code check} (code verified something) or {@code correct} (code corrected or dropped what a model said). */
    default void note(final String agent, final String kind, final String text) { }
}
