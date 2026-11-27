# What the model is told

The model sees four kinds of text. Only the first is a "prompt" in the usual sense; the others are just as important, and the demo is built so that code, not the model, decides everything that can be decided in code.

| Layer | Written where | Sent when |
| --- | --- | --- |
| 1. System prompt | `Prompts.java` | every model request |
| 2. Tool descriptions and parameter descriptions | `@McpTool` / `@McpParam` in `DependencyTools.java` | every model request (the MCP `tools/list` result) |
| 3. The question | the web page (`index.html`) builds it from what you type or drop | first request |
| 4. Tool results | the tools; two verdict lines are decided by code | after each tool call |

## 1. System prompt (both agent paths use the same text)

```text
You are a dependency doctor for Java projects. If you are given an SBOM id, call audit_sbom once with it. For two or more dependencies call check_dependencies once with all of them (one groupId:artifactId:version per line); it returns the vulnerabilities and a version verdict for each. For a single dependency call check_dependencies too. Use vulnerabilities or latest_version only for details of one entry. A version can be outdated without known vulnerabilities, so always go by the version verdict. Start from the verdict: if it says UPDATE AVAILABLE, recommend that version and never advise to stay on the current one; if it says UP TO DATE, say so. Recommend only stable releases: never a milestone, release candidate, alpha, beta or snapshot. Prefer the latest stable release of the same major line, and mention a newer major version only as a second option. Then answer with a short table (dependency, current version, problems, recommended version). Never invent vulnerabilities: use only what the tools return.
```

What each part is for:

- *"If you are given an SBOM id, call audit_sbom once with it."* The page puts `SBOM id: <id>.` in front of the question after an upload. Without "once" a small model tends to repeat the call.
- *"For two or more dependencies call check_dependencies once with all of them"* and *"always go by the version verdict"*: added after two real misses. First, for gson 2.11.0 the model saw no vulnerabilities and advised staying on 2.11.0, although 2.15.0 exists. Second, telling it to call `latest_version` for every dependency made a Gradle file with eight dependencies need sixteen single calls, and the Agentic AI path stopped at the round limit (it handles one or a few calls per model reply). One batch tool answers in one call, and the verdict line is decided by code: `UPDATE AVAILABLE: 2.11.0 -> 2.15.0 (same major line).` or `UP TO DATE within the 2.x line.`
- *"Recommend only stable releases"*: the same rule is enforced in code (the tool drops milestones, release candidates, alphas and betas), the prompt makes the answer consistent with it.
- *"Prefer the latest stable release of the same major line, and mention a newer major version only as a second option."* A major upgrade is a migration, not a patch. The tool says so when the latest release is a new major version.
- *"answer with a short table"*: gives the page something to render as a table.
- *"Never invent vulnerabilities: use only what the tools return."* The data comes from OSV.dev. The model is the narrator, not a source.

## 2. Tool descriptions

The model chooses tools from these texts. They are the Java annotations, unchanged:

- `vulnerabilities`: "Lists known vulnerabilities (OSV.dev) of one Maven artifact in one version. Returns at most 8 entries with id, aliases and summary."
- `audit_sbom`: "Checks every Maven component of an uploaded SBOM against OSV.dev. Returns the components with known vulnerabilities, most affected first (at most 15), with a few vulnerability ids each. Use the vulnerabilities tool for the details of one component and latest_version for an upgrade target."
- `check_dependencies`: "Checks several Maven dependencies in one call: for each one the known vulnerabilities (OSV.dev) and the version verdict (UPDATE AVAILABLE or UP TO DATE, stable releases only). Prefer this tool whenever there is more than one dependency. Use vulnerabilities for the details of one entry."
- `latest_version`: "Returns the latest STABLE release of a Maven artifact on Maven Central; milestones, release candidates, alphas, betas and snapshots are ignored. If the version in use is given, it also returns the latest stable release of the same major line, which is usually the safer upgrade."

The parameter names and types, and the `@McpParam(description = ...)` texts, travel with them as a JSON schema. The server builds it from the Java method signatures (that is why the build needs `-parameters`).

## 3. The question

