package eu.hansolo.demo;

import eu.hansolo.mcp.client.McpClient;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.json.Json;
import jakarta.json.JsonArray;
import jakarta.json.JsonArrayBuilder;
import jakarta.json.JsonException;
import jakarta.json.JsonNumber;
import jakarta.json.JsonObject;
import jakarta.json.JsonObjectBuilder;
import jakarta.json.JsonReader;
import jakarta.json.JsonString;
import jakarta.json.JsonValue;

import java.io.StringReader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;


/**
 * The multi-agent version of the doctor. The workflow is fixed in Java; the models only fill in the steps, and code checks what they say:
 *
 * <ol>
 *   <li><b>Scanner</b> reads a pom.xml, a Gradle file or a question and lists the dependencies. Code drops every entry whose version is not written in the text. For an SBOM
 *       the list comes straight from the store, no model is needed.</li>
 *   <li><b>Inspectors</b>, one per batch, run at the same time. Each calls {@code check_dependencies}. Code reads the tool result itself and overrides the model's JSON where they differ.</li>
 *   <li><b>Security analyst</b> looks at the worst dependencies with the {@code vulnerabilities} tool and rates them.</li>
 *   <li><b>Planner</b> and <b>reviewer</b> in a loop of at most {@code CREW_REVIEW_ROUNDS} corrections. The target version is always the tool's verdict, whatever the planner wrote.</li>
 * </ol>
 *
 * The answer is a table made by code. Agents never talk to each other: they only see the text this class hands them, which keeps small local models on track.
 */
@ApplicationScoped
public class CrewOrchestrator {
    private static final int          MAX_DEPENDENCIES = 24;
    private static final int          MAX_ANALYSED     = 4;
    private static final List<String> PRIORITIES       = List.of("critical", "high", "medium", "low", "none");

    @Inject
    LlmProvider llms;

    @Inject
    SbomStore sboms;


    /** The result of a run, in the shape of {@link AgentLoop.Answer#toJson()} plus {@code "mode": "crew"}. */
    public record Report(String markdown, int modelRequests, boolean truncated, List<AgentLoop.Call> calls) {
        public JsonObject toJson() {
            JsonArrayBuilder toolCalls = Json.createArrayBuilder();
            for (AgentLoop.Call call : calls) { toolCalls.add(call.toJson()); }
            return Json.createObjectBuilder().add("answer", markdown).add("rounds", modelRequests).add("truncated", truncated).add("toolCalls", toolCalls).add("mode", "crew").build();
        }
    }

    private record Rank(String severity, String why) {}

    private record Entry(CrewText.Fact fact, String priority, String reason) {}

    private record Review(boolean approved, List<String> issues, boolean verdictGiven) {}

    /** State of one run, shared by the agents (and their threads). */
    private final class Run {
        final Llm                  llm      = llms.llm();
        final int                  maxRounds = llms.maxRounds();
        final ToolBackend          backend;
        final Object               lock     = new Object();
        final List<AgentLoop.Call> calls    = Collections.synchronizedList(new ArrayList<>());
        final List<String>         notes    = Collections.synchronizedList(new ArrayList<>());
        final AtomicInteger        requests = new AtomicInteger();
        final AtomicBoolean        truncated = new AtomicBoolean();

        Run(final McpClient client) {
            this.backend = new McpToolBackend(client);
        }

        CrewAgent agent(final String id, final String role, final String system, final Set<String> tools) {
            return CrewAgent.of(id, role, system, tools, llm, backend, lock, maxRounds);
        }

        AgentLoop.Answer exec(final CrewAgent agent, final String task, final CrewListener crew) {
            AgentLoop.Answer answer = agent.run(task, crew);
            calls.addAll(answer.calls());
            requests.addAndGet(answer.rounds());
            if (answer.truncated()) { truncated.set(true); }
            return answer;
        }
    }


