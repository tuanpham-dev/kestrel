package app.kestrel.linux.create

import app.kestrel.linux.BuildConfig
import app.kestrel.linux.Sources
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL

/**
 * The image source's menu of images (`index-2.json`; tools/serve.sh and tools/publish-images.sh write
 * it). Each image's own manifest is signed, the list is only a menu: its sizes only tell the
 * person what to expect, the signed manifest's sizes decide.
 */
object ImageIndex {
    /** MB the optional desktop adds to a system of this image: what its packages download, and what they take once installed. */
    data class DesktopSize(val download: Long, val installed: Long)

    /**
     * One image the source offers: its directory under the source ("" for the source itself), or
     * [url], an image directory elsewhere (a GitHub release: its assets are the image's files).
     * [desktops] holds `touch` (MB its packages add). [desktopSets] is desktop (`xfce`, `plasma`, `gnome`) →
     * app set (`minimal`, `full`) → MB the desktop and that set add: the desktops the image can install.
     * Both are empty from an index that does not list them (a single image directory).
     */
    data class Image(
        val dir: String, val distro: String, val label: String, val size: Long, val unpacked: Long,
        val url: String = "", val desktops: Map<String, DesktopSize> = emptyMap(),
        val desktopSets: Map<String, Map<String, DesktopSize>> = emptyMap(),
    ) {
        /** What is kept of the choice (`meta.create.entry`) to find the image again: its address, or its directory. */
        val ref: String get() = url.ifEmpty { dir }
    }

    /**
     * The directory URL (ending in '/') of the image [ref] names (an [Image.ref]) in the source [base]. A pack address
     * (`pack:NAME`, an image that comes in a Google Play asset pack) is returned unchanged: it names no URL.
     */
    fun imageUrl(base: String, ref: String): String =
        if (ref.startsWith(PACK_PREFIX)) ref
        else if (ref.startsWith("https://")) (if (ref.endsWith("/")) ref else "$ref/") else base + if (ref.isEmpty()) "" else "$ref/"

    const val PACK_PREFIX = "pack:"
    private val PACK_NAME = Regex("[A-Za-z0-9_]+")

    /** The pack name in [ref] when it is a pack address (`pack:` and letters, digits and `_` only), else null. */
    fun packName(ref: String): String? =
        if (ref.startsWith(PACK_PREFIX)) ref.substring(PACK_PREFIX.length).takeIf { PACK_NAME.matches(it) } else null

    fun imageUrl(base: String, image: Image) = imageUrl(base, image.ref)

    fun fetch(url: String): ByteArray {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 10000; c.readTimeout = 20000
        try {
            if (c.responseCode != 200) throw java.io.IOException("$url: HTTP ${c.responseCode}")
            return c.inputStream.use { it.readBytes() }
        } finally { c.disconnect() }
    }

    /**
     * The image source the person last used (the `install` preference `url`), else [Sources.IMAGES]; the Google Play
     * variant ignores the preference and has no source (an empty address).
     * A source an older version saved pointed at one image (`.../images/current/`): its folder is used.
     */
    fun source(ctx: android.content.Context): String =
        source(ctx.getSharedPreferences("install", android.content.Context.MODE_PRIVATE).getString("url", null))

    /** [source] for a saved preference value ([saved] null: none). */
    fun source(saved: String?): String {
        if (BuildConfig.PLAY) return Sources.IMAGES
        val saved = saved ?: Sources.IMAGES
        val s = if (saved.trimEnd('/').endsWith("/images/current")) saved.trimEnd('/').removeSuffix("current") else saved
        return if (s.endsWith("/")) s else "$s/"
    }

    /** The index this app build reads: the images without a desktop (`index.json` keeps listing the older XFCE images for released apps). */
    const val INDEX = "index-2.json"

