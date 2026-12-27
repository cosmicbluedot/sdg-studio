# syntax=docker/dockerfile:1.7

# Stage 1: Build React + TypeScript + Mantine + React Flow Web UI (Node 26 Active LTS)
FROM --platform=$BUILDPLATFORM node:26-alpine@sha256:5f34ae846dc28d3666d2929d94301a3cf79ca946c36f467525ee869dfb171e33 AS ui-builder
WORKDIR /ui
COPY sdg-ui/package.json sdg-ui/package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY sdg-ui ./
ARG SKIP_CONTAINER_TESTS=false
RUN npm run check:api-types && npm run lint && npm run format:check \
    && ([ "$SKIP_CONTAINER_TESTS" = "true" ] || npm test) \
    && npm run build && npm run check:budget

# Stage 2: Build & Test Java 25 + Spring Boot 4 Multi-Module Maven Project
FROM --platform=$BUILDPLATFORM maven:3.9-eclipse-temurin-25@sha256:93b8a14ea2f412782e4e842651273b4d903e35cc496284f178fbbe2d67d00976 AS java-builder
WORKDIR /workspace

COPY pom.xml ./
COPY sdg-core/pom.xml ./sdg-core/pom.xml
COPY sdg-exporters/pom.xml ./sdg-exporters/pom.xml
COPY sdg-exporter-parquet/pom.xml ./sdg-exporter-parquet/pom.xml
COPY sdg-cli/pom.xml ./sdg-cli/pom.xml
COPY sdg-server/pom.xml ./sdg-server/pom.xml
COPY sdg-spring-boot-starter/pom.xml ./sdg-spring-boot-starter/pom.xml
COPY sdg-junit5/pom.xml ./sdg-junit5/pom.xml
RUN for attempt in 1 2 3; do \
      mvn -B -Daether.connector.basic.threads=2 dependency:go-offline && break; \
      [ "$attempt" -eq 3 ] && exit 1; \
      echo "Maven dependency fetch hit a transient error (attempt $attempt/3); clearing .lastUpdated and retrying..."; \
      find /root/.m2/repository -name '*.lastUpdated' -delete 2>/dev/null || true; \
      sleep $((attempt * 15)); \
    done

COPY sdg-core ./sdg-core
COPY sdg-exporters ./sdg-exporters
COPY sdg-exporter-parquet ./sdg-exporter-parquet
COPY sdg-cli ./sdg-cli
COPY sdg-server ./sdg-server
COPY sdg-spring-boot-starter ./sdg-spring-boot-starter
COPY sdg-junit5 ./sdg-junit5
COPY examples ./examples
COPY sdg-ui/openapi ./sdg-ui/openapi
COPY spotbugs-exclude.xml ./

# Test & install all modules before overlaying UI dist so UI-only edits skip Java tests.
# CI/release workflows that already ran `mvn verify` pass --build-arg SKIP_CONTAINER_TESTS=true.
ARG SKIP_CONTAINER_TESTS=false
RUN mvn -B -Daether.connector.basic.threads=2 install \
    -DskipTests=${SKIP_CONTAINER_TESTS} \
    -DskipITs \
    -Dspotbugs.skip=${SKIP_CONTAINER_TESTS} \
    -Dcyclonedx.skip=${SKIP_CONTAINER_TESTS}
COPY --from=ui-builder /ui/dist ./sdg-server/src/main/resources/static
RUN mvn -B -o -DskipTests -Dspotbugs.skip=true -Dcyclonedx.skip=true -pl sdg-server package \
    && cp "$(find sdg-server/target -maxdepth 1 -name 'sdg-server-*.jar' ! -name '*-plain.jar' | head -n 1)" sdg-server/target/sdg-server-boot.jar

# Stage 3: Standalone CLI Runtime Base & Targets (Local & CI/CD)
FROM eclipse-temurin:25-jre-alpine@sha256:69c2a26e9894016e274c880fa542956d005b3755f84db765145185e87405bd89 AS cli-base
WORKDIR /app
RUN apk upgrade --no-cache \
    && addgroup -S -g 10001 sdg \
    && adduser -S -u 10001 -G sdg sdg \
    && mkdir -p /app/workspaces /app/drivers /app/output /app/runs \
    && chown -R sdg:sdg /app
