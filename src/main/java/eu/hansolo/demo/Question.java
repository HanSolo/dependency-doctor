package eu.hansolo.demo;


/** The CDI event that starts the agent's workflow. {@code id} ties the run (its listener and its answer) to the request that fired it. */
public record Question(String id, String text) {
}
