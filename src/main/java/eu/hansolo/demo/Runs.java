package eu.hansolo.demo;

import jakarta.enterprise.context.ApplicationScoped;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;


/**
 * The link between a request and the agent workflow it started. A Jakarta Agentic AI agent is started by a CDI event and returns nothing to the caller, so the request leaves its
 * progress listener here before it fires the event, and the agent leaves the answer here from its {@code @Outcome} method.
 */
@ApplicationScoped
public class Runs {
    private final Map<String, Run> runs = new ConcurrentHashMap<>();


    /** One run: where the agent reports progress to, and where it leaves the answer. */
    public static final class Run {
        final AgentLoop.Listener listener;
        volatile AgentLoop.Answer answer;
        /** Set by the agent's @Trigger method: tells "event never observed" apart from "workflow ran but gave no outcome". */
        volatile boolean triggered;

        Run(final AgentLoop.Listener listener) {
            this.listener = listener;
        }
    }


    public Run start(final String id, final AgentLoop.Listener listener) {
        Run run = new Run(listener);
        runs.put(id, run);
        return run;
    }

    /** The run, or null if there is none (the agent was triggered by something else than {@link SpecRunner}). */
    public Run get(final String id) {
        return runs.get(id);
    }

    public Run end(final String id) {
        return runs.remove(id);
    }
}
