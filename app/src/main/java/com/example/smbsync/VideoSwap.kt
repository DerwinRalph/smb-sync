package com.example.smbsync

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

/** The PC video shrinker's record of every video it handled (`.smbsync/shrinker/manifest.jsonl`). */
class ShrunkEntry(
    val rel: String, val status: String, val srcSize: Long, val srcSha: String, val outSize: Long, val outSha: String,
    /** Why the PC left it as it is or couldn't shrink it. */
    val reason: String = "",
    /** The PC's error code for a failed video, and when the PC handled it (its clock). */
    val code: String = "",
    val at: Long = 0,
)

private fun jsonString(line: String, key: String): String? {
    val m = Regex(""""$key"\s*:\s*"((?:[^"\\]|\\.)*)"""").find(line) ?: return null
    val raw = m.groupValues[1]
    val out = StringBuilder()
    var i = 0
    while (i < raw.length) {
        val c = raw[i]
        if (c == '\\' && i + 1 < raw.length) {
            when (val n = raw[i + 1]) {
                'u' -> if (i + 5 < raw.length) {
                    out.append(raw.substring(i + 2, i + 6).toInt(16).toChar()); i += 6; continue
                }
                'n' -> out.append('\n')
                't' -> out.append('\t')
                else -> out.append(n)
            }
            i += 2
        } else {
            out.append(c); i++
        }
    }
    return out.toString()
}

private fun jsonLong(line: String, key: String): Long =
    Regex(""""$key"\s*:\s*(-?\d+)""").find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0

/** Reads the manifest (one JSON object per line, later lines win) without a JSON library. */
fun parseManifest(text: String): Map<String, ShrunkEntry> {
    val m = LinkedHashMap<String, ShrunkEntry>()
    text.lineSequence().filter { it.isNotBlank() }.forEach { l ->
        val rel = jsonString(l, "rel") ?: return@forEach
        m[rel] = ShrunkEntry(
            rel, jsonString(l, "status") ?: "", jsonLong(l, "src_size"), jsonString(l, "src_sha256") ?: "",
            jsonLong(l, "out_size"), jsonString(l, "out_sha256") ?: "", jsonString(l, "reason") ?: "",
            jsonString(l, "code") ?: "", jsonLong(l, "at"),
        )
    }
    return m
}

private val VIDEO_EXT = setOf("mp4", "mov", "m4v", "3gp", "mkv") // the ones the PC looks at

/** Backed-up videos still at full size on the phone, by what is holding them up. */
class ShrinkLeft(
    /** The PC hasn't looked at these yet. */
    val waiting: List<String>,
    /** The PC tried and couldn't. */
    val failed: List<String>,
    /** The small copy is ready, but the video is newer than the "replace videos" age. */
    val tooNew: List<String>,
)

/**
 * Checks every video the backup knows ([stateFile]) that is still the original on the phone against the PC's
 * [manifest]. Videos the PC decided to leave alone (slow motion, already small) don't count, nor do those
 * stored on the PC under another name, which are never swapped, nor the [small] copies already on this phone.
 */
fun shrinkLeft(root: File, stateFile: File, manifest: Map<String, ShrunkEntry>, minAgeDays: Int, now: Long, small: Map<String, SwapLedger.Swap> = emptyMap()): ShrinkLeft {
    val known = LinkedHashMap<String, Long>()
    if (stateFile.exists()) stateFile.forEachLine { l ->
        val p = l.split('\t')
        val size = p.getOrNull(1)?.toLongOrNull()
        if (size == null || p[0].substringAfterLast('.', "").lowercase() !in VIDEO_EXT) return@forEachLine
        if ((p.getOrNull(3)?.ifEmpty { null } ?: p[0]) == p[0]) known[p[0]] = size else known.remove(p[0])
    }
    val waiting = ArrayList<String>()
    val failed = ArrayList<String>()
    val tooNew = ArrayList<String>()
    val cutoff = now - minAgeDays * 86_400_000L
    for ((rel, size) in known) {
        val f = File(root, rel)
        if (small[rel]?.copySize == size) continue // a small copy that was itself backed up
        if (!f.isFile || f.length() != size) continue // gone, or already the small copy
        val e = manifest[rel]
        when {
            e == null || e.srcSize != size -> waiting += rel
            e.status == "failed" -> failed += rel
            e.status == "shrunk" && f.lastModified() > cutoff -> tooNew += rel
        }
    }
    return ShrinkLeft(waiting, failed, tooNew)
}

fun sha256(f: File): String {
    val md = MessageDigest.getInstance("SHA-256")
    f.inputStream().use { input ->
        val buf = ByteArray(1 shl 20)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
        }
    }
    return md.digest().joinToString("") { "%02x".format(it) }
}

