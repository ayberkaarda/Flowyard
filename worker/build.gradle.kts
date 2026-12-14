plugins {
    alias(libs.plugins.spring.boot)
    alias(libs.plugins.dependency.management)
}

extra["testcontainers.version"] = libs.versions.testcontainers.get()

dependencies {
    implementation(project(":common"))
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    // http.call: a DNS resolver hook lets the destination policy check exactly the addresses it connects to.
    implementation("org.apache.httpcomponents.client5:httpclient5")
    // Metrics scraped by Prometheus on the management port; traces through Micrometer Tracing to OTLP.
    implementation("io.micrometer:micrometer-registry-prometheus")
    implementation("io.micrometer:micrometer-tracing-bridge-otel")
    implementation("io.opentelemetry:opentelemetry-exporter-otlp")
    runtimeOnly("org.postgresql:postgresql")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.testcontainers:junit-jupiter")
    testImplementation("org.testcontainers:postgresql")
    testImplementation("io.opentelemetry:opentelemetry-sdk-testing")
    testImplementation("org.flywaydb:flyway-core")
    testImplementation("org.flywaydb:flyway-database-postgresql")
    testImplementation("org.postgresql:postgresql")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// A plain library jar beside the boot jar, for the API's worker API (ADR 0012): the classes only, without the
// worker's application configuration, so it can never shadow the API's. The API uses dev.flowyard.worker.exec.
tasks.named<Jar>("jar") {
    enabled = true
    archiveClassifier = "plain"
    // Outside build/libs, where the image build expects exactly one jar (the boot jar).
    destinationDirectory = layout.buildDirectory.dir("plain-libs")
    exclude("application*.yml", "application*.yaml", "application*.properties")
}

// Integration tests apply the API's Flyway migrations, the single owner of the schema.
tasks.withType<Test>().configureEach {
    systemProperty("flowyard.migrations", rootProject.file("api/src/main/resources/db/migration").absolutePath)
    inputs.dir(rootProject.file("api/src/main/resources/db/migration"))
    // The handler vectors shared with the Go worker.
    inputs.dir(rootProject.file("conformance/handlers"))
    // Replays the randomized writer mix of CompletionLockingIT with a fixed seed: -Dflowyard.mix.seed=<seed>.
    System.getProperty("flowyard.mix.seed")?.let {
        systemProperty("flowyard.mix.seed", it)
        inputs.property("flowyard.mix.seed", it)
    }
}
