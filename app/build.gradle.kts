// Kestrel's Android app. Native libraries come from ./build-native.sh, which builds the
// runtime (runtime/) and the compositor (compositor/) and copies them into src/main/jniLibs.
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Properties

plugins {
    id("com.android.application") version "9.4.1"
}

// The variant (settings.gradle.kts decides): the Google Play app or the standard one.
val play = gradle.extra["kestrelPlay"] as Boolean

// Release signing of the standard variant: KESTREL_RELEASE_STORE (the keystore file), KESTREL_RELEASE_STORE_PASSWORD,
// KESTREL_RELEASE_KEY_ALIAS and KESTREL_RELEASE_KEY_PASSWORD, each from the environment or else from
// ~/.config/kestrel/release-signing.properties (tools/release-key.sh makes both the key and that file). The Play variant
// has a key of its own, the upload key, under the names KESTREL_PLAY_UPLOAD_STORE, _STORE_PASSWORD, _KEY_ALIAS and
// _KEY_PASSWORD or in ~/.config/kestrel/play-upload-signing.properties; it never reads the release key's settings, and
// the standard variant never reads the upload key's. Without all four of its variant's settings no release build runs
// (below); debug builds are signed with the debug key as always.
val releaseSigningKeys = listOf("KESTREL_RELEASE_STORE", "KESTREL_RELEASE_STORE_PASSWORD", "KESTREL_RELEASE_KEY_ALIAS", "KESTREL_RELEASE_KEY_PASSWORD")
val uploadSigningKeys = listOf("KESTREL_PLAY_UPLOAD_STORE", "KESTREL_PLAY_UPLOAD_STORE_PASSWORD", "KESTREL_PLAY_UPLOAD_KEY_ALIAS", "KESTREL_PLAY_UPLOAD_KEY_PASSWORD")
val signingKeys = if (play) uploadSigningKeys else releaseSigningKeys
val signingFile = if (play) "play-upload-signing.properties" else "release-signing.properties"
val releaseSigning: Map<String, String>? = run {
    val home = System.getenv("HOME") ?: System.getProperty("user.home")
    val file = File(home, ".config/kestrel/$signingFile")
    val props = Properties()
    // UTF-8, not Properties' ISO-8859-1 default: the key scripts write the keystore's path as the shell has it
    if (file.isFile) file.reader(Charsets.UTF_8).use { props.load(it) }
    val values = signingKeys.associateWith { k -> System.getenv(k)?.takeIf { it.isNotEmpty() } ?: props.getProperty(k)?.takeIf { it.isNotEmpty() } }
    if (values.values.all { it != null }) values.mapValues { it.value!! } else null
}
// The upload key is never the release key: a Play build stops when the upload store is the release keystore (the same file by
// canonical path; only the store's path is read from release-signing.properties, never its passwords) or holds a key whose
// certificate SHA-256 starts with the release certificate's prefix. -PkestrelTestReleasePin=PREFIX replaces the prefix (tests).
val releaseCertPrefix = (project.findProperty("kestrelTestReleasePin") as String?)?.lowercase()?.takeIf { it.isNotEmpty() } ?: "a74838d6"
if (play && releaseSigning != null) {
    val home = System.getenv("HOME") ?: System.getProperty("user.home")
    val releaseStorePath = System.getenv("KESTREL_RELEASE_STORE")?.takeIf { it.isNotEmpty() }
        ?: File(home, ".config/kestrel/release-signing.properties").takeIf { it.isFile }?.readLines(Charsets.UTF_8)
            ?.firstOrNull { it.startsWith("KESTREL_RELEASE_STORE=") }?.substringAfter('=')?.trim()?.takeIf { it.isNotEmpty() }
    val uploadStore = file(releaseSigning.getValue(uploadSigningKeys[0]))
    if (releaseStorePath != null && File(releaseStorePath).exists() && uploadStore.exists() &&
        File(releaseStorePath).canonicalFile == uploadStore.canonicalFile)
        throw GradleException("Play upload signing: the upload store is the release keystore; make a separate upload key (tools/play-upload-key.sh)")
    val store = KeyStore.getInstance(uploadStore, releaseSigning.getValue(uploadSigningKeys[1]).toCharArray())
    val cert = store.getCertificate(releaseSigning.getValue(uploadSigningKeys[2]))
        ?: throw GradleException("Play upload signing: the upload store has no key under the alias ${releaseSigning.getValue(uploadSigningKeys[2])}")
    val sha = MessageDigest.getInstance("SHA-256").digest(cert.encoded).joinToString("") { "%02x".format(it) }
    if (sha.startsWith(releaseCertPrefix))
        throw GradleException("Play upload signing: the upload key's certificate is the release key's ($releaseCertPrefix...); make a separate upload key (tools/play-upload-key.sh)")
}
// The Play variant's version code counts its own uploads (play-version.properties), apart from the standard one's.
val playVersionCode: Int = if (!play) 0 else run {
    val props = Properties()
    val f = file("play-version.properties")
    if (!f.isFile) throw GradleException("The Play variant needs app/play-version.properties (versionCode=N): it is missing")
    f.reader(Charsets.UTF_8).use { props.load(it) }
    props.getProperty("versionCode")?.trim()?.toIntOrNull() ?: throw GradleException("app/play-version.properties has no integer versionCode")
}
// A build folder of its own for the Play variant (a link to the build disk): the two variants share no compiled state,
// and no Play file ever sits at the standard APK's path.
if (play) layout.buildDirectory.set(file("build-play"))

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
        applicationId = if (play) "app.kestrel.linux.play" else "app.kestrel.linux"
        minSdk = 31
        targetSdk = 37
        // both editions are built from this one tree, so they always share the version code (and name); the Play variant
        // counts its uploads on its own
        versionCode = if (play) playVersionCode else 10
        versionName = "0.3.0-beta3"
        // the foreground service types of SessionService: the camera one only where the camera feature is
        manifestPlaceholders["sessionFgsTypes"] = if (play) "specialUse|microphone" else "specialUse|microphone|camera"
        buildConfigField("boolean", "PLAY", play.toString())
        ndk { abiFilters += "arm64-v8a" }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    // BuildConfig.DEBUG guards the debug-only hooks; BuildConfig.PLAY tells the Google Play variant
    buildFeatures { buildConfig = true }
    if (releaseSigning != null) {
        signingConfigs.create("release") {
            storeFile = file(releaseSigning.getValue(signingKeys[0]))
            storePassword = releaseSigning.getValue(signingKeys[1])
            keyAlias = releaseSigning.getValue(signingKeys[2])
            keyPassword = releaseSigning.getValue(signingKeys[3])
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
    // Android calls the code under test makes without the test caring (Log, SystemClock) return their defaults
    testOptions { unitTests.isReturnDefaultValues = true }
    lint {
        fatal += "NewApi"
        abortOnError = true
        checkDependencies = false
    }
}
tasks.matching { it.name in setOf("assembleDebug", "assembleRelease", "bundleDebug", "bundleRelease") }.configureEach { dependsOn("lintDebug") }
// No release build without its variant's key: when a release task is about to run (packageReleaseBundle and signReleaseBundle
// included), the build stops before any task runs.
if (releaseSigning == null) {
    val releaseTask = Regex("(assemble|bundle|package|sign|install).*Release.*")
    gradle.taskGraph.whenReady {
        if (allTasks.any { it.project == project && releaseTask.matches(it.name) }) {
            throw GradleException(
                if (play) "Play upload signing is not set up: create ~/.config/kestrel/play-upload-signing.properties " +
                    "(tools/play-upload-key.sh) or set ${uploadSigningKeys.joinToString(", ")}"
                else "Release signing is not set up: create ~/.config/kestrel/release-signing.properties " +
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
// The standard variant's manifest entries (accessibility service, All files access, camera) come from a manifest-only library.
if (!play) dependencies { implementation(project(":stdmanifest")) }
// The Play variant's on-demand asset packs and Google's asset delivery library (the Java API; 2.3.0 is the current release).
// Nothing of either is in the standard build's dependencies.
if (play) {
    android.assetPacks += listOf(":debian_xfce", ":debian_base", ":windows")
    dependencies { implementation("com.google.android.play:asset-delivery:2.3.0") }
}
// The variant's own source folders: src/standard or src/play (code, assets, and the unit tests that only make sense in
// that variant: src/testStandard/java, src/testPlay/java). Same kotlin.srcDir rule as above.
val variantDir = if (play) "play" else "standard"
android.sourceSets.getByName("main") { kotlin.srcDir("src/$variantDir/java"); assets.srcDir("src/$variantDir/assets") }
android.sourceSets.getByName("test") { kotlin.srcDir("src/test${variantDir.replaceFirstChar { it.uppercase() }}/java") }
// Every task of the app takes the edition and the variant as inputs: a switch reruns them all from scratch. Incremental
// Kotlin compiling and dexing keep the classes of a source folder that left the source set, which would put the private
// classes into a public APK built after a full one.
tasks.configureEach { inputs.property("edition", full); inputs.property("play", play) }
// The scripts the build runs never see the signing passwords (or the rest of the signing settings) from the environment.
tasks.withType<Exec>().configureEach { doFirst { (releaseSigningKeys + uploadSigningKeys).forEach { environment.remove(it) } } }

// The native libraries in src/main/jniLibs are git-ignored build output: whatever is there gets packaged, so every
// build checks them against Android 12 (tools/check-native-imports.sh; build-native.sh runs it too), and first that the
// folder holds exactly the libraries app/build-native.sh makes (a partial or stale set fails) and that no library is
// left in src/debug/jniLibs (the script no longer makes one there). In the full edition the private folder's libraries
// are packaged too: its main library folder must hold its library, and each of its library folders is checked as well.
val checkNativeImports = tasks.register<Exec>("checkNativeImports") {
    val root = rootProject.projectDir.parentFile
    workingDir = root
    val main = root.resolve("app/src/main/jniLibs/arm64-v8a")
    val expected = setOf("libburrow.so", "libkestrel_compositor.so", "libkestrel_run.so", "libkestrel_untar.so", "libzstd_cli.so", "libkestrel_venus_server.so", "libkestrel_venus_render.so", "libkestrel_venus_probe.so")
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
    environment("KESTREL_PLAY", if (play) "1" else "0")
    inputs.property("edition", full)
    inputs.property("play", play)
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
    // android.jar's org.json only stubs the JVM tests: the real one parses the image lists and manifests they read
    testImplementation("org.json:json:20240303")
    // instrumented tests (a device: the SVG drawing needs Android's graphics)
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}
// The libraries the APK packs (the release runtime classpath, the Kotlin standard library included) are locked in
// gradle.lockfile; a build whose resolution differs from it fails. tools/gen-notices.py --check reads the lockfile and
// fails when an artifact there has no row in licenses/components.tsv. After a dependency change:
// gradle dependencies --configuration releaseRuntimeClasspath --write-locks, then a row for each new artifact.
// The Play variant locks against gradle-play.lockfile and leaves gradle.lockfile alone.
dependencyLocking {
    lockMode.set(LockMode.STRICT)
    if (play) lockFile.set(file("gradle-play.lockfile"))
}
configurations.matching { it.name == "releaseRuntimeClasspath" }.configureEach { resolutionStrategy.activateDependencyLocking() }

// Kestrel's guest tools: tools/build-guest-tools.sh packs the guest files into the
// guest-tools asset the app unpacks and mounts at /opt/kestrel. It runs before every build and only
// when an input changed (the runtime's guest binaries come from `make -C runtime guest`).
val guestTools = tasks.register<Exec>("buildGuestTools") {
    val root = rootProject.projectDir.parentFile
    workingDir = root
    commandLine("tools/build-guest-tools.sh")
    environment("KESTREL_PRIVATE", if (full) "1" else "0")
    environment("KESTREL_PLAY", if (play) "1" else "0")
    inputs.property("edition", full)
    inputs.property("play", play)
    // the full edition adds the private folder's guest files to the bundle
    if (full) inputs.files(fileTree(root.resolve("private/guest/overlay")))
    inputs.files(fileTree(root.resolve("guest")) { exclude("kestrel-session/**") })
    inputs.files(fileTree(root.resolve("runtime/init")), fileTree(root.resolve("runtime/drmshim")))
    // the input-method helpers: the script builds them on this computer (tools/build-im.sh, tools/build-xim.sh) against the
    // Debian packages of guest/sysroot.lock when missing or older than these sources
    inputs.files(root.resolve("guest/im/kestrel-im.c"), root.resolve("guest/xim/kestrel-xim.c"), root.resolve("guest/sysroot.lock"))
    inputs.files(root.resolve("tools/build-im.sh"), root.resolve("tools/build-xim.sh"), root.resolve("tools/guest-sysroot.sh"))
    inputs.files(root.resolve("runtime/out/kestrel-im"), root.resolve("runtime/out/kestrel-xim"))
    inputs.files(root.resolve("runtime/venus/selftest.c"), root.resolve("runtime/out/kestrel-venus-selftest"))
    // the Flatpak bundle's driver and root-mode trampoline, built by tools/build-va-bundle.sh and the runtime build
    inputs.files(root.resolve("tools/build-va-bundle.sh"), root.resolve("guest/va-driver/kestrel_drv_video.c"), root.resolve("runtime/out/bundle/kestrel_drv_video.so"))
    inputs.files(root.resolve("runtime/launcher/kestrel-bwrap-cap.c"), root.resolve("runtime/Makefile"), root.resolve("runtime/out/kestrel-bwrap-cap"))
    inputs.files(root.resolve("tools/build-guest-tools.sh"))
    // the Play variant's archive is written under its own build folder (the standard build's asset files are never touched)
    val guestAssets = if (play) root.resolve("app/build-play/generated/guest-assets") else root.resolve("app/src/main/assets")
    outputs.files(guestAssets.resolve("guest-tools.tar.zst"), guestAssets.resolve("guest-tools.id"))
}
tasks.named("preBuild") { dependsOn(guestTools) }
// The Play variant's assets: src/main/assets without the standard build's guest-tools files, and its own guest tools instead.
if (play) {
    val playAssets = tasks.register<Sync>("playAssets") {
        val root = rootProject.projectDir.parentFile
        into(layout.buildDirectory.dir("generated/play-assets"))
        from(root.resolve("app/src/main/assets")) { exclude("guest-tools.*") }
        from(root.resolve("app/build-play/generated/guest-assets")) { include("guest-tools.tar.zst", "guest-tools.id") }
        dependsOn(guestTools, "buildGuestMesa")
    }
    android.sourceSets.getByName("main") {
        assets.setSrcDirs(listOf(layout.buildDirectory.dir("generated/play-assets").get().asFile, file("src/play/assets")))
    }
    tasks.named("preBuild") { dependsOn(playAssets) }
}

// Kestrel's Mesa: tools/build-guest-mesa.sh packs the kestrel-mesa build (build/out/*.deb, else the package
// mesa/package.lock names, downloaded and checked) into the guest-mesa asset, mounted at /opt/kestrel/mesa. Only when
// the script, the lock or the package changed.
val guestMesa = tasks.register<Exec>("buildGuestMesa") {
    val root = rootProject.projectDir.parentFile
    workingDir = root
    commandLine("tools/build-guest-mesa.sh")
    environment("KESTREL_PRIVATE", if (full) "1" else "0")
    environment("KESTREL_PLAY", if (play) "1" else "0")
    inputs.property("edition", full)
    inputs.property("play", play)
    // KESTREL_MESA_LOCAL=1 packs an own build instead of the locked packages: a later build without it must repack
    inputs.property("mesaLocal", System.getenv("KESTREL_MESA_LOCAL") ?: "0")
    inputs.files(root.resolve("tools/build-guest-mesa.sh"), root.resolve("tools/flatpak-needs.py"), root.resolve("mesa/version.sh"), root.resolve("mesa/package.lock"))
    inputs.files(fileTree(root.resolve("build/out")) { include("kestrel-mesa_*.deb", "kestrel-mesa-compat_*.deb") })
    outputs.files(root.resolve("app/src/main/assets/guest-mesa.tar.zst"), root.resolve("app/src/main/assets/guest-mesa.id"))
}
tasks.named("preBuild") { dependsOn(guestMesa) }

// The licences page's data (Settings, About, Open-source licences): licenses/generated, which tools/gen-notices.py writes
// and app/build-native.sh checks (Gradle does not run it: it needs cargo metadata), packed as assets/licenses/; in the full
// edition also the private folder's own components as assets/licenses-extra/ (the Play variant: its own libraries, there too).
val licensesAssets = tasks.register<Sync>("licensesAssets") {
    val root = rootProject.projectDir.parentFile
    val extra = root.resolve("private/licenses/generated")
    into(layout.buildDirectory.dir("generated/licenses-assets"))
    from(root.resolve("licenses/generated")) { include("index.tsv", "LICENSE.txt", "texts/*.txt"); into("licenses") }
    if (full) from(extra) { include("index.tsv", "texts/*.txt"); into("licenses-extra") }
    // the Play variant's own libraries (Google's asset delivery and what it pulls in): licenses/play/generated/, by tools/gen-notices.py --play
    val playExtra = root.resolve("licenses/play/generated")
    if (play) from(playExtra) { include("index.tsv", "texts/*.txt"); into("licenses-extra") }
    doFirst {
        for (f in listOf("index.tsv", "LICENSE.txt")) if (!root.resolve("licenses/generated/$f").isFile) throw GradleException("licensesAssets: licenses/generated/$f is missing: run tools/gen-notices.py")
        if (play && !playExtra.resolve("index.tsv").isFile) throw GradleException("licensesAssets: Play variant, but ${playExtra.relativeTo(root)}/index.tsv is missing: run tools/gen-notices.py --play")
        if (full && !extra.resolve("index.tsv").isFile) throw GradleException("licensesAssets: full edition, but ${extra.relativeTo(root)}/index.tsv is missing (see private/licenses/components.tsv)")
    }
}
android.sourceSets.getByName("main") { assets.srcDir(layout.buildDirectory.dir("generated/licenses-assets").get().asFile) }
tasks.named("preBuild") { dependsOn(licensesAssets) }
