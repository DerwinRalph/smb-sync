package com.example.smbsync

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

enum class SyncMode(val label: String, val arrow: String, val desc: String) {
    TWO_WAY("Two-way", "⇄", "Anything added or changed on either side is copied to the other."),
    TO_PC("Phone to PC", "→", "Only what you add or change on the phone is sent to the PC. PC changes are ignored."),
    TO_PHONE("PC to phone", "←", "Only what you add or change on the PC is brought to the phone. Phone changes are ignored."),
}

enum class ConflictPolicy(val label: String) {
    KEEP_BOTH("Keep both (rename phone copy)"),
    NEWER_WINS("Newer file wins"),
    PHONE_WINS("Phone version wins"),
    PC_WINS("PC version wins"),
    SKIP("Skip the file"),
}

enum class SchedType(val label: String) {
    MANUAL("Manual only"),
    INTERVAL("Repeat every…"),
    DAILY("At a set time"),
    /** Photo backup only. */
    NEW_PHOTOS("Soon after new photos"),
}

val DAY_LETTERS = listOf("M", "T", "W", "T", "F", "S", "S")
private val DAY_NAMES = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
const val ALL_DAYS = 127

fun fmtInterval(min: Long): String = when {
    min % 1440 == 0L -> if (min == 1440L) "day" else "${min / 1440} days"
    min % 60 == 0L -> if (min == 60L) "hour" else "${min / 60} hours"
    else -> "$min min"
}

fun fmtClock(minutesOfDay: Int, h24: Boolean = true): String {
    val h = minutesOfDay / 60
    val m = minutesOfDay % 60
    return if (h24) String.format(java.util.Locale.US, "%02d:%02d", h, m)
    else String.format(java.util.Locale.US, "%d:%02d %s", if (h % 12 == 0) 12 else h % 12, m, if (h < 12) "AM" else "PM")
}

/**
 * Next moment (epoch millis, strictly after [now]) that falls on an enabled weekday at [dailyAt]
 * minutes past midnight. [days] is a bit mask, bit 0 = Monday … bit 6 = Sunday. Null if no day is enabled.
 */
fun nextDailyTime(now: Long, dailyAt: Int, days: Int, zone: java.time.ZoneId = java.time.ZoneId.systemDefault()): Long? {
    if (days and ALL_DAYS == 0) return null
    val today = java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    for (offset in 0..7) {
        val date = today.plusDays(offset.toLong())
        if (days and (1 shl (date.dayOfWeek.value - 1)) == 0) continue
        val t = date.atTime(dailyAt / 60, dailyAt % 60).atZone(zone).toInstant().toEpochMilli()
        if (t > now) return t
    }
    return null
}

data class SyncPair(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "",
    val host: String = "",
    val share: String = "",
    val username: String = "",
    val password: String = "",
    /** Uses its own PC and sign-in instead of the saved one ([PairStore.linkPc] keeps the others up to date). */
    val ownPc: Boolean = false,
    /** Folder inside the share, '/' separated, no leading slash. Empty = share root. */
    val remotePath: String = "",
    /** Absolute path on the phone. */
    val localPath: String = "",
    val mode: SyncMode = SyncMode.TWO_WAY,
    val syncDeletions: Boolean = false,
    val conflict: ConflictPolicy = ConflictPolicy.KEEP_BOTH,
    val schedType: SchedType = SchedType.INTERVAL,
    /** For INTERVAL: minutes between runs (Android's minimum is 15). */
    val intervalMin: Long = 60,
    /** For DAILY: minutes past midnight, and a weekday bit mask (bit 0 = Monday). */
    val dailyAt: Int = 22 * 60,
    val days: Int = ALL_DAYS,
    /**
     * Things left out of the sync. An entry starting with '/' is a folder path relative to the pair's
     * root; anything else is a name pattern (* and ? wildcards) matched against every file and folder name.
     */
    val excludes: List<String> = emptyList(),
    /** Which side each excluded folder was picked on ("phone" or "pc"), for display; both sides skip it. */
    val excludeSides: Map<String, String> = emptyMap(),
    val wifiOnly: Boolean = true,
    val chargingOnly: Boolean = false,
    val subfolders: Boolean = true,
    val skipHidden: Boolean = true,
    val lastSync: Long = 0,
    val lastResult: String = "",
    val lastOk: Boolean = true,
) {
    val scheduleLabel: String get() = scheduleText(true)

    /** Short description of the schedule; [h24] chooses 22:30 or 10:30 PM. */
    fun scheduleText(h24: Boolean): String = when (schedType) {
            SchedType.MANUAL -> "Manual"
            SchedType.INTERVAL -> "Every ${fmtInterval(intervalMin)}"
            SchedType.NEW_PHOTOS -> "Soon after new photos"
            SchedType.DAILY -> when (days and ALL_DAYS) {
                ALL_DAYS -> "Daily"
                0 -> "No days"
                31 -> "Weekdays"
                96 -> "Weekends"
                else -> (0..6).filter { days and (1 shl it) != 0 }.joinToString(" ") { DAY_NAMES[it] }
            } + " at ${fmtClock(dailyAt, h24)}"
        }

    val remoteDisplay: String
        get() = "\\\\" + host.trim() + "\\" + cleanShare(share) +
            if (remotePath.isBlank()) "" else "\\" + cleanPath(remotePath).replace('/', '\\')
}