/**
 * Videos this phone has swapped for their small copies: rel, size and time of the copy now on the phone,
 * the original's size, when. Kept outside the backup memory so a recheck never forgets them.
 */
class SwapLedger(private val file: File) {
    /** False until something was swapped or recalled: a fresh install. */
    val exists: Boolean get() = file.exists()

    class Swap(val rel: String, val copySize: Long, val copyMtime: Long, val origSize: Long, val at: Long)

    fun all(): Map<String, Swap> {
        if (!file.exists()) return emptyMap()
        val m = HashMap<String, Swap>()
        file.forEachLine { l ->
            val p = l.split('\t')
            // A line cut short by a crash is skipped; the others still count.
            val n = p.drop(1).map { it.toLongOrNull() }
            if (p.size == 5 && n.none { it == null }) m[p[0]] = Swap(p[0], n[0]!!, n[1]!!, n[2]!!, n[3]!!)
        }
        return m
    }

    fun add(s: Swap) = appendLine(file, "${s.rel}\t${s.copySize}\t${s.copyMtime}\t${s.origSize}\t${s.at}")

    /** The video now has another name or album. */
    fun rename(from: String, to: String, mtime: Long) {
        val m = all().toMutableMap()
        val s = m.remove(from) ?: return
        m[to] = Swap(to, s.copySize, mtime, s.origSize, s.at)
        val tmp = File(file.path + ".tmp")
        tmp.writeText("")
        SwapLedger(tmp).let { t -> m.values.forEach(t::add) }
        if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
    }

    /** True when the phone file at [rel] is the small copy this phone put there (so it is already backed up). */
    fun isSwappedCopy(rel: String, size: Long, mtime: Long): Boolean =
        all()[rel]?.let { it.copySize == size && it.copyMtime == mtime } ?: false
}

/**
 * The phone's own trash for replaced originals: a hidden folder next to the backed-up folder (same storage,
 * so moving in and out is instant), with an index of where each file came from.
 */
class SwapTrash(private val dir: File) {
    private val index = File(dir, "index.tsv")

    fun put(original: File, now: Long): File {
        dir.mkdirs()
        File(dir, ".nomedia").let { if (!it.exists()) it.createNewFile() }
        val dest = File(dir, "${now}_${original.name}")
        if (!original.renameTo(dest)) throw IllegalStateException("couldn't move ${original.name} to the app's trash")
        index.appendText("${dest.name}\t${original.path}\t$now\n")
        return dest
    }

    /** Puts a file back where it came from (used if the swap can't finish). */
    fun restore(trashed: File, original: File) {
        if (!trashed.renameTo(original)) throw IllegalStateException("couldn't put ${original.name} back from the trash")
    }

    /** Copies [original] into the trash (it stays where it is) and checks the copy against [sha]. */
    fun keepCopy(original: File, sha: String, now: Long): File {
        dir.mkdirs()
        File(dir, ".nomedia").let { if (!it.exists()) it.createNewFile() }
        val dest = File(dir, "${now}_${original.name}")
        try {
            overwrite(original, dest)
            if (dest.length() != original.length() || sha256(dest) != sha) throw IllegalStateException("the trash copy of ${original.name} didn't match")
        } catch (e: Exception) {
            dest.delete()
            throw e
        }
        index.appendText("${dest.name}\t${original.path}\t$now\n")
        return dest
    }

    /** Deletes a trash file and its index line (the original was put back). */
    fun forget(trashed: File) {
        trashed.delete()
        if (index.exists()) index.writeText(index.readLines().filter { it.isNotBlank() && it.substringBefore('\t') != trashed.name }.joinToString("") { "$it\n" })
    }

    /** Files in the trash: name in the trash, where it came from, when it was put there. */
    fun items(): List<Triple<File, String, Long>> {
        if (!index.exists()) return emptyList()
        return index.readLines().mapNotNull { l ->
            val p = l.split('\t')
            if (p.size < 3) null else Triple(File(dir, p[0]), p[1], p[2].toLongOrNull() ?: 0)
        }.filter { it.first.exists() }
    }

    fun size(): Long = items().sumOf { it.first.length() }