    /**
     * @param executor runs the parallel inspectors; use the container's managed executor
     * @throws IllegalArgumentException if the SBOM in the question is unknown
     * @throws IllegalStateException    if the model fails or no inspector gets a result
     */
    public Report run(final McpClient client, final Executor executor, final String question, final CrewListener crew) {
        Run run = new Run(client);

        crew.phase("scan", "1 · Scanner reads the project");
        List<CrewText.Dep> deps = scan(run, question, crew);
        if (deps.isEmpty()) {
            return new Report("The scanner found no dependency with a version that is written in the text. A version that comes from a variable, a property or a version catalog that is not part of the text cannot be checked; "
                              + "create an SBOM for the whole project instead." + notesText(run), run.requests.get(), run.truncated.get(), List.copyOf(run.calls));
        }
        stop(crew);

        List<List<CrewText.Dep>> batches = CrewText.batches(deps, llms.crewBatchSize());
        crew.phase("inspect", "2 · " + batches.size() + (batches.size() == 1 ? " inspector checks" : " inspectors check in parallel") + " " + deps.size() + " dependencies");
        Map<String, CrewText.Fact> found = inspect(run, executor, batches, crew);
        List<CrewText.Fact> facts = new ArrayList<>();
        List<String> notChecked = new ArrayList<>();
        for (CrewText.Dep dep : deps) {
            CrewText.Fact fact = found.get(dep.line());
            if (fact == null) { notChecked.add(dep.line()); } else { facts.add(fact); }
        }
        if (facts.isEmpty()) { throw new IllegalStateException("No inspector got a result from check_dependencies. Is OSV.dev or Maven Central reachable? " + String.join("; ", run.notes)); }
        if (!notChecked.isEmpty()) { run.notes.add("Not checked (no result from the tools): " + String.join(", ", notChecked)); }
        stop(crew);

        Map<String, Rank> ranking = secure(run, facts, crew);
        stop(crew);

        crew.phase("plan", "4 · Planner and reviewer");
        CrewAgent planner  = run.agent("planner", "Upgrade planner", CrewPrompts.PLANNER, Set.of());
        CrewAgent reviewer = run.agent("reviewer", "Reviewer", CrewPrompts.REVIEWER, Set.of());
        List<Entry> plan    = List.of();
        List<String> issues = List.of();
        String reviewLine   = "";
        for (int round = 0; round <= llms.crewReviewRounds(); round++) {
            plan = plan(run, planner, facts, ranking, issues, crew);
            Review review = review(run, reviewer, facts, ranking, plan, crew);
            if (review.approved()) {
                reviewLine = review.verdictGiven() ? "The reviewer approved the plan" + (round == 0 ? "." : " after " + round + " correction" + (round == 1 ? "." : "s.")) : "The reviewer gave no usable verdict; the checks by code still apply.";
                break;
            }
            issues = review.issues();
            reviewLine = "The reviewer still had remarks after " + round + " correction" + (round == 1 ? "" : "s") + ": " + String.join(" ", issues);
            stop(crew);
        }
        plan = enforce(plan, crew);
        return new Report(markdown(plan, run, reviewLine), run.requests.get(), run.truncated.get(), List.copyOf(run.calls));
    }


    // ---- 1. Scanner -------------------------------------------------------------------------------------------------------------------------------------------------

