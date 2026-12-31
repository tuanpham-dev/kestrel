package app.kestrel.linux.input

import android.content.SharedPreferences

/**
 * The only reader and writer of the saved layouts: one process-wide object, main thread only. A window changes a
 * layout through [edit] and every window hears about it, so a layout deleted in one window cannot come back from another's copy.
 * The app runs in one process (no `android:process` in the manifest), which this relies on.
 */
object PadRepo {
    /** What the repository needs of the preferences; [init] with a [SharedPreferences] adapts them. */
    interface Prefs {
        fun get(key: String): String?
        fun put(key: String, value: String)
        fun remove(key: String)
    }

    /** Where a new layout starts: the Gamepad defaults, the Game controller, a ready-made one, a copy of the current layout, or nothing. */
    enum class Start { GAMEPAD, CONTROLLER, SHOOTER, RACING, PLATFORM, COPY, BLANK }

    /** Told after every change. [docId] is the changed layout (null: none in particular), [by] what asked for it (null: not an edit). */
    interface Listener {
        fun padsChanged(docId: String?, currentChanged: Boolean, by: Any?)
    }

    private var prefs: Prefs? = null
    private var docs: List<PadDoc> = emptyList()
    private var currentId: String = ""
    /** Layout ids are never handed out twice in a process, so a window's Undo stack of a deleted layout cannot meet a new one. */
    private var seq = 0
    private val listeners = ArrayList<Listener>()

    val layouts: List<PadDoc> get() = docs
    val current: PadDoc get() = docs.first { it.id == currentId }

    /** A Linux app with a layout of its own; [name] is what the list calls it. The same app in another system has the same one. */
    data class AppLayout(val appId: String, val name: String, val layoutId: String)

    private var appLayouts: List<AppLayout> = emptyList()
    /** The layout of the apps that have none of their own: the one the person picked last; this one is saved as current. */
    private var generalId: String = ""
    /** The app with the keyboard focus. */
    private var app: String = ""
    /** A window edits or shows a card: the app's layout waits until [hold] is off. */
    private val holders = HashSet<Any>()
    private var waiting = false

    fun appsOf(layoutId: String): List<AppLayout> = appLayouts.filter { it.layoutId == layoutId }

    private fun ofApp(): String? = appLayouts.firstOrNull { it.appId == app }?.layoutId

    /**
     * The keyboard focus went to [appId]: its own layout, or the general one, becomes current. Only a change of app does this, so
     * another layout picked while an app is in front stays until the focus leaves it. An unnamed window changes nothing.
     */
    fun appFocused(appId: String) {
        if (appId.isEmpty() || appId == app) return
        app = appId
        if (prefs == null) return
        if (holders.isNotEmpty()) waiting = true else follow(null)
    }

    /** [who] is in the middle of something a switch would disturb ([on]), or done with it. */
    fun hold(who: Any, on: Boolean) {
        if (on) { holders += who; return }
        if (holders.remove(who) && holders.isEmpty() && waiting) follow(null)
    }

    private fun follow(by: Any?) {
        waiting = false
        val to = ofApp() ?: generalId
        if (to == currentId) return
        currentId = to
        notify(to, true, by)
    }

    /** App [appId] opens layout [layoutId] from now on; null: the general one again. */
    fun assignApp(appId: String, name: String, layoutId: String?, by: Any? = null) {
        if (appId.isEmpty() || layoutId != null && docs.none { it.id == layoutId }) return
        fun clean(s: String) = s.map { if (it < ' ') ' ' else it }.joinToString("")
        if (clean(appId) != appId) return
        appLayouts = appLayouts.filter { it.appId != appId } + listOfNotNull(layoutId?.let { AppLayout(appId, clean(name).trim().ifEmpty { appId }, it) })
        persistApps()
        if (appId == app) follow(by)
    }

    private fun persistApps() {
        val p = prefs ?: return
        if (appLayouts.isEmpty()) p.remove(PadStore.PREF_APPS)
        else p.put(PadStore.PREF_APPS, appLayouts.joinToString("\n") { "${it.layoutId}\t${it.appId}\t${it.name}" })
    }

    /** Once per process; later calls do nothing. */
    fun init(p: SharedPreferences): Unit = init(adapt(p))

