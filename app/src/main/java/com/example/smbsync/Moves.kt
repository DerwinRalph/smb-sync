package com.example.smbsync

import java.io.File

/** One line of the backup's memory: a phone file and where its copy is on the PC. */
class BackedUp(val rel: String, val size: Long, val mtime: Long, val target: String)

fun loadBackedUp(f: File): LinkedHashMap<String, BackedUp> {
    val m = LinkedHashMap<String, BackedUp>()
    if (f.exists()) f.forEachLine { line ->
        val p = line.split('\t')
        val size = p.getOrNull(1)?.toLongOrNull()
        val mtime = p.getOrNull(2)?.toLongOrNull()
        if (p.size >= 3 && size != null && mtime != null) m[p[0]] = BackedUp(p[0], size, mtime, p.getOrNull(3)?.ifEmpty { null } ?: p[0])
    }
    return m
}

fun saveBackedUp(f: File, list: Collection<BackedUp>) {
    val tmp = File(f.path + ".tmp")
    tmp.writeText(list.joinToString("") { "${it.rel}\t${it.size}\t${it.mtime}\t${it.target}\n" })
    if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
}

/** Adds a line to one of the app's lists; a line cut short by a crash never runs into the new one. */
fun appendLine(f: File, line: String) {
    val torn = f.length() > 0 && java.io.RandomAccessFile(f, "r").use { it.seek(it.length() - 1); it.read() != '\n'.code }
    f.appendText((if (torn) "\n" else "") + line + "\n")
}

/** What is in the PC's folders, each read once. */
class PcListing(private val pc: Remote) {
    private val dirs = HashMap<String, Map<String, Meta>?>()

    /** The folder's contents by lower-case name; empty = the folder is gone, null = couldn't tell. */
    fun dir(dir: String): Map<String, Meta>? = dirs.getOrPut(dir) {
        try {
            pc.list(dir).associateBy { it.name.lowercase() }
        } catch (_: Exception) {
            if (dir.isEmpty()) return@getOrPut try { if (pc.baseExists()) null else emptyMap() } catch (_: Exception) { null }
            // The folder is only "gone" if its parent can be listed and doesn't have it.
            val parent = dir(dir.substringBeforeLast('/', "")) ?: return@getOrPut null
            if (parent.containsKey(dir.substringAfterLast('/').lowercase())) null else emptyMap()
        }
    }

    fun knows(rel: String) = dir(rel.substringBeforeLast('/', "")) != null

    /** The file at [rel]. Versions before 2.4.1 noted names with spaces or dots at the ends that the PC keeps without. */
    fun file(rel: String): Meta? {
        val d = dir(rel.substringBeforeLast('/', "")) ?: return null
        val name = rel.substringAfterLast('/').lowercase()
        return listOf(name, name.trim(), pcName(name)).firstNotNullOfOrNull { n -> d[n]?.takeIf { !it.dir } }
    }
}

/** A file somewhere, for finding out where another one went. */
class Seen(val rel: String, val size: Long, val mtime: Long) {
    val name: String get() = rel.substringAfterLast('/')
}

/**
 * Finds the file that used to be called [name]: same size and date; if several fit, the one that kept its name.
 * A file with the same name and size but another date also counts, as some apps change the date when moving.
 */
fun findMoved(name: String, size: Long, mtime: Long, among: Collection<Seen>): Seen? {
    val type = name.substringAfterLast('.', "").lowercase()
    val fits = among.filter { it.size == size && size > 0 && it.name.substringAfterLast('.', "").lowercase() == type }
    val dated = fits.filter { kotlin.math.abs(it.mtime - mtime) <= 2000 }
    return dated.singleOrNull() ?: dated.filter { it.name == name }.singleOrNull() ?: fits.filter { it.name == name }.singleOrNull()
}

/** "a.jpg" → "a (2).jpg", … until [taken] says no. */
fun freeRel(rel: String, taken: (String) -> Boolean): String {
    if (!taken(rel)) return rel
    val dot = rel.lastIndexOf('.').takeIf { it > rel.lastIndexOf('/') + 1 } ?: rel.length
    var n = 2
    while (true) {
        val c = rel.substring(0, dot) + " ($n)" + rel.substring(dot)
        if (!taken(c)) return c
        n++
    }
}

class MoveResult(
    val moved: Int, val old: Set<String>, val unsure: Set<String>,
    /** Small copies on the phone whose original isn't in this PC folder: not backed up here, so they need copying. */
    val notBackedUp: Set<String> = emptySet(),
)

/**
 * Keeps the PC in step when a photo or video is moved to another album or renamed on the phone: its PC copy is
 * moved the same way. Without this a move looks like a delete plus a new file, which for a shrunk video would
 * throw away the full-quality original and back up the small copy instead. Nothing is ever deleted here.
 *
 * Shrunk videos are always followed; other files only when [all] is set (deletions are synced).
 */
