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
# The heap is sized from the container's memory limit (see compose.prod.yaml), not the host's RAM.
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "/app/app.jar"]