    /**
     * The images [base] offers: its [INDEX], or, when it is one image directory, that image. Throws when neither can be read.
     * No address (the Google Play variant has no server) offers none, without a request.
     */
    fun load(base: String): List<Image> {
        if (base.isEmpty()) return emptyList()
        return try {
            parse(fetch(base + INDEX))
        } catch (e: Exception) {
            try { fetch(base + "manifest.json"); listOf(Image("", "", "The image at this address", 0, 0)) } catch (_: Exception) { throw e }
        }
    }

    private val LABELS = listOf("debian" to "Debian", "ubuntu" to "Ubuntu", "fedora" to "Fedora", "archlinux" to "Arch Linux ARM")

    /**
     * index-2.json: [{dir | url, distro, label?, size, unpacked_size, desktops?, desktopSets?}]; anything odd is skipped.
     * A url must be https, or a pack address when [allowPacks] (the Google Play variant: an index served to the standard
     * build never names a pack, which it has none of). The image's own signature is what is trusted either way.
     */
    fun parse(bytes: ByteArray, allowPacks: Boolean = BuildConfig.PLAY): List<Image> {
        val a = JSONArray(String(bytes))
        return (0 until a.length()).mapNotNull { i ->
            val o = a.optJSONObject(i) ?: return@mapNotNull null
            val dir = o.optString("dir")
            // a pack address stays as it is (no trailing '/'); an https address ends in '/'
            val url = o.optString("url").let { if (it.isEmpty() || it.endsWith("/") || it.startsWith(PACK_PREFIX)) it else "$it/" }
            if (url.startsWith(PACK_PREFIX) && (!allowPacks || packName(url) == null)) return@mapNotNull null
            if (url.isNotEmpty() && !url.startsWith(PACK_PREFIX) && !Regex("https://[A-Za-z0-9.-]+(:[0-9]+)?/[A-Za-z0-9._~%/+-]*").matches(url)) return@mapNotNull null
            if (url.isEmpty() && (!Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,99}").matches(dir) || dir.contains(".."))) return@mapNotNull null
            val distro = o.optString("distro")
            val label = o.optString("label").takeIf { it.isNotBlank() && it.length < 60 }
                ?: LABELS.firstOrNull { distro.startsWith(it.first) }?.second ?: distro.ifEmpty { dir }
            val desktops = o.optJSONObject("desktops")?.let { d ->
                d.keys().asSequence().mapNotNull { k ->
                    val s = d.optJSONObject(k) ?: return@mapNotNull null
                    k to DesktopSize(s.optLong("download"), s.optLong("installed"))
                }.toMap()
            } ?: emptyMap()
            val sets = o.optJSONObject("desktopSets")?.let { d ->
                d.keys().asSequence().mapNotNull { k ->
                    val apps = d.optJSONObject(k) ?: return@mapNotNull null
                    val m = listOf("minimal", "full").mapNotNull { a ->
                        apps.optJSONObject(a)?.let { s -> a to DesktopSize(s.optLong("download"), s.optLong("installed")) }
                    }.toMap()
                    if (m.isEmpty()) null else k to m
                }.toMap()
            } ?: emptyMap()
            Image(dir, distro, label, o.optLong("size"), o.optLong("unpacked_size"), url, desktops, sets)
        }
    }
}

/** The wizard's name autofill, apart from the form so it can be tested. */
object NameFill {
    /** “<Distribution> <Desktop>”, numbered ("… 2") while [existing] has the name already (case ignored). */
    fun suggest(distro: String, desktop: String, existing: Collection<String>): String {
        val base = "$distro $desktop"
        val used = existing.map { it.trim().lowercase() }.toSet()
        if (base.lowercase() !in used) return base
        var n = 2
        while ("$base $n".lowercase() in used) n++
        return "$base $n"
    }

    /** The field's next text: [suggestion] while the field is empty or still holds the text filled in before ([filled]); else the person's own. */
    fun next(current: String, filled: String, suggestion: String): String =
        if (current.isEmpty() || current == filled) suggestion else current
}
