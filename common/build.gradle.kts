plugins {
    `java-library`
}

dependencies {
    // Shared execution code (claim, retry policy, reaper, requeue) runs through Spring's JdbcClient.
    api(platform("org.springframework.boot:spring-boot-dependencies:${libs.versions.spring.boot.get()}"))
    api("org.springframework:spring-jdbc")

    testImplementation(platform("org.junit:junit-bom:5.12.2"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
