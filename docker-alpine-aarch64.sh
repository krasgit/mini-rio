#!/bin/sh
# docker-alpine-aarch64.sh - build mini-rio as a static aarch64 native binary,
# package it into an Alpine arm64 image, and (by default) run a smoke test that
# starts the container and checks it serves HTTP.
#
#   sh ./docker-alpine-aarch64.sh build   build the static binary + the arm64 image
#   sh ./docker-alpine-aarch64.sh test    build, then run the container and probe HTTP (default)
#   sh ./docker-alpine-aarch64.sh run     build, then run the container in the foreground
#
# KAVA_HOME must point to a Kava dist (or use --prefix via mini-rio).
#
# Running an arm64 image on an x86-64 host needs QEMU binfmt (one-time):
#   docker run --privileged --rm tonistiigi/binfmt --install arm64
set -eu

HERE=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
IMAGE="mini-rio:alpine-arm64"
PLATFORM="linux/arm64"
PORT="${PORT:-8099}"
CMD="${1:-test}"

build_binary() {
    echo "== building static aarch64 rio-server (host) =="
    sh "$HERE/mini-rio" build --target aarch64 --static
    file "$HERE/out/rio-server" | grep -q "statically linked" \
        || { echo "error: rio-server is not statically linked" >&2; exit 1; }
}

build_image() {
    echo "== building $IMAGE for $PLATFORM =="
    docker buildx build --platform "$PLATFORM" \
        -f "$HERE/Dockerfile.alpine-aarch64" -t "$IMAGE" --load "$HERE"
}

smoke_test() {
    echo "== smoke test: run container, probe HTTP =="
    name="rio-smoke-$$"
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
        echo "SMOKE TEST PASSED: http://127.0.0.1:$PORT/ served HTTP 200 from Alpine arm64"
    else
        echo "SMOKE TEST FAILED: no HTTP 200 on port $PORT" >&2
        exit 1
    fi
}

case "$CMD" in
    build) build_binary; build_image ;;
    test)  build_binary; build_image; smoke_test ;;
    run)   build_binary; build_image
           echo "== running $IMAGE on :$PORT (Ctrl+C to stop) =="
           exec docker run --rm -p "$PORT:8099" "$IMAGE" ;;
    *) echo "usage: $0 [build|test|run]" >&2; exit 2 ;;
esac
