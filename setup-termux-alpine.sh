#!/bin/sh
# setup-termux-alpine.sh - build and run mini-rio natively on Android Termux
# running Alpine (proot-distro), on the phone's own arm64 CPU. No Docker, no
# QEMU, no cross-compile: Termux/Alpine is already aarch64 + musl, so this builds
# everything with the native musl toolchain.
#
#   sh ./setup-termux-alpine.sh deps     apk-install the build + run packages
#   sh ./setup-termux-alpine.sh build    build libkava + corelib + mini-rio (musl)
#   sh ./setup-termux-alpine.sh run      build if needed, then start the server
#   sh ./setup-termux-alpine.sh all      deps + build + run (default)
#
# KAVA_HOME points to a Kava dist; KAVA_SRC points to a Kava source checkout
# providing corelib/ and runtime-native/ for the musl build.
#
# Why the Docker image won't just run here: the Docker build cross-compiles / runs
# under QEMU and links with specific flags; Termux/Alpine under proot is native but
# has its own quirks. The two concrete link issues are handled below:
#   * exceptions need libgcc's _Unwind_* symbols  -> install `libgcc`; link dynamic
#     (NOT --static: Alpine ships no static libgcc_eh.a, so a static link fails with
#     "undefined reference to _Unwind_*").
#   * the build needs gcc + musl-dev + binutils (startfiles, ar) and a JDK 17.
set -eu

HERE=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
KAVA_SRC="${KAVA_SRC:-}"
TRIPLE="$(uname -m)-linux-gnu"          # aarch64-linux-gnu on an arm64 phone
PREFIX="${KAVA_HOME:-}"
JAR="$PREFIX/bin/mini-compiler-all.jar"
PORT="${PORT:-8099}"
CMD="${1:-all}"

java_bin() {
    if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/java" ]; then
        echo "$JAVA_HOME/bin/java"; return
    fi
    for d in /usr/lib/jvm/*/bin/java /usr/lib/jvm/java-17-openjdk/bin/java; do
        [ -x "$d" ] && { echo "$d"; return; }
    done
    command -v java 2>/dev/null || { echo "no java; run '$0 deps'" >&2; exit 1; }
}

do_deps() {
    echo "== installing Alpine packages (needs root in the proot) =="
    # openjdk17: runs the Kava compiler. gcc/musl-dev/binutils: the native musl
    # link + ar. make: the C runtime. libgcc: libgcc_s.so.1 (_Unwind_*). git: GitApp.
    apk add --no-cache openjdk17 gcc musl-dev binutils make libgcc git curl \
        || { echo "apk failed — are you root in the Alpine proot?" >&2; exit 1; }
}

do_build() {
    JAVA=$(java_bin)
    [ -n "$PREFIX" ] || { echo "set KAVA_HOME to a Kava dist" >&2; exit 1; }
    [ -f "$JAR" ] || { echo "missing $JAR — build a Kava dist with 'sh scripts/mini-mvn install --to dist'" >&2; exit 1; }
    [ -n "$KAVA_SRC" ] || { echo "set KAVA_SRC to a Kava source checkout" >&2; exit 1; }
    [ -d "$KAVA_SRC/runtime-native" ] || { echo "no runtime-native in KAVA_SRC" >&2; exit 1; }
    [ -d "$KAVA_SRC/corelib/src" ] || { echo "no corelib/src in KAVA_SRC" >&2; exit 1; }
    mkdir -p "$PREFIX/lib/$TRIPLE"

    # If `mini-mvn install` already staged the native libs into the prefix (the normal
    # case after step 3 of the README), reuse them. Only build them here when missing.
    if [ ! -f "$PREFIX/lib/$TRIPLE/libkava.a" ]; then
        echo "== 1/3 native musl C runtime (libkava.a) =="
        make -C "$KAVA_SRC/runtime-native" TARGET="$TRIPLE"
        cp "$KAVA_SRC/out/$TRIPLE/libmini_runtime.a" "$PREFIX/lib/$TRIPLE/libkava.a"
    else
        echo "== 1/3 libkava.a already present in prefix — reusing =="
    fi

    if [ ! -f "$PREFIX/lib/$TRIPLE/libmini_core.a" ]; then
        echo "== 2/3 corelib (libmini_core.a) =="
        obj=$(mktemp -d)
        CL="$PREFIX/corelib"; [ -d "$CL" ] || CL="$KAVA_SRC/corelib/src"
        SRC=$(find "$CL" -name '*.java')
        # shellcheck disable=SC2086
        "$JAVA" -jar "$JAR" --emit lib --target aarch64 --corelib "$CL" -d "$obj" $SRC
        ar rcs "$PREFIX/lib/$TRIPLE/libmini_core.a" $(find "$obj" -name '*.o')
        rm -rf "$obj"
    else
        echo "== 2/3 libmini_core.a already present in prefix — reusing =="
    fi

    echo "== 3/3 mini-rio (native musl aarch64 binary) =="
    cd "$HERE"
    SP="rio-core/src:rio-ui/src:rio-apps/src:rio-server/src"
    SRC=$(find rio-core/src rio-ui/src rio-apps/src rio-server/src -name '*.java')
    rm -rf out; mkdir -p out
    # --cc gcc: link with Termux/Alpine's native musl gcc (dynamic, not --static).
    # shellcheck disable=SC2086
    "$JAVA" -jar "$JAR" --prefix "$PREFIX" --target aarch64 --cc gcc \
        --main rio.server.HttpServer -sourcepath "$SP" -d out $SRC
    [ -f out/HttpServer ] && mv out/HttpServer out/rio-server
    echo "built -> $HERE/out/rio-server"
    ldd out/rio-server 2>/dev/null | grep -q ld-musl && echo "(musl-linked)" || true
}

do_run() {
    [ -x "$HERE/out/rio-server" ] || do_build
    cd "$HERE"
    echo "== starting on http://localhost:$PORT (Ctrl+C to stop) =="
    exec ./out/rio-server -- "$PORT" rio-browser .
}

case "$CMD" in
    deps)  do_deps ;;
    build) do_build ;;
    run)   do_run ;;
    all)   do_deps; do_build; do_run ;;
    *) echo "usage: $0 [deps|build|run|all]" >&2; exit 2 ;;
esac
