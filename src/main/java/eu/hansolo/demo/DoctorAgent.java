package eu.hansolo.demo;

import eu.hansolo.mcp.client.McpClient;
import eu.hansolo.mcp.client.cdi.McpConnection;
import jakarta.ai.agent.Action;
import jakarta.ai.agent.Agent;
import jakarta.ai.agent.HandleException;
import jakarta.ai.agent.LLMException;
import jakarta.ai.agent.LargeLanguageModel;
import jakarta.ai.agent.Outcome;
import jakarta.ai.agent.Trigger;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.util.logging.Logger;


/**
 * The Jakarta Agentic AI (1.0.0-M1, draft) side of the demo. An agent is a CDI bean; without a scope annotation it is workflow scoped, one instance per question. The model comes
 * from the runtime ({@link LargeLanguageModel}, Payara's Ollama provider), the tools from the injected {@link McpClient}, which talks to this application's own MCP server.
 * The 1.0.0-M1 facade takes text only, so tool calls travel as JSON in the text ({@link TextAgentLoop}) and questions with an image do not come here.
 *
 * <p>Phases: {@link #onQuestion} (trigger), {@link #ask} (action), {@link #llmFailed} (exception handler) and {@link #publish} (outcome).
 */
@Agent(name = "dependency-doctor", description = "Checks Maven and Gradle dependencies for known vulnerabilities and newer stable versions, using the tools of an MCP server.")
public class DoctorAgent {
    private static final Logger LOGGER = Logger.getLogger(DoctorAgent.class.getName());

    @Inject
    @McpConnection("self")
    McpClient client;

    @Inject
    Runs runs;

    @Inject
    @ConfigProperty(name = "agent.max-rounds", defaultValue = "8")
    int maxRounds;


    /** Starts the workflow: every {@code Event<Question>.fire(...)} runs one. */
    @Trigger
    void onQuestion(final Question question) {
        Runs.Run run = runs.get(question.id());
        if (run != null) { run.triggered = true; }
        LOGGER.info(() -> "[TRIGGER] " + question.id() + ": " + question.text().lines().findFirst().orElse(""));
    }

    /** The tool loop. What it returns becomes workflow state for the later phases. */
    @Action
    AgentLoop.Answer ask(final Question question, final LargeLanguageModel llm) {
        Runs.Run run = runs.get(question.id());
        AgentLoop.Listener listener = run == null ? new AgentLoop.Listener() { } : run.listener;
        AgentLoop.Answer answer = new TextAgentLoop(prompt -> llm.query(prompt), new McpToolBackend(client), maxRounds).run(question.text(), listener);
        LOGGER.info(() -> "[ACTION] " + question.id() + ": " + answer.calls().size() + " tool call(s) in " + answer.rounds() + " model request(s)");
        return answer;
    }

    /** The model is down, times out or answers something unusable. Returning normally recovers the workflow, which then still runs {@link #publish}. */
    @HandleException
    void llmFailed(final LLMException e, final Question question) {
        LOGGER.warning(() -> "[EXCEPTION] " + question.id() + ": " + e.getMessage());
        Runs.Run run = runs.get(question.id());
        if (run != null) { run.answer = AgentLoop.Answer.failed(e.getMessage()); }
    }

    /** Ends the workflow. After a recovered failure there is no answer in the workflow state, and the failure is already stored. */
    @Outcome
    void publish(final Question question, final AgentLoop.Answer answer) {
        Runs.Run run = runs.get(question.id());
        if (run != null && answer != null) { run.answer = answer; }
    }
}
