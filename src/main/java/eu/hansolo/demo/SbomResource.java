package eu.hansolo.demo;

import jakarta.enterprise.context.RequestScoped;
import jakarta.inject.Inject;
import jakarta.json.Json;
import jakarta.json.JsonObject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;


/** POST /api/sbom with a CycloneDX JSON document: answers with the {@code id} to use in the question ("Audit SBOM <id>") and the number of Maven {@code components}. */
@Path("/api/sbom")
@RequestScoped
public class SbomResource {
    @Inject
    private SbomStore store;


    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response upload(final JsonObject bom) {
        try {
            String id    = store.put(bom);
            int    count = store.get(id).map(java.util.List::size).orElse(0);
            return Response.ok(Json.createObjectBuilder().add("id", id).add("components", count).build()).build();
        } catch (IllegalArgumentException e) {
            return Response.status(400).type(MediaType.APPLICATION_JSON).entity(Json.createObjectBuilder().add("error", e.getMessage()).build()).build();
        }
    }
}
