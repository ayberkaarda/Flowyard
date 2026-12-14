plugins {
    alias(libs.plugins.spring.boot)
    alias(libs.plugins.dependency.management)
}

extra["testcontainers.version"] = libs.versions.testcontainers.get()

// The container tests run the worker's boot jar in a container.
evaluationDependsOn(":worker")

dependencies {
    implementation(project(":common"))
    // The worker API (ADR 0012) runs the worker's claim and outcome code: its plain library jar, used only through
    // dev.flowyard.worker.exec (the API's component scan stays in dev.flowyard.api).
    // Without the HTTP client of http.call, which the API never runs: on the classpath it would also change the client
    // Spring picks for RestTemplate (TestRestTemplate in the tests).
    implementation(project(":worker")) {
        exclude(group = "org.apache.httpcomponents.client5")
    }
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.flywaydb:flyway-core")
    implementation("org.flywaydb:flyway-database-postgresql")
    // The event reader opens its own connection outside the pool.
    implementation("org.postgresql:postgresql")
    // Metrics scraped by Prometheus on the management port; traces through Micrometer Tracing to OTLP.
    implementation("io.micrometer:micrometer-registry-prometheus")
    implementation("io.micrometer:micrometer-tracing-bridge-otel")
    implementation("io.opentelemetry:opentelemetry-exporter-otlp")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.boot:spring-boot-testcontainers")
    testImplementation("org.testcontainers:junit-jupiter")
    testImplementation("org.testcontainers:postgresql")
    testImplementation("io.opentelemetry:opentelemetry-sdk-testing")
    // Reference JSON Schema validator for the schema conformance test (ADR 0011); test only.
    testImplementation("com.networknt:json-schema-validator:1.5.6")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.named<Jar>("jar") {
    enabled = false
}

// Tests tagged "container" start real worker containers and are slower; they run in their own task, which
// `check` (and so `build`) includes. Skip them locally with `./gradlew build -x containerTest`.
tasks.named<Test>("test") {
    useJUnitPlatform {
        excludeTags("container")
    }
}

// Files outside this module that tests read: without them a change there would take the cached result of an older one.
tasks.withType<Test>().configureEach {
    inputs.files(rootProject.fileTree("schema"), rootProject.fileTree("examples") { include("*.json", "yaml/**") },
        rootProject.file("web/nginx.conf"))
        .withPropertyName("filesReadByTests").withPathSensitivity(PathSensitivity.RELATIVE)
    // HistoryMigrationIT searches the main sources of these modules.
    inputs.files(rootProject.fileTree("common/src/main"), rootProject.fileTree("worker/src/main"))
        .withPropertyName("sourcesReadByTests").withPathSensitivity(PathSensitivity.RELATIVE)
}

val workerJar = project(":worker").tasks.named<Jar>("bootJar").flatMap { it.archiveFile }
// The failover test runs the API itself in containers (several replicas).
val apiJar = tasks.named<Jar>("bootJar").flatMap { it.archiveFile }

val containerTest by tasks.registering(Test::class) {
    description = "Runs the integration tests that start worker and API containers (needs Docker)."
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform {
        includeTags("container")
    }
    shouldRunAfter(tasks.named("test"))
    inputs.file(workerJar).withPropertyName("workerJar").withPathSensitivity(PathSensitivity.NONE)
    inputs.file(apiJar).withPropertyName("apiJar").withPathSensitivity(PathSensitivity.NONE)
    jvmArgumentProviders.add(CommandLineArgumentProvider {
        listOf("-Dflowyard.worker-jar=" + workerJar.get().asFile.absolutePath,
            "-Dflowyard.api-jar=" + apiJar.get().asFile.absolutePath)
    })
}

tasks.named("check") {
    dependsOn(containerTest)
}

// Rewrites schema/workflow-definition.schema.json from the model (ADR 0011); DefinitionSchemaTest fails until it is.
tasks.register<Test>("updateDefinitionSchema") {
    description = "Regenerates the committed JSON Schema of workflow definitions."
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform()
    filter { includeTestsMatching("dev.flowyard.api.schema.DefinitionSchemaTest") }
    systemProperty("flowyard.updateSchema", "true")
    outputs.upToDateWhen { false }
}
