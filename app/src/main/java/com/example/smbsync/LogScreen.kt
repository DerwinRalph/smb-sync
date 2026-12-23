package com.example.smbsync

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

fun logName(id: String) = if (id == PHOTOS_ID) "Photo backup" else PairStore.get(id)?.name?.ifBlank { "Folder pair" } ?: ""

/** One run (backup or sync) out of a log. */
class LogRun(val start: LogEntry?, val end: LogEntry?, val rows: List<LogEntry>, val owner: String) {
    val time: Long get() = (start ?: rows.firstOrNull() ?: end)?.time ?: 0
    val key: String get() = "$owner-$time"
    val failed: Boolean get() = end?.type == LogType.FAILED
    /** A "Restore video info" run rather than a backup. */
    val restore: Boolean get() = start?.text?.startsWith(RESTORE) == true
    fun of(vararg t: LogType) = rows.filter { it.type in t }
    /** Problems with their parts; lines from older app versions become a plain "could not finish" with the old text. */
    val problems: List<Problem> by lazy { of(LogType.ERROR).map { Problem.parse(it.text, it.time) ?: Problem(Err.RUN, "", it.text, it.time, it.time) } }
    /** A finished run in which nothing was copied, deleted, shrunk or went wrong. */
    val quiet: Boolean get() = end != null && !failed && rows.none { it.type != LogType.INFO && it.type != LogType.SCAN }
}

/** Splits one log into runs, oldest first. */
fun groupRuns(entries: List<LogEntry>, owner: String): List<LogRun> {
    val runs = ArrayList<LogRun>()
    var start: LogEntry? = null
    var rows = ArrayList<LogEntry>()
    fun close(end: LogEntry?) {
        if (start != null || rows.isNotEmpty() || end != null) runs += LogRun(start, end, rows, owner)
        start = null
        rows = ArrayList()
    }
    for (e in entries) when (e.type) {
        LogType.START -> { close(null); start = e }
        LogType.END, LogType.FAILED -> close(e)
        else -> rows += e
    }
    close(null)
    return runs
}

/** One line in a run: a file on the left, what happened on the right. */
class LogLine(val left: String, val right: String, val problem: Problem? = null)
class LogGroup(val title: String, val summary: String, val lines: List<LogLine>)

private fun fileName(rel: String) = rel.trimEnd('/').substringAfterLast('/') + if (rel.endsWith('/')) "/" else ""

/** A run arranged by step, for the log screen and the shared log file. */
fun logGroups(run: LogRun): List<LogGroup> {
    val photos = run.owner == PHOTOS_ID
    fun total(l: List<LogEntry>) = l.sumOf { it.size }.let { if (it > 0) ", ${fmtBytes(it)}" else "" }
    fun files(l: List<LogEntry>) = l.map { LogLine(fileName(it.text), if (it.size > 0) fmtBytes(it.size) else "") }
    fun bad(p: List<Problem>) = p.map { LogLine(it.name.ifEmpty { it.err.title }, if (it.rel.isEmpty()) "" else it.err.title, it) }
    fun shrunk(l: List<LogEntry>) = l.map { e ->
        val p = e.text.split(SEP)
        LogLine(fileName(p[0]), "${fmtBytes(p.getOrNull(1)?.toLongOrNull() ?: 0)} to ${fmtBytes(p.getOrNull(2)?.toLongOrNull() ?: 0)}")
    }
    val out = ArrayList<LogGroup>()
    val whole = run.problems.filter { it.rel.isEmpty() }
    val byFile = run.problems.filter { it.rel.isNotEmpty() }
    val video = byFile.filter { it.err.video }
    val replace = byFile.filter { it.err == Err.REPLACE }
    val delete = byFile.filter { it.err == Err.DELETE }
    val copy = byFile - video.toSet() - replace.toSet() - delete.toSet()
    if (whole.isNotEmpty()) out += LogGroup("Problems", "", bad(whole))
    val up = run.of(LogType.UP, LogType.CONFLICT)
    if (photos) {
        if (up.isNotEmpty() || copy.isNotEmpty()) out += LogGroup(
            "Backup", (if (copy.isEmpty()) "${up.size}" else "${up.size} of ${up.size + copy.size}") + " sent" + total(up), bad(copy) + files(up),
        )
    } else {
        if (copy.isNotEmpty()) out += LogGroup("Failed", plural(copy.size, "file"), bad(copy))
        run.of(LogType.UP).let { if (it.isNotEmpty()) out += LogGroup("Sent to PC", plural(it.size, "file") + total(it), files(it)) }
        run.of(LogType.DOWN).let { if (it.isNotEmpty()) out += LogGroup("Received", plural(it.size, "file") + total(it), files(it)) }
        run.of(LogType.CONFLICT).let { if (it.isNotEmpty()) out += LogGroup("Changed on both sides", plural(it.size, "file"), files(it).map { l -> LogLine(l.left, "Kept both") }) }
    }
    val sh = run.of(LogType.SHRUNK)
    if (sh.isNotEmpty() || video.isNotEmpty()) out += LogGroup(
        "Shrink", (if (video.isEmpty()) plural(sh.size, "video") else "${sh.size} of ${sh.size + video.size} videos") + total(sh).let { if (it.isEmpty()) "" else "$it saved" },
        bad(video) + shrunk(sh),
    )
    val re = run.of(LogType.REPLACED)
    if (re.isNotEmpty() || replace.isNotEmpty()) out += LogGroup(
        "Replace", plural(re.size, "video") + total(re).let { if (it.isEmpty()) "" else "$it freed" }, bad(replace) + shrunk(re),
    )
    val del = run.of(LogType.DEL_PHONE, LogType.DEL_PC)
    if (del.isNotEmpty() || delete.isNotEmpty()) out += LogGroup(
        "Deletions", plural(del.size, "file"),
        bad(delete) + del.map { LogLine(fileName(it.text), if (it.type == LogType.DEL_PHONE) "From phone" else "From PC") },
    )
    val moved = run.of(LogType.MOVED)
    if (moved.isNotEmpty()) out += LogGroup("Moved", plural(moved.size, "file"), moved.map { e ->
        LogLine(fileName(e.text.substringAfter(SEP)), "To " + e.text.substringAfter(SEP).substringBeforeLast('/', "top folder"))
    })
    val skip = run.of(LogType.SKIPPED)
    if (skip.isNotEmpty()) out += LogGroup("Skipped", plural(skip.size, "file"), skip.map { LogLine(fileName(it.text.substringBefore(SEP)), it.text.substringAfter(SEP, "")) })
    return out
}

