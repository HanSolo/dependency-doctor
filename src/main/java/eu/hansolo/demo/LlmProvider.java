package eu.hansolo.demo;

import jakarta.enterprise.context.ApplicationScoped;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;


/**
 * Chooses the model access from settings with the same names as the {@code llm.env} file of the Duck agents demo:
 * {@code LLM_PROVIDER} ({@code anthropic} or {@code ollama}), {@code LLM_BASE_URL}, {@code LLM_MODEL}, {@code LLM_API_KEY} and {@code LLM_MAX_TOKENS} (default 4096).
 * Both providers use the Anthropic Messages API ({@code /v1/messages}); Ollama offers it next to its own API. The provider {@code openai} is not implemented here.
 *
 * <p>Each setting is looked up in this order: environment variable, system property, then the file {@code llm.env} in the working directory
 * (another path through {@code LLM_ENV_FILE}). The file is read once, in the format of a properties file ({@code KEY=value}, {@code #} for comments).
 * {@code AGENT_MAX_ROUNDS} (default 8) limits the rounds of the tool-calling loop.
 */
@ApplicationScoped
public class LlmProvider {
    private volatile Llm llm;


    public Llm llm() {
        Llm current = llm;
        if (current == null) {
            synchronized (this) {
                if (llm == null) { llm = create(); }
                current = llm;
            }
        }
        return current;
    }

    public int maxRounds() {
        return intSetting("AGENT_MAX_ROUNDS", 8);
    }

    /** Dependencies per inspector agent in the crew ({@code CREW_BATCH}, default 4). Each batch gets its own agent, and the batches run side by side. */
    public int crewBatchSize() {
        return Math.max(1, Math.min(30, intSetting("CREW_BATCH", 4)));
    }

    /** How often the reviewer may send the plan back to the planner ({@code CREW_REVIEW_ROUNDS}, default 1). */
    public int crewReviewRounds() {
        return Math.max(0, Math.min(3, intSetting("CREW_REVIEW_ROUNDS", 1)));
    }

    /**
     * Demo switch ({@code CREW_DEMO_INJECT=true}, default off): the crew puts two made-up entries into the scanner's list on purpose, so that code visibly drops them.
     * The scanner lane and the answer say that they were injected and not produced by the model.
     */
    public boolean crewDemoInject() {
        String value = setting("CREW_DEMO_INJECT", "false").toLowerCase();
        return value.equals("true") || value.equals("1") || value.equals("yes");
    }

    /** {@code auto} (default): text questions go to the Jakarta Agentic AI agent, questions with an image to the native loop. {@code spec}: always the agent. {@code native}: always the native loop. */
    public String agentMode() {
        String mode = setting("AGENT_MODE", "auto").toLowerCase();
        return mode.equals("spec") || mode.equals("native") ? mode : "auto";
    }

    /** Provider, model and address of the native path, for the status page. The key is never included. */
    public jakarta.json.JsonObject describe() {
        return jakarta.json.Json.createObjectBuilder().add("provider", setting("LLM_PROVIDER", "ollama")).add("model", setting("LLM_MODEL", "")).add("baseUrl", setting("LLM_BASE_URL", "")).build();
    }

    private static Llm create() {
        String provider = setting("LLM_PROVIDER", "ollama").toLowerCase();
        String model    = setting("LLM_MODEL", "");
        if (model.isBlank()) { throw new IllegalStateException("LLM_MODEL is not set (environment, system property or llm.env), for example qwen3.8:27b."); }
        return switch (provider) {
            case "ollama"    -> new AnthropicLlm(setting("LLM_BASE_URL", "http://localhost:11434"), setting("LLM_API_KEY", "ollama"), model, intSetting("LLM_MAX_TOKENS", 4096));
            case "anthropic" -> {
                String key = setting("LLM_API_KEY", "");
                if (key.isBlank()) { throw new IllegalStateException("LLM_API_KEY is not set for the provider anthropic."); }
                yield new AnthropicLlm(setting("LLM_BASE_URL", "https://api.anthropic.com"), key, model, intSetting("LLM_MAX_TOKENS", 4096));
            }
            default -> throw new IllegalStateException("LLM_PROVIDER " + provider + " is not supported by this demo (use ollama or anthropic).");
        };
    }


    private static String setting(final String name, final String fallback) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) { value = System.getProperty(name); }
        if (value == null || value.isBlank()) { value = FileSettings.PROPERTIES.getProperty(name); }
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private static int intSetting(final String name, final int fallback) {
        String value = setting(name, "");
        return value.isEmpty() ? fallback : Integer.parseInt(value);
    }


    /** The llm.env file, read once on first use. A missing file is not an error: the other sources may be enough. */
    private static final class FileSettings {
        static final Properties PROPERTIES = load();

        private static Properties load() {
            Properties properties = new Properties();
            String     custom     = System.getenv("LLM_ENV_FILE");
            if (custom == null || custom.isBlank()) { custom = System.getProperty("LLM_ENV_FILE"); }
            Path file = Path.of(custom == null || custom.isBlank() ? "llm.env" : custom.trim());
            if (Files.isRegularFile(file)) {
                try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                    properties.load(reader);
                } catch (IOException e) {
                    throw new IllegalStateException("The file " + file.toAbsolutePath() + " could not be read: " + e.getMessage(), e);
                }
            }
            return properties;
        }
    }
}
