#!/usr/bin/env bash
# Compiles the designer against the sibling mini-rio modules (no copies).
set -euo pipefail
cd "$(dirname "$0")"
rm -rf out && mkdir -p out
SRCPATH="src:../rio-core/src:../rio-ui/src:../rio-apps/src:../vendor/corelib/src"
javac -d out -sourcepath "$SRCPATH" $(find src -name '*.java')
echo "build ok -> out/"
