@file:OptIn(ExperimentalMaterial3Api::class)

package com.example.smbsync

import android.content.Intent
import android.os.Environment
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@Composable
fun PhotosScreen(hasStorage: Boolean, grantStorage: () -> Unit, openSettings: () -> Unit, openLog: () -> Unit, visible: Boolean) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings by SettingsStore.settings.collectAsState()
    val running by SyncStatus.running.collectAsState()
    val progress = running[PHOTOS_ID]
    val ps = settings.photos
    val pcReady = settings.pc.isSet && cleanShare(ps.pcShare).isNotEmpty()
    val on = ps.auto && ps.configured
    val target = ps.target(settings.pc)
    val storageRoot = remember { Environment.getExternalStorageDirectory().absolutePath }
    var busy by remember { mutableStateOf(false) }
    // Shown before turning on for the first time.
    var preview by remember { mutableStateOf<Result<List<BackupItem>>?>(null) }
    var turningOn by remember { mutableStateOf(false) }
    // Turning on Shrink videos the first time shows what the phone will replace and needs an OK.
    var askAllow by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<String?>(null) }
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    val small = MaterialTheme.typography.bodyMedium
    val problems = ProblemStore.all.collectAsState().value[PHOTOS_ID].orEmpty().filter { !it.ignored }
    var open by remember { mutableStateOf<Problem?>(null) }

    fun save(f: (PhotoSettings) -> PhotoSettings) {
        SettingsStore.update { it.copy(photos = f(it.photos)) }
        Scheduler.applyPhotos(ctx, SettingsStore.settings.value.photos)
    }

    /** Before turning on for the first time: lists what a backup would copy. Reads only, and uses a copy of the memory file so nothing is recorded. */
    fun runPreview(then: (Result<List<BackupItem>>) -> Unit) {
        busy = true
        scope.launch {
            val p = SettingsStore.settings.value.photos
            val r = withContext(Dispatchers.IO) {
                runCatching {
                    Smb(p.target(SettingsStore.settings.value.pc)).use { smb ->
                        val tmp = File(ctx.cacheDir, "photo_preview_state.tsv")
                        PairStore.stateFile(PHOTOS_ID).let { if (it.exists()) it.copyTo(tmp, true) else tmp.delete() }
                        try {
                            val swaps = PairStore.swapLedger().all()
                            PhotoBackup(File(p.phoneFolder), smb, tmp, swapped = { rel, size, mtime ->
                                swaps[rel]?.let { it.copySize == size && it.copyMtime == mtime } ?: false // already backed up
                            }).plan()
                        } finally {
                            tmp.delete()
                        }
                    }
                }
            }
            busy = false
            then(r)
        }
    }

    /** Tells the PC video shrinker about the switch straight away (it also hears at the next backup). */
    fun tellPc() {
        val p = SettingsStore.settings.value.photos
        val t = p.target(SettingsStore.settings.value.pc)
        scope.launch {
            note = withContext(Dispatchers.IO) {
                try {
                    Smb(t).use { smb -> smb.connect(); putMarker(smb, markerJson(p), System.currentTimeMillis()) }
                    // Switched on (or resumed): ask the PC to look at this folder now.
                    if (p.auto && p.shrinkVideos && !p.shrinkPaused) {
                        Smb(p.shareTop(SettingsStore.settings.value.pc)).use { root ->
                            root.connect()
                            requestShrink(root, p.pcFolder, System.currentTimeMillis())
                        }
                    }
                    null
                } catch (e: Exception) {
                    "Couldn't reach the PC (${friendlyError(e)}). It will be told at the next backup."
                }
            }
        }
    }

    /** Stop: the PC cancels the video it is making and stays stopped (marker "paused") until Resume. */
    fun stopShrinking() {
        save { it.copy(shrinkPaused = true) }
        Scheduler.stop(ctx, PHOTOS_ID) // the phone stops waiting for the PC too
        val p = SettingsStore.settings.value.photos
        val pc = SettingsStore.settings.value.pc
        scope.launch {
            note = withContext(Dispatchers.IO) {
                try {
                    Smb(p.target(pc)).use { smb -> smb.connect(); putMarker(smb, markerJson(p), System.currentTimeMillis()) }
                    Smb(p.shareTop(pc)).use { root -> root.connect(); requestStop(root, System.currentTimeMillis()) }
                    null
                } catch (e: Exception) {
                    "Couldn't reach the PC to stop it (${friendlyError(e)})"
                }
            }
        }
    }

    fun turnOn() {
        if (ps.configured) {
            save { it.copy(auto = true) }
            tellPc()
            Scheduler.syncNow(ctx, PHOTOS_ID)
        } else {
            // First time: show exactly what will be copied before anything happens.
            turningOn = true
            runPreview { preview = it }
        }
    }

    fun turnOff() {
        save { it.copy(auto = false) }
        Scheduler.stop(ctx, PHOTOS_ID)
        tellPc()
    }

    val busyNow = progress != null
    // The last run's steps, read from its log.
    val runs by produceState<List<LogRun>>(emptyList(), ps.lastRun, busyNow) {
        value = withContext(Dispatchers.IO) { groupRuns(SyncLog(PairStore.logFile(PHOTOS_ID)).read(), PHOTOS_ID) }
    }
    val last = runs.lastOrNull { it.end != null && !it.restore }
    val lastFiles = remember(runs) { lastBackup(runs) }
    var showFiles by remember { mutableStateOf(false) }

    Page("Photos", actions = { TextButton(onClick = openLog) { Text("Log") } }) {
        if (!hasStorage) Notice("Storage permission needed", "Allow \"All files access\" to read your photos.", "Open settings", grantStorage)
        if (!pcReady) CardBox {
            Column(Modifier.padding(16.dp)) {
                Text(if (settings.pc.isSet) "No PC folder chosen" else "No PC set up", style = MaterialTheme.typography.titleMedium)
                Text(if (settings.pc.isSet) "Choose where to back up to." else "Choose the PC and folder to back up to.", style = small, color = dim)
                Spacer(Modifier.height(10.dp))
                Button(onClick = openSettings) { Text("Set up") }
            }
        }
        ProblemsCard(problems, busyNow, onRetry = { Scheduler.syncNow(ctx, PHOTOS_ID, retry = true) }) { open = it }

        CardBox {
            Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Photo backup", style = MaterialTheme.typography.titleLarge)
                        if (pcReady) Text(
                            ps.phoneFolder.removePrefix(storageRoot).trim('/').ifEmpty { "Phone" } + " to " + pcFolderLabel(settings.pc, ps),
                            style = small, color = dim, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    if (busy) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(12.dp))
                    }
                    Switch(on, { if (it) turnOn() else turnOff() }, enabled = pcReady && hasStorage && !busy)
                }
                if (on || ps.lastRun > 0 || busyNow) {
                    HorizontalDivider(Modifier.padding(vertical = 12.dp), color = MaterialTheme.colorScheme.line)
                    if (progress != null) TransferStats(progress)
                    else {
                        Text(if (ps.lastRun > 0) dayLabel(ctx, ps.lastRun) else "Not backed up yet", style = small, color = dim)
                        last?.let { run -> backupSteps(run, ps).forEach { StepLine(it) } }
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (busyNow) OutlinedButton(onClick = { Scheduler.stop(ctx, PHOTOS_ID) }) { Text("Stop") }
                        else {
                            OutlinedButton(enabled = pcReady && ps.configured, onClick = { Scheduler.syncNow(ctx, PHOTOS_ID) }) { Text("Back up now") }
                            Spacer(Modifier.width(4.dp))
                            if (lastFiles != null) TextButton(onClick = { showFiles = true }) { Text("Last backed up") }
                        }
                    }
                }
                note?.let { Text(it, Modifier.padding(top = 6.dp), style = small, color = MaterialTheme.colorScheme.error) }
            }
            if (on && pcReady) {
                HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.line)
                Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Shrink videos", style = MaterialTheme.typography.titleMedium)
                            Text("${ps.targetP}p on this phone, originals on the PC", style = small, color = dim)
                        }
                        Spacer(Modifier.width(12.dp))
                        Switch(ps.shrinkVideos, { v ->
                            if (v && !ps.freeSpace) askAllow = true // first time: show what will be replaced
                            else { save { it.copy(shrinkVideos = v) }; tellPc() }
                        })
                    }
                    if (ps.shrinkVideos && ps.shrinkPaused) Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Stopped", Modifier.weight(1f), style = small)
                        TextButton(onClick = { save { it.copy(shrinkPaused = false) }; tellPc() }) { Text("Resume") }
                    }
                    // Shown only while the PC is shrinking; found through this backup's .smbsync folder.
                    if (ps.shrinkVideos && !ps.shrinkPaused) ShrinkerPanel(target, active = visible, onStop = ::stopShrinking)
                    FreeUpSpace(ps, target, askAllow, onAsked = { askAllow = false }) {
                        save { it.copy(shrinkVideos = true, freeSpace = true) }
                        tellPc()
                        Scheduler.syncNow(ctx, PHOTOS_ID)
                    }
                }
            }
        }
    }

    if (showFiles && lastFiles != null) LastBackupSheet(lastFiles, ps.phoneFolder) { showFiles = false }
    open?.let { p ->
        val fix = problemFix(ctx, PHOTOS_ID, p)
        ProblemSheet(
            p, ps.phoneFolder, "Photo backup", { open = null },
            onRetry = when {
                p.err == Err.PERMISSION -> grantStorage
                busyNow -> null
                else -> fix?.second ?: { Scheduler.syncNow(ctx, PHOTOS_ID, retry = true) }
            },
            onIgnore = if (p.rel.isEmpty()) null else ({ ProblemStore.ignore(PHOTOS_ID, p.key) }),
            retryLabel = if (p.err == Err.PERMISSION) "Open settings" else fix?.first ?: "Retry",
        )
    }

    preview?.let { res ->
        val items = res.getOrNull()
        val close = { preview = null; turningOn = false }
        AlertDialog(
            onDismissRequest = close,
            title = { Text("Turn on photo backup?") },
            text = {
                Column {
                    if (items == null) Text(friendlyError(res.exceptionOrNull()!!), color = MaterialTheme.colorScheme.error)
                    else {
                        Text(
                            if (items.isEmpty()) "Everything is already on the PC."
                            else "${items.size} files, ${fmtBytes(items.sumOf { it.size })} to copy.",
                        )
                        if (turningOn) Text(
                            "Then: ${ps.schedule().scheduleText(android.text.format.DateFormat.is24HourFormat(ctx)).replaceFirstChar { it.lowercase() }}" + (if (ps.wifiOnly) ", on Wi-Fi." else ".") +
                                " Folders and timing are in Settings.",
                            style = small, color = dim,
                        )
                        val renamed = items.count { it.renamed }
                        if (renamed > 0) Text(
                            "$renamed share a name with a different file on the PC and will be saved as \"name (2)\".",
                            style = small, color = MaterialTheme.colorScheme.error,
                        )
                        if (items.isNotEmpty()) {
                            Spacer(Modifier.height(8.dp))
                            LazyColumn(Modifier.height(360.dp)) {
                                items(items.take(300), key = { it.rel }) { FileRow(ps.phoneFolder, it.rel, fmtBytes(it.size), if (it.renamed) "Saved as ${it.target.substringAfterLast('/')}" else null) }
                                if (items.size > 300) item { Text("${items.size - 300} more", style = small, color = dim) }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                if (turningOn && items != null) TextButton(onClick = {
                    save { it.copy(auto = true, configured = true) }
                    tellPc()
                    Scheduler.syncNow(ctx, PHOTOS_ID)
                    close()
                }) { Text("Turn on") }
                else TextButton(onClick = close) { Text("Close") }
            },
            dismissButton = { if (turningOn) TextButton(onClick = close) { Text("Cancel") } },
        )
    }
}


enum class StepState { OK, BAD, WAIT, NONE }
class Step(val name: String, val text: String, val state: StepState)

/** The last backup in up to four lines: copied, shrunk, replaced, deleted. */
fun backupSteps(run: LogRun, ps: PhotoSettings): List<Step> {
    val out = ArrayList<Step>()
    val groups = logGroups(run).associateBy { it.title }
    fun step(name: String, none: String = "Nothing new") {
        val g = groups[name]
        out += if (g == null) Step(name, none, StepState.NONE)
        else Step(name, g.summary, if (g.lines.any { it.problem != null }) StepState.BAD else StepState.OK)
    }
    val whole = run.problems.firstOrNull { it.rel.isEmpty() && it.err != Err.APP_OFF && it.err != Err.APP_SILENT && it.err != Err.HELD }
    if (run.failed && groups["Backup"] == null) {
        // Ended before copying anything: the reason, in red only when it needs the user.
        out += Step("Backup", whole?.err?.title ?: run.end!!.text, if (whole != null) StepState.BAD else StepState.NONE)
        return out
    }
    step("Backup")
    if (ps.shrinkVideos) {
        val wait = run.problems.firstOrNull { it.err == Err.APP_OFF || it.err == Err.APP_SILENT }
        if (wait != null && groups["Shrink"] == null) out += Step("Shrink", "Waiting for PC, " + wait.detail.substringBefore(" waiting"), StepState.WAIT)
        else step("Shrink")
        if (ps.freeSpace) step("Replace")
    }
    if (groups["Deletions"] != null) step("Deletions")
    return out
}

@Composable
fun StepLine(s: Step) {
    val cs = MaterialTheme.colorScheme
    val (icon, tint) = when (s.state) {
        StepState.OK -> Ic.check to cs.primary
        StepState.BAD -> Ic.alert to cs.error
        StepState.WAIT -> Ic.clock to cs.tertiary
        StepState.NONE -> Ic.minus to cs.onSurfaceVariant
    }
    Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(18.dp), tint = tint)
        Spacer(Modifier.width(10.dp))
        Text(s.name, Modifier.width(84.dp), style = MaterialTheme.typography.bodyMedium)
        Text(s.text, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = if (s.state == StepState.BAD || s.state == StepState.WAIT) cs.onSurface else cs.onSurfaceVariant)
    }
}

private val PlayIcon = filledIcon("Play", "M8,5v14l11,-7z")

/** The PC folder as a Windows path, for the photo backup's PC side. */
fun pcFolderLabel(pc: SavedPc, ps: PhotoSettings) =
    "\\\\" + pc.host + "\\" + cleanShare(ps.pcShare) + (if (ps.pcFolder.isBlank()) "" else "\\" + ps.pcFolder.replace('/', '\\'))

/**
 * Part of Shrink videos: what the phone has freed and its trash. When [ask] is set (Shrink videos turned on
 * for the first time) it shows exactly what would be replaced and how much it frees; [onAllow] only on OK.
 */
@Composable
private fun FreeUpSpace(ps: PhotoSettings, target: SyncPair, ask: Boolean, onAsked: () -> Unit, onAllow: () -> Unit) {
    val scope = rememberCoroutineScope()
    var plan by remember { mutableStateOf<Result<List<SwapItem>>?>(null) }
    var refresh by remember { mutableStateOf(0) }
    val trashBytes = remember(refresh, ps.freeSpace, ps.lastSwapRun) { swapTrash().size() }
    val small = MaterialTheme.typography.bodyMedium
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    LaunchedEffect(ask) {
        if (!ask) return@LaunchedEffect
        plan = withContext(Dispatchers.IO) {
            runCatching {
                Smb(target).use { smb ->
                    VideoSwap(File(ps.phoneFolder), smb, PairStore.swapLedger(), swapTrash(), minAgeDays = ps.swapAfterDays).plan()
                }
            }
        }
        onAsked()
    }
    if (ask) Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(Modifier.height(16.dp).width(16.dp), strokeWidth = 2.dp)
        Spacer(Modifier.width(8.dp))
        Text("Checking which videos have copies…", style = small, color = dim)
    }
    // Shrinking was on before this switch also freed space: ask once.
    if (ps.shrinkVideos && !ps.freeSpace && !ask && plan == null) {
        Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Allow replacing videos on this phone", Modifier.weight(1f), style = small, color = dim)
            TextButton(onClick = {
                scope.launch {
                    plan = withContext(Dispatchers.IO) {
                        runCatching {
                            Smb(target).use { smb ->
                                VideoSwap(File(ps.phoneFolder), smb, PairStore.swapLedger(), swapTrash(), minAgeDays = ps.swapAfterDays).plan()
                            }
                        }
                    }
                }
            }) { Text("Review") }
        }
    }
    if (trashBytes > 0) Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            "Originals in trash: ${fmtBytes(trashBytes)}" + if (ps.trashHours > 0) ", deleted after ${trashLabel(ps.trashHours)}" else "",
            Modifier.weight(1f), style = small, color = dim,
        )
        TextButton(onClick = {
            scope.launch {
                withContext(Dispatchers.IO) { swapTrash().empty(System.currentTimeMillis(), 0) }
                refresh++
            }
        }) { Text("Empty now") }
    }

    plan?.let { res ->
        val items = res.getOrNull()
        val close = { plan = null }
        AlertDialog(
            onDismissRequest = close,
            title = { Text("Shrink videos on this phone?") },
            text = {
                Column {
                    Text(
                        "Videos " + (if (ps.swapAfterDays > 0) "older than ${ps.swapAfterDays} days " else "") +
                            "are replaced by their 1080p copies once the PC has made them. Full-quality originals stay on the PC; " +
                            "each video is checked byte for byte first, and the phone's originals are kept in the app's trash: " +
                            "${trashLabel(ps.trashHours).lowercase()}.",
                        style = small, color = dim,
                    )
                    Spacer(Modifier.height(8.dp))
                    when {
                        items == null -> Text(friendlyError(res.exceptionOrNull()!!), color = MaterialTheme.colorScheme.error)
                        items.isEmpty() -> Text("Right now: nothing to replace yet.")
                        else -> {
                            Text("Right now: ${items.size} video${if (items.size == 1) "" else "s"}, freeing ${fmtBytes(items.sumOf { it.saves })}.")
                            Spacer(Modifier.height(6.dp))
                            LazyColumn(Modifier.heightIn(max = 240.dp)) {
                                items(items, key = { it.rel }) { v ->
                                    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                                        Text(v.rel.substringAfterLast('/'), Modifier.weight(1f), style = small, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                                        Text("${fmtBytes(v.size)} to ${fmtBytes(v.copySize)}", style = small, color = dim)
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                if (items != null) TextButton(onClick = { onAllow(); close() }) { Text("Allow") }
            },
            dismissButton = { TextButton(onClick = close) { Text("Cancel") } },
        )
    }
}

private fun isVideoName(name: String) = name.substringAfterLast('.', "").lowercase() in
    setOf("mp4", "mov", "mkv", "webm", "3gp", "avi", "m4v")

/** A file sent by a backup, and its size on the phone now if its video was replaced by the small copy. */
class SentFile(val rel: String, val size: Long, val now: Long?)
class SentFiles(val time: Long, val files: List<SentFile>)

/** What the most recent backup that copied anything sent; later "nothing new" runs don't count. */
fun lastBackup(runs: List<LogRun>): SentFiles? {
    val run = runs.lastOrNull { it.of(LogType.UP, LogType.CONFLICT).isNotEmpty() } ?: return null
    val small = runs.filter { it.time >= run.time }.flatMap { it.of(LogType.REPLACED) }
        .associate { it.text.split(SEP).let { p -> p[0] to p.getOrNull(2)?.toLongOrNull() } }
    return SentFiles(run.time, run.of(LogType.UP, LogType.CONFLICT).map {
        val rel = if (it.type == LogType.CONFLICT) it.text.substringBefore(" → ") else it.text
        SentFile(rel, it.size, small[rel])
    })
}

@Composable
private fun LastBackupSheet(b: SentFiles, root: String, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.padding(horizontal = 20.dp)) {
            Text("Last backed up", style = MaterialTheme.typography.titleLarge)
            Text(
                "${dayLabel(ctx, b.time)}, ${plural(b.files.size, "file")}, ${fmtBytes(b.files.sumOf { it.size })}",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(10.dp))
            LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
                items(b.files.take(500)) { FileRow(root, it.rel, fmtBytes(it.size) + if (it.now != null) ", now ${fmtBytes(it.now)} on this phone" else "") }
                if (b.files.size > 500) item { Text("${b.files.size - 500} more in the log", Modifier.padding(vertical = 8.dp), style = MaterialTheme.typography.bodyMedium) }
            }
        }
    }
}

/** One phone file: thumbnail, name, folder and [detail]. Tapping opens it in the phone's viewer. */
@Composable
private fun FileRow(root: String, rel: String, detail: String, warning: String? = null) {
    val ctx = LocalContext.current
    val cs = MaterialTheme.colorScheme
    val file = remember(rel) { File(root, rel) }
    var thumb by remember(rel) { mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null) }
    LaunchedEffect(rel) {
        thumb = withContext(Dispatchers.IO) {
            try {
                val size = android.util.Size(192, 192)
                (if (isVideoName(file.name)) android.media.ThumbnailUtils.createVideoThumbnail(file, size, null)
                else android.media.ThumbnailUtils.createImageThumbnail(file, size, null)).asImageBitmap()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
    }
    Row(
        Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small).clickable { openOnPhone(ctx, file) }.padding(vertical = 6.dp, horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(56.dp).clip(MaterialTheme.shapes.small).background(cs.surfaceVariant), contentAlignment = Alignment.Center) {
            thumb?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
            if (isVideoName(file.name)) Icon(PlayIcon, "Video", tint = Color.White)
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(file.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
            val folder = rel.substringBeforeLast('/', "")
            Text(
                listOfNotNull(folder.ifEmpty { null }, detail).joinToString(", "),
                style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant,
            )
            if (warning != null) Text(warning, style = MaterialTheme.typography.bodySmall, color = cs.error)
        }
    }
}

/** Opens a phone file in whatever app handles it (Gallery for photos and videos). */
private fun openOnPhone(ctx: android.content.Context, f: File) {
    try {
        val uri = androidx.core.content.FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
        val mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.extension.lowercase()) ?: "*/*"
        ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    } catch (e: Exception) {
        android.widget.Toast.makeText(ctx, if (f.exists()) "No app can open ${f.name}" else "${f.name} is no longer on this phone", android.widget.Toast.LENGTH_SHORT).show()
    }
}

/** Overall and per-file progress, amount transferred, speed and time left. */
@Composable
fun TransferStats(pr: Progress) {
    val small = MaterialTheme.typography.bodySmall
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    if (pr.count == 0) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        Spacer(Modifier.height(4.dp))
        Text(pr.phase, style = small)
        if (pr.detail.isNotEmpty()) {
            Text(
                "Reading  " + pr.detail.replace("/", " › "), style = small, color = dim,
                maxLines = 1, overflow = TextOverflow.MiddleEllipsis,
            )
        }
        return
    }
    val pct = (pr.fraction * 100).toInt()
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("$pct%", style = MaterialTheme.typography.labelLarge)
        Spacer(Modifier.weight(1f))
        Text("${pr.index} of ${pr.count} files", style = small, color = dim)
    }
    Spacer(Modifier.height(4.dp))
    LinearProgressIndicator(progress = { pr.fraction }, modifier = Modifier.fillMaxWidth())
    Spacer(Modifier.height(4.dp))
    if (pr.totalBytes > 0) {
        val left = pr.totalBytes - pr.totalDone
        val eta = if (pr.speed > 0) left / pr.speed else -1
        Row {
            Text("${fmtBytes(pr.totalDone)} of ${fmtBytes(pr.totalBytes)}", style = small, color = dim)
            Spacer(Modifier.weight(1f))
            Text(
                (if (pr.speed > 0) "${fmtBytes(pr.speed)}/s" else "") + (if (eta >= 0) ", ${fmtDuration(eta)} left" else ""),
                style = small, color = dim,
            )
        }
    }
    Spacer(Modifier.height(8.dp))
    Text(pr.phase, style = small, maxLines = 2, overflow = TextOverflow.Ellipsis)
    if (pr.fileSize > 0) {
        Spacer(Modifier.height(4.dp))
        LinearProgressIndicator(
            progress = { pr.fileFraction }, modifier = Modifier.fillMaxWidth(),
            color = MaterialTheme.colorScheme.tertiary,
        )
        Spacer(Modifier.height(2.dp))
        Text(
            "This file ${(pr.fileFraction * 100).toInt()}%, ${fmtBytes(pr.fileDone)} of ${fmtBytes(pr.fileSize)}",
            style = small, color = dim,
        )
    }
}

