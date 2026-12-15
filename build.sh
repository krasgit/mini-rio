#!/usr/bin/env bash
# Compiles rio-core + rio-apps + rio-server with plain javac.
# No Maven, no external dependencies -- guaranteed to work offline
# with any JDK 11+ on the PATH.
set -euo pipefail
cd "$(dirname "$0")"

rm -rf out
mkdir -p out

# AgentsApp references mini.platform.Sys for GC observability. The JVM build
# uses the local concrete stub in vendor/corelib/src; native builds use the
# corelib shipped by the external Kava distribution instead.
SRCPATH="rio-core/src:rio-ui/src:rio-apps/src:VisualDesigner/src:rio-server/src:vendor/corelib/src"
SOURCES=$(find rio-core/src rio-ui/src rio-apps/src VisualDesigner/src rio-server/src -name "*.java")
javac -d out -sourcepath "$SRCPATH" $SOURCES

# gdb helper loaded by the debugger (DebuggerView passes it with gdb's -x).
cp rio-apps/src/rio/apps/rio_gdb.py out/rio_gdb.py

echo "build ok -> out/"
echo "run with: ./run.sh [port]"
