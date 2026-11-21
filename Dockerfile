# Multi-stage build: compile with a JDK, run on a slimmer JRE.
# Zero Maven/network dependency at build time inside the image beyond
# apt (for git, which GitApp shells out to at runtime).

FROM eclipse-temurin:21-jdk AS build
WORKDIR /app
COPY . .
RUN chmod +x build.sh && ./build.sh

FROM eclipse-temurin:21-jre
RUN apt-get update \
    && apt-get install -y --no-install-recommends git \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /app
COPY --from=build /app/out ./out
COPY --from=build /app/rio-browser ./rio-browser

EXPOSE 8099
# Mount your own repo here to browse/edit/git-integrate with it instead of
# mini-rio's own source tree: `-v /path/to/your/repo:/workspace`
VOLUME ["/workspace"]

CMD ["java", "-cp", "out", "rio.server.HttpServer", "8099", "rio-browser", "/workspace"]
