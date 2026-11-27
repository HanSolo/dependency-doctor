package eu.hansolo.demo;

import eu.hansolo.mcp.rest.McpResource;
import eu.hansolo.mcp.rest.ProtectedResourceMetadataResource;
import jakarta.ws.rs.ApplicationPath;
import jakarta.ws.rs.core.Application;

import java.util.Set;


/** The MCP endpoint at {@code /mcp} and the agent at {@code /api/ask}. Overriding getClasses() switches off scanning, so every resource is listed here. */
@ApplicationPath("/")
public class DemoApplication extends Application {

    @Override public Set<Class<?>> getClasses() {
        return Set.of(McpResource.class, ProtectedResourceMetadataResource.class, AskResource.class, CrewResource.class, SbomResource.class, StatusResource.class, UiResource.class);
    }
}