    private List<CrewText.Dep> scan(final Run run, final String question, final CrewListener crew) {
        String sbomId = CrewText.sbomId(question);
        if (sbomId != null) {
            List<SbomStore.Component> components = sboms.get(sbomId).orElseThrow(() -> new IllegalArgumentException("SBOM " + sbomId + " is not known any more (was the server restarted?). Upload it again."));
            crew.agentStart("scanner", "Scanner (plain code, no model)", "SBOM " + sbomId);
            Set<CrewText.Dep> unique = new LinkedHashSet<>();
            for (SbomStore.Component component : components) { unique.add(new CrewText.Dep(component.coordinates(), component.version())); }
            List<CrewText.Dep> deps = limit(new ArrayList<>(unique), run, crew, "scanner");
            crew.agentDone("scanner", deps.size() + " Maven components read from the SBOM", 0);
            return deps;
        }
        CrewAgent scanner = run.agent("scanner", "Scanner", CrewPrompts.SCANNER, Set.of());
        JsonValue reply   = askJson(run, scanner, question, crew);
        List<CrewText.Dep> candidates = new ArrayList<>();
        JsonArray array = arrayOf(reply, "dependencies");
        if (array != null) {
            for (JsonValue value : array) {
                if (value instanceof JsonObject object) {
                    CrewText.Dep dep = depOf(object);
                    if (dep != null) { candidates.add(dep); }
                }
            }
        }
        // Demo switch: two made-up entries, labeled as such everywhere, so that the check by code has something to drop even when the model does everything right.
        List<CrewText.Dep> injected = new ArrayList<>();
        if (llms.crewDemoInject()) {
            injected.add(new CrewText.Dep("org.example:ghost-lib", "9.9.9"));
            if (!candidates.isEmpty()) { injected.add(new CrewText.Dep(candidates.get(0).coordinates(), "99.0.0")); }
            candidates.addAll(injected);
            crew.note("scanner", "correct", "DEMO SWITCH, not the model: injected " + injected.stream().map(CrewText.Dep::line).collect(Collectors.joining(" and ")) + " into the list (CREW_DEMO_INJECT=true).");
            run.notes.add("Demo switch CREW_DEMO_INJECT=true: " + injected.size() + " entries were added to the scanner's list on purpose, not by the model.");
        }
        List<String> dropped = new ArrayList<>();
        List<CrewText.Dep> kept = CrewText.keepWritten(candidates, question, dropped);
        int fakes = 0;
        for (String text : dropped) {
            boolean fake = injected.stream().anyMatch(dep -> text.startsWith(dep.line()));
            if (fake) { fakes++; }
            crew.note("scanner", "correct", "Dropped by code: " + text + (fake ? " (an injected entry)" : ""));
        }
        int real = dropped.size() - fakes;
        if (real > 0) { run.notes.add("The scanner listed " + real + (real == 1 ? " entry that is" : " entries that are") + " not written in the text; code dropped " + (real == 1 ? "it." : "them.")); }
        if (!kept.isEmpty()) { crew.note("scanner", "check", kept.size() + " dependenc" + (kept.size() == 1 ? "y" : "ies") + " verified against the text: artifact and version are really written there."); }
        return limit(kept, run, crew, "scanner");
    }

    private static List<CrewText.Dep> limit(final List<CrewText.Dep> deps, final Run run, final CrewListener crew, final String agent) {
        if (deps.size() <= MAX_DEPENDENCIES) { return deps; }
        String text = "Only the first " + MAX_DEPENDENCIES + " of " + deps.size() + " dependencies are checked in a crew run.";
        run.notes.add(text);
        crew.note(agent, "correct", text);
        return new ArrayList<>(deps.subList(0, MAX_DEPENDENCIES));
    }

    private static CrewText.Dep depOf(final JsonObject object) {
        String dep = object.getString("dependency", "").trim();
        if (dep.isEmpty()) { dep = (object.getString("groupId", "") + ":" + object.getString("artifactId", "")).trim(); }
        JsonValue raw     = object.get("version");
        String    version = raw instanceof JsonString string ? string.getString().trim() : raw instanceof JsonNumber number ? number.toString() : null;
        String[]  parts   = dep.split(":");
        if (parts.length == 3) {
            dep = parts[0] + ":" + parts[1];
            if (version == null || version.isBlank()) { version = parts[2]; }
        }
        if (parts.length < 2 || version == null || version.isBlank()) { return null; }
        return new CrewText.Dep(dep, version);
    }


    // ---- 2. Inspectors, in parallel -------------------------------------------------------------------------------------------------------------------------------

    private Map<String, CrewText.Fact> inspect(final Run run, final Executor executor, final List<List<CrewText.Dep>> batches, final CrewListener crew) {
        List<CompletableFuture<Map<String, CrewText.Fact>>> futures = new ArrayList<>();
        for (int i = 0; i < batches.size(); i++) {
            final String             id    = "inspector-" + (i + 1);
            final List<CrewText.Dep> batch = batches.get(i);
            futures.add(CompletableFuture.supplyAsync(() -> inspectBatch(run, id, batch, crew), executor));
        }
        Map<String, CrewText.Fact> all = new LinkedHashMap<>();
        for (CompletableFuture<Map<String, CrewText.Fact>> future : futures) { all.putAll(future.join()); }
        return all;
    }

