package com.example.smbsync

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Every error the app shows: a fixed code, a short title, and one line saying what to do or what happens next. */
enum class Err(val code: String, val title: String, val hint: String) {
    PC_UNREACHABLE("PC-01", "PC not reachable", "Check that the PC is on and on the same network."),
    SIGN_IN("PC-02", "Sign-in failed", "Check the username and password for this PC."),
    APP_OFF("PC-03", "PC app not running", "Starts after you sign in to Windows."),
    APP_SILENT("PC-04", "PC app stopped responding", "Continues on the next backup."),
    SHARE("PC-05", "PC folder not found", "Check the PC folder in the settings."),
    PC_FULL("PC-06", "Not enough space on PC", "Free up space on the PC."),
    VID_AUDIO("VID-01", "Unsupported audio format", "Not shrunk. Original kept."),
    VID_DAMAGED("VID-02", "Video file is damaged", "Not shrunk. Original kept."),
    VID_FAILED("VID-03", "Conversion failed", "Not shrunk. Original kept."),
    VID_SPACE("VID-04", "Not enough space on PC", "Free up space on the PC. Original kept."),
    COPY("FILE-01", "Could not copy file", "Retries on the next run."),
    REPLACE("FILE-02", "Could not replace video", "Original kept on phone."),
    DENIED("FILE-03", "Access denied", "Check this file's permissions on the PC."),
    DELETE("FILE-04", "Could not delete file", "Retries on the next run."),
    IN_USE("FILE-05", "File is open on the PC", "Close it there. Retries on the next run."),
    READ_DIR("FILE-06", "Could not read folder", "Skipped this time. Nothing in it was changed."),
    NAME_CLASH("FILE-07", "File and folder share a name", "Rename one of them."),
    HELD("DEL-01", "Deletions need confirmation", "Many files are gone from one side."),
    PERMISSION("APP-01", "Storage permission needed", "Allow \"All files access\" for this app."),
    SAFETY("SYNC-01", "Stopped for safety", "One side looks empty. Nothing was deleted."),
    OVERLAP("SYNC-02", "Folder used by photo backup", "Choose another PC folder for this pair."),
    OTHER_PHONE("SYNC-03", "Another phone uses this folder", "New photos are still copied. Shrinking and deletions are paused."),
    PC_MOVED("PC-07", "PC has a new address", "Update it to continue."),
    PHONE_FULL("FILE-08", "Not enough space on phone", "Original kept on phone."),
    MOVE("FILE-09", "Could not move file on PC", "Retries on the next run."),
    MAYBE_MOVED("FILE-10", "Video may have been moved", "The original on the PC is kept."),
    BAD_NAME("FILE-11", "Name not allowed on Windows", "Rename it to sync it. Nothing was changed."),
    RUN("RUN-01", "Could not finish", "Retries on the next run."),
    ;

    /** About a video the PC couldn't shrink. */
    val video: Boolean get() = code.startsWith("VID-")

    companion object {
        fun of(code: String) = entries.firstOrNull { it.code == code }
    }
}

/** Separates the parts of a structured log line (error, shrunk, replaced, skipped). */
const val SEP = '\u001F'

fun errLine(err: Err, rel: String, detail: String) = "${err.code}$SEP$rel$SEP$detail"

/** One thing that is wrong now. [rel] is the file, or empty when it concerns the whole run. */
data class Problem(
    val err: Err, val rel: String, val detail: String = "",
    val first: Long = 0, val last: Long = 0, val ignored: Boolean = false,
) {
    val key: String get() = "${err.code}|$rel"
    val name: String get() = rel.trimEnd('/').substringAfterLast('/')

    companion object {
        /** From an ERROR log line; null for lines written by older versions. */
        fun parse(line: String, time: Long = 0): Problem? {
            val p = line.split(SEP, limit = 3)
            if (p.size < 3) return null
            return Problem(Err.of(p[0]) ?: return null, p[1], p[2], time, time)
        }
    }
}

/** The original error with its causes, for the details screen and the shared log. */
fun rawError(e: Throwable): String {
    val seen = LinkedHashSet<String>()
    var t: Throwable? = e
    while (t != null && seen.size < 5) {
        seen += t.javaClass.simpleName + (t.message?.let { ": $it" } ?: "")
        t = t.cause
    }
    return seen.joinToString(" | ").take(600)
}

/** The error for one file; [default] unless the PC gave a more precise reason. */
fun fileErr(e: Throwable, default: Err): Err {
    val t = rawError(e)
    return when {
        "STATUS_DISK_FULL" in t -> Err.PC_FULL
        "STATUS_SHARING_VIOLATION" in t -> Err.IN_USE
        "STATUS_ACCESS_DENIED" in t -> Err.DENIED
        else -> default
    }
}

/** The error for a run that ended early; null when the user stopped it. */
fun runErr(e: Throwable): Err? {
    val msg = e.message ?: ""
    if (e is SyncAbort) return when {
        msg.startsWith("Stopped") -> null
        msg.startsWith("PC not reachable") || msg.startsWith("Connection to the PC was lost") -> Err.PC_UNREACHABLE
        "permission" in msg -> Err.PERMISSION
        msg.startsWith("Safety stop") -> Err.SAFETY
        msg == OVERLAP -> Err.OVERLAP
        msg.startsWith("Folder not found on the PC") -> Err.SHARE
        else -> Err.RUN
    }
    val friendly = friendlyError(e)
    val raw = rawError(e)
    return when {
        isUnreachable(friendly) -> Err.PC_UNREACHABLE
        "STATUS_LOGON_FAILURE" in raw || "STATUS_ACCOUNT_" in raw -> Err.SIGN_IN
        "STATUS_BAD_NETWORK_NAME" in raw || "STATUS_OBJECT_" in raw -> Err.SHARE
        else -> fileErr(e, Err.RUN)
    }
}

