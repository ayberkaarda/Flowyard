pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
}

rootProject.name = "flowyard"

include("common", "api", "worker")
// The protocol conformance suite (ADR 0012). The image builds copy only the modules they need, so it is included only
// where its directory exists.
if (file("conformance").isDirectory) {
    include("conformance")
}
