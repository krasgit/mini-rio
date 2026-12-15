#!/usr/bin/env bash
# Plain-Java test harness -- no JUnit (no network access to fetch it, and
# the project deliberately has zero runtime dependencies). Compiles into a
# separate out-test/ directory, kept out of run.sh's classpath entirely.
set -euo pipefail
cd "$(dirname "$0")"

rm -rf out-test
mkdir -p out-test

# AgentsApp references mini.platform.Sys; use the same local stub as build.sh.
SRCPATH="rio-core/src:rio-ui/src:rio-apps/src:VisualDesigner/src:rio-server/src:rio-tests/src:vendor/corelib/src"
SOURCES=$(find rio-core/src rio-ui/src rio-apps/src VisualDesigner/src rio-server/src rio-tests/src -name "*.java")
javac -d out-test -sourcepath "$SRCPATH" $SOURCES

echo "----------------------------------------"
java -cp out-test rio.test.Tests
