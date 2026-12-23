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
fun SettingsScreen(onAllLogs: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings by SettingsStore.settings.collectAsState()
    val ignored = ProblemStore.all.collectAsState().value.values.sumOf { l -> l.count { it.ignored } }
    var sharing by remember { mutableStateOf(false) }
    Page("Settings") {
        Header("PC")
        PcRows(settings.pc.asPair()) { n ->
            val pc = SavedPc(n.host.trim(), cleanShare(n.share), n.username.trim(), n.password)
            // Photo backup remembers what is on the old PC; a different PC or share means checking again.
            if (pc.host != settings.pc.host || pc.share != settings.pc.share) PairStore.resetState(PHOTOS_ID)
            SettingsStore.update { it.copy(pc = pc) }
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
        Header("Log")
        Group {
            SettingRow("Log", "Photo backup and every folder pair") { onAllLogs() }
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
    val pcReady = settings.pc.isSet && cleanShare(settings.pc.share).isNotEmpty()
    val storageRoot = remember { Environment.getExternalStorageDirectory().absolutePath }
    var pickPhone by remember { mutableStateOf(false) }
    var pickPc by remember { mutableStateOf(false) }
    var confirmRecheck by remember { mutableStateOf(false) }
    var askDeletes by remember { mutableStateOf(false) }
    var confirmHeld by remember { mutableStateOf(false) }
    fun save(f: (PhotoSettings) -> PhotoSettings) {
        SettingsStore.update { it.copy(photos = f(it.photos)) }
        Scheduler.applyPhotos(ctx, SettingsStore.settings.value.photos)
    }
    fun changeFolders(phone: String? = null, pcFolder: String? = null) {
        // The "already backed up" memory belongs to one pair of folders.
        PairStore.resetState(PHOTOS_ID)
        save { it.copy(phoneFolder = phone ?: it.phoneFolder, pcFolder = pcFolder ?: it.pcFolder) }
    }

    Header("Photo backup")
    Group {
        SettingRow("Phone folder", phoneLabel(ps.phoneFolder), icon = Ic.phone) { pickPhone = true }
        SettingRow("PC folder", if (pcReady) pcFolderLabel(settings.pc, ps) else "Set up the PC first", enabled = pcReady, icon = Ic.pc, iconTint = MaterialTheme.colorScheme.tertiary) { pickPc = true }
        ChoiceRow("Back up automatically", "Every ${fmtInterval(ps.intervalMin)}", PHOTO_INTERVALS.map { "Every ${fmtInterval(it)}" }) { i ->
            save { it.copy(intervalMin = PHOTO_INTERVALS[i]) }
        }
        SwitchRow("Only on Wi-Fi", checked = ps.wifiOnly) { v -> save { it.copy(wifiOnly = v) } }
        SwitchRow("Only while charging", checked = ps.chargingOnly) { v -> save { it.copy(chargingOnly = v) } }
        SwitchRow("Sync deletions", "Delete on one side, deleted on the other", checked = ps.syncDeletes) { v ->
            if (v) askDeletes = true else save { it.copy(syncDeletes = false, heldDeletes = 0) }
        }
        if (ps.syncDeletes) {
            ChoiceRow("Keep files deleted on PC for", deletedKeepLabel(ps.deletedKeepDays), DELETED_KEEP_DAYS.map(::deletedKeepLabel)) { i ->
                save { it.copy(deletedKeepDays = DELETED_KEEP_DAYS[i]) }
            }
            if (ps.heldDeletes > 0) SettingRow("Delete ${plural(ps.heldDeletes, "file")}", "Many files are gone from one side. Confirm to delete them") { confirmHeld = true }
        } else {
            // With deletions synced, a file missing on the PC means "deleted", so it is never copied back.
            ChoiceRow("Recheck all files", recheckLabel(ps.recheckDays), RECHECK_DAYS.map(::recheckLabel)) { i ->
                save { it.copy(recheckDays = RECHECK_DAYS[i]) }
            }
            SettingRow("Recheck now", "Compares every file with the PC", enabled = ps.configured, arrow = false) { confirmRecheck = true }
        }
    }
    if (askDeletes) ConfirmDialog(
        "Sync deletions?",
        "Files deleted on the phone go to the PC's Recycle Bin. Files deleted on the PC stay in this app's trash for ${deletedKeepLabel(ps.deletedKeepDays)}.",
        "Turn on", onNo = { askDeletes = false },
    ) { askDeletes = false; save { it.copy(syncDeletes = true) } }
    if (confirmHeld) ConfirmDialog(
        "Delete ${plural(ps.heldDeletes, "file")}?", "They were deleted on one side and will be moved to the trash on the other.", "Delete", onNo = { confirmHeld = false },
    ) { confirmHeld = false; Scheduler.syncNow(ctx, PHOTOS_ID, allowDeletes = true) }
    if (confirmRecheck) ConfirmDialog(
        "Recheck all files?", "Compares every file with the PC and copies anything missing there. Nothing is deleted.", "Recheck", onNo = { confirmRecheck = false },
    ) {
        PairStore.resetState(PHOTOS_ID)
        save { it.copy(lastRecheck = System.currentTimeMillis()) }
        Scheduler.syncNow(ctx, PHOTOS_ID)
        confirmRecheck = false
    }
    if (pickPhone) FolderPicker(
        "Phone folder", ps.phoneFolder.removePrefix(storageRoot).trim('/'), { rel -> phoneFolders(File(storageRoot), rel) },
        { rel -> changeFolders(phone = if (rel.isEmpty()) storageRoot else "$storageRoot/$rel"); pickPhone = false }, { pickPhone = false },
    )
    if (pickPc) FolderPicker(
        "Folder in ${cleanShare(settings.pc.share)}", cleanPath(ps.pcFolder), { rel -> pcFolders(settings.pc.asPair(), rel) },
        { rel -> changeFolders(pcFolder = rel); pickPc = false }, { pickPc = false }, create = { rel -> makePcFolder(settings.pc.asPair(), rel) },
    )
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
                if (p.auto && p.shrinkVideos) Smb(pc.asPair()).use { root -> root.connect(); requestShrink(root, p.pcFolder, System.currentTimeMillis()) }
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

    Header("Shrink videos")
    Group {
    ChoiceRow("Only videos bigger than", if (ps.minSizeMb == 0) "Any size" else "${ps.minSizeMb} MB",
        sizes.map { if (it == 0) "Any size" else "$it MB" }) { i -> change { it.copy(minSizeMb = sizes[i]) } }
    ChoiceRow("Only videos above", if (ps.aboveP == 0) "Any resolution" else "${ps.aboveP}p",
        above.map { if (it == 0) "Any resolution" else "${it}p" }) { i -> change { it.copy(aboveP = above[i]) } }
    ChoiceRow("Shrink to", "${ps.targetP}p", targets.map { "${it}p" }) { i -> change { it.copy(targetP = targets[i]) } }
    ChoiceRow("HDR videos", hdr.firstOrNull { it.first == ps.hdrMode }?.second ?: "Keep HDR", hdr.map { it.second }) { i ->
        change { it.copy(hdrMode = hdr[i].first) }
    }
    SwitchRow("Shrink slow-motion videos", checked = ps.shrinkSlowMo) { v -> change { it.copy(shrinkSlowMo = v) } }
    ChoiceRow("Quality", quality.firstOrNull { it.first == ps.quality }?.second ?: "Balanced", quality.map { it.second }) { i ->
        change { it.copy(quality = quality[i].first) }
    }
    ChoiceRow("Skip videos that save less than", "${ps.minSavingPercent}%", savings.map { "$it%" }) { i ->
        change { it.copy(minSavingPercent = savings[i]) }
    }
    FreeSpaceRows()
    }
}

/** "Free up space" settings: which videos are swapped and how long replaced originals stay in the trash. */
@Composable
private fun FreeSpaceRows() {
    val scope = rememberCoroutineScope()
    val settings by SettingsStore.settings.collectAsState()
    val ps = settings.photos
    var confirm by remember { mutableStateOf(false) }
    var trashBytes by remember { mutableStateOf(swapTrash().size()) }
    fun set(f: (PhotoSettings) -> PhotoSettings) = SettingsStore.update { it.copy(photos = f(it.photos)) }
    ChoiceRow("Replace videos on the phone", swapAfterLabel(ps.swapAfterDays), SWAP_AFTER_DAYS.map(::swapAfterLabel)) { i -> set { it.copy(swapAfterDays = SWAP_AFTER_DAYS[i]) } }
    ChoiceRow("Keep replaced originals for", trashLabel(ps.trashHours), TRASH_HOURS.map(::trashLabel)) { i -> set { it.copy(trashHours = TRASH_HOURS[i]) } }
    SettingRow("Empty trash", if (trashBytes > 0) fmtBytes(trashBytes) else "Nothing in it", enabled = trashBytes > 0, arrow = false) { confirm = true }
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
    if (confirm) ConfirmDialog(
        "Empty trash?", "Deletes the phone's replaced originals (${fmtBytes(trashBytes)}) for good. The full-quality versions stay on the PC.", "Empty", onNo = { confirm = false },
    ) {
        confirm = false
        scope.launch {
            withContext(Dispatchers.IO) { swapTrash().empty(System.currentTimeMillis(), 0) }
            trashBytes = swapTrash().size()
        }
    }
}
