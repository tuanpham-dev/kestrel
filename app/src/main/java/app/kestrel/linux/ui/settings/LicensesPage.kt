package app.kestrel.linux.ui.settings

import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView

/**
 * The components the app holds, as tools/gen-notices.py writes them into the APK: assets/licenses/index.tsv (and, in the
 * private build, assets/licenses-extra/index.tsv), one row per component, its texts in texts/ beside the index.
 */
object Licenses {
    /** One component. [texts]: file names in the index's texts/ folder, shown one after another. */
    data class Entry(val id: String, val name: String, val version: String, val licence: String, val source: String, val texts: List<String>) {
        /** The name as the list shows it: `{version}` in the name puts the version there, else it follows the name. */
        val title: String get() = when {
            "{version}" in name -> name.replace("{version}", version)
            version.isEmpty() -> name
            else -> "$name $version"
        }
    }

    /** The rows of an index: tab separated id, name, version, licence, source, texts (comma separated); `#` lines are comments. */
    fun parse(text: String): List<Entry> = text.lineSequence()
        .filter { it.isNotBlank() && !it.startsWith("#") }
        .mapNotNull { line ->
            val f = line.split('\t')
            if (f.size < 6) null
            else Entry(f[0], f[1], f[2], f[3], f[4], f[5].split(',').map { it.trim() }.filter { it.isNotEmpty() })
        }
        .toList()

    /** Kestrel's own licence (a copy of the tree's LICENSE) beside the index: the text of the page's first row. */
    const val KESTREL_TEXT = "LICENSE.txt"

    /** An address without its scheme, as the rows show it. */
    fun short(url: String): String = url.removePrefix("https://").removePrefix("http://").trimEnd('/')
}

/**
 * Settings → About → Open-source licences: Kestrel's own licence and source, then every component of the APK with its
 * licence; a tapped component shows its texts in place of the list, and Back returns to the list. Everything shown comes
 * from the APK's assets, so the page needs no network; a source address opens in the browser when there is one.
 */
class LicensesPage(c: SettingsCtx) : Page(c) {
    override val title = "Open-source licences"

    /** A component, the asset folder of its index and the folder its texts are in. */
    private class Item(val entry: Licenses.Entry, val folder: String, val texts: String = "$folder/texts")

    /** Kestrel itself: its licence text is the tree's LICENSE, packed beside the public index. */
    private val kestrel = Item(Licenses.Entry("kestrel", "Kestrel", "", "GPL-3.0-or-later", KESTREL_SOURCE, listOf(Licenses.KESTREL_TEXT)),
        INDEXES[0], INDEXES[0])

    private val items: List<Item> by lazy {
        INDEXES.flatMap { folder ->
            val text = try { c.host.assets.open("$folder/index.tsv").bufferedReader().use { it.readText() } } catch (e: Exception) { null }
            text?.let { Licenses.parse(it).map { e -> Item(e, folder) } } ?: emptyList()
        }
    }

    private var shown: Item? = null
    /** Counts the switches between list and text: a text still being added stops when it changes. */
    private var generation = 0
    private var listScroll = 0

    override val holdsBack: Boolean get() = shown != null

    override fun onBack(): Boolean {
        if (shown == null) return false
        showList()
        return true
    }

    override fun build() {
        // a configuration change that recreated the activity comes back to the text it left
        val back = kept?.let { k -> (listOf(kestrel) + items).firstOrNull { "${it.folder}/${it.entry.id}" == k } }
        if (back != null) showText(back) else showList()
    }

    override fun onDestroy() {
        generation++
        if (!c.host.isChangingConfigurations) kept = null
    }

    private fun showList() {
        shown = null; kept = null; generation++
        c.ui.page.removeAllViews()
        val list = c.ui.section("Open-source licences")
        // Kestrel's own row: its source is a link, a tap elsewhere on the row shows its licence
        val own = c.kit.titled("Kestrel", "").apply { tappable(this, kestrel) }
        (own.getChildAt(1) as TextView).apply {
            text = SpannableStringBuilder("GPL-3.0-or-later. Source: ").also { linked(it, Licenses.short(KESTREL_SOURCE), KESTREL_SOURCE) }
            linkable(this)
        }
        list.addView(own, LinearLayout.LayoutParams(-1, -2))
        for (item in items) {
            val e = item.entry
            val summary = if (e.source.isEmpty()) e.licence else "${e.licence}. Source: ${Licenses.short(e.source)}"
            list.addView(c.kit.titled(e.title, summary).apply { tappable(this, item) }, LinearLayout.LayoutParams(-1, -2))
        }
        if (items.isEmpty()) c.ui.note(list, "This build holds no licence list.")
        val y = listScroll
        c.ui.scroll.post { c.ui.scroll.scrollTo(0, y) }
        backChanged()
    }

