package eu.hansolo.demo;

import jakarta.enterprise.context.RequestScoped;
import jakarta.enterprise.inject.spi.BeanManager;
import jakarta.inject.Inject;
import jakarta.json.Json;
import jakarta.json.JsonObject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import org.eclipse.microprofile.config.Config;
import org.eclipse.microprofile.config.ConfigProvider;


/**
 * GET /api/status: which agent mode is set, and what both model paths are configured with. Check it before a talk: the Jakarta Agentic AI runtime reads its
 * model from MicroProfile Config ({@code payara.agentic.llm.*}), the native path from {@code llm.env}, and the two can be out of step.
 */
@Path("/api/status")
@RequestScoped
public class StatusResource {
    @Inject
    private LlmProvider llms;

    @Inject
    private BeanManager beans;


    @GET
    @Produces(MediaType.APPLICATION_JSON)
    public JsonObject status() {
        Config config = ConfigProvider.getConfig();
        JsonObject spec = Json.createObjectBuilder()
                              .add("provider", config.getOptionalValue("payara.agentic.llm.provider", String.class).orElse("not set"))
                              .add("model", config.getOptionalValue("payara.agentic.llm.model", String.class).orElse("not set"))
                              .build();
        return Json.createObjectBuilder().add("agentMode", llms.agentMode()).add("specModel", spec).add("nativeModel", llms.describe()).add("specRuntime", runtime()).add("crewDemoInject", llms.crewDemoInject()).build();
    }

    /** Why the Jakarta Agentic AI path does or does not start: is the API loadable, is the agent a bean, does anything observe the trigger event? */
    private JsonObject runtime() {
        boolean api = true;
        try {
            Class.forName("jakarta.ai.agent.Agent", false, getClass().getClassLoader());
        } catch (ClassNotFoundException | LinkageError e) {
            api = false;
        }
        String command = System.getProperty("sun.java.command", "");
        int    space   = command.indexOf(' ');
        return Json.createObjectBuilder()
                   .add("agentApiLoadable", api)
                   .add("doctorAgentBeans", beans.getBeans(DoctorAgent.class).size())
                   .add("observersOfQuestionEvent", beans.resolveObserverMethods(new Question("status", "status")).size())
                   .add("javaCommand", space > 0 ? command.substring(0, space) : command)
                   .build();
    }
}
