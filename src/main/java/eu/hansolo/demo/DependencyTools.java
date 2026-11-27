package eu.hansolo.demo;

import eu.hansolo.mcp.api.McpParam;
import eu.hansolo.mcp.api.McpTool;
import eu.hansolo.mcp.api.ToolExecutionException;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.json.Json;
import jakarta.json.JsonArray;
import jakarta.json.JsonArrayBuilder;
import jakarta.json.JsonObject;
import jakarta.json.JsonValue;

import java.io.IOException;
import java.io.StringReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.math.BigInteger;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;


/**
 * Three MCP tools that wrap keyless public APIs: OSV.dev (known vulnerabilities) and the Maven Central version lists (latest stable version).
 * Everything the model sees comes from these calls; the results are shortened so that a local model is not flooded.
 */
@ApplicationScoped
public class DependencyTools {
    private static final int MAX_VULNS   = 8;
    private static final int BATCH_SIZE   = 500;
    private static final int MAX_LISTED   = 15;

    /** Milestones, release candidates, alphas, betas, snapshots and similar, as a separate word of the version (for example 3.0.0-M1, 6.0.0-RC2, 2.0-beta-3). */
    private static final Pattern PRE_RELEASE = Pattern.compile("(?i)(^|[.\\-_])(alpha|beta|rc|cr|m|milestone|snapshot|preview|ea|dev|pre|a|b)\\d*($|[.\\-_])");
    private static final Pattern VERSION_TAG = Pattern.compile("<version>([^<]+)</version>");

    @Inject
    private SbomStore store;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();


