// Manifest-only library: the standard variant's own manifest entries (no code): the accessibility service for keyboard
// shortcuts, All files access and the camera. The app includes it unless it is the Google Play variant
// (app/settings.gradle.kts); the classes it names come from the app's own source folders.
plugins { id("com.android.library") }

android {
    namespace = "app.kestrel.linux.stdmanifest"
    compileSdk = 37
    defaultConfig { minSdk = 31 }
}