    internal fun init(p: Prefs) {
        if (prefs != null) return
        prefs = p
        val text = p.get(PadStore.PREF)
        if (text == null) {
            // the old key stays as the backup of the v1 text and is never read again
            docs = listOf(PadStore.migrate(p.get(GamePadStore.PREF)))
            currentId = docs[0].id
            persist()
        } else {
            foreign = text.lines().first().trim() != "v2"
            val l = PadStore.load(text)
            docs = l.layouts
            currentId = l.current
        }
        seq = docs.maxOf { numberOf(it.id) }
        generalId = currentId
        appLayouts = (p.get(PadStore.PREF_APPS) ?: "").lines().mapNotNull { l ->
            val f = l.split('\t')
            if (f.size == 3 && f[1].isNotEmpty() && docs.any { it.id == f[0] }) AppLayout(f[1], f[2], f[0]) else null
        }.distinctBy { it.appId }
        currentId = ofApp() ?: generalId
    }

    /** For the debug receiver: forgets the saved layouts (and their backup) and starts again as on a first run. */
    fun resetForTest(p: SharedPreferences): Unit = resetForTest(adapt(p))

    internal fun resetForTest(p: Prefs) {
        p.remove(PadStore.PREF); p.remove(PadStore.PREF_BAK); p.remove(PadStore.PREF_APPS)
        prefs = null
        foreign = false
        init(p)
        notify(null, true, null)
    }

    /** For the debug receiver: reads the saved text again (it was replaced by hand), as on a start; nothing is written. */
    fun reloadForTest(p: SharedPreferences) {
        prefs = null
        foreign = false
        init(adapt(p))
        notify(null, true, null)
    }

    /** Drops all state, listeners included: unit tests only. */
    internal fun clearForTest() {
        prefs = null; foreign = false; docs = emptyList(); currentId = ""; seq = 0; listeners.clear()
        appLayouts = emptyList(); generalId = ""; app = ""; holders.clear(); waiting = false
    }

    private fun adapt(p: SharedPreferences) = object : Prefs {
        override fun get(key: String) = p.getString(key, null)
        override fun put(key: String, value: String) { p.edit().putString(key, value).apply() }
        override fun remove(key: String) { p.edit().remove(key).apply() }
    }

    private fun numberOf(id: String) = id.removePrefix("l").toIntOrNull() ?: 0

    /** The text [init] found was written by another version (or cannot be read as v2): the first write over it keeps it in PREF_BAK. */
    private var foreign = false

    // The stored text from another version is copied to PREF_BAK once (the first write after it is read), before it is written over.
    // Blank text is never kept: it would only replace an earlier backup with nothing.
    private fun persist() {
        val p = prefs ?: return
        if (foreign) {
            foreign = false
            val old = p.get(PadStore.PREF)
            if (old != null && old.isNotBlank()) p.put(PadStore.PREF_BAK, old)
        }
        p.put(PadStore.PREF, PadStore.save(docs, generalId.ifEmpty { currentId }))
    }

    private fun notify(docId: String?, currentChanged: Boolean, by: Any?) {
        for (l in listeners.toList()) l.padsChanged(docId, currentChanged, by)
    }

    fun addListener(l: Listener) { if (l !in listeners) listeners += l }
    fun removeListener(l: Listener) { listeners -= l }

    /** Picked by the person: in an app with a layout of its own until the focus leaves it, anywhere else for good. */
    fun use(id: String, by: Any? = null) {
        if (docs.none { it.id == id }) return
        waiting = false
        if (ofApp() == null && generalId != id) { generalId = id; persist() }
        if (id == currentId) return
        currentId = id
        notify(id, true, by)
    }

    private fun newId(): String { seq += 1; return "l$seq" }

    private const val COPY = " copy"

    /** [name] with " copy" added; a long name gives way, so it still ends in it. */
    fun copyName(name: String) = name.take(PadStore.NAME_MAX - COPY.length).trimEnd() + COPY

    private fun names(except: String? = null) = docs.filter { it.id != except }.map { it.name }

    /** A new layout at the end of the list (not made current), or null at [PadStore.MAX_LAYOUTS]. */
    fun create(name: String, start: Start, by: Any? = null): PadDoc? {
        if (docs.size >= PadStore.MAX_LAYOUTS) return null
        val n = PadStore.uniqueName(PadStore.cleanName(name) ?: "Layout", names())
        val id = newId()
        val d = when (start) {
            Start.GAMEPAD -> PadDocs.gamepad(id, n)
            Start.CONTROLLER -> PadDocs.controller(id, n)
            Start.SHOOTER -> PadDocs.readyMade(id, n, ReadyMade.SHOOTER)
            Start.RACING -> PadDocs.readyMade(id, n, ReadyMade.RACING)
            Start.PLATFORM -> PadDocs.readyMade(id, n, ReadyMade.PLATFORM)
            Start.COPY -> current.copy(id = id, name = n)
            Start.BLANK -> PadDocs.blank(id, n)
        }
        return append(d, by)
    }

