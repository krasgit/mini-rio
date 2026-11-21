#!/bin/sh
# docker-alpine-aarch64-musl.sh - build mini-rio as a GENUINE
# aarch64-alpine-linux-musl binary, entirely inside Alpine arm64 with the native
# musl toolchain, and (by default) smoke-test that the container serves HTTP.
#
# Unlike docker-alpine-aarch64.sh (static glibc, built on the host), everything
# here — the C runtime, the corelib and mini-rio — is compiled with Alpine's own
# musl gcc, so `ldd` shows ld-musl.
#
#   sh ./docker-alpine-aarch64-musl.sh build   build the musl arm64 image
#   sh ./docker-alpine-aarch64-musl.sh test    build, then run and probe HTTP (default)
#   sh ./docker-alpine-aarch64-musl.sh run     build, then run in the foreground
#
# KAVA_HOME points to a Kava dist; KAVA_SRC points to a Kava source checkout
# providing rules/, corelib/ and runtime-native/ for the musl build context.
#
# arm64-on-x86_64 needs QEMU binfmt with the F flag (one-time):
#   docker run --privileged --rm tonistiigi/binfmt --install arm64
set -eu

HERE=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
KAVA_SRC="${KAVA_SRC:-}"
IMAGE="mini-rio:alpine-musl"
PORT="${PORT:-8099}"
CMD="${1:-test}"

build_image() {
    [ -n "$KAVA_SRC" ] || { echo "set KAVA_SRC to a Kava source checkout" >&2; exit 1; }
    [ -d "$KAVA_SRC/rules" ] || { echo "no rules/ in KAVA_SRC" >&2; exit 1; }
    [ -d "$KAVA_SRC/corelib/src" ] || { echo "no corelib/src in KAVA_SRC" >&2; exit 1; }
    [ -d "$KAVA_SRC/runtime-native" ] || { echo "no runtime-native in KAVA_SRC" >&2; exit 1; }

    PREFIX="${KAVA_HOME:-$KAVA_SRC/dist}"
    [ -f "$PREFIX/bin/mini-compiler-all.jar" ] \
        || { echo "no Kava dist at $PREFIX; set KAVA_HOME" >&2; exit 1; }

    CTX=$(mktemp -d)
    trap 'rm -rf "$CTX"' EXIT
    mkdir -p "$CTX/dist/bin"
    cp "$PREFIX/bin/mini-compiler-all.jar" "$CTX/dist/bin/"
    cp -R "$KAVA_SRC/rules" "$CTX/rules"
    cp -R "$KAVA_SRC/corelib" "$CTX/corelib"
    cp -R "$KAVA_SRC/runtime-native" "$CTX/runtime-native"
    cp -R "$HERE" "$CTX/mini-rio"

    echo "== building $IMAGE (native musl, inside Alpine arm64) =="
    docker buildx build --platform linux/arm64 \
        -f "$CTX/mini-rio/Dockerfile.alpine-aarch64-musl" -t "$IMAGE" --load "$CTX"
}

smoke_test() {
    echo "== smoke test: musl binary check + HTTP probe =="
    docker run --rm --entrypoint sh "$IMAGE" -c 'ldd rio-server 2>&1 | grep -q ld-musl' \
        && echo "binary is musl-linked (ld-musl)" \
        || { echo "error: binary is not musl-linked" >&2; exit 1; }

    name="rio-musl-$$"
    docker rm -f "$name" >/dev/null 2>&1 || true
    docker run -d --name "$name" -p "$PORT:8099" "$IMAGE" >/dev/null
    trap 'docker rm -f "$name" >/dev/null 2>&1 || true' EXIT

    ok=""
    for _ in $(seq 1 30); do
        code=$(curl -s -o /dev/null -w '%{http_code}' -m 3 "http://127.0.0.1:$PORT/" 2>/dev/null || true)
        if [ "$code" = "200" ]; then ok=1; break; fi
        sleep 1
    done
    echo "-- container logs --"
    docker logs "$name" 2>&1 | head -5
    if [ -n "$ok" ]; then
        echo "SMOKE TEST PASSED: musl arm64 container served HTTP 200"
    else
        echo "SMOKE TEST FAILED: no HTTP 200 on port $PORT" >&2
        exit 1
    fi
}

case "$CMD" in
    build) build_image ;;
    test)  build_image; smoke_test ;;
    run)   build_image
           echo "== running $IMAGE on :$PORT (Ctrl+C to stop) =="
           exec docker run --rm -p "$PORT:8099" "$IMAGE" ;;
    *) echo "usage: $0 [build|test|run]" >&2; exit 2 ;;
esac