    /** Deletes what has been in the trash at least [keepMs] (0 = everything). Returns how many bytes it freed. */
    fun empty(now: Long, keepMs: Long): Long {
        var freed = 0L
        val keep = ArrayList<String>()
        if (index.exists()) index.readLines().forEach { l ->
            val p = l.split('\t')
            val f = if (p.size >= 3) File(dir, p[0]) else null
            val at = p.getOrNull(2)?.toLongOrNull() ?: 0
            if (f == null || !f.exists()) return@forEach
            if (now - at >= keepMs) {
                val len = f.length()
                if (f.delete()) freed += len else keep += l
            } else keep += l
        }
        if (index.exists()) index.writeText(keep.joinToString("") { "$it\n" })
        // Copies the app was making when it was closed never got a line; their name says when they were made.
        val listed = keep.map { it.substringBefore('\t') }.toHashSet()
        dir.listFiles()?.forEach { f ->
            val at = f.name.substringBefore('_', "").takeIf { it.length == 13 }?.toLongOrNull() ?: return@forEach
            if (!f.isFile || f.name in listed || now - at < keepMs) return@forEach
            val len = f.length()
            if (f.delete()) freed += len
        }
        return freed
    }
}

/**
 * Notes which video is being replaced, so that if the app is closed or the phone dies halfway, the next run puts
 * things right ([recover]). Empty while nothing is being replaced.
 */
class SwapJournal(private val file: File) {
    /** The small copy is being fetched to [tmp]; the video itself isn't touched yet. */
    fun fetching(rel: String, tmp: File) = file.writeText("$rel\t${tmp.path}\n")

    fun replacing(rel: String, tmp: File, original: File, trashed: File, srcSha: String, newSha: String, mtime: Long, size: Long) {
        val next = File(file.path + ".tmp")
        FileOutputStream(next).use { o ->
            o.write(listOf(rel, tmp.path, original.path, trashed.path, srcSha, newSha, mtime, size).joinToString("\t", postfix = "\n").toByteArray())
            o.fd.sync()
        }
        if (!next.renameTo(file)) { file.delete(); next.renameTo(file) }
    }

    fun clear() { file.delete() }

    /** Finishes or undoes a replacement that was cut off. Call before anything looks at the phone's videos. */
    fun recover(trash: SwapTrash, ledger: SwapLedger, now: Long, log: (LogType, String, Long) -> Unit, scanned: (File) -> Unit) {
        if (!file.exists()) return
        val p = file.readText().trimEnd('\n').split('\t')
        p.getOrNull(1)?.let { File(it) }?.takeIf { it.name.endsWith(".smbsync-new") }?.delete()
        val mtime = p.getOrNull(6)?.toLongOrNull()
        val size = p.getOrNull(7)?.toLongOrNull()
        if (mtime == null || size == null) return clear() // the video itself wasn't touched
        val rel = p[0]
        val video = File(p[2])
        val saved = File(p[3])
        if (!video.isFile) return clear() // deleted or moved since; the original stays in the trash for its time
        val sha = sha256(video)
        try {
            if (sha == p[5]) {
                video.setLastModified(mtime)
                if (rel !in ledger.all()) ledger.add(SwapLedger.Swap(rel, video.length(), video.lastModified(), size, now))
            } else if (sha == p[4]) {
                video.setLastModified(mtime)
                trash.forget(saved)
            } else {
                if (!saved.isFile || sha256(saved) != p[4]) throw IllegalStateException("its saved original is gone")
                overwrite(saved, video)
                if (sha256(video) != p[4]) throw IllegalStateException("it couldn't be written")
                video.setLastModified(mtime)
                trash.forget(saved)
                log(LogType.INFO, "Repaired $rel: the app was closed while replacing it", 0)
            }
            scanned(video)
            clear()
        } catch (e: Exception) {
            log(LogType.ERROR, errLine(Err.REPLACE, rel, "Interrupted earlier and not repaired: ${e.message}. The original is on the PC."), 0)
            if (!saved.isFile) clear()
        }
    }

    val pending: Boolean get() = file.exists()
}

/** One video the phone can swap: the phone's original and the PC's small copy of it. */
class SwapItem(val rel: String, val size: Long, val copySize: Long, val srcSha: String, val copySha: String) {
    val saves: Long get() = size - copySize
}

