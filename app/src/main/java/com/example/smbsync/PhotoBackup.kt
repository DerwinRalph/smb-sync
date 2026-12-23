package com.example.smbsync

import java.io.File
import java.io.FileInputStream

/** Work id, log file and progress key used for photo backup (folder pairs use UUIDs). */
const val PHOTOS_ID = "photos"

/** The app's hidden folder inside the PC backup folder: marker, and what the PC video shrinker writes. */
const val APP_DIR = ".smbsync"
/** Tells the PC video shrinker "this folder is a photo backup"; it only works on folders that have it. */
const val MARKER = "$APP_DIR/backup.json"
const val SHRINKER_STATUS = "$APP_DIR/status.json"
/** The "shrink now" note left at the top of the PC share; Windows tells the shrinker the moment it appears. */
const val SHRINK_REQUEST = ".smbsync-request"

/**
 * Leaves the "shrink now" note at the top of the share [shareRoot] (a connection with no folder set),
 * naming the backup folder inside it. Only that one app file is written.
 */
fun requestShrink(shareRoot: Remote, pcFolder: String, now: Long) {
    val text = cleanPath(pcFolder) + "\n" + now + "\n"
    shareRoot.upload(SHRINK_REQUEST, text.byteInputStream(), now, {}, { false })
}

/** Stop: cancels the video the PC is making; the marker's "paused" keeps it stopped until Resume. */
fun requestStop(shareRoot: Remote, now: Long) {
    shareRoot.upload(".smbsync-stop", "stop\n$now\n".byteInputStream(), now, {}, { false })
}

/** Asks the PC to try these failed videos again; read (and removed) by its next pass. */
fun putRetries(pc: Remote, rels: List<String>, now: Long) {
    pc.mkdirs(APP_DIR)
    pc.upload("$APP_DIR/retry.tsv", rels.joinToString("") { "$it\n" }.byteInputStream(), now, {}, { false })
}

/** The PC video shrinker's record of every video it has handled (JSON lines). */
const val SHRINKER_MANIFEST = "$APP_DIR/shrinker/manifest.jsonl"

private fun flag(text: String, key: String) =
    Regex(""""$key"\s*:\s*(true|false)""").find(text)?.groupValues?.get(1) != "false"

private val SHRINK_PART = Regex(""""shrink"\s*:\s*\{[^}]*\}""")

/** The "shrink" settings object in a marker's text, with spaces removed ("" if there is none). */
fun shrinkPart(text: String): String = SHRINK_PART.find(text)?.value?.replace(Regex("\\s"), "") ?: ""

/** Whether the PC should make video copies for this backup, from a marker's text (missing = yes). */
fun markerEnabled(text: String): Boolean =
    flag(text, "enabled") && flag(text, "shrinkVideos") && !Regex(""""paused"\s*:\s*true""").containsMatchIn(text)

/** Tells this phone from others in the marker; the same after a reinstall. Set at start. */
var phoneId = ""

