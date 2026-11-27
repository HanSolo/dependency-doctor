package eu.hansolo.demo;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Response;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;


/**
 * Serves the web page at {@code /}. It is a resource and not a static file because the JAX-RS application owns the root path
 * (the MCP endpoint and the OAuth metadata need it there), and a static file would be shadowed on some servers.
 */
@Path("/")
@ApplicationScoped
public class UiResource {

    @GET
    @Produces("text/html;charset=UTF-8")
    public Response index() throws IOException {
        return page("/ui/index.html");
    }

    /** The multi-agent view at {@code /crew}: one lane per agent. */
    @GET
    @Path("crew")
    @Produces("text/html;charset=UTF-8")
    public Response crew() throws IOException {
        return page("/ui/crew.html");
    }

    private static Response page(final String resource) throws IOException {
        try (InputStream in = UiResource.class.getResourceAsStream(resource)) {
            if (in == null) { return Response.status(404).build(); }
            return Response.ok(new String(in.readAllBytes(), StandardCharsets.UTF_8)).header("Cache-Control", "no-cache").build();
        }
    }
}
