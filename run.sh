#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
PORT="${1:-8099}"
# Real git repo the Git panel operates on, and root of the browsable Vfs.
# Defaults to this project's own directory.
WORKSPACE="${2:-.}"
# Optional passcode: if set, the WebSocket upgrade (and /export) require it.
# Falls back to $RIO_PASSCODE if not given as an argument. Leave both unset
# for no auth (fine for local/trusted-network use).
PASSCODE="${3:-${RIO_PASSCODE:-}}"
WS_LOG="${4:-${RIO_WS_LOG:-rio-ws.log}}"

# Load mini-compiler dist env (MINI_HOME) if not already configured.
if [ -z "${MINI_HOME:-}" ] && [ -z "${RIO_KAVA_JAR:-}" ] && [ -z "${RIO_KAVA_HOME:-}" ] && [ -z "${KAVA_HOME:-}" ]; then
  ENV_FILE="${RIO_KAVA_ENV:-}"
  if [ -n "$ENV_FILE" ] && [ -f "$ENV_FILE" ]; then
    # shellcheck disable=SC1090
    . "$ENV_FILE"
  fi
elif [ -n "${MINI_HOME:-}" ] && [ -f "${MINI_HOME}/env" ] && [ -z "${RIO_KAVA_JAR:-}" ]; then
  # shellcheck disable=SC1090
  . "$MINI_HOME/env"
fi

java -cp out rio.server.HttpServer "$PORT" rio-browser "$WORKSPACE" "$PASSCODE" "$WS_LOG"
