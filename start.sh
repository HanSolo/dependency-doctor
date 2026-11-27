#!/bin/bash
# Starts the whole demo on a Mac: checks Java and Maven, prepares llm.env, starts Ollama and loads the model,
# builds the WAR when the sources changed, starts Payara Micro and opens the browser.
# Usage: ./start.sh            (stop with Ctrl-C)
# Optional: PAYARA_MICRO_JAR=/path/to/payara-micro.jar ./start.sh   (or PAYARA_HOME, a folder with the jar or the jar itself)      PORT=8080
set -euo pipefail
cd "$(dirname "$0")"

PORT="${PORT:-8080}"
WAR="target/dependency-doctor.war"

say()  { printf '\033[1m==>\033[0m %s\n' "$*"; }
fail() { printf '\033[31mError:\033[0m %s\n' "$*" >&2; exit 1; }
warn() { printf '\033[33mWarning:\033[0m %s\n' "$*" >&2; }

# ---- Java 21 or newer (macOS keeps several JDKs side by side) ----
if JH="$(/usr/libexec/java_home -v 21+ 2>/dev/null)"; then export JAVA_HOME="$JH"; fi
command -v java >/dev/null 2>&1 || fail "Java 21 or newer was not found."
JAVA_MAJOR="$(java -version 2>&1 | sed -n '1s/.*version "\([0-9]*\).*/\1/p')"
[ "${JAVA_MAJOR:-0}" -ge 21 ] || fail "Java 21 or newer is needed, found ${JAVA_MAJOR:-none}."
command -v mvn >/dev/null 2>&1 || fail "Maven was not found (brew install maven)."

# ---- llm.env: created from the template the first time ----
if [ ! -f llm.env ]; then
  cp llm.env.example llm.env
  say "Created llm.env from llm.env.example. Check provider, model and key in it, then run ./start.sh again."
  exit 0
fi
setting() { sed -n "s/^$1=//p" llm.env | tail -n 1 | tr -d '\r'; }
PROVIDER="$(setting LLM_PROVIDER | tr '[:upper:]' '[:lower:]')"
MODEL="$(setting LLM_MODEL)"
BASE_URL="$(setting LLM_BASE_URL)"
[ -n "$MODEL" ] || fail "LLM_MODEL is not set in llm.env."

# ---- Ollama: running, model present, model loaded into memory ----
if [ "${PROVIDER:-ollama}" = "ollama" ]; then
  OLLAMA_URL="${BASE_URL:-http://localhost:11434}"
  OLLAMA_URL="${OLLAMA_URL//host.docker.internal/localhost}"      # that name only works inside Docker
  if ! curl -s -m 2 "$OLLAMA_URL/api/tags" >/dev/null 2>&1; then
    say "Ollama is not running, starting it ..."
    if [ -d /Applications/Ollama.app ]; then open -a Ollama
    elif command -v ollama >/dev/null 2>&1; then (nohup ollama serve >/tmp/ollama-serve.log 2>&1 &)
    else fail "Ollama was not found. Install it from https://ollama.com or change llm.env."; fi
    for _ in $(seq 1 30); do curl -s -m 2 "$OLLAMA_URL/api/tags" >/dev/null 2>&1 && break; sleep 1; done
    curl -s -m 2 "$OLLAMA_URL/api/tags" >/dev/null 2>&1 || fail "Ollama did not answer at $OLLAMA_URL."
  fi
  if ! curl -s -m 5 "$OLLAMA_URL/api/tags" | grep -q "\"$MODEL\""; then
    say "Model $MODEL is not available locally, pulling it (this can take a while) ..."
    command -v ollama >/dev/null 2>&1 || fail "Pull the model $MODEL in Ollama first."
    ollama pull "$MODEL"
  fi
  say "Loading $MODEL into memory in the background (keeps it for 2 hours) ..."
  (curl -s -m 600 "$OLLAMA_URL/api/generate" -d "{\"model\":\"$MODEL\",\"keep_alive\":\"2h\"}" >/dev/null 2>&1 &)
fi

