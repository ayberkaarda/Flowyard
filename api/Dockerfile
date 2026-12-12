# syntax=docker/dockerfile:1

# Build context: repository root (needs the wrapper, root build files and :common).
FROM eclipse-temurin:21-jdk AS build
WORKDIR /src

# Wrapper and build scripts first so dependency resolution is cached separately from sources.
COPY gradlew settings.gradle.kts build.gradle.kts gradle.properties ./
COPY gradle ./gradle
COPY common/build.gradle.kts common/
COPY api/build.gradle.kts api/
COPY worker/build.gradle.kts worker/
RUN sed -i 's/\r$//' gradlew && chmod +x gradlew
RUN --mount=type=cache,target=/root/.gradle \
    ./gradlew :api:dependencies --no-daemon --console=plain -q > /dev/null

COPY common/src common/src
# The worker API runs the worker's claim and outcome code (ADR 0012): :api depends on the worker's library jar.
COPY worker/src worker/src
COPY api/src api/src
RUN --mount=type=cache,target=/root/.gradle \
    ./gradlew :api:bootJar --no-daemon --console=plain -x test \
    && java -Djarmode=tools -jar api/build/libs/api-*.jar extract --layers --launcher --destination /extracted

FROM eclipse-temurin:21-jre
RUN groupadd --system app && useradd --system --gid app --home /app app
WORKDIR /app
COPY --from=build /extracted/dependencies/ ./
COPY --from=build /extracted/spring-boot-loader/ ./
COPY --from=build /extracted/snapshot-dependencies/ ./
COPY --from=build /extracted/application/ ./
USER app
# 8082: the worker API (ADR 0012), off unless FLOWYARD_WORKER_API_ENABLED=true.
EXPOSE 8080 8082
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"
HEALTHCHECK --interval=10s --timeout=3s --start-period=40s --retries=5 \
    CMD curl -fsS http://localhost:8080/actuator/health || exit 1
ENTRYPOINT ["java", "org.springframework.boot.loader.launch.JarLauncher"]
