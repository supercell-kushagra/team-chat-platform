# Backend image. Built natively for linux/arm64 in GitHub Actions (the production server is ARM).
# Tests are not run here: CI runs `./mvnw verify` before any image is built.

FROM eclipse-temurin:21-jdk AS build
WORKDIR /workspace
# Copy the build definition first so the dependency download layer is reused when only code changes.
COPY mvnw pom.xml ./
COPY .mvn .mvn
RUN ./mvnw --batch-mode --quiet dependency:go-offline
COPY src src
RUN ./mvnw --batch-mode --quiet -DskipTests package \
 && cp target/platform-*.jar app.jar

FROM eclipse-temurin:21-jre
# Run as an unprivileged user, never root.
RUN useradd --system --uid 10001 --no-create-home app
WORKDIR /app
COPY --from=build /workspace/app.jar app.jar
USER app
EXPOSE 8080
# The C library otherwise keeps a memory pool per few threads. Under load that took 150 MB more.
ENV MALLOC_ARENA_MAX=2
# The heap is sized from the container's memory limit (see compose.prod.yaml), not the host's RAM. Only half
# of it: with 1000 connections Java needs about 300 MB beside the heap (measured, load/README.md).
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=50", "-jar", "/app/app.jar"]
