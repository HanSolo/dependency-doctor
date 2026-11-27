package eu.hansolo.demo;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.inject.Inject;

import java.util.UUID;


/**
 * Starts a {@link DoctorAgent} workflow and waits for it. The runtime observes the trigger event synchronously, so the workflow has ended when {@code fire} returns.
 * Call it from a worker thread, not from the thread that serves the HTTP request.
 */
@ApplicationScoped
public class SpecRunner {
    @Inject
    Event<Question> questions;

    @Inject
    Runs runs;


    /** @throws IllegalStateException if the workflow failed or ended without an answer */
    public AgentLoop.Answer run(final String text, final AgentLoop.Listener listener) {
        String id = UUID.randomUUID().toString();
        runs.start(id, listener);
        Runs.Run run;
        try {
            questions.fire(new Question(id, text));
        } catch (RuntimeException e) {
            runs.end(id);
            throw new IllegalStateException("The workflow failed: " + e.getMessage(), e);
        }
        run = runs.end(id);
        AgentLoop.Answer answer = run == null ? null : run.answer;
        if (answer == null) {
            throw new IllegalStateException(run != null && run.triggered
                    ? "The agent was triggered but no outcome arrived (see server.log for [ACTION] and [EXCEPTION])."
                    : "The runtime never called the agent's @Trigger method: the event was not observed (agent not discovered, or the runtime ignores events fired from this thread).");
        }
        if (answer.error() != null) { throw new IllegalStateException(answer.error()); }
        return answer;
    }
}