    @McpTool(description = "Lists known vulnerabilities (OSV.dev) of one Maven artifact in one version. Returns at most 8 entries with id, aliases and summary.", readOnlyHint = McpTool.Hint.TRUE)
    public String vulnerabilities(@McpParam(description = "Maven coordinates as groupId:artifactId, for example org.apache.logging.log4j:log4j-core") String coordinates,
                                  @McpParam(description = "The exact version, for example 2.14.1") String version) {
        checkCoordinates(coordinates);
        if (version == null || version.isBlank() || version.length() > 100) { throw new ToolExecutionException("version must be 1 to 100 characters"); }
        String body = Json.createObjectBuilder().add("version", version.trim())
                          .add("package", Json.createObjectBuilder().add("name", coordinates.trim()).add("ecosystem", "Maven"))
                          .build().toString();
        JsonObject answer = send(HttpRequest.newBuilder(URI.create("https://api.osv.dev/v1/query")).timeout(Duration.ofSeconds(20))
                                            .header("content-type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build());
        JsonArray vulns = answer.containsKey("vulns") ? answer.getJsonArray("vulns") : Json.createArrayBuilder().build();
        if (vulns.isEmpty()) { return "No known vulnerabilities for " + coordinates + " " + version + " in OSV.dev."; }
        StringBuilder text = new StringBuilder(vulns.size() + " known vulnerabilities for " + coordinates + " " + version + (vulns.size() > MAX_VULNS ? " (first " + MAX_VULNS + " shown)" : "") + ":");
        int count = 0;
        for (JsonValue value : vulns) {
            if (count++ == MAX_VULNS) { break; }
            JsonObject vuln = value.asJsonObject();
            text.append("\n- ").append(vuln.getString("id", "?"));
            if (vuln.containsKey("aliases")) { text.append(" ").append(vuln.getJsonArray("aliases").toString()); }
            text.append(": ").append(vuln.getString("summary", "(no summary)"));
        }
        return text.toString();
    }

    @McpTool(description = "Checks every Maven component of an uploaded SBOM against OSV.dev. Returns the components with known vulnerabilities, most affected first (at most 15), with a few vulnerability ids each. Use the vulnerabilities tool for the details of one component and latest_version for an upgrade target.", readOnlyHint = McpTool.Hint.TRUE)
    public String audit_sbom(@McpParam(description = "The id that the SBOM upload returned") String id) {
        String key = id == null ? "" : id.trim();
        List<SbomStore.Component> components = store.get(key).orElseThrow(() -> new ToolExecutionException("There is no uploaded SBOM with id " + key));
        Map<SbomStore.Component, List<String>> vulnerable = new LinkedHashMap<>();
        for (int from = 0; from < components.size(); from += BATCH_SIZE) {
            List<SbomStore.Component> chunk   = components.subList(from, Math.min(from + BATCH_SIZE, components.size()));
            JsonArrayBuilder          queries = Json.createArrayBuilder();
            for (SbomStore.Component component : chunk) { queries.add(Json.createObjectBuilder().add("package", Json.createObjectBuilder().add("purl", component.purl()))); }
            String     body    = Json.createObjectBuilder().add("queries", queries).build().toString();
            JsonObject answer  = send(HttpRequest.newBuilder(URI.create("https://api.osv.dev/v1/querybatch")).timeout(Duration.ofSeconds(60))
                                                 .header("content-type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build());
            JsonArray  results = answer.getJsonArray("results");
            for (int i = 0; i < chunk.size() && i < results.size(); i++) {
                JsonObject result = results.getJsonObject(i);
                if (!result.containsKey("vulns")) { continue; }
                List<String> ids = new ArrayList<>();
                for (JsonValue vuln : result.getJsonArray("vulns")) { ids.add(vuln.asJsonObject().getString("id", "?")); }
                if (!ids.isEmpty()) { vulnerable.put(chunk.get(i), ids); }
            }
        }
        if (vulnerable.isEmpty()) { return "Checked " + components.size() + " components: no known vulnerabilities in OSV.dev."; }
        StringBuilder text = new StringBuilder("Checked " + components.size() + " components: " + vulnerable.size() + " have known vulnerabilities" + (vulnerable.size() > MAX_LISTED ? " (the " + MAX_LISTED + " most affected are listed)" : "") + ":");
        vulnerable.entrySet().stream().sorted(Comparator.comparingInt((Map.Entry<SbomStore.Component, List<String>> e) -> e.getValue().size()).reversed()).limit(MAX_LISTED).forEach(entry -> {
            List<String> ids = entry.getValue();
            text.append("\n- ").append(entry.getKey()).append(": ").append(ids.size()).append(" vulnerabilities, e.g. ").append(String.join(", ", ids.subList(0, Math.min(3, ids.size()))));
        });
        return text.toString();
    }

    @McpTool(description = "Returns the latest STABLE release of a Maven artifact on Maven Central; milestones, release candidates, alphas, betas and snapshots are ignored. If the version in use is given, it also returns the latest stable release of the same major line, which is usually the safer upgrade.", readOnlyHint = McpTool.Hint.TRUE)
    public String latest_version(@McpParam(description = "Maven coordinates as groupId:artifactId, for example org.apache.logging.log4j:log4j-core") String coordinates,
                                 @McpParam(description = "The version in use now, for example 2.14.1 (optional)") Optional<String> currentVersion) {
        return versionInfo(coordinates, currentVersion.map(String::trim).orElse(""));
    }

    @McpTool(description = "Checks several Maven dependencies in one call: for each one the known vulnerabilities (OSV.dev) and the version verdict (UPDATE AVAILABLE or UP TO DATE, stable releases only). Prefer this tool whenever there is more than one dependency. Use vulnerabilities for the details of one entry.", readOnlyHint = McpTool.Hint.TRUE)
    public String check_dependencies(@McpParam(description = "One dependency per line as groupId:artifactId:version, for example org.apache.logging.log4j:log4j-core:2.14.1 (at most 30)") String dependencies) {
        List<String[]> items = new ArrayList<>();
        for (String token : (dependencies == null ? "" : dependencies).split("[\\n,;]+")) {
            String entry = token.trim();
            if (entry.isEmpty()) { continue; }
            String[] parts = entry.split(":");
            if (parts.length != 3 || parts[2].isBlank() || parts[2].length() > 100) { throw new ToolExecutionException("Each entry must look like groupId:artifactId:version, got: " + entry); }
            checkCoordinates(parts[0] + ":" + parts[1]);
            items.add(new String[] {parts[0].trim(), parts[1].trim(), parts[2].trim()});
        }
        if (items.isEmpty()) { throw new ToolExecutionException("No dependencies given. Use groupId:artifactId:version, one per line."); }
        if (items.size() > 30) { throw new ToolExecutionException("At most 30 dependencies per call, got " + items.size() + ". Call again with the rest."); }
        JsonArrayBuilder queries = Json.createArrayBuilder();
        for (String[] item : items) { queries.add(Json.createObjectBuilder().add("package", Json.createObjectBuilder().add("purl", "pkg:maven/" + item[0] + "/" + item[1] + "@" + item[2]))); }
        JsonObject answer = send(HttpRequest.newBuilder(URI.create("https://api.osv.dev/v1/querybatch")).timeout(Duration.ofSeconds(60)).header("content-type", "application/json")
                                            .POST(HttpRequest.BodyPublishers.ofString(Json.createObjectBuilder().add("queries", queries).build().toString())).build());
        JsonArray     results = answer.getJsonArray("results");
        StringBuilder text    = new StringBuilder("Checked " + items.size() + " dependencies:");
        for (int i = 0; i < items.size(); i++) {
            String[]   item = items.get(i);
            JsonObject r    = i < results.size() ? results.getJsonObject(i) : Json.createObjectBuilder().build();
            JsonArray  v    = r.containsKey("vulns") ? r.getJsonArray("vulns") : Json.createArrayBuilder().build();
            text.append("\n- ").append(item[0]).append(':').append(item[1]).append(' ').append(item[2]).append(": ");
            if (v.isEmpty()) {
                text.append("no known vulnerabilities");
            } else {
                List<String> ids = new ArrayList<>();
                for (JsonValue vuln : v) { ids.add(vuln.asJsonObject().getString("id", "?")); }
                text.append(ids.size()).append(" known vulnerabilities, e.g. ").append(String.join(", ", ids.subList(0, Math.min(3, ids.size()))));
            }
            try {
                text.append("; ").append(versionInfo(item[0] + ":" + item[1], item[2]));
            } catch (ToolExecutionException e) {
                text.append("; version check failed: ").append(e.getMessage());
            }
        }
        return text.toString();
    }

    private String versionInfo(final String coordinates, final String current) {
        checkCoordinates(coordinates);
        String[] parts = coordinates.trim().split(":");
        URI      uri   = URI.create("https://repo1.maven.org/maven2/" + parts[0].replace('.', '/') + "/" + parts[1] + "/maven-metadata.xml");
        String   xml   = fetch(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(20)).GET().build(), "Maven Central does not know " + coordinates);
        int from = xml.indexOf("<versions>");
        int to   = xml.indexOf("</versions>");
        if (from < 0 || to < from) { throw new ToolExecutionException("Maven Central has no version list for " + coordinates); }
        List<String> stable = new ArrayList<>();
        Matcher      matcher = VERSION_TAG.matcher(xml.substring(from, to));
        while (matcher.find()) {
            String version = matcher.group(1).trim();
            if (!PRE_RELEASE.matcher(version).find()) { stable.add(version); }
        }
        if (stable.isEmpty()) { throw new ToolExecutionException(coordinates + " has no stable release on Maven Central"); }
        stable.sort(DependencyTools::compareVersions);
        String       latest = stable.get(stable.size() - 1);
        StringBuilder text  = new StringBuilder(coordinates + ": latest stable release is " + latest);
        if (!current.isEmpty()) {
            String       major     = current.split("[.\\-_]")[0];
            List<String> sameMajor = stable.stream().filter(v -> v.split("[.\\-_]")[0].equals(major)).toList();
            if (!sameMajor.isEmpty()) {
                String best = sameMajor.get(sameMajor.size() - 1);
                // The verdict is decided here, not by the model: a small model may otherwise talk itself into "stay on this version".
                text.insert(0, compareVersions(best, current) > 0 ? "UPDATE AVAILABLE: " + current + " -> " + best + " (same major line). " : "UP TO DATE within the " + major + ".x line. ");
                text.append("; latest stable release in the same major line (").append(major).append(".x) is ").append(best);
                if (compareVersions(best, current) <= 0) { text.append(" (nothing newer than ").append(current).append(" there)"); }
            }
            if (!major.equals(latest.split("[.\\-_]")[0])) { text.append("; the latest release is a new major version, so check the migration notes before moving to it"); }
        }
        return text.append(".").toString();
    }

    /** Compares versions word by word: numbers numerically, other words alphabetically; a number is higher than a word. */
    static int compareVersions(final String a, final String b) {
        String[] x = a.split("[.\\-_]");
        String[] y = b.split("[.\\-_]");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            String  p = i < x.length ? x[i] : "0";
            String  q = i < y.length ? y[i] : "0";
            boolean pn = p.matches("\\d+");
            boolean qn = q.matches("\\d+");
            int     c  = pn && qn ? new BigInteger(p).compareTo(new BigInteger(q)) : pn ? 1 : qn ? -1 : p.compareToIgnoreCase(q);
            if (c != 0) { return c; }
        }
        return 0;
    }


    private static void checkCoordinates(final String coordinates) {
        if (coordinates == null || !coordinates.trim().matches("[A-Za-z0-9_.\\-]+:[A-Za-z0-9_.\\-]+")) {
            throw new ToolExecutionException("coordinates must look like groupId:artifactId, got: " + coordinates);
        }
    }

    private JsonObject send(final HttpRequest request) {
        return Json.createReader(new StringReader(fetch(request, "The service answered with status 404"))).readObject();
    }

    private String fetch(final HttpRequest request, final String notFound) {
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 404) { throw new ToolExecutionException(notFound); }
            if (response.statusCode() != 200) { throw new ToolExecutionException("The service answered with status " + response.statusCode()); }
            return response.body();
        } catch (IOException e) {
            throw new ToolExecutionException("The service could not be reached: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ToolExecutionException("Interrupted");
        }
    }
}