    /** [doc], read from a file, as a new layout with an id and a name of its own (not made current); null at the limit. */
    fun addCopy(doc: PadDoc, by: Any? = null): PadDoc? =
        if (docs.size >= PadStore.MAX_LAYOUTS) null else append(doc.copy(id = newId(), name = PadStore.uniqueName(doc.name, names())), by)

    private fun append(d: PadDoc, by: Any?): PadDoc {
        docs = docs + d
        persist()
        notify(d.id, false, by)
        return d
    }

    /** A copy of [id] named "<name> copy" right after it, or null at the limit or for an unknown id. */
    fun duplicate(id: String, by: Any? = null): PadDoc? {
        val src = docs.firstOrNull { it.id == id } ?: return null
        if (docs.size >= PadStore.MAX_LAYOUTS) return null
        val n = PadStore.uniqueName(copyName(src.name), names())
        val d = src.copy(id = newId(), name = n)
        val at = docs.indexOfFirst { it.id == id } + 1
        docs = docs.take(at) + d + docs.drop(at)
        persist()
        notify(d.id, false, by)
        return d
    }

    /** False for an unknown id or a name with nothing in it. A name another layout has gets a number. */
    fun rename(id: String, name: String, by: Any? = null): Boolean {
        val clean = PadStore.cleanName(name) ?: return false
        if (docs.none { it.id == id }) return false
        val n = PadStore.uniqueName(clean, names(except = id))
        if (docs.first { it.id == id }.name == n) return true
        docs = docs.map { if (it.id == id) it.copy(name = n) else it }
        persist()
        notify(id, false, by)
        return true
    }

    /** False for an unknown id and for the last layout. Deleting the current one makes the first current. */
    fun delete(id: String): Boolean {
        if (docs.size <= 1 || docs.none { it.id == id }) return false
        val was = id == currentId
        docs = docs.filter { it.id != id }
        if (generalId == id) generalId = docs.first().id
        if (appLayouts.any { it.layoutId == id }) { appLayouts = appLayouts.filter { it.layoutId != id }; persistApps() }
        if (was) currentId = ofApp() ?: generalId
        persist()
        notify(id, was, null)
        return true
    }

    /** Replaces layout [id] by what [change] makes of it ([by] is the caller, passed on to the listeners); nothing changes when it returns the same. */
    fun edit(id: String, by: Any, change: (PadDoc) -> PadDoc) {
        val old = docs.firstOrNull { it.id == id } ?: return
        val new = change(old).copy(id = id)
        if (new == old) return
        docs = docs.map { if (it.id == id) new else it }
        persist()
        notify(id, false, by)
    }
}

/**
 * Undo as snapshots: up to [max] earlier documents per layout id. Owned by one window; main thread only.
 * A snapshot holds the name it had, so the caller keeps the current name when it restores one (a rename is not an Undo step).
 */
class PadHistory(private val max: Int = 30) {
    private val stacks = HashMap<String, ArrayDeque<PadDoc>>()

    fun push(docId: String, before: PadDoc) {
        val s = stacks.getOrPut(docId) { ArrayDeque() }
        s.addLast(before)
        while (s.size > max) s.removeFirst()
    }

    fun undo(docId: String): PadDoc? = stacks[docId]?.removeLastOrNull()

    fun canUndo(docId: String): Boolean = stacks[docId]?.isNotEmpty() == true

    fun clear(docId: String) { stacks.remove(docId) }

    private val seen = HashMap<String, PadDoc>()

    /**
     * What a window does with its Undo steps when [PadRepo.Listener.padsChanged] is called: they go for a deleted layout, for a
     * reset ([docId] null) and for another window's change of a layout's content ([by] not [me]); never for a switch, for a new layout,
     * or for a rename (the name is not part of an Undo step). [docs] is the repository's list after the change.
     */
    fun heard(docId: String?, by: Any?, me: Any, docs: List<PadDoc>) {
        if (docId == null) { stacks.clear(); seen.clear(); docs.forEach { seen[it.id] = it }; return }
        val d = docs.firstOrNull { it.id == docId }
        if (d == null) { clear(docId); seen.remove(docId); return }
        val before = seen.put(docId, d)
        if (by !== me && before?.copy(name = "") != d.copy(name = "")) clear(docId)
    }
}
