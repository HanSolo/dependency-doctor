package eu.hansolo.demo;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.json.JsonArray;
import jakarta.json.JsonObject;
import jakarta.json.JsonValue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;


/**
 * Keeps uploaded CycloneDX SBOMs (JSON) in memory, so that the model only has to pass an id to a tool and never carries hundreds of
 * dependencies itself. Only Maven components are kept. At most {@value #MAX_STORED} SBOMs are held; the oldest is dropped first.
 */
@ApplicationScoped
public class SbomStore {
    static final int MAX_STORED     = 20;
    static final int MAX_COMPONENTS = 5000;

    /** One resolved Maven dependency. */
    public record Component(String group, String name, String version) {
        public String coordinates() { return group + ":" + name; }
        public String purl()        { return "pkg:maven/" + group + "/" + name + "@" + version; }
        @Override public String toString() { return group + ":" + name + ":" + version; }
    }

    private final Map<String, List<Component>> sboms = Collections.synchronizedMap(new LinkedHashMap<String, List<Component>>() {
        @Override protected boolean removeEldestEntry(final Map.Entry<String, List<Component>> eldest) { return size() > MAX_STORED; }
    });


    /** @return the id under which the components are stored
     *  @throws IllegalArgumentException if the document has no Maven components or too many */
    public String put(final JsonObject bom) {
        Set<Component> found = new LinkedHashSet<>();
        collect(bom.containsKey("components") ? bom.getJsonArray("components") : null, found);
        if (found.isEmpty()) { throw new IllegalArgumentException("No Maven components found. Is this a CycloneDX JSON file created for a Maven or Gradle project?"); }
        if (found.size() > MAX_COMPONENTS) { throw new IllegalArgumentException("Too many components: " + found.size() + " (limit " + MAX_COMPONENTS + ")"); }
        String id = UUID.randomUUID().toString().substring(0, 8);
        sboms.put(id, List.copyOf(new ArrayList<>(found)));
        return id;
    }

    public Optional<List<Component>> get(final String id) {
        return Optional.ofNullable(sboms.get(id));
    }


    private static void collect(final JsonArray array, final Set<Component> found) {
        if (array == null) { return; }
        for (JsonValue value : array) {
            if (!(value instanceof JsonObject component)) { continue; }
            String group   = component.getString("group", "");
            String name    = component.getString("name", "");
            String version = component.getString("version", "");
            String purl    = component.getString("purl", "");
            if (purl.startsWith("pkg:maven/")) {
                String body = purl.substring("pkg:maven/".length());
                int    q    = body.indexOf('?');
                if (q >= 0) { body = body.substring(0, q); }
                int    at   = body.lastIndexOf('@');
                String path = at < 0 ? body : body.substring(0, at);
                if (at >= 0) { version = body.substring(at + 1); }
                int slash = path.indexOf('/');
                if (slash > 0) { group = path.substring(0, slash); name = path.substring(slash + 1); }
            }
            if (!group.isEmpty() && !name.isEmpty() && !version.isEmpty()) { found.add(new Component(group, name, version)); }
            if (component.containsKey("components")) { collect(component.getJsonArray("components"), found); }
        }
    }
}
