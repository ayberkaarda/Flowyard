plugins {
    `java-library`
}

dependencies {
    // Shared execution code (claim, retry policy, reaper, requeue) runs through Spring's JdbcClient.
    api(platform("org.springframework.boot:spring-boot-dependencies:${libs.versions.spring.boot.get()}"))
    api("org.springframework:spring-jdbc")
    // Telemetry switch (OTLP endpoint present or not) as an environment post-processor of both applications.
    implementation("org.springframework.boot:spring-boot")
    implementation("io.micrometer:micrometer-core")

    testImplementation(platform("org.junit:junit-bom:5.12.2"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
