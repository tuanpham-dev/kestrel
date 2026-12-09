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

// Variant: the Google Play app (applicationId app.kestrel.linux.play) when KESTREL_PLAY is 1, else the standard app. Decided
// once here, like the edition, and handed to every script the build runs as KESTREL_PLAY=1 or 0 (tools/variant.sh is the
// same rule). The Play variant is public-edition only.
val play = System.getenv("KESTREL_PLAY") == "1"
gradle.extra["kestrelPlay"] = play
if (play && full) {
    throw GradleException("KESTREL_PLAY=1 builds the public edition only: set KESTREL_PRIVATE=0")
}
if (!play) {
    include(":stdmanifest")
} else {
    // The Play variant's on-demand asset packs (their contents are build output: tools/play-packs.sh fills src/main/assets)
    for (pack in listOf("debian_xfce", "debian_base", "windows")) {
        include(":$pack")
        project(":$pack").projectDir = file("packs/$pack")
    }
}
