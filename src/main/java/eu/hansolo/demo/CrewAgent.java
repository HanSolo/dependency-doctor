package eu.hansolo.demo;

import jakarta.json.JsonObject;

import java.util.Set;


/**
 * One role of the crew: a system prompt, the tools it may use and a round limit, on top of the shared model. It is the same tool-calling loop as the single agent
 * ({@link AgentLoop}), only with its own prompt and its own view of the tools. It keeps no state, so one instance can be run more than once.
 */
final class CrewAgent {
    private final String      id;
    private final String      role;
    private final String      system;
    private final Llm         llm;
    private final ToolBackend tools;
    private final int         maxRounds;


    /** @param id    the lane name, for example {@code inspector-2}
     *  @param tools the tools of this role, already restricted ({@link FilteredToolBackend}) */
    CrewAgent(final String id, final String role, final String system, final Llm llm, final ToolBackend tools, final int maxRounds) {
        this.id        = id;
        this.role      = role;
        this.system    = system;
        this.llm       = llm;
        this.tools     = tools;
        this.maxRounds = maxRounds;
    }


    String id() { return id; }

    static CrewAgent of(final String id, final String role, final String system, final Set<String> toolNames, final Llm llm, final ToolBackend backend, final Object lock, final int maxRounds) {
        return new CrewAgent(id, role, system, llm, new FilteredToolBackend(backend, toolNames, lock), maxRounds);
    }

    /** Runs the role on one task and reports to the crew listener. */
    AgentLoop.Answer run(final String task, final CrewListener crew) {
        crew.agentStart(id, role, task);
        final long start = System.currentTimeMillis();
        AgentLoop.Answer answer;
        try {
            answer = new AgentLoop(llm, tools, maxRounds, system).run(task, null, null, new AgentLoop.Listener() {
                @Override public boolean continueRunning() { return crew.continueRunning(); }
                @Override public void onModelRequest(final int round) { crew.agentModel(id, round); }
                @Override public void onToolCall(final String name, final JsonObject arguments) { crew.agentToolCall(id, name, arguments); }
                @Override public void onToolResult(final AgentLoop.Call call) { crew.agentToolResult(id, call); }
            });
        } catch (RuntimeException e) {
            crew.agentFailed(id, String.valueOf(e.getMessage()));
            throw e;
        }
        crew.agentDone(id, answer.text(), System.currentTimeMillis() - start);
        return answer;
    }
}
