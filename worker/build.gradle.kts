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
    runtimeOnly("org.postgresql:postgresql")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.testcontainers:junit-jupiter")
    testImplementation("org.testcontainers:postgresql")
    testImplementation("org.flywaydb:flyway-core")
    testImplementation("org.flywaydb:flyway-database-postgresql")
    testRuntimeOnly("org.postgresql:postgresql")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.named<Jar>("jar") {
    enabled = false
}

// Integration tests apply the API's Flyway migrations, the single owner of the schema.
tasks.withType<Test>().configureEach {
    systemProperty("flowyard.migrations", rootProject.file("api/src/main/resources/db/migration").absolutePath)
    inputs.dir(rootProject.file("api/src/main/resources/db/migration"))
}