class FollowMoves(
    private val root: File, private val pc: Remote, private val stateFile: File, private val ledger: SwapLedger,
    private val all: Boolean,
    private val log: (LogType, String, Long) -> Unit = { _, _, _ -> },
    private val stopped: () -> Boolean = { false },
) {
    private fun onPc(rel: String): Long? = try { pc.stat(rel).size } catch (_: Exception) { null }

    fun run(): MoveResult {
        val entries = loadBackedUp(stateFile)
        val swaps = ledger.all()
        // A recheck or reinstall empties the backup's memory, but shrunk videos aren't sent again, so they would
        // stay forgotten. The ledger still knows them.
        val lost = swaps.values.filter { it.rel !in entries && it.origSize > 0 }.map { BackedUp(it.rel, it.origSize, it.copyMtime, it.rel) }
        val (here, away) = lost.partition { File(root, it.rel).isFile }
        // Only if the original really is here. It isn't in a newly chosen PC folder, or when the video was deleted
        // and then restored on the phone; taking it for "deleted on the PC" would delete the phone's copy.
        val notHere = HashSet<String>()
        if (here.isNotEmpty()) {
            if (!pc.isConnected) pc.connect()
            val listing = PcListing(pc)
            val found = here.filter { b ->
                if (!listing.knows(b.rel)) return@filter false
                (listing.file(b.rel)?.size == b.size).also { if (!it) notHere += b.rel }
            }
            found.forEach { entries[it.rel] = it }
            if (found.isNotEmpty()) saveBackedUp(stateFile, entries.values)
        }
        val missing = entries.values.filter { (all || it.rel in swaps) && !File(root, it.rel).isFile } + away
        if (missing.isEmpty()) return MoveResult(0, emptySet(), emptySet(), notHere)
        val new = ArrayList<Seen>()
        root.walkTopDown().onEnter { it == root || !it.name.startsWith(".") }.filter { it.isFile && !it.name.startsWith(".") }.forEach {
            val rel = it.relativeTo(root).invariantSeparatorsPath
            if (rel !in entries && rel !in notHere) new += Seen(rel, it.length(), it.lastModified())
        }
        if (new.isEmpty()) return MoveResult(0, emptySet(), emptySet(), notHere)
        if (!pc.isConnected) pc.connect()
        val old = HashSet<String>()
        val unsure = HashSet<String>()
        for (e in missing) {
            if (stopped()) break
            val swap = swaps[e.rel]
            val size = swap?.copySize ?: e.size
            val to = findMoved(e.rel.substringAfterLast('/'), size, swap?.copyMtime ?: e.mtime, new)
            if (to == null) {
                // Several files could be this video: leave its original alone rather than guess.
                if (swap != null && new.any { it.size == size && it.name.substringAfterLast('.', "").equals(e.rel.substringAfterLast('.', ""), true) }) {
                    unsure += e.rel
                    log(LogType.ERROR, errLine(Err.MAYBE_MOVED, e.rel, "More than one file on the phone matches it"), 0)
                }
                continue
            }
            if (onPc(e.target) != e.size) continue // no longer the file that was backed up
            try {
                val dest = freeRel(pcPath(to.rel)) { onPc(it) != null }
                pc.mkdirs(dest.substringBeforeLast('/', ""))
                pc.move(e.target, dest)
                entries.remove(e.rel)
                entries[to.rel] = BackedUp(to.rel, e.size, if (swap != null) e.mtime else to.mtime, dest)
                saveBackedUp(stateFile, entries.values)
                if (swap != null) ledger.rename(e.rel, to.rel, to.mtime)
                new.remove(to)
                old += e.rel
                log(LogType.MOVED, "${e.rel}$SEP${to.rel}", 0)
            } catch (ex: Exception) {
                unsure += e.rel // still where it was; tried again next time
                log(LogType.ERROR, errLine(fileErr(ex, Err.MOVE), e.rel, rawError(ex)), 0)
            }
        }
        return MoveResult(old.size, old, unsure, notHere)
    }

    /**
     * The other way round: [gone] files disappeared from their place on the PC. Those found elsewhere on the PC
     * were moved there, so the phone's files are moved the same way. Updates [entries]; returns the ones handled.
     */
    fun followPc(gone: List<BackedUp>, entries: MutableMap<String, BackedUp>, scanned: (File) -> Unit): Set<String> {
        val known = entries.values.map { it.target.lowercase() }.toHashSet()
        val seen = ArrayList<Seen>()
        var complete = true
        fun walk(dir: String) {
            if (stopped()) { complete = false; return }
            for (m in try { pc.list(dir) } catch (_: Exception) { complete = false; return }) {
                if (m.name.startsWith(".")) continue
                if (m.dir) walk(m.path) else if (m.path.lowercase() !in known) seen += Seen(m.path, m.size, m.mtime)
            }
        }
        walk("")
        // Part of the PC couldn't be read: they may be there, so nothing counts as deleted this time.
        if (!complete) return gone.map { it.rel }.toSet()
        val swaps = ledger.all()
        val done = HashSet<String>()
        for (e in gone) {
            val to = findMoved(e.target.substringAfterLast('/'), e.size, e.mtime, seen) ?: continue
            val from = File(root, e.rel)
            val dest = File(root, to.rel)
            done += e.rel // moved, not deleted: whatever happens next, the phone's file stays
            if (dest.exists()) continue
            val time = from.lastModified()
            dest.parentFile?.mkdirs()
            if (!from.renameTo(dest)) continue
            entries.remove(e.rel)
            entries[to.rel] = BackedUp(to.rel, e.size, if (e.rel in swaps) e.mtime else time, to.rel)
            if (e.rel in swaps) ledger.rename(e.rel, to.rel, dest.lastModified())
            seen.remove(to)
            scanned(from)
            scanned(dest)
            log(LogType.MOVED, "${e.rel}$SEP${to.rel}", 0)
        }
        return done
    }
}

