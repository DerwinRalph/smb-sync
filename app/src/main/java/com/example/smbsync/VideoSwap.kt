package com.example.smbsync

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

/** The PC video shrinker's record of every video it handled (`.smbsync/shrinker/manifest.jsonl`). */
class ShrunkEntry(
    val rel: String, val status: String, val srcSize: Long, val srcSha: String, val outSize: Long, val outSha: String,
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
            jsonLong(l, "out_size"), jsonString(l, "out_sha256") ?: "",
        )
    }
    return m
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
    class Swap(val rel: String, val copySize: Long, val copyMtime: Long, val origSize: Long, val at: Long)

    fun all(): Map<String, Swap> {
        if (!file.exists()) return emptyMap()
        val m = HashMap<String, Swap>()
        file.forEachLine { l ->
            val p = l.split('\t')
            if (p.size >= 5) m[p[0]] = Swap(p[0], p[1].toLong(), p[2].toLong(), p[3].toLong(), p[4].toLong())
        }
        return m
    }

    fun add(s: Swap) = file.appendText("${s.rel}\t${s.copySize}\t${s.copyMtime}\t${s.origSize}\t${s.at}\n")

    /** True when the phone file at [rel] is the small copy this phone put there (so it is already backed up). */
    fun isSwappedCopy(rel: String, size: Long, mtime: Long): Boolean =
        all()[rel]?.let { it.copySize == size && it.copyMtime == mtime } ?: false

    /** The list the PC reads to delete copies it no longer needs: one "rel<TAB>copy size" line each. */
    fun forPc(): String = all().values.joinToString("") { "${it.rel}\t${it.copySize}\n" }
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
        return freed
    }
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
) {
    private fun manifest(): Map<String, ShrunkEntry> {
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
            log(LogType.INFO, "Kept $rel: $why", 0)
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
            } catch (_: Exception) {
                -1L
            }
            if (onPc != it.size) return@forEachIndexed skip(it.rel, "the original is no longer on the PC")
            // 3. Fetch the small copy next to the original and check it.
            val tmp = File(original.parentFile, ".${original.name}.smbsync-new")
            try {
                FileOutputStream(tmp).use { out -> pc.download("$APP_DIR/1080p/${it.rel}", out, {}, stopped) }
            } catch (e: Exception) {
                tmp.delete()
                return@forEachIndexed skip(it.rel, "couldn't fetch the copy (${friendlyError(e)})")
            }
            if (tmp.length() != it.copySize || sha256(tmp) != it.copySha) {
                tmp.delete()
                return@forEachIndexed skip(it.rel, "the copy didn't arrive intact")
            }
            tmp.setLastModified(mtime)
            // 4. Original to the trash, copy in its place; undo if the second step fails.
            val trashed = try {
                trash.put(original, now())
            } catch (e: Exception) {
                tmp.delete()
                return@forEachIndexed skip(it.rel, e.message ?: "couldn't move it to the trash")
            }
            if (!tmp.renameTo(original)) {
                try {
                    trash.restore(trashed, original)
                } catch (_: Exception) {
                }
                tmp.delete()
                return@forEachIndexed skip(it.rel, "couldn't put the copy in place; original restored")
            }
            original.setLastModified(mtime)
            ledger.add(SwapLedger.Swap(it.rel, original.length(), original.lastModified(), it.size, now()))
            scanned(original)
            swapped++
            freed += it.saves
            log(LogType.INFO, "Made smaller: ${it.rel} (saves ${fmtBytes(it.saves)})", 0)
        }
        return SwapResult(swapped, freed, skipped)
    }
}