class SwapResult(val swapped: Int, val freed: Long, val skipped: List<String>) {
    fun summary(): String = when {
        swapped == 0 && skipped.isEmpty() -> "Nothing to free up"
        else -> "$swapped video${if (swapped == 1) "" else "s"} made smaller (${fmtBytes(freed)} freed)" +
            if (skipped.isNotEmpty()) ", ${skipped.size} skipped" else ""
    }
}

/**
 * Swaps the phone's big videos for the PC's 1080p copies, only when every check passes:
 * the PC made a copy; the video is old enough; the phone file is byte for byte the PC's original
 * (SHA-256) and that original is still on the PC; the downloaded copy matches the PC's (SHA-256).
 * The original goes to [trash], never straight to deletion; [ledger] remembers the swap.
 * [pc] is the backup folder on the PC.
 */
class VideoSwap(
    private val root: File,
    private val pc: Remote,
    private val ledger: SwapLedger,
    private val trash: SwapTrash,
    private val log: (LogType, String, Long) -> Unit = { _, _, _ -> },
    private val progress: (Progress) -> Unit = {},
    private val stopped: () -> Boolean = { false },
    private val now: () -> Long = System::currentTimeMillis,
    /** Only videos older than this many days (by file date). */
    private val minAgeDays: Int = 30,
    private val scanned: (File) -> Unit = {},
    private val freeSpace: () -> Long = { root.usableSpace },
    /** Frees space if it can (empties the app's trash when it isn't kept). */
    private val makeSpace: () -> Unit = {},
    private val journal: SwapJournal? = null,
) {
    fun manifest(): Map<String, ShrunkEntry> {
        if (!pc.isConnected) pc.connect()
        val buf = ByteArrayOutputStream()
        try {
            pc.download(SHRINKER_MANIFEST, buf, {}, stopped)
        } catch (_: Exception) {
            return emptyMap() // the PC hasn't made any copies yet
        }
        return parseManifest(buf.toString(Charsets.UTF_8.name()))
    }

    /** What could be swapped. Reads only: the expensive checks happen in [run]. */
    fun plan(): List<SwapItem> {
        val done = ledger.all()
        val cutoff = now() - minAgeDays * 86_400_000L
        return manifest().values.filter { it.status == "shrunk" && it.outSize in 1 until it.srcSize && it.rel !in done }
            .mapNotNull { e ->
                val f = File(root, e.rel)
                if (f.isFile && f.length() == e.srcSize && f.lastModified() <= cutoff) {
                    SwapItem(e.rel, e.srcSize, e.outSize, e.srcSha, e.outSha)
                } else null
            }
            .sortedBy { it.rel }
    }

    fun run(items: List<SwapItem> = plan()): SwapResult {
        var swapped = 0
        var freed = 0L
        val skipped = ArrayList<String>()
        fun skip(rel: String, why: String) {
            skipped += "$rel: $why"
            log(LogType.ERROR, errLine(Err.REPLACE, rel, why.replaceFirstChar { it.uppercase() }), 0)
        }
        items.forEachIndexed { i, it ->
            if (stopped()) throw SyncAbort(if (swapped > 0) "Stopped – $swapped videos made smaller" else "Stopped")
            val original = File(root, it.rel)
            progress(Progress("Freeing up space  ${it.rel}", index = i + 1, count = items.size))
            val mtime = original.lastModified()
            // 1. The phone's file is exactly the original the PC has.
            if (!original.isFile || original.length() != it.size) return@forEachIndexed skip(it.rel, "changed on the phone")
            if (sha256(original) != it.srcSha) return@forEachIndexed skip(it.rel, "differs from the PC's original")
            // 2. That original is still on the PC.
            val onPc = try {
                pc.stat(it.rel).size
            } catch (e: Exception) {
                if (lostConnection(e)) throw SyncAbort("PC not reachable")
                -1L
            }
            if (onPc != it.size) return@forEachIndexed skip(it.rel, "the original is no longer on the PC")
            // Room for the small copy and for the original's copy in the trash.
            val need = it.size + it.copySize + 50L * 1024 * 1024
            if (freeSpace() < need) makeSpace()
            if (freeSpace() < need) {
                skipped += "${it.rel}: no space"
                log(LogType.ERROR, errLine(Err.PHONE_FULL, it.rel, "Needs ${fmtBytes(need)} free, ${fmtBytes(freeSpace())} available"), 0)
                return@forEachIndexed
            }
            // 3. Fetch the small copy next to the original and check it.
            val tmp = File(original.parentFile, ".${original.name}.smbsync-new")
            journal?.fetching(it.rel, tmp)
            try {
                FileOutputStream(tmp).use { out -> pc.download("$APP_DIR/1080p/${it.rel}", out, {}, stopped) }
            } catch (e: Exception) {
                tmp.delete()
                if (lostConnection(e)) throw SyncAbort("PC not reachable")
                return@forEachIndexed skip(it.rel, "couldn't fetch the copy (${friendlyError(e)})")
            }
            if (tmp.length() != it.copySize || sha256(tmp) != it.copySha) {
                tmp.delete()
                return@forEachIndexed skip(it.rel, "the copy didn't arrive intact")
            }
            // Put back what the camera wrote (model, lens, location…); the copy is fine without it if that fails.
            try {
                FileBytes(original).use { b -> VideoInfo.of(b) }?.putInto(tmp)
            } catch (e: Exception) {
                log(LogType.INFO, "Camera info not copied for ${it.rel}: ${e.message}", 0)
            }
            val newSize = tmp.length()
            val newSha = sha256(tmp)
            // 4. A checked copy of the original into the trash, then the small copy written over the original in
            //    place. (Renaming files away and back makes Gallery lose the video.) Undone if anything fails.
            val trashed = try {
                trash.keepCopy(original, it.srcSha, now())
            } catch (e: Exception) {
                tmp.delete()
                return@forEachIndexed skip(it.rel, e.message ?: "couldn't copy it to the trash")
            }
            try {
                journal?.replacing(it.rel, tmp, original, trashed, it.srcSha, newSha, mtime, it.size)
                overwrite(tmp, original)
                if (original.length() != newSize || sha256(original) != newSha) throw IllegalStateException("copy didn't land intact")
            } catch (e: Exception) {
                val back = try {
                    overwrite(trashed, original)
                    original.length() == it.size && sha256(original) == it.srcSha
                } catch (_: Exception) {
                    false
                }
                if (back) { trash.forget(trashed); journal?.clear() }
                original.setLastModified(mtime)
                tmp.delete()
                return@forEachIndexed skip(it.rel, if (back) "couldn't put the copy in place; original kept" else "couldn't put the copy in place; original is in the app's trash")
            }
            tmp.delete()
            original.setLastModified(mtime)
            ledger.add(SwapLedger.Swap(it.rel, original.length(), original.lastModified(), it.size, now()))
            journal?.clear()
            scanned(original)
            swapped++
            freed += it.saves
            log(LogType.REPLACED, "${it.rel}$SEP${it.size}$SEP${it.copySize}", it.saves)
        }
        return SwapResult(swapped, freed, skipped)
    }

    /**
     * The "Restore video info" button. New swaps carry the camera info over by themselves; this is for videos
     * swapped before that, or if it ever failed. Reads it from the originals on the PC (a few KB each) and puts it
     * into the copies here; videos that already have it stay as they are. Returns how many were changed.
     */
    fun restoreInfo(): Int {
        val todo = ledger.all().values.sortedBy { it.rel }
        var done = 0
        todo.forEachIndexed { i, s ->
            if (stopped()) return done
            val f = File(root, s.rel)
            // Only a copy this app put there and nobody has changed since.
            if (!f.isFile || f.length() != s.copySize || f.lastModified() != s.copyMtime) return@forEachIndexed
            progress(Progress("Checking video info  ${s.rel}", index = i + 1, count = todo.size))
            if (!pc.isConnected) pc.connect()
            val changed = try {
                pc.open(s.rel).use { b -> if (b.size == s.origSize || s.origSize == 0L) VideoInfo.of(b)?.putInto(f) ?: false else false }
            } catch (e: Exception) {
                f.setLastModified(s.copyMtime)
                if (!pc.isConnected) throw SyncAbort("PC not reachable")
                log(LogType.INFO, "Camera info not restored for ${s.rel}: ${friendlyError(e)}", 0)
                false
            }
            f.setLastModified(s.copyMtime)
            if (changed) {
                ledger.add(SwapLedger.Swap(s.rel, f.length(), f.lastModified(), s.origSize, s.at))
                scanned(f)
                done++
            }
        }
        return done
    }
}

/** Writes [from]'s bytes over [to] in place (same file, so the media index keeps its entry), synced to disk. */
fun overwrite(from: File, to: File) {
    java.io.FileInputStream(from).use { input ->
        FileOutputStream(to).use { out ->
            input.copyTo(out, 1 shl 20)
            out.fd.sync()
        }
    }
}
