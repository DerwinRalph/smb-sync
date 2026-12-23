package com.example.smbsync

import java.io.File

/** Where photo backup puts files deleted on the phone, inside the PC backup folder, and its list. */
const val PC_TRASH = "$APP_DIR/deleted"
const val PC_TRASH_LIST = "$APP_DIR/deleted.tsv"

class DeleteResult(val onPc: Int, val onPhone: Int, val held: Int, val errors: List<String>, val moved: Set<String> = emptySet()) {
    fun summary(): String {
        val parts = ArrayList<String>()
        if (onPc > 0) parts += "$onPc deleted on PC"
        if (onPhone > 0) parts += "$onPhone deleted on phone"
        if (held > 0) parts += "$held deletions waiting for you"
        return parts.joinToString(", ")
    }
}

/**
 * Two-way deletes for photo backup. A file both sides had (it is in the backup's state file) and that is now
 * gone from one side is deleted on the other: into the PC's .smbsync/deleted folder or the phone's trash, so it
 * can be got back for [keepMs]. Nothing is deleted when a side can't be read, when the other side's file has
 * changed since the backup, or (unless [allowMany]) when more than half of the files seem gone at once, or when
 * the PC has none of them any more (another drive or folder in its place).
 */
class DeleteSync(
    private val root: File,
    private val pc: Remote,
    private val stateFile: File,
    private val phoneTrash: SwapTrash,
    private val log: (LogType, String, Long) -> Unit = { _, _, _ -> },
    private val stopped: () -> Boolean = { false },
    private val now: () -> Long = System::currentTimeMillis,
    private val keepMs: Long = 30L * 86_400_000,
    private val allowMany: Boolean = false,
    /** True for a phone file that is a small copy this phone swapped in for the backed-up original. */
    private val swapped: (rel: String, size: Long, mtime: Long) -> Boolean = { _, _, _ -> false },
    private val scanned: (File) -> Unit = {},
    /** Files that may have been moved rather than deleted: left alone. */
    private val unsure: Set<String> = emptySet(),
    /** Looks for files that were moved on the PC, so the phone follows instead of deleting. */
    private val moves: FollowMoves? = null,
) {
    private val listing = PcListing(pc)

    fun run(): DeleteResult {
        val entries = loadBackedUp(stateFile)
        val errors = ArrayList<String>()
        emptyPcTrash()
        if (entries.isEmpty()) return DeleteResult(0, 0, 0, errors)
        // A phone folder that can't be read or looks empty says nothing about what was deleted.
        if (root.list().isNullOrEmpty()) return DeleteResult(0, 0, 0, errors)
        if (!pc.isConnected) pc.connect()
        if (!pc.baseExists() || listing.dir("") == null) return DeleteResult(0, 0, 0, errors)

        val forget = HashSet<String>()
        val delPc = ArrayList<Pair<BackedUp, String>>()
        var phoneHas = 0
        val delPhone = ArrayList<BackedUp>()
        for (e in entries.values) {
            if (stopped()) throw SyncAbort("Stopped")
            if (e.rel in unsure) continue
            val phoneFile = File(root, e.rel)
            val onPhone = phoneFile.isFile
            if (onPhone) phoneHas++
            if (!listing.knows(e.target)) continue
            val pcFile = listing.file(e.target)
            when {
                !onPhone && pcFile == null -> forget += e.rel
                !onPhone -> if (pcFile!!.size == e.size) delPc += e to pcFile.path else forget += e.rel // changed on the PC: keep it
                pcFile == null -> {
                    val len = phoneFile.length()
                    val mt = phoneFile.lastModified()
                    // Changed on the phone since the backup: keep it (the next backup copies it again).
                    if ((len == e.size && mt == e.mtime) || swapped(e.rel, len, mt)) delPhone += e else forget += e.rel
                }
            }
        }

        val moved = if (delPhone.isEmpty() || moves == null) emptySet() else moves.followPc(delPhone, entries, scanned)
        if (moved.isNotEmpty()) {
            delPhone.removeAll { it.rel in moved }
            saveBackedUp(stateFile, entries.values)
        }

        val count = delPc.size + delPhone.size
        val nothingLeft = delPhone.isNotEmpty() && delPhone.size == phoneHas - moved.size
        if ((nothingLeft || count >= 20 && count * 2 > entries.size) && !allowMany) {
            log(LogType.ERROR, errLine(Err.HELD, "", (if (nothingLeft) "None of them are in the PC folder any more. " else "") + "${plural(count, "file")} waiting. Tap to review."), 0)
            rewrite(entries, forget)
            return DeleteResult(0, 0, count, errors, moved)
        }

        var onPc = 0
        // Listed first, then moved: if the connection drops in between, nothing is left behind unlisted.
        val dests = delPc.map { (_, at) -> freeTrashName(at) }
        if (delPc.isNotEmpty()) writePcTrashList(readPcTrashList() + delPc.mapIndexed { i, (_, at) -> "${dests[i]}\t${now()}\t$at" })
        for ((i, del) in delPc.withIndex()) {
            val (e, at) = del
            if (stopped()) break
            try {
                pc.mkdirs(dests[i].substringBeforeLast('/', ""))
                pc.move(at, dests[i])
                try { pc.deleteFile("$APP_DIR/1080p/${e.target}") } catch (_: Exception) {}
                forget += e.rel
                onPc++
                log(LogType.DEL_PC, e.target, e.size)
            } catch (ex: Exception) {
                if (lostConnection(ex)) {
                    rewrite(entries, forget)
                    throw SyncAbort("PC not reachable")
                }
                errors += "${e.target}: ${friendlyError(ex)}"
                log(LogType.ERROR, errLine(fileErr(ex, Err.DELETE), e.rel, "On the PC: " + rawError(ex)), 0)
            }
        }

        var onPhone = 0
        for (e in delPhone) {
            if (stopped()) break
            val f = File(root, e.rel)
            try {
                phoneTrash.put(f, now())
                scanned(f)
                forget += e.rel
                onPhone++
                log(LogType.DEL_PHONE, e.rel, e.size)
            } catch (ex: Exception) {
                errors += "${e.rel}: ${ex.message}"
                log(LogType.ERROR, errLine(Err.DELETE, e.rel, "On the phone: " + rawError(ex)), 0)
            }
        }
        rewrite(entries, forget)
        if (stopped()) throw SyncAbort("Stopped")
        return DeleteResult(onPc, onPhone, 0, errors, moved)
    }

    private fun rewrite(entries: Map<String, BackedUp>, forget: Set<String>) {
        if (forget.isEmpty()) return
        saveBackedUp(stateFile, entries.values.filter { it.rel !in forget })
    }

    private fun freeTrashName(target: String): String {
        val first = "$PC_TRASH/$target"
        if (!exists(first)) return first
        val dot = first.lastIndexOf('.').takeIf { it > first.lastIndexOf('/') } ?: first.length
        return first.substring(0, dot) + " (" + now() + ")" + first.substring(dot)
    }

    private fun exists(rel: String) = try { pc.stat(rel); true } catch (_: Exception) { false }

    private fun readPcTrashList(): List<String> = try {
        val buf = java.io.ByteArrayOutputStream()
        pc.download(PC_TRASH_LIST, buf, {}, { false })
        buf.toString(Charsets.UTF_8.name()).lines().filter { it.isNotBlank() }
    } catch (_: Exception) {
        emptyList()
    }

    private fun writePcTrashList(lines: List<String>) {
        pc.mkdirs(APP_DIR)
        pc.upload(PC_TRASH_LIST, lines.joinToString("") { "$it\n" }.byteInputStream(), now(), {}, { false })
    }

    /** Deletes for good what has been in the PC's .smbsync/deleted folder longer than [keepMs]. */
    private fun emptyPcTrash() {
        try {
            if (!pc.isConnected) pc.connect()
            val lines = readPcTrashList()
            if (lines.isEmpty()) return
            val keep = lines.filter { l ->
                val p = l.split('\t')
                val at = p.getOrNull(1)?.toLongOrNull() ?: return@filter false
                if (now() - at < keepMs) return@filter true
                try { pc.deleteFile(p[0]) } catch (_: Exception) {}
                false
            }
            if (keep.size != lines.size) writePcTrashList(keep)
        } catch (_: Exception) {
        }
    }
}