    /** One inspector. A failure ends this batch only: the other inspectors carry on and the dependencies of this batch show up as not checked. */
    private Map<String, CrewText.Fact> inspectBatch(final Run run, final String id, final List<CrewText.Dep> batch, final CrewListener crew) {
        Map<String, CrewText.Fact> mine = new LinkedHashMap<>();
        try {
            String           task  = batch.stream().map(CrewText.Dep::line).collect(Collectors.joining("\n"));
            AgentLoop.Answer reply = run.exec(run.agent(id, "Inspector", CrewPrompts.INSPECTOR, Set.of("check_dependencies")), task, crew);

            StringBuilder results   = new StringBuilder();
            String        toolError = null;
            for (AgentLoop.Call call : reply.calls()) {
                if (!"check_dependencies".equals(call.name())) { continue; }
                if (call.isError()) { toolError = call.result(); } else { results.append(call.result()).append('\n'); }
            }
            Map<String, CrewText.Fact> read = CrewText.parseFacts(results.toString());
            for (CrewText.Dep dep : batch) {
                CrewText.Fact fact = read.get(dep.line());
                if (fact != null) { mine.put(dep.line(), fact); }
            }
            if (mine.isEmpty()) {
                String why = toolError != null ? toolError : "the model did not call check_dependencies";
                run.notes.add(id + " got no result: " + why);
                crew.note(id, "correct", "No usable result: " + why);
                return mine;
            }
            if (mine.size() < batch.size()) { crew.note(id, "correct", (batch.size() - mine.size()) + " dependenc" + (batch.size() - mine.size() == 1 ? "y is" : "ies are") + " missing in the tool result."); }

            // The facts come from the tool text, read by code. The model's own JSON is only compared with them.
            JsonArray findings = arrayOf(parseJson(reply.text()), "findings");
            if (findings == null) {
                crew.note(id, "check", "Facts read from the tool result by code; the model's JSON was not usable.");
            } else {
                int differences = 0;
                for (JsonValue value : findings) {
                    if (!(value instanceof JsonObject object)) { continue; }
                    CrewText.Fact fact = mine.get(object.getString("dependency", ""));
                    if (fact == null) { continue; }
                    int    said      = object.get("vulnerabilities") instanceof JsonNumber number ? number.intValue() : -1;
                    String recommend = object.get("recommended") instanceof JsonString string ? string.getString().trim() : null;
                    boolean none     = recommend == null || recommend.isBlank() || recommend.equals("null");
                    boolean sameRec  = fact.recommended() == null ? none : Objects.equals(recommend, fact.recommended());
                    if (said != fact.vulnerabilities() || !sameRec) {
                        differences++;
                        crew.note(id, "correct", fact.dep().line() + ": the model said " + said + " vulnerabilities and " + (none ? "no recommended version" : recommend) + ", the tool said " + fact.vulnerabilities() + " and "
                                                 + (fact.recommended() == null ? "none" : fact.recommended()) + ". Code uses the tool.");
                    }
                }
                crew.note(id, differences == 0 ? "check" : "correct", differences == 0 ? "The findings match the tool result." : differences + " finding(s) corrected by code.");
            }
        } catch (RuntimeException e) {
            run.notes.add(id + " failed: " + e.getMessage());
            crew.note(id, "correct", "Failed: " + e.getMessage());
        }
        return mine;
    }


    // ---- 3. Security analyst ----------------------------------------------------------------------------------------------------------------------------------------