/** How a run ended, in a few words, and whether that is a problem. */
fun runResult(run: LogRun, running: Boolean = false): Pair<String, Boolean> {
    val bad = run.problems
    return when {
        run.end == null -> (if (running) "In progress" else "Interrupted") to false // no end: Android or the user closed the app
        bad.size == 1 && bad[0].rel.isEmpty() -> bad[0].err.title to true
        bad.isNotEmpty() -> plural(bad.size, "problem") to true
        run.failed -> run.end.text to false // stopped, or the PC was out of reach on a scheduled run
        run.restore -> run.end.text to false
        run.quiet -> "Nothing new" to false
        else -> "" to false
    }
}

private enum class LogFilter(val label: String) { ALL("All"), PROBLEMS("Problems"), CHANGES("Changes") }

/** One log, or with [id] == null every pair's and the photo backup's runs together, newest first. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LogScreen(id: String?, onDone: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val running by SyncStatus.running.collectAsState()
    var runs by remember { mutableStateOf<List<LogRun>?>(null) }
    var version by remember { mutableIntStateOf(0) }
    var filter by remember { mutableStateOf(LogFilter.ALL) }
    var sharing by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    var open by remember { mutableStateOf<Pair<Problem, String>?>(null) }
    val isRunning = if (id == null) running.isNotEmpty() else running[id] != null
    LaunchedEffect(isRunning, version) {
        do {
            runs = withContext(Dispatchers.IO) {
                val ids = if (id == null) PairStore.pairs.value.map { it.id } + PHOTOS_ID else listOf(id)
                ids.flatMap { groupRuns(SyncLog(PairStore.logFile(it)).read(), it) }.sortedByDescending { it.time }
            }
            if (isRunning) delay(1500)
        } while (isRunning)
    }
    Scaffold(topBar = {
        TopAppBar(
            title = { Text(if (id == null) "Log" else logName(id) + " log", maxLines = 1, overflow = TextOverflow.Ellipsis) },
            navigationIcon = { IconButton(onClick = onDone) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
            actions = {
                if (id != null) TextButton(enabled = !isRunning && !runs.isNullOrEmpty(), onClick = { confirmClear = true }) { Text("Clear") }
                TextButton(enabled = !sharing, onClick = {
                    sharing = true
                    scope.launch { shareLog(ctx); sharing = false }
                }) { Text(if (sharing) "Preparing…" else "Share") }
            },
        )
    }) { pad ->
        Column(Modifier.fillMaxSize().padding(pad)) {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) { LogFilter.entries.forEach { f -> FilterChip(filter == f, { filter = f }, { Text(f.label) }) } }
            val shown = (runs ?: emptyList()).filter {
                when (filter) {
                    LogFilter.ALL -> true
                    LogFilter.PROBLEMS -> it.problems.isNotEmpty()
                    LogFilter.CHANGES -> !it.quiet && it.rows.any { r -> r.type != LogType.INFO && r.type != LogType.SCAN && r.type != LogType.ERROR }
                }
            }
            LazyColumn(
                Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (runs != null && shown.isEmpty()) item {
                    Text(
                        when (filter) { LogFilter.ALL -> "Nothing logged yet."; LogFilter.PROBLEMS -> "No problems."; LogFilter.CHANGES -> "No changes." },
                        Modifier.padding(12.dp), color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                itemsIndexed(shown, key = { i, r -> "${r.key}-$i" }) { i, run ->
                    // Only an owner's newest run can still be going.
                    val now = running[run.owner] != null && runs?.firstOrNull { it.owner == run.owner } === run
                    RunCard(run, i == 0 || filter != LogFilter.ALL, id == null, now) { open = it to run.owner }
                }
            }
        }
    }
    open?.let { (p, owner) ->
        ProblemSheet(p, rootOf(owner), logName(owner), { open = null }, onRetry = null, onIgnore = null)
    }
    if (confirmClear && id != null) ConfirmDialog("Clear this log?", "Your files aren't affected.", "Clear", onNo = { confirmClear = false }) {
        SyncLog(PairStore.logFile(id)).clear(); version++; confirmClear = false
    }
}

/** The phone folder a problem's file path starts from. */
fun rootOf(owner: String) = if (owner == PHOTOS_ID) SettingsStore.settings.value.photos.phoneFolder else PairStore.get(owner)?.localPath ?: ""