private fun textOf(marker: String, key: String) = Regex(""""$key"\s*:\s*"([^"]*)"""").find(marker)?.groupValues?.get(1) ?: ""

private fun readMarker(pc: Remote): String? = try {
    val buf = java.io.ByteArrayOutputStream()
    pc.download(MARKER, buf, {}, { false })
    buf.toString(Charsets.UTF_8.name())
} catch (_: Exception) {
    null
}

/** The name of another phone that already backs up to this folder, or null. */
fun otherPhone(pc: Remote): String? {
    if (!pc.isConnected) pc.connect()
    val m = readMarker(pc) ?: return null
    val id = textOf(m, "phoneId")
    return if (id.isEmpty() || phoneId.isEmpty() || id == phoneId) null else textOf(m, "phone").ifEmpty { "another phone" }
}

/** Marker contents for this phone; `enabled` and `shrinkVideos` mirror the two switches. */
fun markerJson(ps: PhotoSettings): String = """{
  "app": "SMB Sync",
  "kind": "photo backup",
  "version": 1,
  "enabled": ${ps.auto},
  "shrinkVideos": ${ps.shrinkVideos},
  "paused": ${ps.shrinkPaused},
  "shrink": {"minSizeMb": ${ps.minSizeMb}, "above": ${ps.aboveP}, "target": ${ps.targetP}, "hdr": "${ps.hdrMode}", "slowMotion": ${ps.shrinkSlowMo}, "quality": "${ps.quality}", "minSavingPercent": ${ps.minSavingPercent}},
  "phoneId": "$phoneId",
  "phone": "${(android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL).replace("\"", "")}",
  "phoneFolder": "${ps.phoneFolder.replace("\\", "/").replace("\"", "")}",
  "updated": ${System.currentTimeMillis()}
}
"""

/**
 * Makes sure the marker in the PC folder exists and says the same On/Off as [text]. An existing marker with
 * the same On/Off is left alone. Only ever writes inside the app's own .smbsync folder.
 */
fun putMarker(pc: Remote, text: String, now: Long, stopped: () -> Boolean = { false }, takeOver: Boolean = false): Boolean {
    val have = try {
        val buf = java.io.ByteArrayOutputStream()
        pc.download(MARKER, buf, {}, stopped)
        buf.toString(Charsets.UTF_8.name())
    } catch (_: Exception) {
        null
    }
    // Rewritten only when the switches or the shrink settings changed.
    if (have != null) {
        val theirs = textOf(have, "phoneId")
        val mine = textOf(text, "phoneId")
        if (theirs.isNotEmpty() && theirs != mine && !takeOver) return false // another phone's folder
        if (theirs == mine && markerEnabled(have) == markerEnabled(text) && shrinkPart(have) == shrinkPart(text)) return false
    }
    pc.mkdirs(APP_DIR)
    pc.upload(MARKER, text.toByteArray().inputStream(), now, {}, stopped)
    return true
}

/** One file the backup will copy. [target] differs from [rel] when the PC already has another file by that name. */
class BackupItem(val rel: String, val target: String, val size: Long, val mtime: Long) {
    val renamed: Boolean get() = target != rel
}

class BackupResult(
    val sent: Int, val bytes: Long, val alreadyThere: Int, val errors: List<String>,
    /** What was copied this run: PC path and size. */
    val files: List<Pair<String, Long>> = emptyList(),
) {
    fun summary(): String {
        val parts = ArrayList<String>()
        if (sent > 0) parts += "$sent sent to PC"
        if (errors.isNotEmpty()) parts += if (errors.size == 1) "1 error" else "${errors.size} errors"
        if (parts.isEmpty()) return "Everything is backed up"
        return parts.joinToString(", ") + if (bytes > 0) " (${fmtBytes(bytes)})" else ""
    }
}

/**
 * Copies photos and videos from a phone folder to a PC folder. Backup only: it never deletes or
 * overwrites anything on either side. A file is skipped once the PC has it, and remembered in
 * [stateFile] so later runs don't re-check it.
 */
class PhotoBackup(
    private val root: File,
    private val pc: Remote,
    private val stateFile: File,
    private val log: (LogType, String, Long) -> Unit = { _, _, _ -> },
    private val progress: (Progress) -> Unit = {},
    private val stopped: () -> Boolean = { false },
    private val now: () -> Long = System::currentTimeMillis,
    /** Files changed more recently than this may still be being written by the camera. */
    private val minAgeMs: Long = 15_000,
    /** Contents of the marker file left in the PC folder; null = don't write one (tests). */
    private val marker: String? = null,
    /** True for a phone file that is a small copy this phone swapped in: its original is already on the PC. */
    private val swapped: (rel: String, size: Long, mtime: Long) -> Boolean = { _, _, _ -> false },
    /** Wait for files the camera saved moments ago instead of leaving them for the next run. */
    private val waitForNew: Boolean = false,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
) {
    private class Done(val size: Long, val mtime: Long)

    private val done = HashMap<String, Done>()
    private var alreadyThere = 0

    private fun loadState() {
        done.clear()
        if (!stateFile.exists()) return
        stateFile.forEachLine { line ->
            val p = line.split('\t')
            if (p.size >= 3) {
                val size = p[1].toLongOrNull()
                val mtime = p[2].toLongOrNull()
                if (size != null && mtime != null) done[p[0]] = Done(size, mtime)
            }
        }
    }

    private fun remember(rel: String, size: Long, mtime: Long, target: String) {
        done[rel] = Done(size, mtime)
        appendLine(stateFile, "$rel\t$size\t$mtime\t$target")
    }

    /** Phone files under [root], skipping hidden ones (".thumbnails", ".trashed-…", Samsung ".temp-…"). */
    private fun phoneFiles(): List<Triple<String, Long, Long>> {
        val out = ArrayList<Triple<String, Long, Long>>()
        fun walk(dir: File, rel: String) {
            if (stopped()) throw SyncAbort("Stopped")
            val kids = dir.listFiles() ?: if (rel.isEmpty()) throw SyncAbort("Can't read the phone folder") else return
            for (f in kids.sortedBy { it.name }) {
                if (f.name.startsWith(".")) continue
                val r = if (rel.isEmpty()) f.name else "$rel/${f.name}"
                if (f.isDirectory) walk(f, r)
                else if (f.isFile) out += Triple(r, f.length(), f.lastModified())
            }
        }
        if (!root.isDirectory) throw SyncAbort("Phone folder not found: ${root.path}")
        walk(root, "")
        return out
    }

    /** Works out what needs copying. Reads the PC but changes nothing. */
    fun plan(): List<BackupItem> {
        loadState()
        alreadyThere = 0
        progress(Progress("Looking for new photos…"))
        fun isNew(rel: String, size: Long, mtime: Long): Boolean {
            val d = done[rel]
            return !(d != null && d.size == size && d.mtime == mtime) && !swapped(rel, size, mtime)
        }
        var files = phoneFiles()
        if (waitForNew) {
            val newest = files.filter { (r, s, m) -> isNew(r, s, m) }.maxOfOrNull { it.third } ?: 0L
            val wait = newest + minAgeMs - now()
            if (wait > 0) {
                progress(Progress("Waiting for the camera to finish saving…"))
                sleep(minOf(wait, minAgeMs) + 500)
                files = phoneFiles()
            }
        }
        val cutoff = now() - minAgeMs
        val todo = files.filter { (rel, size, mtime) -> isNew(rel, size, mtime) && mtime <= cutoff }
        if (todo.isEmpty()) return emptyList()

        progress(Progress("Checking the PC…"))
        if (!pc.isConnected) pc.connect()
        val items = ArrayList<BackupItem>()
        for ((dir, files) in todo.groupBy { pcPath(it.first).substringBeforeLast('/', "") }) {
            if (stopped()) throw SyncAbort("Stopped")
            val onPc = try {
                pc.list(dir).associateBy { it.name.lowercase() }
            } catch (e: Exception) {
                if (lostConnection(e)) throw SyncAbort("PC not reachable")
                emptyMap() // folder doesn't exist on the PC yet
            }
            val taken = onPc.keys.toHashSet()
            for ((rel, size, mtime) in files) {
                val target = pcPath(rel)
                val name = target.substringAfterLast('/')
                val there = onPc[name.lowercase()]
                when {
                    there == null && name.lowercase() !in taken -> {
                        items += BackupItem(rel, target, size, mtime)
                        taken += name.lowercase()
                    }
                    there != null && !there.dir && there.size == size && samePhoto(rel, there, mtime) -> {
                        // Already on the PC (copied before this app, or by an earlier version of it).
                        remember(rel, size, mtime, target)
                        alreadyThere++
                    }
                    else -> {
                        // Copied as "name (2)" earlier, and forgotten since (a recheck or reinstall).
                        val twin = numbered(name).let { r -> onPc.values.firstOrNull { !it.dir && it.size == size && kotlin.math.abs(it.mtime - mtime) <= 2000 && r.matches(it.name) } }
                        if (twin != null) {
                            remember(rel, size, mtime, if (dir.isEmpty()) twin.name else "$dir/${twin.name}")
                            alreadyThere++
                            continue
                        }
                        val alt = freeName(name, taken)
                        taken += alt.lowercase()
                        items += BackupItem(rel, if (dir.isEmpty()) alt else "$dir/$alt", size, mtime)
                    }
                }
            }
        }
        return items
    }

    /** Matches "IMG_1 (2).jpg", "IMG_1 (3).jpg", … for "IMG_1.jpg". */
    private fun numbered(name: String): Regex {
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        return Regex(Regex.escape(name.substring(0, dot)) + " \\(\\d+\\)" + Regex.escape(name.substring(dot)), RegexOption.IGNORE_CASE)
    }

    /** "IMG_1.jpg" → "IMG_1 (2).jpg", "IMG_1 (3).jpg", … whichever is free. */
    private fun freeName(name: String, taken: Set<String>): String {
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var n = 2
        while (true) {
            val c = "$base ($n)$ext"
            if (c.lowercase() !in taken) return c
            n++
        }
    }

    /**
     * Whether [there], with the same name and size, really is the phone's [rel]. RAW photos often have the same size.
     * The same date settles it (copies keep the date); otherwise pieces of both files are compared.
     */
    private fun samePhoto(rel: String, there: Meta, mtime: Long): Boolean {
        if (kotlin.math.abs(there.mtime - mtime) <= 2000) return true
        return try {
            FileBytes(File(root, rel)).use { a -> pc.open(there.path).use { b -> samePieces(a, b) } }
        } catch (e: Exception) {
            if (lostConnection(e)) throw SyncAbort("PC not reachable")
            false // can't tell: a second copy is better than none
        }
    }

    private fun existsOnPc(rel: String): Boolean = try {
        pc.stat(rel)
        true
    } catch (_: Exception) {
        false
    }

    /** Leaves (or updates) the marker that lets the PC video shrinker find this backup folder. */
    private fun writeMarker() {
        val text = marker ?: return
        try {
            if (!pc.isConnected) pc.connect() // nothing new to copy: not connected yet
            if (putMarker(pc, text, now(), stopped)) log(LogType.INFO, "Told the PC video shrinker about this backup folder", 0)
        } catch (e: Exception) {
            log(LogType.INFO, "Couldn't write the backup marker: ${friendlyError(e)}", 0)
        }
    }

    fun run(): BackupResult {
        val items = plan()
        writeMarker()
        val errors = ArrayList<String>()
        if (alreadyThere > 0) log(LogType.INFO, "$alreadyThere already on the PC", 0)
        if (items.isEmpty()) return BackupResult(0, 0, alreadyThere, errors)

        val total = items.sumOf { it.size }
        log(LogType.INFO, "${items.size} new files, ${fmtBytes(total)} to copy", 0)
        var moved = 0L
        var sent = 0
        var sentBytes = 0L
        val sentFiles = ArrayList<Pair<String, Long>>()
        var sampleTime = System.currentTimeMillis()
        var sampleMoved = 0L
        var speed = 0L
        val madeDirs = HashSet<String>()
        items.forEachIndexed { i, item ->
            if (stopped()) throw SyncAbort(if (sent > 0) "Stopped – $sent sent to PC" else "Stopped")
            val phase = "Backing up  ${item.rel}"
            fun report(fileDone: Long) {
                val t = System.currentTimeMillis()
                if (t - sampleTime >= 1000) {
                    speed = (moved + fileDone - sampleMoved) * 1000 / (t - sampleTime)
                    sampleTime = t
                    sampleMoved = moved + fileDone
                }
                progress(Progress(phase, index = i + 1, count = items.size, fileDone = fileDone, fileSize = item.size,
                    totalDone = moved + fileDone, totalBytes = total, speed = speed))
            }
            report(0)
            try {
                val dir = item.target.substringBeforeLast('/', "")
                if (madeDirs.add(dir)) pc.mkdirs(dir)
                // Last check right before writing, so nothing on the PC is ever replaced.
                if (existsOnPc(item.target)) throw IllegalStateException("a file named ${item.target} appeared on the PC; skipped")
                FileInputStream(File(root, item.rel)).use { input ->
                    pc.upload(item.target, input, item.mtime, { report(it) }, stopped)
                }
                val got = pc.stat(item.target).size
                if (got != item.size) throw IllegalStateException("PC copy is $got bytes, phone file is ${item.size}")
                remember(item.rel, item.size, item.mtime, item.target)
                sent++
                sentBytes += item.size
                sentFiles += item.target to item.size
                if (item.renamed) log(LogType.CONFLICT, "${item.rel} → ${item.target} (" + (if (item.target == pcPath(item.rel)) "Windows can't store that name" else "PC has a different file with that name") + ")", item.size)
                else log(LogType.UP, item.rel, item.size)
            } catch (e: Exception) {
                if (stopped()) throw SyncAbort(if (sent > 0) "Stopped – $sent sent to PC" else "Stopped")
                // The rest would fail the same way: one message, and the next run carries on from here.
                if (!pc.isConnected || lostConnection(e)) throw SyncAbort("PC not reachable" + if (sent > 0) " – $sent sent to PC" else "")
                val msg = "${item.rel}: ${friendlyError(e)}"
                errors += msg
                log(LogType.ERROR, errLine(fileErr(e, Err.COPY), item.rel, rawError(e)), 0)
            }
            moved += item.size
        }
        return BackupResult(sent, sentBytes, alreadyThere, errors, sentFiles)
    }
}

/** Compares size and five 64 KB pieces, spread from start to end. */
fun samePieces(a: Bytes, b: Bytes): Boolean {
    if (a.size != b.size) return false
    val n = minOf(65_536L, a.size)
    return (0..4L).map { (a.size - n) * it / 4 }.distinct().all { a.read(it, n.toInt()).contentEquals(b.read(it, n.toInt())) }
}

/** Tells the PC which files just arrived complete, so it can shrink them at once instead of waiting. */
fun putArrived(pc: Remote, files: List<Pair<String, Long>>, now: Long) {
    if (files.isEmpty()) return
    pc.mkdirs(APP_DIR)
    pc.upload("$APP_DIR/arrived.tsv", files.joinToString("") { "${it.first}\t${it.second}\n" }.byteInputStream(), now, {}, { false })
}