fun cleanShare(s: String) = s.trim().trim('/', '\\')
fun cleanPath(s: String) = s.trim().replace('\\', '/').split('/').filter { it.isNotBlank() }.joinToString("/")

private inline fun <reified T : Enum<T>> enumOr(name: String, def: T): T =
    enumValues<T>().firstOrNull { it.name == name } ?: def

private fun SyncPair.toJson() = JSONObject().apply {
    put("id", id); put("name", name); put("host", host); put("share", share)
    put("username", username); put("password", Crypto.enc(password)); put("ownPc", ownPc)
    put("remotePath", remotePath); put("localPath", localPath)
    put("mode", mode.name); put("syncDeletions", syncDeletions); put("conflict", conflict.name)
    put("schedType", schedType.name); put("intervalMin", intervalMin); put("dailyAt", dailyAt); put("days", days)
    put("excludes", JSONArray(excludes)); put("excludeSides", JSONObject(excludeSides))
    put("wifiOnly", wifiOnly); put("chargingOnly", chargingOnly)
    put("subfolders", subfolders); put("skipHidden", skipHidden)
    put("lastSync", lastSync); put("lastResult", lastResult); put("lastOk", lastOk)
}

/** [savedHost]: pairs from before "ownPc" follow the saved PC if they already use it. */
private fun pairFromJson(o: JSONObject, savedHost: String) = SyncPair(
    id = o.getString("id"), name = o.optString("name"), host = o.optString("host"),
    share = o.optString("share"), username = o.optString("username"),
    password = Crypto.dec(o.optString("password")),
    ownPc = o.optBoolean("ownPc", savedHost.isEmpty() || !o.optString("host").trim().equals(savedHost, true)),
    remotePath = o.optString("remotePath"), localPath = o.optString("localPath"),
    mode = enumOr(o.optString("mode"), SyncMode.TWO_WAY),
    syncDeletions = o.optBoolean("syncDeletions", false),
    conflict = enumOr(o.optString("conflict"), ConflictPolicy.KEEP_BOTH),
    // "schedule" is the fixed-choice setting from the first versions of the app.
    schedType = if (o.has("schedType")) enumOr(o.optString("schedType"), SchedType.INTERVAL)
    else if (o.optString("schedule") == "MANUAL") SchedType.MANUAL else SchedType.INTERVAL,
    intervalMin = if (o.has("intervalMin")) o.optLong("intervalMin", 60) else when (o.optString("schedule")) {
        "M15" -> 15L; "M30" -> 30L; "H6" -> 360L; "D1" -> 1440L; else -> 60L
    },
    dailyAt = o.optInt("dailyAt", 22 * 60), days = o.optInt("days", ALL_DAYS),
    excludes = o.optJSONArray("excludes")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList(),
    excludeSides = o.optJSONObject("excludeSides")?.let { s -> s.keys().asSequence().associateWith { s.getString(it) } } ?: emptyMap(),
    wifiOnly = o.optBoolean("wifiOnly", true), chargingOnly = o.optBoolean("chargingOnly", false),
    subfolders = o.optBoolean("subfolders", true), skipHidden = o.optBoolean("skipHidden", true),
    lastSync = o.optLong("lastSync"), lastResult = o.optString("lastResult"),
    lastOk = o.optBoolean("lastOk", true),
)

