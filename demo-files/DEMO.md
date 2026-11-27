# Demo script (about 8 minutes)

Diagram for the slides: `dependency-doctor-flow.png` (transparent, 3840 x 2160) and the editable `dependency-doctor-flow.svg`.
Diagram for the crew part (branch `multiple-agents`): `dependency-doctor-crew-flow.png` (transparent, 3840 x 2700) and the editable `dependency-doctor-crew-flow.svg`. The first diagram still describes the single agent view.
What the model is told (system prompt, tool descriptions, JSON protocol): `PROMPTS.md`.
Files in this folder: `sample-sbom.json`, `pom-screenshot.png`, `gradle-screenshot.png`, `pom.xml`, `build.gradle.kts`, and for the crew `pom-crew-clean.xml`.
Start with `./start.sh` (Payara Micro Community 7.2026.9 or newer), open the page, and have these files ready on the desktop. All results come live from OSV.dev and Maven Central, so the exact lists can differ from run to run.

| Step | What you do | What to point out |
| --- | --- | --- |
| 1. Plain question | Click the chip **log4j + jackson** | The line above the answer says which agent works: a Jakarta Agentic AI `@Agent` (a draft spec, 1.0.0-M1; show `DoctorAgent`). Tool rows appear one by one: `vulnerabilities`, `latest_version`. Expand a row to show the raw MCP result. The tools are plain `@McpTool` methods on a CDI bean. |
| 2. A pom.xml | Drop `pom.xml` on the text box, then press Ask | The file text becomes part of the question. The model must read the coordinates itself. Note the version `${jackson.version}`: a property in the file text. Whether the model resolves it correctly is a good moment to explain why step 4 exists. |
| 3. A screenshot | Drop `pom-screenshot.png` ("Look at this screenshot and check the dependencies you can see in it.") | The badge switches to the native loop: the draft spec's model facade takes text only, so image questions use the native tool-calling loop. The local model reads the image, then calls the same tools. Nothing leaves the laptop except the OSV and Maven Central lookups. |
| 4. A Gradle file | Drop `build.gradle.kts`, or its screenshot `gradle-screenshot.png` | Same tools, different build tool. The model reads `group:artifact:version` notation. A version that comes from a variable or a version catalog (`libs.xxx`) is not visible in the file, and the question text tells the model to say so instead of guessing. |
| 5. Whole project | Drop `sample-sbom.json` (a CycloneDX file, 16 components), then Ask: "Audit this SBOM and tell me the three most urgent upgrades" | One call to `audit_sbom` checks all components in batches. The model never sees the whole file. For a real project, create it with `mvn org.cyclonedx:cyclonedx-maven-plugin:makeAggregateBom -DoutputFormat=json` (all modules) or the Gradle CycloneDX plugin. |
| 6. Optional: offline | Switch Wi-Fi off and ask something about the SBOM | The model and the MCP server are local; the OSV lookup fails with a visible error row, and the model has to say so. A good moment to talk about error handling in tools (`ToolExecutionException`). |

## Optional: the crew (branch `multiple-agents`, page `/crew`, about 4 minutes)

| Step | What you do | What to point out |
| --- | --- | --- |
| A. Four dependencies | Click the chip **four dependencies** | One lane per agent appears. The scanner lists the dependencies, then **several inspector lanes run at the same time**, each with its own `check_dependencies` call to the same MCP server. |
| B. The code has the last word | Expand a lane's notes (✎ in amber) | When a model says something the tool did not say (a made-up version, a wrong target), a note shows that code dropped or corrected it. Say it plainly: the workflow is Java, the models fill in steps. |
| C. Reviewer loop | Watch the planner and reviewer lanes | The reviewer can send the plan back once. The table at the end is made by code, and the target versions are the tool's verdicts. |
| D. Whole project | Drop `sample-sbom.json` | No scanner model is needed: the SBOM is read by code. 16 components become four inspector lanes. |
| E. A clean run | Drop `pom-crew-clean.xml` | Eight dependencies, every version written out in the file. The scanner lane ends with a green note that all eight were verified against the text, and with the default `CREW_BATCH=4` you get exactly two inspector lanes working side by side. Nothing needs correcting: this is the run to show first. |
| F. The check, on demand | Set `CREW_DEMO_INJECT=true` in `llm.env`, restart, drop `pom-crew-clean.xml` | The scanner lane shows an amber note `DEMO SWITCH, not the model`: two made-up entries were put into its list. Two more amber notes show code dropping them (a library that is not in the file, and a real dependency with the version 99.0.0). Say it plainly: these are injected, this is how the check behaves when a model slips. Switch it off again afterwards; `/api/status` shows `crewDemoInject`. |

Rehearse once with `OLLAMA_NUM_PARALLEL=3` set; without it the inspectors wait for each other. A full run takes a few minutes on a 27B model, so start it, then talk over the lanes. Keep a screen recording as a fallback.

## What to expect (not verified, check once before the talk)

- `log4j-core 2.14.1` should list the Log4Shell vulnerabilities.
- `jackson-databind 2.9.8`, `snakeyaml 1.26`, `commons-collections 3.2.1` and `commons-text 1.9` are old versions with well-known entries.
- `slf4j-api`, `jakarta.json-api`, `parsson` and `h2` in the SBOM are recent versions; whether OSV lists anything for them is for the live lookup to decide.
- A 27B local model may need two or three model requests for step 5; the page shows the count.

## Rehearse these first

0. Open `/api/status` and check that both model entries name your Qwen model. Then ask a text question and confirm the Agentic AI badge. If the agent path fails, set `AGENT_MODE=native` in `llm.env` as a fallback for the talk.
1. Run each step once with the model loaded (`start.sh` loads it in the background).
2. Note the time of step 3 (image plus tools). If it is too slow, show it last or skip it.
3. If a tool row shows an error from OSV or Maven Central, the network or a rate limit is the usual cause; try again.