# ---- The same model for the Jakarta Agentic AI runtime (it reads MicroProfile Config keys payara.agentic.llm.*) ----
case "${PROVIDER:-ollama}" in
  ollama)
    export PAYARA_AGENTIC_LLM_PROVIDER=ollama
    export PAYARA_AGENTIC_LLM_MODEL="$MODEL"
    export PAYARA_AGENTIC_LLM_OLLAMA_BASE_URL="${OLLAMA_URL:-http://localhost:11434}" ;;
  anthropic)
    export PAYARA_AGENTIC_LLM_PROVIDER=anthropic
    export PAYARA_AGENTIC_LLM_MODEL="$MODEL"
    [ -n "$BASE_URL" ] && export PAYARA_AGENTIC_LLM_ANTHROPIC_BASE_URL="$BASE_URL"
    export ANTHROPIC_API_KEY="$(setting LLM_API_KEY)" ;;
esac
export MCP_CLIENT_SELF_URL="http://localhost:$PORT/mcp"

# ---- Payara Micro jar ----
JAR="${PAYARA_MICRO_JAR:-}"
# PAYARA_HOME may be the jar itself or the folder that holds it (also one level down). It wins over the search below, so an old jar in ~ is not picked by accident.
if [ -z "$JAR" ] && [ -n "${PAYARA_HOME:-}" ]; then
  if [ -f "$PAYARA_HOME" ]; then
    JAR="$PAYARA_HOME"
  else
    for candidate in "$PAYARA_HOME"/payara-micro*.jar "$PAYARA_HOME"/*/payara-micro*.jar; do
      [ -f "$candidate" ] && JAR="$candidate" && break
    done
  fi
  [ -n "$JAR" ] || warn "PAYARA_HOME is set ($PAYARA_HOME) but holds no payara-micro*.jar; searching other places."
fi
if [ -z "$JAR" ]; then
  for candidate in ./payara-micro*.jar "$HOME"/Downloads/payara-micro*.jar "$HOME"/payara-micro*.jar; do
    [ -f "$candidate" ] && JAR="$candidate" && break
  done
fi
[ -n "$JAR" ] && [ -f "$JAR" ] || fail "Payara Micro 7 was not found. Put payara-micro-<version>.jar next to this script, or set PAYARA_MICRO_JAR=/path/to/it."
# The Jakarta Agentic AI preview is in Payara Community 7.2026.9 or newer (Micro included). The file name carries the version, for example payara-micro-7.2026.9.jar.
V="$(basename "$JAR" | sed -n 's/.*\(7\.[0-9][0-9][0-9][0-9]\.[0-9][0-9]*\).*/\1/p')"
if [ -n "$V" ]; then
  IFS=. read -r _ V_YEAR V_MONTH <<EOF
$V
EOF
  if [ "$V_YEAR" -lt 2026 ] || { [ "$V_YEAR" -eq 2026 ] && [ "$V_MONTH" -lt 9 ]; }; then
    warn "$V is older than Payara Community 7.2026.9: the Jakarta Agentic AI runtime is probably missing and the WAR may not deploy. Use AGENT_MODE=native only with a WAR built without the agent."
  fi
else
  case "$(basename "$JAR")" in *enterprise*) warn "$(basename "$JAR") is an Enterprise build; the Agentic AI preview is documented for Community 7.2026.9 or newer." ;; esac
  warn "Cannot read the Payara version from the file name $(basename "$JAR"). Jakarta Agentic AI needs Payara Community 7.2026.9 or newer (Micro included)."
fi

# ---- Build when the WAR is missing or older than the sources ----
if [ ! -f "$WAR" ] || [ -n "$(find src pom.xml -newer "$WAR" -type f 2>/dev/null | head -n 1)" ]; then
  say "Building ..."
  mvn -q clean package
fi
[ -f "$WAR" ] || fail "The build did not produce $WAR."

# ---- Open the browser as soon as the page answers ----
(for _ in $(seq 1 120); do
   if curl -s -m 2 -o /dev/null "http://localhost:$PORT/"; then open "http://localhost:$PORT/"; exit 0; fi
   sleep 1
 done) &

say "Starting Payara Micro on port $PORT (Ctrl-C stops everything) ..."
exec java -jar "$JAR" --nocluster --port "$PORT" --deploy "$WAR"