    private Map<String, Rank> secure(final Run run, final List<CrewText.Fact> facts, final CrewListener crew) {
        List<CrewText.Fact> vulnerable = facts.stream().filter(f -> f.vulnerabilities() > 0).sorted(Comparator.comparingInt(CrewText.Fact::vulnerabilities).reversed()).limit(MAX_ANALYSED).toList();
        Map<String, Rank> ranking = new LinkedHashMap<>();
        if (vulnerable.isEmpty()) {
            crew.phase("secure", "3 · Security analyst: no vulnerabilities found, nothing to analyse");
            return ranking;
        }
        crew.phase("secure", "3 · Security analyst rates the " + vulnerable.size() + " most affected dependenc" + (vulnerable.size() == 1 ? "y" : "ies"));
        Map<String, CrewText.Fact> byLine = new HashMap<>();
        for (CrewText.Fact fact : vulnerable) { byLine.put(fact.dep().line(), fact); }
        String task = vulnerable.stream().map(f -> f.dep().line() + " (" + f.vulnerabilities() + " known vulnerabilities)").collect(Collectors.joining("\n"));
        try {
            JsonArray array = arrayOf(askJson(run, run.agent("security", "Security analyst", CrewPrompts.SECURITY, Set.of("vulnerabilities")), task, crew), "ranking");
            if (array != null) {
                for (JsonValue value : array) {
                    if (!(value instanceof JsonObject object)) { continue; }
                    String key = lineOf(object.getString("dependency", ""));
                    if (!byLine.containsKey(key)) { crew.note("security", "correct", "Ignored a rating for a dependency that was not asked about: " + key); continue; }
                    String severity = object.getString("severity", "").toLowerCase(Locale.ROOT).trim();
                    if (!PRIORITIES.contains(severity) || severity.equals("none")) {
                        crew.note("security", "correct", key + ": severity \"" + severity + "\" is not valid, using medium.");
                        severity = "medium";
                    }
                    ranking.put(key, new Rank(severity, clean(object.getString("why", ""))));
                }
            }
        } catch (RuntimeException e) {
            run.notes.add("The security analyst failed: " + e.getMessage());
            crew.note("security", "correct", "Failed: " + e.getMessage());
        }
        return ranking;
    }

    private static String lineOf(final String dependency) {
        String[] parts = dependency.trim().split(":");
        return parts.length >= 3 ? parts[0] + ":" + parts[1] + ":" + parts[2].split("\\s")[0] : dependency.trim();
    }


    // ---- 4. Planner and reviewer ------------------------------------------------------------------------------------------------------------------------------------

    private List<Entry> plan(final Run run, final CrewAgent planner, final List<CrewText.Fact> facts, final Map<String, Rank> ranking, final List<String> issues, final CrewListener crew) {
        String task = "Facts (JSON):\n" + factsJson(facts, ranking) + (issues.isEmpty() ? "" : "\n\nReviewer remarks to fix:\n- " + String.join("\n- ", issues));
        JsonArray array = arrayOf(askJson(run, planner, task, crew), "plan");
        Map<String, JsonObject> said = new HashMap<>();
        if (array != null) {
            for (JsonValue value : array) {
                if (value instanceof JsonObject object) { said.put(object.getString("dependency", "").trim(), object); }
            }
        }
        List<Entry> entries = new ArrayList<>();
        for (CrewText.Fact fact : facts) {
            JsonObject object = said.get(fact.dep().coordinates());
            if (object != null) {
                String to = object.getString("to", "").trim();
                if (!to.isEmpty() && !to.equals(fact.target())) {
                    crew.note(planner.id(), "correct", fact.dep().coordinates() + ": the planner chose " + to + ", code set " + fact.target() + " (the tool's verdict).");
                }
            }
            String priority = object == null ? "" : object.getString("priority", "").toLowerCase(Locale.ROOT).trim();
            if (!PRIORITIES.contains(priority)) { priority = fallbackPriority(fact, ranking.get(fact.dep().line())); }
            String reason = object == null ? "" : clean(object.getString("reason", ""));
            if (reason.isBlank()) { reason = fallbackReason(fact); }
            entries.add(new Entry(fact, priority, reason));
        }
        return entries;
    }

