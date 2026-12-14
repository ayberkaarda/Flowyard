// Protocol conformance suite (ADR 0012): end-to-end scenarios against the API, Java and Go workers run as processes.
// It needs Docker (PostgreSQL in Testcontainers) and Go, so it runs only when asked for:
//   ./gradlew :conformance:test -Pconformance [-PgoWorker=<path to a built flowyard-worker>] [-Pfleets=go,mixed,java]
// and never as part of `./gradlew build`. The handler vectors under conformance/handlers run in :worker and worker-go.
plugins {
    alias(libs.plugins.spring.boot)
    alias(libs.plugins.dependency.management)
}

extra["testcontainers.version"] = libs.versions.testcontainers.get()

evaluationDependsOn(":api")
evaluationDependsOn(":worker")

dependencies {
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("com.fasterxml.jackson.core:jackson-databind")
    testImplementation("org.testcontainers:junit-jupiter")
    testImplementation("org.testcontainers:postgresql")
    testImplementation("org.postgresql:postgresql")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.named<Jar>("bootJar") {
    enabled = false
}

val apiJar = project(":api").tasks.named<Jar>("bootJar").flatMap { it.archiveFile }
val workerJar = project(":worker").tasks.named<Jar>("bootJar").flatMap { it.archiveFile }
val windows = System.getProperty("os.name").lowercase().contains("windows")
val goBinary = layout.buildDirectory.file(if (windows) "go/flowyard-worker.exe" else "go/flowyard-worker")

val buildGoWorker by tasks.registering(Exec::class) {
    description = "Builds the Go worker for the conformance suite."
    workingDir = rootProject.file("worker-go")
    inputs.dir(rootProject.file("worker-go"))
    outputs.file(goBinary)
    commandLine("go", "build", "-o", goBinary.get().asFile.absolutePath, "./cmd/flowyard-worker")
    // Only for a conformance run, and only when no binary was given: `./gradlew build` must not need Go.
    onlyIf { project.hasProperty("conformance") && !project.hasProperty("goWorker") }
}

tasks.named<Test>("test") {
    onlyIf { project.hasProperty("conformance") }
    dependsOn(project(":api").tasks.named("bootJar"), project(":worker").tasks.named("bootJar"), buildGoWorker)
    // The processes under test (the jars, the Go binary) and the fleets are not declared as inputs, and a run that meets real
    // processes and timing is worth repeating: never take an earlier result for this one.
    outputs.upToDateWhen { false }
    outputs.cacheIf { false }
    maxHeapSize = "1g"
    jvmArgumentProviders.add(CommandLineArgumentProvider {
        listOf("-Dflowyard.api-jar=" + apiJar.get().asFile.absolutePath,
            "-Dflowyard.worker-jar=" + workerJar.get().asFile.absolutePath,
            "-Dflowyard.go-worker=" + (project.findProperty("goWorker")?.toString() ?: goBinary.get().asFile.absolutePath),
            "-Dflowyard.repo=" + rootProject.projectDir.absolutePath,
            "-Dflowyard.fleets=" + (project.findProperty("fleets")?.toString() ?: "go,mixed"))
    })
}