- Typed text goes in as it is.
- After an SBOM upload: `SBOM id: <id>. ` is put in front.
- Dropping a screenshot with an empty box fills in `Look at this screenshot and check the dependencies you can see in it.`
- Dropping a pom.xml or a Gradle file with an empty box fills in `Check the dependencies in this <Maven pom.xml | Gradle build file | Gradle version catalog>. Use only the versions that are written in it; if a version comes from a variable, a property or a version catalog that is not shown, say so instead of guessing.` followed by the file text.
- Files over 30,000 characters are refused; use an SBOM for large projects. The SBOM never goes through the model: `audit_sbom` reads it from the server and checks it in batches.

## 4. Tool results

Plain text, written for the model to read: at most 8 vulnerabilities per artifact, at most 15 components for an SBOM, and the `latest_version` verdict. When a tool fails (OSV.dev unreachable, unknown artifact) it throws a `ToolExecutionException`, and its message goes back as a tool result marked as an error, so the model can say what went wrong.

## Two ways the same text reaches the model

**Native loop (used for questions with an image).** The system prompt goes in the `system` field of the Anthropic-style `/v1/messages` request, the tool list in the `tools` field, the image as an image block. The model answers with `tool_use` blocks; the results go back as `tool_result` blocks. The model's API has a real tool-calling protocol, so nothing else is needed.

**Jakarta Agentic AI agent (used for text questions).** The 1.0.0-M1 `LargeLanguageModel` takes a string and returns a string. There is no tool-calling field, so `TextAgentLoop` builds one text prompt (`%s` marks where the system prompt, the tool list as JSON and the question go):

```text
%s

You can use tools. The available tools, as JSON with their input schemas:
%s

Reply with one JSON object and nothing else, no markdown. To call a tool: {"tool": "<name>", "arguments": {<arguments>}}. To call several independent tools at once: {"tools": [{"tool": "<name>", "arguments": {...}}, ...]}. To give the final answer: {"answer": "<text>"}.
After a tool call the next message holds the tool's result. Call a tool only when it helps. Prefer one call that covers everything over many small calls.

Question: %s
```

Each tool result then goes back as `Tool result for <name>: ...` followed by `Continue: call another tool or give the final answer, as one JSON object.` The runtime keeps the conversation, so only the new message is sent each time. A reply that is not valid JSON in this shape is taken as the final answer, which is why a model that ignores the format shows up as an answer with no tool rows.

## What is prompt, what is code

| Decided by code | Left to the model |
| --- | --- |
| which versions count as stable | which tools to call, with which arguments (one `check_dependencies` call covers a whole file) |
| the newest version in the same major line, and the UPDATE AVAILABLE / UP TO DATE verdict | reading coordinates out of a pom, a Gradle file or a screenshot |
| the batch lookup of a whole SBOM | ranking the upgrades and writing the table |
| the vulnerability list (from OSV.dev) | explaining it in plain words |

The rule behind the table: if the answer can be computed, compute it in the tool and let the model report it. A 27B local model reads and explains well, but it is the least reliable place to compare version numbers.

## Changing the behaviour

- Output style (table columns, language, length): the last sentences of `Prompts.SYSTEM`.
- What a tool can do or when it is chosen: the `@McpTool` description of that tool.
- A new rule that can be checked in code (for example "never suggest a version newer than X"): put it in the tool, then mention it in one sentence of the prompt.
- Restart is needed for both; the prompt is a Java constant.

## Things to know before showing it

- [Certain] Qwen's thinking output counts against `LLM_MAX_TOKENS` (default 4096) in the native path.
- [Likely] The JSON-in-text protocol is the weaker path. If a question gets an answer without tool rows, look at the model's raw reply in `server.log` first.
- [Guessing] The prompt wording is tuned for Qwen 3.8 27B on one case (gson). Another model may need different wording.

## The crew (branch `multiple-agents`)

The crew at `/crew` uses five more system prompts, one per role, in `CrewPrompts.java`: scanner, inspector, security analyst, planner and reviewer. Each role answers with one JSON object, and code (`CrewText`, `CrewOrchestrator`) checks it: the scanner's entries must be written in the file text, the inspector's numbers are compared with the tool result read by code, the planner's target version is replaced by the tool's verdict, and the final table is made by code. The tool descriptions (layer 2 above) are the same; each role only sees the tools that its prompt names (`FilteredToolBackend`).
