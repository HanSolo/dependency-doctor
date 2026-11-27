# dependency-doctor

One WAR on Payara Micro 7 (Jakarta EE 11) that is both an MCP server and an MCP client:

- **Server** (`/mcp`, `jakarta-mcp-server`): four `@McpTool` methods in `DependencyTools`: `check_dependencies` (several dependencies in one call: vulnerabilities plus a version verdict), `vulnerabilities` and `audit_sbom` (OSV.dev) and `latest_version` (the version list on Maven Central; only stable releases, plus the latest of the current major line). Both public APIs need no key.
- **Client / agent** (`POST /api/ask`, `mcp-jakarta-client-cdi`): `@Inject @McpConnection("self") McpClient` gives the agent its tools. Two agents share them (see "Agent modes").

Not compiled or run when it was written (including the SBOM part). First steps: `mvn clean package` and check the two `mcp-*` coordinates in `pom.xml` against Maven Central.

## Agent modes: Jakarta Agentic AI and a native loop

| Question | Agent | Why |
| --- | --- | --- |
| text (default) | `DoctorAgent`, an `@Agent` of **Jakarta Agentic AI 1.0.0-M1** (`@Trigger`, `@Action`, `@HandleException`, `@Outcome`) | shows the spec; the runtime injects the `LargeLanguageModel` |
| with an image | native loop (`AgentLoop`) against `/v1/messages` | the 1.0.0-M1 `LargeLanguageModel` takes text only |

The page shows which agent answered. Tool calls in the spec path travel as JSON in the text (`TextAgentLoop`), because the facade has no tool-calling API. `AGENT_MODE` in `llm.env` overrides the choice: `auto` (default), `spec` (always the agent; image questions get HTTP 400) or `native` (always the native loop). `GET /api/status` shows the mode and the model both paths are configured with.

Requirements and caveats:

- Jakarta Agentic AI 1.0.0-M1 is a **draft**, not part of the Jakarta EE platform or any profile. The runtime comes with **Payara Community 7.2026.9 or newer**, Payara Micro included. `start.sh` warns if the jar name shows an older version. Without the agentic API at runtime the WAR may fail to deploy.
- The spec path reads its model from MicroProfile Config (`payara.agentic.llm.*`, defaults in `microprofile-config.properties`); `start.sh` sets them from `llm.env`. The native path reads `llm.env` directly.
- Not verified here: that Payara's runtime accepts an event fired from a worker thread, the exact coordinates and package names of the API, and whether Qwen's thinking output disturbs the JSON replies.

## Multi-agent crew (branch `multiple-agents`)

Open **http://localhost:8080/crew**. Instead of one agent that does everything, a crew of agents with their own system prompts and their own tools shares the same local model and the same MCP server. The workflow is fixed in Java (`CrewOrchestrator`); the models only fill in the steps, and code checks what they say. Agents never talk to each other, they only get the text the orchestrator hands them.

| Step | Agent | Tools (of the MCP server) | What code checks |
| --- | --- | --- | --- |
| 1 | Scanner | none | every entry must be written in the file text (artifactId and version), otherwise it is dropped. For an SBOM the list is read by code, no model |
| 2 | Inspector 1..N, **in parallel**, `CREW_BATCH` dependencies each (default 4) | `check_dependencies` | the facts are read from the tool result by code; where the model's JSON differs, the tool wins and the lane shows a note |
| 3 | Security analyst, for the 4 most affected dependencies | `vulnerabilities` | severity must be one of critical, high, medium, low; ratings for dependencies nobody asked about are ignored |
| 4 | Upgrade planner and reviewer, at most `CREW_REVIEW_ROUNDS` corrections (default 1) | none | the target version is always the tool's verdict; after the loop, code enforces the reviewer's rules on the final table |

The flow diagram for the slides is `demo-files/dependency-doctor-crew-flow.svg` (and `.png`). The page shows one lane per agent (tool calls, notes by code, the raw reply) and the final table. Events come from `POST /api/crew/stream` (server-sent events, every event has an `agent` field). `/api/ask` and the single agent view are unchanged; switch back with `git checkout main`.

### What happens on a click

