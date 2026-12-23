@file:OptIn(ExperimentalMaterial3Api::class)

package com.example.smbsync

import android.os.Environment
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@Composable
fun SettingsScreen() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings by SettingsStore.settings.collectAsState()
    val ignored = ProblemStore.all.collectAsState().value.values.sumOf { l -> l.count { it.ignored } }
    var sharing by remember { mutableStateOf(false) }
    Page("Settings") {
        Header("PC")
        PcRows(settings.pc.asPair()) { n ->
            val host = n.host.trim()
            val same = host.equals(settings.pc.host, true)
            val pc = SavedPc(host, n.username.trim(), n.password, if (same) settings.pc.name else "")
            // What was backed up belongs to the old PC: another one is checked from the start.
            if (!same) PairStore.resetState(PHOTOS_ID)
            SettingsStore.update { it.copy(pc = pc) }
            PairStore.linkPc(pc, samePc = same)
        }
        PhotoBackupSettings()
        ShrinkSettingsSection()
        Header("Speed limit")
        Group {
            ChoiceRow("Upload to PC", speedLimitLabel(settings.uploadLimitKb), SPEED_LIMITS_KB.map(::speedLimitLabel)) { i ->
                SettingsStore.update { it.copy(uploadLimitKb = SPEED_LIMITS_KB[i]) }
            }
            ChoiceRow("Download from PC", speedLimitLabel(settings.downloadLimitKb), SPEED_LIMITS_KB.map(::speedLimitLabel)) { i ->
                SettingsStore.update { it.copy(downloadLimitKb = SPEED_LIMITS_KB[i]) }
            }
        }
        Header("App")
        Group {
            BackgroundRow()
            SettingRow("Share log", if (sharing) "Preparing…" else "Phone and PC logs in one file, no passwords", enabled = !sharing) {
                sharing = true
                scope.launch { shareLog(ctx); sharing = false }
            }
            if (ignored > 0) SettingRow("Show ignored problems", plural(ignored, "problem"), arrow = false) { ProblemStore.showIgnored() }
        }
        val version = remember { try { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName } catch (_: Exception) { "" } }
        Text(
            "SMB Sync $version", Modifier.fillMaxWidth().padding(top = 8.dp), textAlign = TextAlign.Center,
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Photo backup settings, on the Settings tab: folders, schedule, conditions and the periodic recheck. */
@Composable
private fun PhotoBackupSettings() {
    val ctx = LocalContext.current
    val settings by SettingsStore.settings.collectAsState()
    val ps = settings.photos
    val chosen = cleanShare(ps.pcShare).isNotEmpty()
    val storageRoot = remember { Environment.getExternalStorageDirectory().absolutePath }
    var pickPhone by remember { mutableStateOf(false) }
    var pickPc by remember { mutableStateOf(false) }
    var confirmRecheck by remember { mutableStateOf(false) }
    var askDeletes by remember { mutableStateOf(false) }
    var pickTime by remember { mutableStateOf(false) }
    var overlap by remember { mutableStateOf<String?>(null) }
    val h24 = android.text.format.DateFormat.is24HourFormat(ctx)
    fun save(f: (PhotoSettings) -> PhotoSettings) {
        SettingsStore.update { it.copy(photos = f(it.photos)) }
        Scheduler.applyPhotos(ctx, SettingsStore.settings.value.photos)
    }
    fun changeFolders(phone: String? = null, pcShare: String? = null, pcFolder: String? = null) {
        // The "already backed up" memory belongs to one pair of folders.
        PairStore.resetState(PHOTOS_ID)
        save { it.copy(phoneFolder = phone ?: it.phoneFolder, pcShare = pcShare ?: it.pcShare, pcFolder = pcFolder ?: it.pcFolder) }
    }

    Header("Photo backup")
    Group {
        SettingRow("Phone folder", phoneLabel(ps.phoneFolder), icon = Ic.phone) { pickPhone = true }
        SettingRow("PC folder", if (!settings.pc.isSet) "Set up the PC first" else if (chosen) pcFolderLabel(settings.pc, ps) else "Choose a folder", enabled = settings.pc.isSet, icon = Ic.pc, iconTint = MaterialTheme.colorScheme.tertiary) { pickPc = true }
        SettingRow("Automatic backup", if (ps.schedType == SchedType.MANUAL) "Off" else ps.schedule().scheduleText(h24)) { pickTime = true }
        SwitchRow("Only on Wi-Fi", checked = ps.wifiOnly) { v -> save { it.copy(wifiOnly = v) } }
        SwitchRow("Only while charging", checked = ps.chargingOnly) { v -> save { it.copy(chargingOnly = v) } }
        SwitchRow("Sync deletions", "Delete on one side, deleted on the other", checked = ps.syncDeletes) { v ->
            if (v) askDeletes = true else save { it.copy(syncDeletes = false, heldDeletes = 0) }
        }
        if (ps.syncDeletes) {
            ChoiceRow("Keep files deleted on PC for", deletedKeepLabel(ps.deletedKeepDays), DELETED_KEEP_DAYS.map(::deletedKeepLabel)) { i ->
                save { it.copy(deletedKeepDays = DELETED_KEEP_DAYS[i]) }
            }
        } else {
            // With deletions synced, a file missing on the PC means "deleted", so it is never copied back.
            SettingRow("Recheck all files", recheckLabel(ps.recheckDays)) { confirmRecheck = true }
        }
    }
    if (askDeletes) ConfirmDialog(
        "Sync deletions?",
        "Files deleted on the phone go to the PC's Recycle Bin. Files deleted on the PC stay in this app's trash for ${deletedKeepLabel(ps.deletedKeepDays)}.",
        "Turn on", onNo = { askDeletes = false },
    ) { askDeletes = false; save { it.copy(syncDeletes = true) } }
    if (confirmRecheck) AlertDialog(
        onDismissRequest = { confirmRecheck = false }, title = { Text("Recheck all files") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("Compares every file with the PC and copies anything missing there. Nothing is deleted.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(8.dp))
                RECHECK_DAYS.forEach { d -> RadioLine(recheckLabel(d), selected = ps.recheckDays == d) { save { it.copy(recheckDays = d) } } }
            }
        },
        confirmButton = { TextButton(onClick = { confirmRecheck = false }) { Text("Done") } },
        dismissButton = {
            TextButton(enabled = ps.configured, onClick = {
                PairStore.resetState(PHOTOS_ID)
                save { it.copy(lastRecheck = System.currentTimeMillis()) }
                Scheduler.syncNow(ctx, PHOTOS_ID)
                confirmRecheck = false
            }) { Text("Recheck now") }
        },
    )
    if (pickTime) ScheduleDialog("Automatic backup", ps.schedule(), listOf(SchedType.NEW_PHOTOS, SchedType.INTERVAL, SchedType.DAILY, SchedType.MANUAL), { pickTime = false }) { n ->
        save { it.copy(schedType = n.schedType, intervalMin = n.intervalMin, dailyAt = n.dailyAt, days = n.days) }
        pickTime = false
    }
    overlap?.let { name -> ConfirmDialog("Choose another folder", "The folder pair \"$name\" uses this PC folder. Syncing over the backup could overwrite its originals.", "OK", "Cancel", { overlap = null }) { overlap = null; pickPc = true } }
    if (pickPhone) FolderPicker(
        "Phone folder", ps.phoneFolder.removePrefix(storageRoot).trim('/'), { rel -> phoneFolders(File(storageRoot), rel) },
        { rel -> changeFolders(phone = if (rel.isEmpty()) storageRoot else "$storageRoot/$rel"); pickPhone = false }, { pickPhone = false },
    )
    if (pickPc) PcFolderPicker(ps.target(settings.pc), { share, path ->
        val clash = PairStore.pairs.value.firstOrNull { it.host.equals(settings.pc.host, true) && sameOrInside(it.share, it.remotePath, share, path) }
        if (clash != null) overlap = clash.name else changeFolders(pcShare = share, pcFolder = path)
        pickPc = false
    }, { pickPc = false })
}

/** "What to shrink", on the Settings tab. Each change is sent to the PC, which remakes copies to match. */
@Composable
private fun ShrinkSettingsSection() {
    val scope = rememberCoroutineScope()
    val settings by SettingsStore.settings.collectAsState()
    val ps = settings.photos
    fun change(f: (PhotoSettings) -> PhotoSettings) {
        SettingsStore.update { it.copy(photos = f(it.photos)) }
        val p = SettingsStore.settings.value.photos
        val pc = SettingsStore.settings.value.pc
        if (!p.configured || !pc.isSet) return
        // Tell the PC now; it also hears at the next backup if it can't be reached.
        scope.launch(Dispatchers.IO) {
            try {
                Smb(p.target(pc)).use { smb -> smb.connect(); putMarker(smb, markerJson(p), System.currentTimeMillis()) }
                if (p.auto && p.shrinkVideos && !p.shrinkPaused) Smb(p.shareTop(pc)).use { root -> root.connect(); requestShrink(root, p.pcFolder, System.currentTimeMillis()) }
            } catch (_: Exception) {
            }
        }
    }
    val sizes = listOf(0, 20, 50, 100, 200)
    val above = listOf(0, 720, 1080, 1440)
    val targets = listOf(720, 1080, 1440)
    val hdr = listOf("keep" to "Keep HDR", "normal" to "Convert to normal", "skip" to "Don't shrink")
    val quality = listOf("smaller" to "Smaller files", "balanced" to "Balanced", "higher" to "Higher quality")
    val savings = listOf(10, 20, 30)

    var advanced by remember { mutableStateOf(false) }
    Header("Shrink videos")
    Group {
        ChoiceRow("Shrink to", "${ps.targetP}p", targets.map { "${it}p" }) { i -> change { it.copy(targetP = targets[i]) } }
        ChoiceRow("Quality", quality.firstOrNull { it.first == ps.quality }?.second ?: "Balanced", quality.map { it.second }) { i -> change { it.copy(quality = quality[i].first) } }
        ChoiceRow("Replace videos on the phone", swapAfterLabel(ps.swapAfterDays), SWAP_AFTER_DAYS.map(::swapAfterLabel)) { i ->
            SettingsStore.update { it.copy(photos = it.photos.copy(swapAfterDays = SWAP_AFTER_DAYS[i])) }
        }
        SettingRow("Advanced", if (advanced) "Hide" else "What to shrink, trash, video info", arrow = false) { advanced = !advanced }
        if (advanced) {
            ChoiceRow("Only videos bigger than", if (ps.minSizeMb == 0) "Any size" else "${ps.minSizeMb} MB",
                sizes.map { if (it == 0) "Any size" else "$it MB" }) { i -> change { it.copy(minSizeMb = sizes[i]) } }
            ChoiceRow("Only videos above", if (ps.aboveP == 0) "Any resolution" else "${ps.aboveP}p",
                above.map { if (it == 0) "Any resolution" else "${it}p" }) { i -> change { it.copy(aboveP = above[i]) } }
            ChoiceRow("HDR videos", hdr.firstOrNull { it.first == ps.hdrMode }?.second ?: "Keep HDR", hdr.map { it.second }) { i -> change { it.copy(hdrMode = hdr[i].first) } }
            SwitchRow("Shrink slow-motion videos", checked = ps.shrinkSlowMo) { v -> change { it.copy(shrinkSlowMo = v) } }
            ChoiceRow("Skip videos that save less than", "${ps.minSavingPercent}%", savings.map { "$it%" }) { i -> change { it.copy(minSavingPercent = savings[i]) } }
            FreeSpaceRows()
        }
    }
}

/** How long replaced originals stay in the trash, and putting back lost video info. */
@Composable
private fun FreeSpaceRows() {
    val settings by SettingsStore.settings.collectAsState()
    val ps = settings.photos
    fun set(f: (PhotoSettings) -> PhotoSettings) = SettingsStore.update { it.copy(photos = f(it.photos)) }
    ChoiceRow("Keep replaced originals for", trashLabel(ps.trashHours), TRASH_HOURS.map(::trashLabel)) { i -> set { it.copy(trashHours = TRASH_HOURS[i]) } }
    val ctx = LocalContext.current
    val going = SyncStatus.running.collectAsState().value[PHOTOS_ID]
    var restoring by remember { mutableStateOf(false) }
    // The result of the last restore, from the log, once it has ended.
    val result by produceState("", going == null) {
        if (going == null) {
            restoring = false
            value = withContext(Dispatchers.IO) {
                groupRuns(SyncLog(PairStore.logFile(PHOTOS_ID)).read(), PHOTOS_ID).lastOrNull { it.restore }?.let { "${it.end?.text ?: "Interrupted"}, ${dayLabel(ctx, it.time)}" } ?: ""
            }
        }
    }
    SettingRow(
        "Restore video info",
        when {
            restoring && going != null && going.count > 0 -> "Checking ${going.index} of ${going.count}"
            restoring -> "Starting…"
            result.isNotEmpty() -> result
            else -> "Copies missing camera details and location from the originals on the PC"
        },
        enabled = going == null && ps.configured && settings.pc.isSet, arrow = false,
    ) { restoring = true; Scheduler.syncNow(ctx, PHOTOS_ID, restore = true) }
}

/** Phones put apps to sleep that aren't opened for a while, and then scheduled runs are late or skipped. */
@Composable
private fun BackgroundRow() {
    val ctx = LocalContext.current
    val pm = remember { ctx.getSystemService(android.os.PowerManager::class.java) }
    val state = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState().value
    val allowed = remember(state) { pm.isIgnoringBatteryOptimizations(ctx.packageName) } // again after the system's dialog
    SettingRow(
        "Run in the background", if (allowed) "Allowed" else "Limited. Backups may be late. Tap to allow", enabled = !allowed, arrow = !allowed,
    ) {
        try {
            ctx.startActivity(android.content.Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, android.net.Uri.parse("package:${ctx.packageName}")))
        } catch (_: Exception) {
            ctx.startActivity(android.content.Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }
}
