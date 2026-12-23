package com.example.smbsync

import java.io.File

/** Where photo backup puts files deleted on the phone, inside the PC backup folder, and its list. */
const val PC_TRASH = "$APP_DIR/deleted"
const val PC_TRASH_LIST = "$APP_DIR/deleted.tsv"

class DeleteResult(val onPc: Int, val onPhone: Int, val held: Int, val errors: List<String>) {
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
 * changed since the backup, or (unless [allowMany]) when more than half of the files seem gone at once.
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
) {
    private class Entry(val rel: String, val size: Long, val mtime: Long, val target: String)

    private fun load(): LinkedHashMap<String, Entry> {
        val m = LinkedHashMap<String, Entry>()
        if (!stateFile.exists()) return m
        stateFile.forEachLine { line ->
            val p = line.split('\t')
            val size = p.getOrNull(1)?.toLongOrNull()
            val mtime = p.getOrNull(2)?.toLongOrNull()
            if (p.size >= 3 && size != null && mtime != null) m[p[0]] = Entry(p[0], size, mtime, p.getOrNull(3)?.ifEmpty { null } ?: p[0])
        }
        return m
    }

    /** PC listings by folder: name (lower case) → size. null = couldn't tell; empty = the folder is gone. */
    private val dirs = HashMap<String, Map<String, Meta>?>()

    private fun pcDir(dir: String): Map<String, Meta>? = dirs.getOrPut(dir) {
        try {
            pc.list(dir).associateBy { it.name.lowercase() }
        } catch (_: Exception) {
            if (dir.isEmpty()) return@getOrPut null
            // The folder is only "gone" if its parent can be listed and doesn't have it.
            val parent = pcDir(dir.substringBeforeLast('/', "")) ?: return@getOrPut null
            if (parent.containsKey(dir.substringAfterLast('/').lowercase())) null else emptyMap()
        }
    }

    fun run(): DeleteResult {
        val entries = load()
        val errors = ArrayList<String>()
        emptyPcTrash()
        if (entries.isEmpty()) return DeleteResult(0, 0, 0, errors)
        // A phone folder that can't be read or looks empty says nothing about what was deleted.
        if (root.list().isNullOrEmpty()) return DeleteResult(0, 0, 0, errors)
        if (!pc.isConnected) pc.connect()
        if (!pc.baseExists() || pcDir("") == null) return DeleteResult(0, 0, 0, errors)

        val forget = HashSet<String>()
        val delPc = ArrayList<Entry>()
        val delPhone = ArrayList<Entry>()
        for (e in entries.values) {
            if (stopped()) throw SyncAbort("Stopped")
            val phoneFile = File(root, e.rel)
            val onPhone = phoneFile.isFile
            val listing = pcDir(e.target.substringBeforeLast('/', "")) ?: continue
            val pcFile = listing[e.target.substringAfterLast('/').lowercase()]?.takeIf { !it.dir }
            when {
                !onPhone && pcFile == null -> forget += e.rel
                !onPhone -> if (pcFile!!.size == e.size) delPc += e else forget += e.rel // changed on the PC: keep it
                pcFile == null -> {
                    val len = phoneFile.length()
                    val mt = phoneFile.lastModified()
                    // Changed on the phone since the backup: keep it (the next backup copies it again).
                    if ((len == e.size && mt == e.mtime) || swapped(e.rel, len, mt)) delPhone += e else forget += e.rel
                }
            }
        }

        val count = delPc.size + delPhone.size
        if (count >= 20 && count * 2 > entries.size && !allowMany) {
            log(LogType.ERROR, errLine(Err.HELD, "", "${plural(count, "file")} waiting. Tap to review."), 0)
            rewrite(entries, forget)
            return DeleteResult(0, 0, count, errors)
        }

        var onPc = 0
        val trashed = ArrayList<String>()
        for (e in delPc) {
            if (stopped()) break
            try {
                val dest = freeTrashName(e.target)
                pc.mkdirs(dest.substringBeforeLast('/', ""))
                pc.move(e.target, dest)
                trashed += "$dest\t${now()}\t${e.target}"
                try { pc.deleteFile("$APP_DIR/1080p/${e.target}") } catch (_: Exception) {}
                forget += e.rel
                onPc++
                log(LogType.DEL_PC, e.target, e.size)
            } catch (ex: Exception) {
                errors += "${e.target}: ${friendlyError(ex)}"
                log(LogType.ERROR, errLine(fileErr(ex, Err.DELETE), e.rel, "On the PC: " + rawError(ex)), 0)
            }
        }
        if (trashed.isNotEmpty()) writePcTrashList(readPcTrashList() + trashed)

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
        return DeleteResult(onPc, onPhone, 0, errors)
    }

    private fun rewrite(entries: Map<String, Entry>, forget: Set<String>) {
        if (forget.isEmpty()) return
        val tmp = File(stateFile.path + ".tmp")
        tmp.writeText(entries.values.filter { it.rel !in forget }.joinToString("") { "${it.rel}\t${it.size}\t${it.mtime}\t${it.target}\n" })
        if (!tmp.renameTo(stateFile)) { stateFile.delete(); tmp.renameTo(stateFile) }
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