@Composable
private fun RunCard(run: LogRun, startOpen: Boolean, showOwner: Boolean, running: Boolean, onProblem: (Problem) -> Unit) {
    val ctx = LocalContext.current
    val cs = MaterialTheme.colorScheme
    val dim = cs.onSurfaceVariant
    val mid = MaterialTheme.typography.bodyMedium
    val groups = remember(run) { logGroups(run) }
    val info = run.of(LogType.INFO, LogType.SCAN)
    var expanded by remember { mutableStateOf(startOpen && groups.isNotEmpty()) }
    val (result, bad) = runResult(run, running)
    CardBox {
        Column(Modifier.fillMaxWidth().clickable { expanded = !expanded }.padding(horizontal = 16.dp, vertical = 13.dp)) {
            if (showOwner) Text(logName(run.owner), style = MaterialTheme.typography.labelLarge, color = cs.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(dayLabel(ctx, run.time), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.width(12.dp))
                val right = result.ifEmpty { groups.firstOrNull()?.summary ?: "" }
                Text(right, style = mid, color = if (bad) cs.error else dim, maxLines = 2)
            }
        }
        if (expanded) Column(Modifier.padding(bottom = 6.dp)) {
            groups.forEach { g -> GroupView(g, onProblem) }
            if (info.isNotEmpty() || run.start != null) {
                HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = cs.line)
                val how = listOfNotNull(
                    run.start?.text?.substringAfterLast(" · ", "")?.takeIf { it.isNotEmpty() }?.let { if (it == "manual") "Started by you" else "Started automatically" },
                    run.end?.let { e -> run.start?.let { s -> fmtDuration(maxOf(0, (e.time - s.time) / 1000)) } },
                ).joinToString(", ")
                Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    (listOf(how) + info.map { it.text }).filter { it.isNotEmpty() }.forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = dim) }
                }
            }
        }
    }
}

@Composable
private fun GroupView(g: LogGroup, onProblem: (Problem) -> Unit) {
    val cs = MaterialTheme.colorScheme
    val mid = MaterialTheme.typography.bodyMedium
    var all by remember { mutableStateOf(false) }
    HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = cs.line)
    Column(Modifier.padding(vertical = 7.dp)) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 3.dp)) {
            Text(g.title, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, color = cs.primary)
            Text(g.summary, style = mid, color = cs.onSurfaceVariant)
        }
        // Problems are always listed; other files after the first few are behind "Show".
        val bad = g.lines.filter { it.problem != null }
        val rest = g.lines.filter { it.problem == null }
        val shown = bad + if (all || rest.size <= 4) rest.take(500) else rest.take(3)
        shown.forEach { l ->
            Row(
                Modifier.fillMaxWidth().then(if (l.problem != null) Modifier.clickable { onProblem(l.problem) } else Modifier)
                    .heightIn(min = if (l.problem != null) 36.dp else 26.dp).padding(horizontal = 16.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(l.left, Modifier.weight(1f), style = mid, maxLines = 1, overflow = TextOverflow.MiddleEllipsis, color = if (l.problem != null && l.right.isEmpty()) cs.error else Color.Unspecified)
                Spacer(Modifier.width(10.dp))
                Text(l.right, style = mid, color = if (l.problem != null) cs.error else cs.onSurfaceVariant)
                if (l.problem != null) Icon(Ic.chevron, null, Modifier.size(16.dp), tint = cs.onSurfaceVariant)
            }
        }
        if (rest.size > 4) Row(Modifier.fillMaxWidth().clickable { all = !all }.heightIn(min = 40.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(if (all) (if (rest.size > 500) "First 500 of ${rest.size}" else "") else "${rest.size - 3} more files", Modifier.weight(1f), style = mid, color = cs.onSurfaceVariant)
            Text(if (all) "Show fewer" else "Show", style = MaterialTheme.typography.labelLarge, color = cs.primary)
        }
    }
}