/** All configured folder pairs, persisted as JSON in the app's private storage. */
object PairStore {
    private lateinit var dir: File
    val pairs = MutableStateFlow<List<SyncPair>>(emptyList())

    @Synchronized
    fun init(ctx: Context) {
        if (::dir.isInitialized) return
        dir = ctx.applicationContext.filesDir
        ProblemStore.init(ctx)
        val f = File(dir, "pairs.json")
        if (f.exists()) {
            try {
                val saved = try { JSONObject(File(dir, "settings.json").readText()).getJSONObject("pc").optString("host").trim() } catch (_: Exception) { "" }
                val arr = JSONArray(f.readText())
                pairs.value = (0 until arr.length()).map { pairFromJson(arr.getJSONObject(it), saved) }
            } catch (_: Exception) {
            }
        }
    }

    fun get(id: String) = pairs.value.firstOrNull { it.id == id }
    fun stateFile(id: String) = File(dir, "state_$id.tsv")
    /** Videos this phone swapped for the PC's small copies (never cleared by a recheck). */
    fun swapJournal() = SwapJournal(File(dir, "swap_journal.tsv"))
    fun swapLedger() = SwapLedger(File(dir, "swapped_photos.tsv"))
    fun logFile(id: String) = File(dir, "log_$id.txt")

    @Synchronized
    fun upsert(p: SyncPair) {
        val old = get(p.id)
        // The remembered "what was synced last time" only makes sense for the same two folders.
        if (old != null && (old.host != p.host || cleanShare(old.share) != cleanShare(p.share) ||
                cleanPath(old.remotePath) != cleanPath(p.remotePath) || old.localPath != p.localPath)
        ) resetState(p.id)
        pairs.value = if (old == null) pairs.value + p else pairs.value.map { if (it.id == p.id) p else it }
        save()
    }

    /**
     * The saved PC changed: gives its details to every pair that uses it. [samePc] when only the address or
     * sign-in is new; otherwise each pair starts over, so nothing missing on the new PC counts as deleted.
     */
    @Synchronized
    fun linkPc(pc: SavedPc, samePc: Boolean) {
        pairs.value = pairs.value.map { p ->
            if (p.ownPc) p else {
                if (!samePc && p.host != pc.host) resetState(p.id)
                p.copy(host = pc.host, username = pc.username, password = pc.password)
            }
        }
        save()
    }

    @Synchronized
    fun update(id: String, f: (SyncPair) -> SyncPair) {
        pairs.value = pairs.value.map { if (it.id == id) f(it) else it }
        save()
    }

    @Synchronized
    fun delete(id: String) {
        pairs.value = pairs.value.filter { it.id != id }
        save()
        resetState(id)
        logFile(id).delete()
        ProblemStore.clear(id)
    }

    fun resetState(id: String) {
        stateFile(id).delete()
    }

    private fun save() {
        val arr = JSONArray()
        pairs.value.forEach { arr.put(it.toJson()) }
        val tmp = File(dir, "pairs.json.tmp")
        tmp.writeText(arr.toString())
        tmp.renameTo(File(dir, "pairs.json"))
    }
}

/** The PC saved once in Settings and offered as the default for new folder pairs. */
data class SavedPc(
    val host: String = "", val username: String = "", val password: String = "",
    /** Its Windows name, learned from the network; used to find it when its address changes. */
    val name: String = "",
) {
    val isSet: Boolean get() = host.isNotBlank()
    /** A pair-shaped view of these details so the existing [Smb] code can use them. */
    fun asPair() = SyncPair(host = host, username = username, password = password)
}

/** Choices for the global speed limit, in KB/s; 0 = no limit. */
val SPEED_LIMITS_KB = listOf(0, 512, 1024, 2048, 5120, 10240, 25600, 51200)

fun speedLimitLabel(kb: Int): String = when {
    kb <= 0 -> "No limit"
    kb < 1024 -> "$kb KB/s"
    else -> "${kb / 1024} MB/s"
}

