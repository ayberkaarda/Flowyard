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
    ./gradlew :worker:dependencies --no-daemon --console=plain -q > /dev/null

COPY common/src common/src
COPY worker/src worker/src
RUN --mount=type=cache,target=/root/.gradle \
    ./gradlew :worker:bootJar --no-daemon --console=plain -x test \
    && java -Djarmode=tools -jar worker/build/libs/worker-*.jar extract --layers --launcher --destination /extracted

FROM eclipse-temurin:21-jre
RUN groupadd --system app && useradd --system --gid app --home /app app
WORKDIR /app
COPY --from=build /extracted/dependencies/ ./
COPY --from=build /extracted/spring-boot-loader/ ./
COPY --from=build /extracted/snapshot-dependencies/ ./
COPY --from=build /extracted/application/ ./
USER app
EXPOSE 8081
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"
HEALTHCHECK --interval=10s --timeout=3s --start-period=40s --retries=5 \
    CMD curl -fsS http://localhost:8081/actuator/health || exit 1
ENTRYPOINT ["java", "org.springframework.boot.loader.launch.JarLauncher"]