    private Review review(final Run run, final CrewAgent reviewer, final List<CrewText.Fact> facts, final Map<String, Rank> ranking, final List<Entry> plan, final CrewListener crew) {
        String task = "Facts (JSON):\n" + factsJson(facts, ranking) + "\n\nPlan (JSON):\n" + planJson(plan);
        JsonValue reply = askJson(run, reviewer, task, crew);
        if (!(reply instanceof JsonObject object) || object.get("approve") == null) { return new Review(true, List.of(), false); }
        List<String> issues = new ArrayList<>();
        if (object.get("issues") instanceof JsonArray array) {
            for (JsonValue value : array) {
                if (value instanceof JsonString string && !string.getString().isBlank()) { issues.add(clean(string.getString())); }
            }
        }
        boolean approve = object.get("approve").getValueType() == JsonValue.ValueType.TRUE || issues.isEmpty();
        return new Review(approve, issues, true);
    }

    /**
     * Rules the reviewer was asked to check, applied by code to the plan that is finally shown, so the table never breaks them even when the models do:
     * a dependency with vulnerabilities is at least medium; one that is up to date and has none is none.
     */
    private List<Entry> enforce(final List<Entry> plan, final CrewListener crew) {
        List<Entry> result = new ArrayList<>();
        for (Entry entry : plan) {
            CrewText.Fact fact     = entry.fact();
            String        priority = entry.priority();
            if (fact.vulnerabilities() > 0 && PRIORITIES.indexOf(priority) > PRIORITIES.indexOf("medium")) {
                crew.note("reviewer", "correct", fact.dep().coordinates() + ": has " + fact.vulnerabilities() + " known vulnerabilities, code raised the priority from " + priority + " to medium.");
                priority = "medium";
            } else if (fact.vulnerabilities() == 0 && fact.verdict() != CrewText.Verdict.UPDATE && !priority.equals("none")) {
                crew.note("reviewer", "correct", fact.dep().coordinates() + ": nothing to do, code set the priority from " + priority + " to none.");
                priority = "none";
            }
            result.add(new Entry(fact, priority, entry.reason()));
        }
        return result;
    }

    private static String fallbackPriority(final CrewText.Fact fact, final Rank rank) {
        if (rank != null) { return rank.severity(); }
        if (fact.vulnerabilities() > 0) { return "medium"; }
        return fact.verdict() == CrewText.Verdict.UPDATE ? "low" : "none";
    }

    private static String fallbackReason(final CrewText.Fact fact) {
        if (fact.vulnerabilities() > 0) { return fact.vulnerabilities() + " known vulnerabilities" + (fact.ids().isEmpty() ? "" : ", e.g. " + fact.ids()); }
        if (fact.verdict() == CrewText.Verdict.UNKNOWN) { return "The version check failed; only the vulnerabilities were checked."; }
        return fact.verdict() == CrewText.Verdict.UPDATE ? "A newer stable version exists." : "Nothing newer in this major line.";
    }


    // ---- the answer -------------------------------------------------------------------------------------------------------------------------------------------------

    private static String markdown(final List<Entry> plan, final Run run, final String reviewLine) {
        List<Entry> sorted = new ArrayList<>(plan);
        sorted.sort(Comparator.comparingInt((Entry e) -> PRIORITIES.indexOf(e.priority())));
        StringBuilder text = new StringBuilder("| Dependency | Current | Problems | Upgrade to | Priority | Why |\n| --- | --- | --- | --- | --- | --- |\n");
        for (Entry entry : sorted) {
            CrewText.Fact fact = entry.fact();
            String        why  = entry.reason() + (fact.newMajor() && fact.latest() != null ? (entry.reason().matches(".*[.!?]$") ? " " : ". ") + "A new major version (" + fact.latest() + ") exists; check the migration notes first." : "");
            text.append("| ").append(cell(fact.dep().coordinates())).append(" | ").append(cell(fact.dep().version())).append(" | ")
                .append(fact.vulnerabilities() > 0 ? fact.vulnerabilities() + " known" + (fact.ids().isEmpty() ? "" : " (" + cell(fact.ids()) + ")") : "none known").append(" | ")
                .append(fact.target().equals(fact.dep().version()) ? "–" : "**" + cell(fact.target()) + "**").append(" | ")
                .append(entry.priority()).append(" | ").append(cell(why)).append(" |\n");
        }
        text.append('\n');
        if (!reviewLine.isBlank()) { text.append("- ").append(reviewLine).append('\n'); }
        synchronized (run.notes) {
            for (String note : run.notes) { text.append("- ").append(note).append('\n'); }
        }
        return text.toString();
    }