// ---------------------------------------------------------------- the PC's list of shrunk videos

const val SWAP_LIST = "$APP_DIR/swapped.tsv"

private fun readText(pc: Remote, rel: String): String? = try {
    val buf = java.io.ByteArrayOutputStream()
    pc.download(rel, buf, {}, { false })
    buf.toString(Charsets.UTF_8.name())
} catch (_: Exception) {
    null
}

private fun parseSwapList(text: String): LinkedHashMap<String, Long> {
    val m = LinkedHashMap<String, Long>()
    text.lineSequence().forEach { l ->
        val p = l.split('\t')
        val n = p.getOrNull(1)?.trim()?.toLongOrNull()
        if (n != null && p[0].isNotEmpty()) m[p[0]] = n
    }
    return m
}

/**
 * Tells the PC which videos are small copies on this phone (it never remakes those). Lines from before, such as
 * another install's, stay unless their video [moved]. Written only if something changed.
 */
fun putSwapList(pc: Remote, ledger: SwapLedger, moved: Set<String>, now: Long): Boolean {
    val have = readText(pc, SWAP_LIST)
    val list = parseSwapList(have ?: "")
    moved.forEach { list.remove(it) }
    ledger.all().values.forEach { list[it.rel] = it.copySize }
    val text = list.entries.joinToString("") { "${it.key}\t${it.value}\n" }
    if (text == (have ?: "")) return false
    pc.mkdirs(APP_DIR)
    pc.upload(SWAP_LIST, text.byteInputStream(), now, {}, { false })
    return true
}

/**
 * After a reinstall or on a new phone this app doesn't know which videos are small copies, and would back all of
 * them up again as "name (2)". The PC's list says which they are. Returns how many were recognised.
 */
fun recallSwaps(root: File, pc: Remote, ledger: SwapLedger, now: Long): Int {
    if (ledger.exists) return 0
    if (!pc.isConnected) pc.connect()
    val list = parseSwapList(readText(pc, SWAP_LIST) ?: return 0)
    val sizes = parseManifest(readText(pc, SHRINKER_MANIFEST) ?: "")
    var n = 0
    for ((rel, size) in list) {
        val f = File(root, rel)
        if (!f.isFile || f.length() != size) continue
        ledger.add(SwapLedger.Swap(rel, size, f.lastModified(), sizes[rel]?.srcSize ?: try { pc.stat(rel).size } catch (_: Exception) { 0 }, now))
        n++
    }
    return n
}

// ---------------------------------------------------------------- folders that must not be shared

/** Whether two PC folders are the same or one is inside the other. */
fun sameOrInside(shareA: String, pathA: String, shareB: String, pathB: String): Boolean {
    if (!cleanShare(shareA).equals(cleanShare(shareB), true) || cleanShare(shareA).isEmpty()) return false
    val a = cleanPath(pathA).lowercase()
    val b = cleanPath(pathB).lowercase()
    return a == b || a.isEmpty() || b.isEmpty() || a.startsWith("$b/") || b.startsWith("$a/")
}

const val OVERLAP = "Folder used by photo backup"

/** True if [dir] or a folder above it in the share holds a photo backup. [share] is a connection to the share's top. */
fun insidePhotoBackup(share: Remote, dir: String): Boolean {
    val parts = cleanPath(dir).split('/').filter { it.isNotEmpty() }
    return (0 until parts.size).any { n ->
        val at = parts.take(n).joinToString("/")
        try { share.stat((if (at.isEmpty()) "" else "$at/") + MARKER); true } catch (_: Exception) { false }
    }
}