/** Photo backup setup. Off until the user turns it on; copies only, never deletes. */
data class PhotoSettings(
    /** Absolute path on the phone. */
    val phoneFolder: String = "/storage/emulated/0/DCIM",
    /** Folder inside the saved PC's share, '/' separated. */
    val pcFolder: String = "",
    /** The shared folder on the PC that [pcFolder] is in. */
    val pcShare: String = "",
    val auto: Boolean = false,
    val schedType: SchedType = SchedType.INTERVAL,
    /** For DAILY, as in [SyncPair]. */
    val dailyAt: Int = 22 * 60,
    val days: Int = ALL_DAYS,
    val intervalMin: Long = 60,
    val wifiOnly: Boolean = true,
    val chargingOnly: Boolean = false,
    val lastRun: Long = 0,
    val lastResult: String = "",
    val lastOk: Boolean = true,
    /** False until the user has saved a setup once, so nothing runs on the defaults by accident. */
    val configured: Boolean = false,
    /** Second switch: ask the PC video shrinker to make 1080p copies of the backed-up videos. */
    val shrinkVideos: Boolean = true,
    /** Every this many days the next backup compares every file with the PC again (0 = never). */
    val recheckDays: Int = 10,
    val lastRecheck: Long = 0,
    /** What to shrink (sent to the PC in the marker): only videos bigger than this many MB (0 = any) … */
    val minSizeMb: Int = 0,
    /** … whose short side is above this (0 = any) … */
    val aboveP: Int = 0,
    /** … to at most this many pixels on the short side. */
    val targetP: Int = 1080,
    /** "keep" (stay HDR), "normal" (convert) or "skip". */
    val hdrMode: String = "keep",
    val shrinkSlowMo: Boolean = false,
    /** "smaller", "balanced" or "higher". */
    val quality: String = "balanced",
    val minSavingPercent: Int = 20,
    /** The user allowed Shrink videos to replace the phone's videos with the PC's copies (asked once, with a preview). */
    val freeSpace: Boolean = false,
    /** Only videos older than this many days are swapped. */
    val swapAfterDays: Int = 30,
    /** How long replaced originals stay in the app's trash (0 = deleted right away). */
    val trashHours: Int = 2,
    /** Stop was tapped: the PC stops shrinking (and stays stopped) until Resume. */
    val shrinkPaused: Boolean = false,
    /** Two-way deletes: a file deleted on one side is deleted on the other (kept in a trash for [deletedKeepDays]). */
    val syncDeletes: Boolean = false,
    val deletedKeepDays: Int = 30,
    /** Deletions held back because they were many at once; the user confirms them in Settings. */
    val heldDeletes: Int = 0,
    /** When the last run that swapped videos started: its swaps are the "last backup" summary. */
    val lastSwapRun: Long = 0,
) {
    /** The PC side of a photo backup, shaped like a folder pair so [Smb] can use it. */
    fun target(pc: SavedPc) = pc.asPair().copy(share = pcShare, remotePath = pcFolder)
    /** The top of the shared folder, where notes for the PC app go. */
    fun shareTop(pc: SavedPc) = pc.asPair().copy(share = pcShare)
    /** The schedule in the form the shared editor and scheduler use. */
    fun schedule() = SyncPair(id = PHOTOS_ID, schedType = schedType, intervalMin = intervalMin, dailyAt = dailyAt, days = days, wifiOnly = wifiOnly, chargingOnly = chargingOnly)
}

val RECHECK_DAYS = listOf(0, 1, 3, 7, 10, 30)
val SWAP_AFTER_DAYS = listOf(0, 7, 30, 90)
val TRASH_HOURS = listOf(0, 2, 24, 168, 720)
val DELETED_KEEP_DAYS = listOf(1, 7, 30, 90)
fun deletedKeepLabel(d: Int) = if (d == 1) "1 day" else "$d days"
/** The phone's trash for files deleted because they were deleted on the PC. */
fun deletedTrash() = SwapTrash(File(android.os.Environment.getExternalStorageDirectory(), ".SMBSyncTrash/Deleted"))
fun swapAfterLabel(d: Int) = if (d == 0) "Any age" else "When older than $d days"
fun trashLabel(h: Int) = when (h) { 0 -> "Delete right away"; 2 -> "2 hours"; 24 -> "1 day"; 168 -> "7 days"; else -> "${h / 24} days" }