    private static String notesText(final Run run) {
        synchronized (run.notes) {
            return run.notes.isEmpty() ? "" : "\n\n" + run.notes.stream().map(n -> "- " + n).collect(Collectors.joining("\n"));
        }
    }

    private static JsonArray factsJson(final List<CrewText.Fact> facts, final Map<String, Rank> ranking) {
        JsonArrayBuilder array = Json.createArrayBuilder();
        for (CrewText.Fact fact : facts) {
            JsonObjectBuilder object = Json.createObjectBuilder().add("dependency", fact.dep().coordinates()).add("current", fact.dep().version()).add("vulnerabilities", fact.vulnerabilities())
                                           .add("verdict", fact.verdict() == CrewText.Verdict.UPDATE ? "UPDATE AVAILABLE" : fact.verdict() == CrewText.Verdict.CURRENT ? "UP TO DATE" : "UNKNOWN")
                                           .add("target", fact.target()).add("newerMajorVersionExists", fact.newMajor());
            if (!fact.ids().isEmpty()) { object.add("exampleIds", fact.ids()); }
            Rank rank = ranking.get(fact.dep().line());
            if (rank != null) { object.add("severity", rank.severity()).add("securityNote", rank.why()); }
            array.add(object);
        }
        return array.build();
    }

    private static JsonArray planJson(final List<Entry> plan) {
        JsonArrayBuilder array = Json.createArrayBuilder();
        for (Entry entry : plan) {
            array.add(Json.createObjectBuilder().add("dependency", entry.fact().dep().coordinates()).add("from", entry.fact().dep().version()).add("to", entry.fact().target())
                          .add("priority", entry.priority()).add("reason", entry.reason()));
        }
        return array.build();
    }


    // ---- helpers ----------------------------------------------------------------------------------------------------------------------------------------------------

    /** Asks an agent for a JSON reply, and once more with a reminder if it was not usable. Null if both replies were not. */
    private JsonValue askJson(final Run run, final CrewAgent agent, final String task, final CrewListener crew) {
        for (int attempt = 1; attempt <= 2; attempt++) {
            String           text  = attempt == 1 ? task : task + "\n\nYour previous reply was not valid JSON in the requested shape. Reply with the JSON object only, no other text.";
            AgentLoop.Answer reply = run.exec(agent, text, crew);
            JsonValue        json  = parseJson(reply.text());
            if (json != null) { return json; }
            crew.note(agent.id(), "correct", "The reply was not usable JSON" + (attempt == 1 ? ", asking once more." : "."));
            stop(crew);
        }
        return null;
    }

    private static JsonValue parseJson(final String text) {
        String json = CrewText.sliceJson(text);
        if (json == null) { return null; }
        try (JsonReader reader = Json.createReader(new StringReader(json))) {
            return reader.read();
        } catch (JsonException | IllegalStateException e) {
            return null;
        }
    }

    /** The array in a reply: the reply itself, or the array under {@code key}. */
    private static JsonArray arrayOf(final JsonValue value, final String key) {
        if (value instanceof JsonArray array) { return array; }
        if (value instanceof JsonObject object && object.get(key) instanceof JsonArray inner) { return inner; }
        return null;
    }

    private static void stop(final CrewListener crew) {
        if (!crew.continueRunning()) { throw new IllegalStateException("Stopped: the client is gone."); }
    }

    private static String clean(final String text) {
        return text.replaceAll("\\s+", " ").strip();
    }

    /** Text for a markdown table cell. */
    private static String cell(final String text) {
        return text.replace('|', '/').replaceAll("\\s+", " ").strip();
    }
}
