#!/usr/bin/env bash
set -euo pipefail

# ── Configuration ──────────────────────────────────────────────
LLM_BASE_URL="${LLM_BASE_URL:-http://localhost:1234}"
LLM_MODEL="${LLM_MODEL:-mistralai/ministral-3-14b-reasoning}"
# Random per-launch token unless the user explicitly set AGENTICA_TOKEN.
if [[ -z "${AGENTICA_TOKEN:-}" ]]; then
    AGENTICA_TOKEN="$(openssl rand -hex 16 2>/dev/null || head -c 16 /dev/urandom | od -An -tx1 | tr -d ' \n')"
fi
AGENTICA_PORT="${AGENTICA_PORT:-8080}"

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
JAR="$SCRIPT_DIR/backend/target/agentica-backend-1.0-SNAPSHOT.jar"
CUSTOM_JRE_JAVA="$SCRIPT_DIR/backend/target/customjre/bin/java"
JAVA_BIN="java"
if [[ -x "$CUSTOM_JRE_JAVA" ]]; then
    JAVA_BIN="$CUSTOM_JRE_JAVA"
else
    JAVA_BIN="$(command -v java)"
fi
# Drop JVM-control variables so inherited environment cannot inject agents,
# libraries, or classpath entries into the production launcher.
unset JAVA_TOOL_OPTIONS _JAVA_OPTIONS JDK_JAVA_OPTIONS CLASSPATH LD_PRELOAD LD_LIBRARY_PATH 2>/dev/null || true
while IFS= read -r dyld_var; do
    [[ -n "$dyld_var" ]] && unset "$dyld_var" 2>/dev/null || true
done < <(env | sed -n 's/^\(DYLD_[A-Za-z0-9_]*\)=.*/\1/p')
export AGENTICA_UI_ROOT="$SCRIPT_DIR/ui"
# ────────────────────────────────────────────────────────────────

if [[ ! -f "$JAR" ]]; then
    echo "ERROR: Fat-jar not found at $JAR"
    echo "Build it first with:  cd backend && mvn package -DskipTests"
    exit 1
fi

export LLM_BASE_URL LLM_MODEL AGENTICA_TOKEN AGENTICA_PORT

echo "Starting Agentica backend with: $JAVA_BIN"
echo "Open your browser at: http://localhost:${AGENTICA_PORT}/#token=${AGENTICA_TOKEN}"
echo "Press Ctrl+C to stop."
echo

exec "$JAVA_BIN" -XX:+DisableAttachMechanism -Djava.awt.headless=true -jar "$JAR"
