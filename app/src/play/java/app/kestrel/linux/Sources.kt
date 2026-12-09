package app.kestrel.linux

/**
 * The Google Play variant has no server of its own to fetch images, the catalog or a package source from: its images and
 * the Windows bundle come with the app from Google Play, its catalog is the one built into the app. The standard
 * variant's file of the same name holds the addresses.
 */
object Sources {
    const val IMAGES = ""
    const val CATALOG = ""
    const val APT_SOURCE = ""
}
