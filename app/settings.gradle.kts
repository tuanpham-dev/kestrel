pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}
rootProject.name = "kestrel"

// Edition: full when the private folder is there and KESTREL_PRIVATE is not 0 (the rule of tools/edition.sh), decided
// once here. Its code and libraries join the app's source sets (build.gradle.kts); its manifest entries come from a
// manifest-only library. Every script the build runs is handed the same answer as KESTREL_PRIVATE=1 or 0.
val full = file("../private/app/src/main").isDirectory && System.getenv("KESTREL_PRIVATE") != "0"
gradle.extra["kestrelFull"] = full
if (full) {
    include(":extmanifest")
    project(":extmanifest").projectDir = file("../private/app/manifest")
}
