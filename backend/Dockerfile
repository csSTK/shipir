# syntax=docker/dockerfile:1

# Build stage: JDK + Maven wrapper. Tests are skipped here because they need
# Docker/Testcontainers and run in `./mvnw verify` outside the image build.
FROM eclipse-temurin:25.0.5.1_2-jdk-alpine AS build
WORKDIR /workspace

# Dependencies first, so this layer stays cached until pom.xml or the wrapper changes.
COPY mvnw pom.xml ./
COPY .mvn .mvn
RUN chmod +x mvnw
RUN --mount=type=cache,target=/root/.m2 ./mvnw -B -q dependency:go-offline

COPY src src
RUN --mount=type=cache,target=/root/.m2 ./mvnw -B -DskipTests package

# The Compose CLI plugin, from Docker's official image and pinned by digest: the Compose file checks depend on how
# compose reads a file and are verified against exactly this version (DockerSupport.VERIFIED_COMPOSE_VERSION,
# enforced by scripts/ci/check-compose-version.sh). CI takes its compose binary from this stage too.
FROM docker/compose-bin:v5.8.1@sha256:37ba7d58d1177e10aa5a1bd0053aab6b8c4e09f20f24f5f27b5684bd430164cb AS compose

# The buildx CLI plugin, which compose builds with (BuildKit features such as cache mounts and build secrets).
FROM docker/buildx-bin:0.39.1@sha256:65035f720fc63f266620394a62edcde2318b3611ceb50b77af984578d011a0d6 AS buildx

# Runtime stage: JRE plus the Docker, Compose and buildx CLIs, non-root user, no build tools or sources.
FROM eclipse-temurin:25.0.5.1_2-jre-alpine AS runtime

# Pick up Alpine security fixes the base image tag does not contain yet. release.yml passes a new value
# for every run, so the layer cache never serves old packages to a later release.
ARG APK_CACHE_BUST=local
# docker-cli talks to the mounted socket. Installed as root, before the USER switch.
RUN apk upgrade --no-cache && apk add --no-cache docker-cli
# `docker compose`, which the app runs as a subprocess for Compose stacks.
COPY --from=compose /docker-compose /usr/local/lib/docker/cli-plugins/docker-compose
COPY --from=buildx /buildx /usr/local/lib/docker/cli-plugins/docker-buildx

RUN addgroup -S -g 10001 shipir \
 && adduser -S -u 10001 -G shipir -h /app shipir

# Stack directory. Owned by the app user so a fresh named volume mounted here (docker-compose.yml)
# inherits that ownership on first use.
# Same for the volume-backup archives (scheduled backups).
RUN mkdir -p /data/stacks /data/volume-backups && chown shipir:shipir /data/stacks /data/volume-backups
ENV SHIPIR_STACKS_BASE_DIR=/data/stacks
ENV SHIPIR_VOLUME_BACKUP_DIR=/data/volume-backups

WORKDIR /app
COPY --from=build --chown=shipir:shipir /workspace/target/*.jar app.jar

USER shipir:shipir
EXPOSE 8080

# Configuration comes from the environment only (DB_HOST, DB_PORT, DB_NAME,
# DB_USER, DB_PASSWORD); see application.yml. No secrets are set in the image.
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
