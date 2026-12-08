// Kestrel's Android app. Native libraries come from ./build-native.sh, which builds the
// runtime (runtime/) and the compositor (compositor/) and copies them into src/main/jniLibs.
import java.util.Properties

plugins {
    id("com.android.application") version "9.4.1"
}

// Release signing: KESTREL_RELEASE_STORE (the keystore file), KESTREL_RELEASE_STORE_PASSWORD, KESTREL_RELEASE_KEY_ALIAS and
// KESTREL_RELEASE_KEY_PASSWORD, each from the environment or else from ~/.config/kestrel/release-signing.properties
// (tools/release-key.sh makes both the key and that file). Without all four no release build runs (below); debug
// builds are signed with the debug key as always.
val releaseSigningKeys = listOf("KESTREL_RELEASE_STORE", "KESTREL_RELEASE_STORE_PASSWORD", "KESTREL_RELEASE_KEY_ALIAS", "KESTREL_RELEASE_KEY_PASSWORD")
val releaseSigning: Map<String, String>? = run {
    val home = System.getenv("HOME") ?: System.getProperty("user.home")
    val file = File(home, ".config/kestrel/release-signing.properties")
    val props = Properties()
    // UTF-8, not Properties' ISO-8859-1 default: tools/release-key.sh writes the keystore's path as the shell has it
    if (file.isFile) file.reader(Charsets.UTF_8).use { props.load(it) }
    val values = releaseSigningKeys.associateWith { k -> System.getenv(k)?.takeIf { it.isNotEmpty() } ?: props.getProperty(k)?.takeIf { it.isNotEmpty() } }
    if (values.values.all { it != null }) values.mapValues { it.value!! } else null
}

