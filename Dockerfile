# Stage 1: Build the headless Parabellum server fat JAR with JDK 21 and sbt
FROM eclipse-temurin:21-jdk AS builder

ARG SBT_LAUNCHER_VERSION=1.10.7
RUN apt-get update && apt-get install -y --no-install-recommends curl ca-certificates \
    && curl -fsSL "https://github.com/sbt/sbt/releases/download/v${SBT_LAUNCHER_VERSION}/sbt-${SBT_LAUNCHER_VERSION}.tgz" \
       | tar -xz -C /usr/local \
    && ln -s /usr/local/sbt/bin/sbt /usr/local/bin/sbt \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /workspace

# Cache sbt launcher + library dependencies before copying application sources
COPY build.sbt ./
COPY project/build.properties project/plugins.sbt ./project/
RUN sbt update

COPY core ./core
COPY client ./client
COPY server ./server

RUN mkdir -p /out \
    && sbt server/assembly \
    && find target server -name "ParabellumServer.jar" -exec cp {} /out/ParabellumServer.jar \; \
    && test -f /out/ParabellumServer.jar

# Stage 2: Minimal JRE 21 container image
FROM eclipse-temurin:21-jre-alpine

RUN apk add --no-cache curl

WORKDIR /app
COPY --from=builder /out/ParabellumServer.jar /app/ParabellumServer.jar

EXPOSE 8080 2551

HEALTHCHECK --interval=5s --timeout=3s --start-period=20s --retries=5 \
  CMD curl -fsS http://127.0.0.1:${HTTP_PORT:-8080}/health || exit 1

ENTRYPOINT ["java", "-XX:+UseContainerSupport", "-XX:MaxRAMPercentage=75.0", "-jar", "/app/ParabellumServer.jar", "--single"]
