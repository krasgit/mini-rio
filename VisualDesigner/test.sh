#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
rm -rf out-test && mkdir -p out-test
SRCPATH="src:test:../rio-core/src:../rio-ui/src:../rio-apps/src:../vendor/corelib/src"
javac -d out-test -sourcepath "$SRCPATH" $(find src test -name '*.java')
java -cp out-test rio.designer.DesignerTests