android {
    namespace = "app.kestrel.linux"
    // no dependency-info block in the APK signature (an encrypted blob only Google can read; IzzyOnDroid and F-Droid ask
    // for it to be left out)
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
    compileSdk = 37
    ndkVersion = "30.0.16248370"

    defaultConfig {
        applicationId = "app.kestrel.linux"
        minSdk = 31
        targetSdk = 37
        // both editions are built from this one tree, so they always share the version code (and name)
        versionCode = 4
        versionName = "0.2.1"
        ndk { abiFilters += "arm64-v8a" }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    // BuildConfig.DEBUG guards the debug-only hooks
    buildFeatures { buildConfig = true }
    if (releaseSigning != null) {
        signingConfigs.create("release") {
            storeFile = file(releaseSigning.getValue("KESTREL_RELEASE_STORE"))
            storePassword = releaseSigning.getValue("KESTREL_RELEASE_STORE_PASSWORD")
            keyAlias = releaseSigning.getValue("KESTREL_RELEASE_KEY_ALIAS")
            keyPassword = releaseSigning.getValue("KESTREL_RELEASE_KEY_PASSWORD")
        }
    }
    buildTypes {
        getByName("debug") { isDebuggable = true }
        getByName("release") { if (releaseSigning != null) signingConfig = signingConfigs.getByName("release") }
    }
    // Executables shipped as "libraries" (libburrow.so, libkestrel_run.so, libzstd_cli.so) must be
    // extracted to nativeLibraryDir, the one app directory Android lets an app execute from.
    packaging { jniLibs { useLegacyPackaging = true } }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // minSdk 31 (Android 12): a call to a newer API without a version guard fails every build of the APK (assembleDebug
    // and assembleRelease depend on lintDebug below). Newer-only code lives in @RequiresApi holders (Api33.kt).
    lint {
        fatal += "NewApi"
        abortOnError = true
        checkDependencies = false
    }
}
tasks.matching { it.name == "assembleDebug" || it.name == "assembleRelease" }.configureEach { dependsOn("lintDebug") }
// No release build without the release key: when a release task is about to run (packageReleaseBundle and signReleaseBundle
// included), the build stops before any task runs.
if (releaseSigning == null) {
    val releaseTask = Regex("(assemble|bundle|package|sign|install).*Release.*")
    gradle.taskGraph.whenReady {
        if (allTasks.any { it.project == project && releaseTask.matches(it.name) }) {
            throw GradleException("Release signing is not set up: create ~/.config/kestrel/release-signing.properties " +
                "(tools/release-key.sh) or set ${releaseSigningKeys.joinToString(", ")}")
        }
    }
}

// Full edition (settings.gradle.kts decides): the private folder's code and native libraries join the existing source
// sets, so task names, test results and the APK path are the same in both editions; its manifest entries come from the
// manifest-only library. kotlin.srcDir, not java.srcDir: the built-in Kotlin compiles only the kotlin folders.
val full = gradle.extra["kestrelFull"] as Boolean
if (full) {
    android.sourceSets.getByName("main") { kotlin.srcDir("../private/app/src/main/java"); jniLibs.srcDir("../private/app/src/main/jniLibs") }
    android.sourceSets.getByName("debug") { kotlin.srcDir("../private/app/src/debug/java"); jniLibs.srcDir("../private/app/src/debug/jniLibs") }
    android.sourceSets.getByName("test") { kotlin.srcDir("../private/app/src/test/java") }
    dependencies { implementation(project(":extmanifest")) }
}
// Every task of the app takes the edition as an input: a switch reruns them all from scratch. Incremental Kotlin
// compiling and dexing keep the classes of a source folder that left the source set, which would put the private
// classes into a public APK built after a full one.
tasks.configureEach { inputs.property("edition", full) }
// The scripts the build runs never see the release passwords (or the rest of the signing settings) from the environment.
tasks.withType<Exec>().configureEach { doFirst { releaseSigningKeys.forEach { environment.remove(it) } } }

// The native libraries in src/main/jniLibs are git-ignored build output: whatever is there gets packaged, so every
// build checks them against Android 12 (tools/check-native-imports.sh; build-native.sh runs it too), and first that the
// folder holds exactly the libraries app/build-native.sh makes (a partial or stale set fails) and that no library is
// left in src/debug/jniLibs (the script no longer makes one there). In the full edition the private folder's libraries
// are packaged too: its main library folder must hold its library, and each of its library folders is checked as well.
val checkNativeImports = tasks.register<Exec>("checkNativeImports") {
    val root = rootProject.projectDir.parentFile
    workingDir = root
    val main = root.resolve("app/src/main/jniLibs/arm64-v8a")
    val expected = setOf("libburrow.so", "libkestrel_compositor.so", "libkestrel_run.so", "libkestrel_untar.so", "libzstd_cli.so")
    val debugLibs = root.resolve("app/src/debug/jniLibs")
    val privateMain = root.resolve("private/app/src/main/jniLibs/arm64-v8a")
    val privateDebug = root.resolve("private/app/src/debug/jniLibs/arm64-v8a")
    fun sos(d: File) = d.listFiles { f -> f.name.endsWith(".so") }?.map { it.name }?.toSet() ?: emptySet()
    val libs = listOf(main) + (if (full) listOf(privateMain) + listOf(privateDebug).filter { sos(it).isNotEmpty() } else emptyList())
    doFirst {
        val found = sos(main)
        val missing = expected - found
        val unexpected = found - expected
        if (missing.isNotEmpty()) throw GradleException("checkNativeImports: ${main.relativeTo(root)} lacks ${missing.sorted().joinToString()}: run app/build-native.sh")
        if (unexpected.isNotEmpty()) throw GradleException("checkNativeImports: ${main.relativeTo(root)} holds libraries app/build-native.sh does not make: ${unexpected.sorted().joinToString()} (run app/build-native.sh, which clears them)")
        if (debugLibs.exists()) throw GradleException("checkNativeImports: ${debugLibs.relativeTo(root)} exists; its libraries would replace the main ones in debug builds (run app/build-native.sh, which removes it)")
        if (full && sos(privateMain).isEmpty()) throw GradleException("checkNativeImports: full edition, but ${privateMain.relativeTo(root)} holds no library: run app/build-native.sh (or build the public edition with KESTREL_PRIVATE=0)")
    }
    commandLine(listOf("bash", "-c", "for d in \"\$@\"; do tools/check-native-imports.sh \"\$d\" || exit; done", "checkNativeImports") +
        libs.map { it.absolutePath })
    environment("KESTREL_PRIVATE", if (full) "1" else "0")
    inputs.property("edition", full)
    (libs + listOf(privateDebug).filter { full }).distinct().forEach { inputs.files(fileTree(it) { include("*.so") }) }
    inputs.files(fileTree(debugLibs))
    inputs.files(root.resolve("tools/check-native-imports.sh"))
    outputs.upToDateWhen { true }
}
tasks.named("preBuild") { dependsOn(checkNativeImports) }

dependencies {
    // @RequiresApi for the code that exists only on newer Android (annotations only, nothing at run time)
    compileOnly("androidx.annotation:annotation:1.10.0")
    // draws the SVG icons of the Linux apps (Apache-2.0, no dependencies of its own)
    implementation("com.caverock:androidsvg-aar:1.4")
    // unit tests (JVM)
    testImplementation("junit:junit:4.13.2")
    // instrumented tests (a device: the SVG drawing needs Android's graphics)
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}
// The libraries the APK packs (the release runtime classpath, the Kotlin standard library included) are locked in
// gradle.lockfile; a build whose resolution differs from it fails. tools/gen-notices.py --check reads the lockfile and
// fails when an artifact there has no row in licenses/components.tsv. After a dependency change:
// gradle dependencies --configuration releaseRuntimeClasspath --write-locks, then a row for each new artifact.
dependencyLocking { lockMode.set(LockMode.STRICT) }
configurations.matching { it.name == "releaseRuntimeClasspath" }.configureEach { resolutionStrategy.activateDependencyLocking() }

// Kestrel's guest tools: tools/build-guest-tools.sh packs the guest files into the
// guest-tools asset the app unpacks and mounts at /opt/kestrel. It runs before every build and only
// when an input changed (the runtime's guest binaries come from `make -C runtime guest`).
val guestTools = tasks.register<Exec>("buildGuestTools") {
    val root = rootProject.projectDir.parentFile
    workingDir = root
    commandLine("tools/build-guest-tools.sh")
    environment("KESTREL_PRIVATE", if (full) "1" else "0")
    inputs.property("edition", full)
    // the full edition adds the private folder's guest files to the bundle
    if (full) inputs.files(fileTree(root.resolve("private/guest/overlay")))
    inputs.files(fileTree(root.resolve("guest")) { exclude("kestrel-session/**") })
    inputs.files(fileTree(root.resolve("runtime/init")), fileTree(root.resolve("runtime/drmshim")))
    // the input-method helpers: the script builds them on this computer (tools/build-im.sh, tools/build-xim.sh) against the
    // Debian packages of guest/sysroot.lock when missing or older than these sources
    inputs.files(root.resolve("guest/im/kestrel-im.c"), root.resolve("guest/xim/kestrel-xim.c"), root.resolve("guest/sysroot.lock"))
    inputs.files(root.resolve("tools/build-im.sh"), root.resolve("tools/build-xim.sh"), root.resolve("tools/guest-sysroot.sh"))
    inputs.files(root.resolve("runtime/out/kestrel-im"), root.resolve("runtime/out/kestrel-xim"))
    inputs.files(root.resolve("tools/build-guest-tools.sh"))
    outputs.files(root.resolve("app/src/main/assets/guest-tools.tar.zst"), root.resolve("app/src/main/assets/guest-tools.id"))
}
tasks.named("preBuild") { dependsOn(guestTools) }

// Kestrel's Mesa: tools/build-guest-mesa.sh packs the kestrel-mesa build (build/out/*.deb, else the package
// mesa/package.lock names, downloaded and checked) into the guest-mesa asset, mounted at /opt/kestrel/mesa. Only when
// the script, the lock or the package changed.
val guestMesa = tasks.register<Exec>("buildGuestMesa") {
    val root = rootProject.projectDir.parentFile
    workingDir = root
    commandLine("tools/build-guest-mesa.sh")
    environment("KESTREL_PRIVATE", if (full) "1" else "0")
    inputs.property("edition", full)
    inputs.files(root.resolve("tools/build-guest-mesa.sh"), root.resolve("mesa/version.sh"), root.resolve("mesa/package.lock"))
    inputs.files(fileTree(root.resolve("build/out")) { include("kestrel-mesa_*.deb") })
    outputs.files(root.resolve("app/src/main/assets/guest-mesa.tar.zst"), root.resolve("app/src/main/assets/guest-mesa.id"))
}
tasks.named("preBuild") { dependsOn(guestMesa) }

// The licences page's data (Settings, About, Open-source licences): licenses/generated, which tools/gen-notices.py writes
// and app/build-native.sh checks (Gradle does not run it: it needs cargo metadata), packed as assets/licenses/; in the full
// edition also the private folder's own components as assets/licenses-extra/.
val licensesAssets = tasks.register<Sync>("licensesAssets") {
    val root = rootProject.projectDir.parentFile
    val extra = root.resolve("private/licenses/generated")
    into(layout.buildDirectory.dir("generated/licenses-assets"))
    from(root.resolve("licenses/generated")) { include("index.tsv", "LICENSE.txt", "texts/*.txt"); into("licenses") }
    if (full) from(extra) { include("index.tsv", "texts/*.txt"); into("licenses-extra") }
    doFirst {
        for (f in listOf("index.tsv", "LICENSE.txt")) if (!root.resolve("licenses/generated/$f").isFile) throw GradleException("licensesAssets: licenses/generated/$f is missing: run tools/gen-notices.py")
        if (full && !extra.resolve("index.tsv").isFile) throw GradleException("licensesAssets: full edition, but ${extra.relativeTo(root)}/index.tsv is missing (see private/licenses/components.tsv)")
    }
}
android.sourceSets.getByName("main") { assets.srcDir(layout.buildDirectory.dir("generated/licenses-assets").get().asFile) }
tasks.named("preBuild") { dependsOn(licensesAssets) }
