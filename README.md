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
