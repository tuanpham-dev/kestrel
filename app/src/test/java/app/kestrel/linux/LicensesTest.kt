package app.kestrel.linux

import app.kestrel.linux.ui.settings.Licenses
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The licences page's index (licenses/generated/index.tsv, packed as assets/licenses/) against the list it is made from:
 * every component of licenses/components.tsv marked apk=yes is on the page with the same name, version, licence and
 * source, none marked no is, and the page's components are exactly those THIRD-PARTY-NOTICES.md marks as in the APK.
 */
class LicensesTest {
    private fun repoFile(p: String): File = listOf(File(p), File("../$p")).first { it.exists() }

    private val index by lazy { Licenses.parse(repoFile("licenses/generated/index.tsv").readText()) }

    /** The hand-kept rows: id to (columns, apk). */
    private val components by lazy {
        repoFile("licenses/components.tsv").readLines().filter { it.isNotBlank() && !it.startsWith("#") }.map { it.split('\t') }
    }

    @Test fun parsesRowsAndSkipsComments() {
        val e = Licenses.parse("# a comment\n\nzstd\tZstandard\t1.5.7\tBSD-3-Clause\thttps://github.com/facebook/zstd\ta.txt\n" +
            "mesa\tMesa {version}, with Kestrel's patches\t26.2.7\tMIT\thttps://gitlab.freedesktop.org/mesa/mesa\ta.txt,b.txt\n" +
            "burrow\tBurrow (modified for Kestrel)\t\tGPL-3.0\thttps://github.com/tuanpham-dev/kestrel-burrow\tc.txt\n" +
            "short\tline\n")
        assertEquals(listOf("zstd", "mesa", "burrow"), e.map { it.id })
        assertEquals("Zstandard 1.5.7", e[0].title)
        assertEquals("Mesa 26.2.7, with Kestrel's patches", e[1].title)
        assertEquals(listOf("a.txt", "b.txt"), e[1].texts)
        assertEquals("Burrow (modified for Kestrel)", e[2].title)
        assertEquals("github.com/tuanpham-dev/kestrel-burrow", Licenses.short(e[2].source))
    }

    @Test fun indexHasEveryApkComponentAndNoOther() {
        val byId = index.associateBy { it.id }
        for (c in components) {
            val (id, name, version, licence, source, apk) = c
            if (apk == "yes") {
                val e = byId[id] ?: throw AssertionError("$id is marked apk=yes but is not on the page")
                assertEquals(listOf(name, version, licence, source), listOf(e.name, e.version, e.licence, e.source))
                assertEquals("$id's texts", c[6].split(',').size, e.texts.size)
            } else assertTrue("$id is marked apk=no but is on the page", id !in byId)
        }
        assertEquals("ids are unique", index.size, byId.size)
    }

    @Test fun everyTextIsBundledAndTheGplIsComplete() {
        val texts = repoFile("licenses/generated/texts")
        for (e in index) {
            assertTrue("${e.id} has no text", e.texts.isNotEmpty())
            for (t in e.texts) assertTrue("${e.id}: $t missing", File(texts, t).isFile)
        }
        // the GPL-3.0 text, readable in full without a network: Kestrel's own row shows the tree's LICENSE, packed beside the
        // index (Burrow keeps the text it ships, an older revision of the same licence)
        assertEquals(repoFile("LICENSE").readText(), repoFile("licenses/generated/${Licenses.KESTREL_TEXT}").readText())
        assertTrue("kestrel is the page's own row, not a component", index.none { it.id == "kestrel" })
    }

    @Test fun pageMatchesTheNoticesFile() {
        // the notices file's tables: | name | version | licence | source | in the APK | texts |
        val rows = repoFile("THIRD-PARTY-NOTICES.md").readLines()
            .filter { it.startsWith("| ") && !it.startsWith("| Component") && !it.startsWith("| Crate") && !it.startsWith("| Text") }
            .map { l -> l.trim('|').split(" | ").map { it.trim() } }
            .filter { it.size == 6 }
        val inApk = rows.filter { it[4] == "yes" }.map { it[0] }.sorted()
        val page = index.map { e -> if (e.id.contains('@')) "${e.name}" else e.title }.sorted()
        assertEquals(inApk.size, page.size)
        assertEquals(inApk, page)
        assertTrue("crates listed", index.count { it.id.contains('@') } > 50)
    }

    private operator fun <T> List<T>.component6() = this[5]
}