COPY --chown=sdg:sdg examples /app/examples
USER 10001
ENTRYPOINT ["java", "-XX:+UseCompactObjectHeaders", "-XX:MaxRAMPercentage=75.0", "-jar", "/app/sdg-cli.jar"]

FROM cli-base AS cli
COPY --from=java-builder --chown=sdg:sdg /workspace/sdg-cli/target/sdg-cli.jar /app/sdg-cli.jar

FROM cli-base AS cli-prebuilt
ARG PREBUILT_CLI_JAR=.ci-jars/sdg-cli.jar
COPY --chown=sdg:sdg ${PREBUILT_CLI_JAR} /app/sdg-cli.jar

# Stage 3b (Optional): GraalVM 25 Native Image CLI Binary (build via: podman build --target cli-native -t sdg-cli-native -f Containerfile .)
FROM ghcr.io/graalvm/native-image-community:25@sha256:0d936f32bb8acb5bc60c41b33e05f064d7a6aaf36b726538296c54949bd4a3c0 AS cli-native-builder
WORKDIR /native
COPY --from=java-builder /workspace/sdg-cli/target/sdg-cli.jar ./sdg-cli.jar
RUN native-image \
    --no-fallback \
    -Ob \
    --parallelism=2 \
    -J-Xmx3g \
    --enable-url-protocols=http,https \
    -H:+ReportExceptionStackTraces \
    --initialize-at-build-time=org.slf4j,ch.qos.logback,org.xml.sax \
    -jar /native/sdg-cli.jar \
    -o /native/sdg

FROM debian:bookworm-slim@sha256:8fc23199a66929a35c183c2592c022cd5a99f07fd512fc0e1b9cee4b7329fe2c AS cli-native
WORKDIR /app
RUN groupadd -g 10001 sdg \
    && useradd -u 10001 -g 10001 -m -s /sbin/nologin sdg \
    && mkdir -p /app/workspaces /app/drivers /app/output /app/runs \
    && chown -R sdg:sdg /app
COPY --from=cli-native-builder --chown=sdg:sdg /native/sdg /usr/local/bin/sdg
COPY --chown=sdg:sdg examples /app/examples
USER 10001
ENTRYPOINT ["/usr/local/bin/sdg"]

# Stage 4: Full Web UI + Spring Boot 4 REST Server Runtime Base & Targets
FROM eclipse-temurin:25-jre-alpine@sha256:69c2a26e9894016e274c880fa542956d005b3755f84db765145185e87405bd89 AS server-base
WORKDIR /app
RUN apk upgrade --no-cache \
    && addgroup -S -g 10001 sdg \
    && adduser -S -u 10001 -G sdg sdg \
    && mkdir -p /app/workspaces /app/drivers /app/ext-drivers /app/output /app/runs \
    && chown -R sdg:sdg /app
COPY --chown=sdg:sdg examples /app/examples
ENV SERVER_ADDRESS=0.0.0.0 \
    SDG_WORKSPACES_DIR=/app/workspaces \
    SDG_DRIVERS_DIR=/app/drivers \
    SDG_OUTPUT_DIR=/app/output \
    SDG_RUNS_DIR=/app/runs \
    SDG_EXAMPLES_DIR=/app/examples
EXPOSE 8080
USER 10001
HEALTHCHECK --interval=15s --timeout=3s --start-period=25s --retries=3 \
    CMD wget -qO- http://127.0.0.1:8080/actuator/health/readiness > /dev/null || exit 1
ENTRYPOINT ["java", "-XX:+UseCompactObjectHeaders", "-XX:MaxRAMPercentage=75.0", "-Dloader.path=/app/ext-drivers", "-jar", "/app/sdg-server.jar"]

FROM server-base AS server-prebuilt
ARG PREBUILT_SERVER_JAR=.ci-jars/sdg-server-boot.jar
COPY --chown=sdg:sdg ${PREBUILT_SERVER_JAR} /app/sdg-server.jar

# Default target
FROM server-base AS server
COPY --from=java-builder --chown=sdg:sdg /workspace/sdg-server/target/sdg-server-boot.jar /app/sdg-server.jar
