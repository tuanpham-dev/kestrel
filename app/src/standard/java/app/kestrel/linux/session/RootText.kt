package app.kestrel.linux.session

/**
 * The words about Magisk, the rooted-device tool Root mode needs: in the standard variant's own source folder, so the Google
 * Play variant (which has no Root mode, and an empty copy of this file) holds none of them.
 */
object RootText {
    /** The SELinux domain's name part of Magisk's own `su` context (`u:r:magisk:LEVEL`). */
    const val SU_DOMAIN = "u:r:magisk:"
    /** The program that loads the module's SELinux rules into the running policy. */
    const val POLICY_TOOL = "magiskpolicy"
    /** The folder of the module's files in the app's assets and in its own files. */
    const val MODULE_DIR = "magisk"

    const val WIZARD_NOTE_WIDE = "For rooted devices (Magisk). Faster file access and real system services; Android asks for root first. Normal mode needs no root and still gives you sudo."
    const val WIZARD_NOTE = "For rooted devices (Magisk). Normal mode needs no root and still gives you sudo."
    const val NEEDS_ROOT = "Root mode needs a rooted device (Magisk). This device has no root."
    const val NOT_GRANTED = "root access was not granted (Magisk)"
    const val ROOT_GONE = "Root mode is on, but this device has no root (Magisk) now: Linux cannot start. Restore root to use it again or to switch back."
}