/** The PC's error for a video, also for entries from PC versions that didn't write a code yet. */
fun videoErr(code: String, reason: String): Err = Err.of(code)?.takeIf { it.video } ?: when {
    "its sound" in reason -> Err.VID_AUDIO
    "ffprobe" in reason || "Invalid data" in reason -> Err.VID_DAMAGED
    "No space left" in reason -> Err.VID_SPACE
    else -> Err.VID_FAILED
}

/** Why the PC left a video as it is, in two or three words. */
fun skipReason(reason: String): String = when {
    reason.startsWith("slow-motion") -> "Slow motion"
    reason.startsWith("already") -> "Already small"
    reason.startsWith("BT.2020") -> "Unknown colors"
    reason.startsWith("HDR") -> "HDR"
    reason.startsWith("smaller than") -> "Below the size limit"
    reason.startsWith("not above") -> "Below the resolution limit"
    "would only save" in reason -> "Little to save"
    else -> reason.replaceFirstChar { it.uppercase() }.take(40)
}

/**
 * The problems after a run. When the run finished ([complete]) only what went wrong this time remains, so
 * anything fixed disappears. When it was cut short, file problems from before stay, since they weren't checked.
 * First-seen times and "ignored" carry over. The second list holds problems that weren't there before.
 */
fun mergeProblems(old: List<Problem>, fresh: List<Problem>, complete: Boolean, now: Long): Pair<List<Problem>, List<Problem>> {
    val before = old.associateBy { it.key }
    val out = LinkedHashMap<String, Problem>()
    for (p in fresh) {
        val was = before[p.key]
        out[p.key] = p.copy(first = was?.first ?: now, last = now, ignored = was?.ignored ?: false)
    }
    if (!complete) for (p in old) if (p.rel.isNotEmpty() && p.key !in out) out[p.key] = p
    return out.values.toList() to out.values.filter { it.key !in before }
}

/** What is wrong right now, per folder pair and for photo backup ([PHOTOS_ID]); shown outside the log. */
object ProblemStore {
    private var file: File? = null
    val all = MutableStateFlow<Map<String, List<Problem>>>(emptyMap())

    @Synchronized
    fun init(ctx: Context) {
        if (file != null) return
        val f = File(ctx.applicationContext.filesDir, "problems.json")
        file = f
        try {
            if (f.exists()) all.value = fromJson(f.readText())
        } catch (_: Exception) {
        }
    }

    fun of(owner: String): List<Problem> = all.value[owner] ?: emptyList()

    @Synchronized
    private fun set(owner: String, list: List<Problem>) {
        all.value = if (list.isEmpty()) all.value - owner else all.value + (owner to list)
        val f = file ?: return
        try {
            val tmp = File(f.path + ".tmp")
            tmp.writeText(toJson(all.value))
            tmp.renameTo(f)
        } catch (_: Exception) {
        }
    }

    /** Records a run's problems and returns the ones that are new. */
    @Synchronized
    fun update(owner: String, fresh: List<Problem>, complete: Boolean, now: Long = System.currentTimeMillis()): List<Problem> {
        val (list, new) = mergeProblems(of(owner), fresh, complete, now)
        set(owner, list)
        return new
    }

    fun ignore(owner: String, key: String) = set(owner, of(owner).map { if (it.key == key) it.copy(ignored = true) else it })
    fun showIgnored() = all.value.keys.toList().forEach { o -> set(o, of(o).map { it.copy(ignored = false) }) }
    fun clear(owner: String) = set(owner, emptyList())

    fun toJson(m: Map<String, List<Problem>>): String = JSONObject().apply {
        m.forEach { (o, list) ->
            put(o, JSONArray().apply {
                list.forEach { p ->
                    put(JSONObject().put("code", p.err.code).put("rel", p.rel).put("detail", p.detail)
                        .put("first", p.first).put("last", p.last).put("ignored", p.ignored))
                }
            })
        }
    }.toString()

    private fun fromJson(text: String): Map<String, List<Problem>> {
        val o = JSONObject(text)
        return o.keys().asSequence().associateWith { k ->
            val a = o.getJSONArray(k)
            (0 until a.length()).map { a.getJSONObject(it) }.mapNotNull { j ->
                Err.of(j.optString("code"))?.let {
                    Problem(it, j.optString("rel"), j.optString("detail"), j.optLong("first"), j.optLong("last"), j.optBoolean("ignored"))
                }
            }
        }
    }
}

/**
 * Writes one run's log and collects its problems on the way. A file problem that was already known isn't
 * logged again by scheduled runs; they only count it, so an hourly backup doesn't fill the log with it.
 */
class RunLog(private val out: SyncLog, private val known: Set<String>, private val manual: Boolean) {
    val problems = LinkedHashMap<String, Problem>()
    private var repeated = 0

    fun add(type: LogType, text: String, size: Long = 0) {
        val p = if (type == LogType.ERROR) Problem.parse(text) else null
        if (p != null) {
            problems[p.key] = p
            if (!manual && p.rel.isNotEmpty() && p.key in known) {
                repeated++
                return
            }
        }
        out.add(type, text, size)
    }

    fun problem(err: Err, rel: String, detail: String) = add(LogType.ERROR, errLine(err, rel, detail))

    /** A problem that isn't from this run (the PC failed on a video earlier): logged once, when first heard of. */
    fun still(err: Err, rel: String, detail: String) {
        val p = Problem(err, rel, detail)
        if (p.key in known) problems[p.key] = p else problem(err, rel, detail)
    }

    fun finish() {
        if (repeated > 0) out.add(LogType.INFO, "${plural(repeated, "earlier problem")} not solved yet")
        out.trim()
    }
}
