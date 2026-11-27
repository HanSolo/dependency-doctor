package eu.hansolo.demo;

import eu.hansolo.mcp.client.McpClient;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;


/**
 * Decides which agent answers a question. Text goes to the Jakarta Agentic AI agent ({@link DoctorAgent}); a question with an image goes to the native tool-calling loop,
 * because the 1.0.0-M1 model facade takes text only. {@code AGENT_MODE} ({@code auto}, {@code spec}, {@code native}) overrides this.
 */
@ApplicationScoped
public class AgentRouter {

    public enum Mode {
        SPEC("Agent: Jakarta Agentic AI (@Agent, 1.0.0-M1 draft), tools as JSON in text"),
        NATIVE("Agent: native tool calling (the 1.0.0-M1 facade has no image input)");

        private final String label;

        Mode(final String label) { this.label = label; }

        public String label() { return label; }
    }

    @Inject
    LlmProvider llms;

    @Inject
    SpecRunner spec;


    /** @throws IllegalArgumentException if the mode setting cannot answer this kind of question */
    public Mode choose(final boolean hasImage) {
        return switch (llms.agentMode()) {
            case "native" -> Mode.NATIVE;
            case "spec"   -> {
                if (hasImage) { throw new IllegalArgumentException("Images need AGENT_MODE=auto or native: the Jakarta Agentic AI 1.0.0-M1 model facade takes text only."); }
                yield Mode.SPEC;
            }
            default       -> hasImage ? Mode.NATIVE : Mode.SPEC;
        };
    }

    /** The answer and the agent that really produced it (differs from the chosen mode after a fallback). */
    public record Result(AgentLoop.Answer answer, Mode mode) {}

    /**
     * In {@code auto} mode a failed Jakarta Agentic AI workflow falls back to the native loop, so a draft runtime that misbehaves does not end the demo; the listener is told.
     * With {@code spec} there is no fallback.
     * @throws IllegalStateException if the model or the workflow fails
     */
    public Result run(final Mode mode, final McpClient client, final String question, final String imageBase64, final String mediaType, final AgentLoop.Listener listener) {
        if (mode == Mode.SPEC) {
            try {
                return new Result(spec.run(question, listener), Mode.SPEC);
            } catch (IllegalStateException e) {
                if (!llms.agentMode().equals("auto")) { throw e; }
                listener.onFallback(e.getMessage());
            }
        }
        return new Result(new AgentLoop(llms.llm(), new McpToolBackend(client), llms.maxRounds()).run(question, imageBase64, mediaType, listener), Mode.NATIVE);
    }
}