fun fmtDuration(sec: Long): String = when {
    sec >= 3600 -> "${sec / 3600} h ${sec % 3600 / 60} min"
    sec >= 60 -> "${sec / 60} min ${sec % 60} s"
    else -> "$sec s"
}

// ---------------------------------------------------------------- sharing

/** Everything needed to work out a problem, as one text file. Passwords and usernames are never included. */
fun logReport(ctx: Context, pcLog: String, pcVersion: String): String = buildString {
    val time = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
    val s = SettingsStore.settings.value
    val p = s.photos
    val app = try { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName } catch (_: Exception) { "?" }
    appendLine("SMB Sync log, ${time.format(System.currentTimeMillis())}")
    appendLine("Phone app $app, PC app $pcVersion")
    appendLine("${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE}")
    appendLine()
    appendLine("SETTINGS")
    appendLine("Photo backup: ${if (p.auto) "on" else "off"}, ${p.phoneFolder} to ${pcFolderLabel(s.pc, p)}, every ${fmtInterval(p.intervalMin)}, Wi-Fi only ${p.wifiOnly}, charging only ${p.chargingOnly}")
    appendLine("Shrink videos: ${p.shrinkVideos}, stopped ${p.shrinkPaused}, to ${p.targetP}p, HDR ${p.hdrMode}, quality ${p.quality}, replace ${swapAfterLabel(p.swapAfterDays)}")
    appendLine("Sync deletions: ${p.syncDeletes}")
    PairStore.pairs.value.forEach { appendLine("Pair \"${it.name}\": ${it.localPath}, ${it.mode.label}, ${it.remoteDisplay}, ${it.scheduleText(true)}, deletions ${it.syncDeletions}, excluded ${it.excludes}") }
    appendLine()
    appendLine("PROBLEMS NOW")
    val now = ProblemStore.all.value
    if (now.isEmpty()) appendLine("None")
    now.forEach { (o, list) -> list.forEach { appendLine("${logName(o)}: ${it.err.code} ${it.err.title}${if (it.rel.isEmpty()) "" else ": ${it.rel}"}${if (it.ignored) " (ignored)" else ""}, since ${time.format(it.first)}: ${it.detail}") } }
    for (o in listOf(PHOTOS_ID) + PairStore.pairs.value.map { it.id }) {
        appendLine()
        appendLine("PHONE LOG: ${logName(o).uppercase()}")
        SyncLog(PairStore.logFile(o)).read().takeLast(4000).forEach { e ->
            appendLine("${time.format(e.time)} ${e.type.name.padEnd(9)} ${e.text.replace(SEP, '|')}${if (e.size > 0) " (${fmtBytes(e.size)})" else ""}")
        }
    }
    appendLine()
    appendLine("PC LOG (UTC)")
    appendLine(pcLog)
}

suspend fun shareLog(ctx: Context) {
    val f = withContext(Dispatchers.IO) {
        var pcLog = "Not available: photo backup isn't set up."
        var version = "unknown"
        val s = SettingsStore.settings.value
        if (s.pc.isSet && s.photos.configured) try {
            Smb(s.photos.target(s.pc)).use { smb ->
                smb.connect()
                fun read(rel: String): String {
                    val buf = java.io.ByteArrayOutputStream()
                    smb.download(rel, buf, {}, { false })
                    return buf.toString(Charsets.UTF_8.name())
                }
                pcLog = read("$APP_DIR/shrinker/shrinker.log").lines().takeLast(2000).joinToString("\n")
                version = Regex(""""app"\s*:\s*"([^"]+)"""").find(read(SHRINKER_STATUS))?.groupValues?.get(1) ?: "2.0 or older"
            }
        } catch (e: Exception) {
            pcLog = "Not available: ${friendlyError(e)}"
        }
        File(ctx.cacheDir, "logs").apply { mkdirs() }.resolve("smb-sync-log.txt").apply { writeText(logReport(ctx, pcLog, version)) }
    }
    val uri = androidx.core.content.FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
    ctx.startActivity(Intent.createChooser(
        Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Share log",
    ))
}