/** The app's trash for replaced originals: hidden, on the same storage as the photos (instant moves). */
fun swapTrash() = SwapTrash(File(android.os.Environment.getExternalStorageDirectory(), ".SMBSyncTrash"))
fun recheckLabel(days: Int) = when (days) { 0 -> "Never"; 1 -> "Every day"; else -> "Every $days days" }

data class AppSettings(
    val pc: SavedPc = SavedPc(),
    val uploadLimitKb: Int = 0,
    val downloadLimitKb: Int = 0,
    val photos: PhotoSettings = PhotoSettings(),
) {
    val uploadLimitBytes: Long get() = uploadLimitKb.toLong() * 1024
    val downloadLimitBytes: Long get() = downloadLimitKb.toLong() * 1024
}

/** App-wide settings, kept in settings.json next to (not inside) pairs.json. */
object SettingsStore {
    private var file: File? = null
    val settings = MutableStateFlow(AppSettings())

    @Synchronized
    fun init(ctx: Context) {
        if (file != null) return
        val f = File(ctx.applicationContext.filesDir, "settings.json")
        file = f
        phoneId = android.provider.Settings.Secure.getString(ctx.contentResolver, android.provider.Settings.Secure.ANDROID_ID)
            ?.let { id -> java.security.MessageDigest.getInstance("SHA-256").digest(id.toByteArray()).take(6).joinToString("") { "%02x".format(it) } } ?: ""
        if (f.exists()) {
            try {
                val o = JSONObject(f.readText())
                val pc = o.optJSONObject("pc")
                settings.value = AppSettings(
                    pc = if (pc == null) SavedPc() else SavedPc(
                        pc.optString("host"), pc.optString("username"), Crypto.dec(pc.optString("password")), pc.optString("name"),
                    ),
                    // Older versions had one limit for both directions.
                    uploadLimitKb = o.optInt("uploadLimitKb", o.optInt("speedLimitKb", 0)).coerceAtLeast(0),
                    downloadLimitKb = o.optInt("downloadLimitKb", o.optInt("speedLimitKb", 0)).coerceAtLeast(0),
                    photos = o.optJSONObject("photos")?.let { j ->
                        val d = PhotoSettings()
                        PhotoSettings(
                            phoneFolder = j.optString("phoneFolder", d.phoneFolder), pcFolder = j.optString("pcFolder"),
                            // The shared folder used to be part of the saved PC.
                            pcShare = j.optString("pcShare", pc?.optString("share") ?: ""),
                            schedType = enumOr(j.optString("schedType"), SchedType.INTERVAL),
                            dailyAt = j.optInt("dailyAt", 22 * 60), days = j.optInt("days", ALL_DAYS),
                            auto = j.optBoolean("auto", false), intervalMin = j.optLong("intervalMin", 60),
                            wifiOnly = j.optBoolean("wifiOnly", true), chargingOnly = j.optBoolean("chargingOnly", false),
                            lastRun = j.optLong("lastRun"), lastResult = j.optString("lastResult"), lastOk = j.optBoolean("lastOk", true),
                            configured = j.optBoolean("configured", false),
                            shrinkVideos = j.optBoolean("shrinkVideos", true),
                            recheckDays = j.optInt("recheckDays", 10), lastRecheck = j.optLong("lastRecheck"),
                            minSizeMb = j.optInt("minSizeMb", 0), aboveP = j.optInt("aboveP", 0), targetP = j.optInt("targetP", 1080),
                            hdrMode = j.optString("hdrMode", "keep"), shrinkSlowMo = j.optBoolean("shrinkSlowMo", false),
                            quality = j.optString("quality", "balanced"), minSavingPercent = j.optInt("minSavingPercent", 20),
                            freeSpace = j.optBoolean("freeSpace", false), swapAfterDays = j.optInt("swapAfterDays", 30),
                            syncDeletes = j.optBoolean("syncDeletes", false), deletedKeepDays = j.optInt("deletedKeepDays", 30),
                            heldDeletes = j.optInt("heldDeletes", 0), lastSwapRun = j.optLong("lastSwapRun", 0),
                            trashHours = j.optInt("trashHours", 2), shrinkPaused = j.optBoolean("shrinkPaused", false),
                        )
                    } ?: PhotoSettings(),
                )
            } catch (_: Exception) {
            }
        }
    }