1. The page sends `POST /api/crew/stream` with `{"question": ...}` (after an SBOM upload the question starts with `SBOM id: <id>.`). `CrewResource` hands the work to the container's managed executor and returns; from then on everything arrives as server-sent events. Several agents run at the same time, so every event except `phase` carries the `agent` it belongs to, and the page uses it to pick the lane.
2. `phase` "1 · Scanner", then `agentstart` for `scanner`. With an SBOM the scanner is plain code: one `agentdone` with the number of components and no model request. Otherwise the model is asked (`model` with the round), and `agentdone` carries its raw JSON reply. Then come `note` events: `correct` for every entry code dropped because it is not written in the text, `check` for the number that was verified. An unusable reply gets one more try (a `note`, then another `agentstart`).
3. `phase` "2 · N inspectors check in parallel". N `agentstart` events arrive almost at once (`inspector-1` to `inspector-N`, `CREW_BATCH` dependencies each). Each lane then goes through `model` (round 1), `toolcall` `check_dependencies`, `toolresult`, `model` (round 2) and `agentdone`; the events of the lanes interleave. After `agentdone` come the `note` events: `check` if the model's JSON matched the tool result, `correct` for every difference (code used the tool). An inspector that fails sends `agentfailed`; the others carry on, and its dependencies are listed as not checked in the answer.
4. `phase` "3 · Security analyst" and a lane `security`: `toolcall` `vulnerabilities` once per dependency (the four with the most findings), `agentdone`, then `note` events for ratings that code replaced or ignored. Without any vulnerability the phase says so and there is no lane.
5. `phase` "4 · Planner and reviewer": lanes `planner` and `reviewer`, each with `agentstart`, `model` and `agentdone`; a `note` on the planner lane when code replaced a target version. If the reviewer rejects the plan, both lanes run again (at most `CREW_REVIEW_ROUNDS` times). After the loop code enforces the reviewer's rules on the final plan and reports every change as a `note` on the reviewer lane.
6. The last event is `answer` (`answer` as markdown with the table and the bullet notes, `rounds`, `truncated`, `toolCalls`, `mode: "crew"`), or `error` if the run could not finish. If the browser goes away, the run stops before the next step.

Notes:

- Files: `CrewOrchestrator` (workflow), `CrewAgent` (one role: prompt, tools, round limit, on top of `AgentLoop`), `CrewPrompts`, `CrewText` (plain-Java checks), `FilteredToolBackend` (an agent only sees its tools), `CrewResource` (SSE), `ui/crew.html`. `Llm` got a variant of `complete` with its own system prompt per call; `AgentLoop` takes it as an optional constructor argument.
- The crew uses the native tool-calling loop (`/v1/messages` with `tools`), not the draft Jakarta Agentic AI agent: roles with their own prompts and tool subsets are easier there, and the loop is already used for image questions. A crew run therefore does not depend on the Agentic AI runtime.
- A run is about 8 to 15 model requests. The parallel inspectors only help if Ollama serves requests at the same time: set `OLLAMA_NUM_PARALLEL=3` (or more) before `ollama serve`, and check that the memory still fits (each parallel request needs its own context). Otherwise the lanes run side by side but the model answers one after the other.
- Tool calls are serialised through one lock, because it is not known whether `McpClient` can be used from several threads. They are short compared to the model requests.
- `CREW_BATCH` and `CREW_REVIEW_ROUNDS` are read like the other settings (environment, system property, `llm.env`). At most 24 dependencies are checked per run.
- `CREW_DEMO_INJECT=true` is a demo switch (default off): the scanner's list gets two made-up entries (a library that is not in the file, and a real dependency with the version 99.0.0), and code drops them. The scanner lane says `DEMO SWITCH, not the model`, and so does the answer. It is for showing the check when the model does everything right; say so in the talk. `GET /api/status` shows whether it is on. It only affects text input; with an SBOM there is no scanner model.
- Not compiled against the real Jakarta and MCP libraries when it was written: the new classes were compiled and run against minimal stand-ins of the JSON-P, JAX-RS and MCP client APIs, with a scripted fake model server. First steps on your machine: `mvn clean package`, then `/crew` with the sample pom.xml. Not verified: that `/crew` does not clash with a path of `McpResource` (the page is a method of `UiResource`), that the managed executor serves four threads at once, and how Qwen answers with its thinking output (stripped by `CrewText.stripThinking`).

## Run (macOS)

```bash
./start.sh
```

