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
java -cp out rio.server.HttpServer "$PORT" rio-browser "$WORKSPACE" "$PASSCODE" "$WS_LOG"