    @Synchronized
    fun update(f: (AppSettings) -> AppSettings) {
        settings.value = f(settings.value)
        val s = settings.value
        val o = JSONObject().apply {
            put("pc", JSONObject().apply {
                put("host", s.pc.host); put("name", s.pc.name); put("username", s.pc.username)
                put("password", Crypto.enc(s.pc.password))
            })
            put("uploadLimitKb", s.uploadLimitKb)
            put("downloadLimitKb", s.downloadLimitKb)
            put("photos", JSONObject().apply {
                val p = s.photos
                put("phoneFolder", p.phoneFolder); put("pcFolder", p.pcFolder); put("pcShare", p.pcShare); put("auto", p.auto)
                put("schedType", p.schedType.name); put("dailyAt", p.dailyAt); put("days", p.days)
                put("intervalMin", p.intervalMin); put("wifiOnly", p.wifiOnly); put("chargingOnly", p.chargingOnly)
                put("lastRun", p.lastRun); put("lastResult", p.lastResult); put("lastOk", p.lastOk); put("configured", p.configured); put("shrinkVideos", p.shrinkVideos)
                put("recheckDays", p.recheckDays); put("lastRecheck", p.lastRecheck)
                put("minSizeMb", p.minSizeMb); put("aboveP", p.aboveP); put("targetP", p.targetP); put("hdrMode", p.hdrMode)
                put("shrinkSlowMo", p.shrinkSlowMo); put("quality", p.quality); put("minSavingPercent", p.minSavingPercent)
                put("freeSpace", p.freeSpace); put("swapAfterDays", p.swapAfterDays); put("syncDeletes", p.syncDeletes)
                put("deletedKeepDays", p.deletedKeepDays); put("heldDeletes", p.heldDeletes); put("lastSwapRun", p.lastSwapRun); put("trashHours", p.trashHours)
                put("shrinkPaused", p.shrinkPaused)
            })
        }
        val target = file ?: return
        val tmp = File(target.parentFile, "settings.json.tmp")
        tmp.writeText(o.toString())
        tmp.renameTo(target)
    }
}

/** Encrypts the SMB password with a key held in the Android Keystore. */
object Crypto {
    private const val ALIAS = "smbsync_pw"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build()
            )
        }.generateKey()
    }

    fun enc(s: String): String {
        if (s.isEmpty()) return ""
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        return Base64.encodeToString(c.iv + c.doFinal(s.toByteArray()), Base64.NO_WRAP)
    }

    fun dec(s: String): String {
        if (s.isEmpty()) return ""
        return try {
            val raw = Base64.decode(s, Base64.NO_WRAP)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, raw, 0, 12))
            String(c.doFinal(raw, 12, raw.size - 12))
        } catch (_: Exception) {
            ""
        }
    }
}

class LogEntry(val time: Long, val type: LogType, val size: Long, val text: String)

/** Per-pair activity log: one tab-separated line per event (time, type, size, text). */
class SyncLog(private val file: File) {
    @Synchronized
    fun add(type: LogType, text: String, size: Long = 0) {
        try {
            file.appendText("${System.currentTimeMillis()}\t${type.name}\t$size\t${text.replace('\n', ' ').replace('\t', ' ')}\n")
        } catch (_: Exception) {
        }
    }

    @Synchronized
    fun trim(max: Int = 20_000, keepDays: Int = 30, now: Long = System.currentTimeMillis()) {
        try {
            val lines = file.readLines()
            val oldest = now - keepDays * 86_400_000L
            val keep = lines.takeLast(max).dropWhile { (it.substringBefore('\t').toLongOrNull() ?: 0) < oldest }
            if (keep.size < lines.size) file.writeText(keep.joinToString("") { it + "\n" })
        } catch (_: Exception) {
        }
    }

    @Synchronized
    fun read(): List<LogEntry> = try {
        file.readLines().mapNotNull { line ->
            val p = line.split('\t', limit = 4)
            val type = if (p.size == 4) LogType.entries.firstOrNull { it.name == p[1] } else null
            val time = p[0].toLongOrNull()
            if (type != null && time != null) LogEntry(time, type, p[2].toLongOrNull() ?: 0, p[3]) else null
        }
    } catch (_: Exception) {
        emptyList()
    }

    @Synchronized
    fun clear() {
        file.delete()
    }
}