The script checks Java 21+ and Maven, creates `llm.env` from the template on the first run (edit it, then run the script again), starts Ollama if needed, pulls the model if it is missing, loads it into memory in the background, builds the WAR when the sources changed, starts Payara Micro and opens the browser. It looks for `payara-micro*.jar` next to itself, then in `~/Downloads` and `~`; otherwise set `PAYARA_MICRO_JAR=/path/to/payara-micro.jar`. Stop it with Ctrl-C. Change the port with `PORT=9090 ./start.sh`; then `mcp.client.self.url` in `microprofile-config.properties` must match.

By hand: `mvn clean package`, `cp llm.env.example llm.env`, then `java -jar payara-micro-7.x.jar --deploy target/dependency-doctor.war` from this folder, so that `llm.env` is found.

Settings are looked up as environment variable, then system property, then `llm.env` (another path: `LLM_ENV_FILE`). Providers: `ollama` and `anthropic`, both through the Anthropic Messages API (`/v1/messages`); `openai` is not implemented. Outside Docker use `http://localhost:11434` as `LLM_BASE_URL`; `host.docker.internal` only works inside a container. `llm.env` is in `.gitignore`.

Open **http://localhost:8080/** for the web page: type a question, or drop an SBOM (`.json`), a screenshot (image), a `pom.xml` or a `build.gradle(.kts)` / `libs.versions.toml`. Every MCP tool call appears live while the model works (`POST /api/ask/stream`, server-sent events); the answer is shown as formatted text at the end, and each call can be expanded. `POST /api/ask` still returns everything at once.

Check the server alone (needs the 2026-07-28 headers, see the server README):

```bash
curl -s http://localhost:8080/mcp -H 'Content-Type: application/json' -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2026-07-28' -H 'Mcp-Method: tools/list' \
  -d '{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}}}'
```

Ask the agent:

```bash
curl -s localhost:8080/api/ask -H 'Content-Type: application/json' \
  -d '{"question":"Check org.apache.logging.log4j:log4j-core 2.14.1 and com.fasterxml.jackson.core:jackson-databind 2.9.8"}'
```

With a screenshot (stack trace, pom.xml in an IDE):

```bash
IMG=$(base64 -w0 shot.png)   # macOS: base64 -i shot.png
curl -s localhost:8080/api/ask -H 'Content-Type: application/json' \
  -d "{\"question\":\"Check the dependencies in this screenshot\",\"mediaType\":\"image/png\",\"image\":\"$IMG\"}"
```

## Whole projects: multi-module Maven and Gradle through an SBOM

The model never reads build files. A CycloneDX SBOM (JSON) lists every resolved dependency, parents, BOMs, properties and version catalogs already applied. Upload it once, then ask about its id; the tool `audit_sbom` checks all components against OSV.dev in batches and returns only the worst ones.

```bash
# Maven, all modules in one SBOM (run in the root project)
mvn org.cyclonedx:cyclonedx-maven-plugin:makeAggregateBom -DoutputFormat=json     # target/bom.json

# Gradle: add the plugin id org.cyclonedx.bom to the build (or an init script), then
gradle cyclonedxBom                                                                # the output folder depends on the plugin version

curl -s localhost:8080/api/sbom -H 'Content-Type: application/json' --data-binary @target/bom.json
# {"id":"3f9a1c2e","components":212}

curl -s localhost:8080/api/ask -H 'Content-Type: application/json' \
  -d '{"question":"Audit SBOM 3f9a1c2e and tell me the three most urgent upgrades"}'
```

The plugin and task names are from memory: check them against the CycloneDX documentation. Only Maven coordinates are used (`pkg:maven/...`); other component types in the file are ignored. SBOMs are held in memory (the last 20, up to 5000 components each) and are lost on restart.

## Demo files

`demo-files/PROMPTS.md` explains the prompts the model gets and what the code decides for it.

`demo-files/` has a sample SBOM (16 components, several with well-known vulnerabilities), a sample `pom.xml` and `build.gradle.kts`, two screenshots (a Maven `<dependencies>` block and a Gradle `build.gradle.kts`) and `DEMO.md`, a step-by-step script with what to point out.

## Things to check first

0. Deployment: does the WAR start on your Payara Micro (7.2026.9+)? Open `/api/status`, then ask a text question and check that the badge says Jakarta Agentic AI.
1. The model: does Ollama's `/v1/messages` accept images together with tools for `qwen3.8:27b`? Test the screenshot call before the talk.
2. Latency of one full round (try thinking off if your Ollama version lets you).
3. `AGENT_MAX_ROUNDS` (default 8) is enough for about three or four dependencies; raise it for larger poms.
4. Authentication is off (server default); do not expose port 8080.
