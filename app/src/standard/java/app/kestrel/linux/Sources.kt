package app.kestrel.linux

/**
 * Where this variant gets Kestrel's own content from: the images repository's GitHub releases (written by
 * tools/publish-images.sh, tools/publish-catalog.sh and tools/publish-apt.sh). In development, tools/serve.sh's
 * http://127.0.0.1:8090/images/ through adb reverse. The Google Play variant has its own file of the same name with every
 * address empty.
 */
object Sources {
    /** The folder of the image index (`index-2.json`). */
    const val IMAGES = "https://github.com/tuanpham-dev/kestrel-images/releases/download/index/"

    /** The folder of the signed app catalog's description and bundles. */
    const val CATALOG = "https://github.com/tuanpham-dev/kestrel-images/releases/download/catalog/"

    /** guest/session/apt/kestrel.sources, as kestrel-session installs it */
    const val APT_SOURCE = "Types: deb\nURIs: https://github.com/tuanpham-dev/kestrel-images/releases/download/apt/\nSuites: ./\nSigned-By: /usr/share/keyrings/kestrel-archive.asc\n"
}
