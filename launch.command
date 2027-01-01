#!/bin/bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
cd "$SCRIPT_DIR"

LLM_BASE_URL="${LLM_BASE_URL:-http://localhost:1234}"
LLM_MODEL="${LLM_MODEL:-google/gemma-4-12b-qat}"
JAR="$SCRIPT_DIR/backend/target/agentica-backend-1.0-SNAPSHOT.jar"
JAVA_BIN="java"
if [[ -x "$SCRIPT_DIR/backend/target/customjre/bin/java" ]]; then
    JAVA_BIN="$SCRIPT_DIR/backend/target/customjre/bin/java"
elif [[ -n "${JAVA_HOME:-}" && -x "$JAVA_HOME/bin/java" ]]; then
    JAVA_BIN="$JAVA_HOME/bin/java"
else
    JAVA_BIN="$(command -v java || true)"
fi

unset JAVA_TOOL_OPTIONS _JAVA_OPTIONS JDK_JAVA_OPTIONS CLASSPATH LD_PRELOAD LD_LIBRARY_PATH 2>/dev/null || true
while IFS= read -r dyld_var; do
    [[ -n "$dyld_var" ]] && unset "$dyld_var" 2>/dev/null || true
done < <(env | sed -n 's/^\(DYLD_[A-Za-z0-9_]*\)=.*/\1/p')

export LLM_BASE_URL LLM_MODEL
export AGENTICA_UI_ROOT="$SCRIPT_DIR/ui"

if [[ ! -f "$JAR" ]]; then
    echo "ERROR: Fat-jar not found at $JAR" >&2
    echo "Build it first with:  cd backend && mvn package -DskipTests" >&2
    exit 1
fi

if [[ -z "$JAVA_BIN" ]]; then
    echo "ERROR: Java 25 was not found on PATH. Install JDK 25 or use the bundled JRE." >&2
    exit 1
fi

echo "Starting Agentica desktop..."
exec "$JAVA_BIN" -XX:+DisableAttachMechanism -cp "$JAR" agentica.DesktopLauncher