    private fun showText(item: Item) {
        shown = item; kept = "${item.folder}/${item.entry.id}"
        c.ui.page.removeAllViews()
        val e = item.entry
        val card = c.ui.section(e.title)
        val head = c.kit.titled(e.licence, "").apply { pad(this) }
        (head.getChildAt(1) as TextView).apply {
            if (e.source.isEmpty()) visibility = View.GONE
            else { text = SpannableStringBuilder("Source: ").also { linked(it, e.source, e.source) }; linkable(this) }
        }
        card.addView(head, LinearLayout.LayoutParams(-1, -2))
        c.ui.scroll.post { c.ui.scroll.scrollTo(0, 0) }
        backChanged()
        // The texts are read off the main thread and added a block per frame: the C library's notice (9000 lines) laid out
        // at once held the Note10+'s main thread for 1.2 s. A later switch (Back, another text) stops the adding.
        val gen = ++generation
        val assets = c.host.assets
        Thread {
            val texts = e.texts.map { name ->
                val text = try { assets.open("${item.texts}/$name").bufferedReader().use { it.readText() } } catch (ex: Exception) { null }
                blocks(text ?: "This text is missing from the build.")
            }
            card.post { if (gen == generation) addTexts(card, texts, gen) }
        }.start()
    }

    /** Adds [texts] (each a list of blocks) to [card] one view per frame while [gen] is still the shown text. */
    private fun addTexts(card: LinearLayout, texts: List<List<String>>, gen: Int) {
        val steps = ArrayDeque<() -> Unit>()
        texts.forEachIndexed { i, blocks ->
            steps.addLast {
                card.addView(View(c.host).apply { setBackgroundColor(c.t.divider) },
                    LinearLayout.LayoutParams(-1, c.dp(1)).apply { setMargins(c.dp(16), c.dp(if (i == 0) 4 else 12), c.dp(16), c.dp(12)) })
            }
            for (block in blocks) steps.addLast {
                card.addView(TextView(c.host).apply {
                    this.text = block
                    textSize = 12f
                    typeface = Typeface.MONOSPACE
                    setTextColor(c.t.text2)
                    setTextIsSelectable(true)
                    setPadding(c.dp(16), 0, c.dp(16), 0)
                }, LinearLayout.LayoutParams(-1, -2))
            }
        }
        // room under the last line: nothing ends against the system bar
        steps.addLast { card.addView(View(c.host), LinearLayout.LayoutParams(-1, c.dp(16))) }
        val step = object : Runnable {
            override fun run() {
                if (gen != generation) return
                steps.removeFirstOrNull()?.invoke() ?: return
                // a divider and the first block together, so the text starts at once
                if (card.childCount == 2) steps.removeFirstOrNull()?.invoke()
                card.postOnAnimation(this)
            }
        }
        step.run()
    }

    /** A list row that shows [item]'s texts when tapped. */
    private fun tappable(row: View, item: Item) {
        pad(row)
        row.background = c.kit.pressable(c.kit.shape(0, 12), 12)
        row.isClickable = true; row.isFocusable = true
        row.setOnClickListener { listScroll = c.ui.scroll.scrollY; showText(item) }
    }

    private fun pad(row: View) {
        row.setPadding(c.dp(16), c.dp(10), c.dp(16), c.dp(10))
        row.minimumHeight = c.dp(56)
    }

    /** Appends [label] to [sb] as a link to [url] in the link colour. */
    private fun linked(sb: SpannableStringBuilder, label: String, url: String) {
        val at = sb.length
        sb.append(label)
        sb.setSpan(object : ClickableSpan() {
            override fun onClick(widget: View) = open(url)
            override fun updateDrawState(ds: TextPaint) { super.updateDrawState(ds); ds.color = c.t.link }
        }, at, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    /** Selectable text whose links react to a tap. */
    private fun linkable(v: TextView) {
        v.setTextIsSelectable(true)
        v.movementMethod = LinkMovementMethod.getInstance()
    }

    /** The browser, when there is one; without one (or with no handler for the address) nothing happens. */
    private fun open(url: String) {
        try { c.host.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (e: Exception) {}
    }

    private fun blocks(text: String): List<String> {
        val lines = text.trimEnd().lines()
        return lines.chunked(BLOCK_LINES).map { it.joinToString("\n") }
    }

    private companion object {
        const val KESTREL_SOURCE = "https://github.com/tuanpham-dev/kestrel"
        /** The public components, then the ones only the private build holds (absent from the public APK). */
        val INDEXES = listOf("licenses", "licenses-extra")
        const val BLOCK_LINES = 100
        /** The text shown ("folder/id") when a configuration change recreates the activity. */
        var kept: String? = null
    }
}
