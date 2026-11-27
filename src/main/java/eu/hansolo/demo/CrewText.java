package eu.hansolo.demo;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;


/**
 * The parts of the crew that are plain text handling and need no JSON or server: cleaning model replies, cutting a reply down to its JSON, checking a scanner's
 * list against the file it read, batching, and reading the tool result lines of {@code check_dependencies} back into facts. Code, not the model, has the last word on
 * these, so they live apart from the agents.
 */
final class CrewText {
    private static final Pattern THINK        = Pattern.compile("(?s)<think>.*?</think>");
    private static final Pattern LINE         = Pattern.compile("^- ([A-Za-z0-9_.\\-]+:[A-Za-z0-9_.\\-]+) (\\S+): (.*)$");
    private static final Pattern VULNS        = Pattern.compile("(\\d+) known vulnerabilities(?:, e\\.g\\. ([^;]*))?");
    private static final Pattern UPDATE       = Pattern.compile("UPDATE AVAILABLE: (\\S+) -> (\\S+) \\(same major line\\)");
    private static final Pattern LATEST       = Pattern.compile("latest stable release is (\\S+)");
    private static final Pattern SBOM_ID      = Pattern.compile("SBOM id: ([0-9a-f]{8})");

    private CrewText() {
    }


    /** One dependency as groupId:artifactId plus the version in use. */
    record Dep(String coordinates, String version) {
        /** The line format of {@code check_dependencies}. */
        String line() { return coordinates + ":" + version; }
    }

    enum Verdict { UPDATE, CURRENT, UNKNOWN }

    /** What {@code check_dependencies} said about one dependency; {@code recommended} is the version the code derives, never one the model wrote. */
    record Fact(Dep dep, int vulnerabilities, String ids, Verdict verdict, String recommended, String latest, boolean newMajor) {
        /** The version the dependency should have after the upgrade: the verdict's version, or the current one if there is nothing newer in the same major line. */
        String target() { return verdict == Verdict.UPDATE ? recommended : dep.version(); }
    }


    /** Removes the thinking block that some local models put in front of the answer. */
    static String stripThinking(final String reply) {
        if (reply == null) { return ""; }
        String text = THINK.matcher(reply).replaceAll("");
        int    end  = text.lastIndexOf("</think>");     // a reply that starts inside the block
        if (end >= 0) { text = text.substring(end + "</think>".length()); }
        return text.strip();
    }

    /** The JSON array or object in a reply, whichever starts first; markdown fences and chatter around it are dropped. Null if there is none. */
    static String sliceJson(final String reply) {
        String text  = stripThinking(reply);
        int    array = text.indexOf('[');
        int    obj   = text.indexOf('{');
        char   open;
        char   close;
        int    start;
        if (array >= 0 && (obj < 0 || array < obj)) { open = '['; close = ']'; start = array; }
        else if (obj >= 0)                           { open = '{'; close = '}'; start = obj; }
        else                                         { return null; }
        int end = text.lastIndexOf(close);
        return end > start ? text.substring(start, end + 1) : null;
    }

    /** The SBOM id the web page puts in front of a question after an upload, or null. */
    static String sbomId(final String question) {
        Matcher matcher = SBOM_ID.matcher(question == null ? "" : question);
        return matcher.find() ? matcher.group(1) : null;
    }

    /**
     * Keeps only the entries of a scanner's list that are really in the text it read: the artifactId and the version must both appear in the source. A model that
     * invents or "corrects" a version loses that entry here. Duplicates are dropped.
     *
     * @param dropped receives a note for every entry that was removed
     */
    static List<Dep> keepWritten(final List<Dep> candidates, final String source, final List<String> dropped) {
        Set<Dep> kept = new LinkedHashSet<>();
        for (Dep dep : candidates) {
            String[] parts = dep.coordinates().split(":");
            if (parts.length != 2 || !dep.coordinates().matches("[A-Za-z0-9_.\\-]+:[A-Za-z0-9_.\\-]+")) { dropped.add(dep.coordinates() + ": not a groupId:artifactId pair"); continue; }
            if (dep.version() == null || dep.version().isBlank() || dep.version().length() > 100 || dep.version().contains("$") || dep.version().contains(":")) {
                dropped.add(dep.coordinates() + ": the version is not a literal value");
                continue;
            }
            if (!source.contains(parts[1]) || !source.contains(dep.version())) { dropped.add(dep.coordinates() + ":" + dep.version() + " is not written in the file"); continue; }
            kept.add(dep);
        }
        return new ArrayList<>(kept);
    }

    static <T> List<List<T>> batches(final List<T> items, final int size) {
        List<List<T>> result = new ArrayList<>();
        int           step   = Math.max(1, size);
        for (int i = 0; i < items.size(); i += step) { result.add(items.subList(i, Math.min(items.size(), i + step))); }
        return result;
    }

    /**
     * Reads the lines of a {@code check_dependencies} result ("- group:artifact version: ...") into facts. Lines that do not match are ignored. A dependency
     * missing from the result simply has no fact: the caller must handle that.
     */
    static Map<String, Fact> parseFacts(final String toolResult) {
        Map<String, Fact> facts = new LinkedHashMap<>();
        if (toolResult == null) { return facts; }
        for (String raw : toolResult.split("\\R")) {
            Matcher line = LINE.matcher(raw.strip());
            if (!line.matches()) { continue; }
            Dep     dep  = new Dep(line.group(1), line.group(2));
            String  rest = line.group(3);
            int     count = 0;
            String  ids   = "";
            Matcher v     = VULNS.matcher(rest);
            if (v.find()) { count = Integer.parseInt(v.group(1)); ids = v.group(2) == null ? "" : v.group(2).strip(); }
            Verdict verdict     = Verdict.UNKNOWN;
            String  recommended = null;
            Matcher up          = UPDATE.matcher(rest);
            if (up.find() && up.group(1).equals(dep.version())) { verdict = Verdict.UPDATE; recommended = up.group(2); }
            else if (rest.contains("UP TO DATE"))               { verdict = Verdict.CURRENT; }
            String  latest = null;
            Matcher l      = LATEST.matcher(rest);
            if (l.find()) { latest = l.group(1).replaceAll("[;.]$", ""); }
            facts.put(dep.line(), new Fact(dep, count, ids, verdict, recommended, latest, rest.contains("new major version")));
        }
        return facts;
    }
}
