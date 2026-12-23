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

private enum class PairPage { MAIN, EXCLUSIONS, PC }

/** Creates or edits a folder pair. Nothing is saved until Save. */
@Composable
fun PairScreen(id: String?, onDone: () -> Unit) {
    val ctx = LocalContext.current
    val h24 = android.text.format.DateFormat.is24HourFormat(ctx)
    val existing = remember { id?.let { PairStore.get(it) } }
    val saved = SettingsStore.settings.collectAsState().value.pc
    // A new pair uses the saved PC; its shared folder is chosen here, nothing is picked in advance.
    val initial = remember { existing ?: SyncPair(host = saved.host, username = saved.username, password = saved.password) }
    var p by remember { mutableStateOf(initial) }
    var page by remember { mutableStateOf(PairPage.MAIN) }
    var ask by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    val photos = SettingsStore.settings.collectAsState().value.photos
    var wasReset by remember { mutableStateOf(false) }
    val storageRoot = remember { Environment.getExternalStorageDirectory() }

    fun save() {
        val clean = p.copy(
            name = p.name.trim().ifEmpty { File(p.localPath).name.ifEmpty { "Folder pair" } },
            host = p.host.trim(), share = cleanShare(p.share), remotePath = cleanPath(p.remotePath), localPath = p.localPath.trim().trimEnd('/'),
            excludeSides = p.excludeSides.filterKeys { it in p.excludes },
        )
        error = when {
            !clean.localPath.startsWith("/") -> "Choose a phone folder"
            clean.host.isEmpty() || clean.share.isEmpty() -> "Choose a PC folder"
            photos.configured && clean.host.equals(saved.host, true) && sameOrInside(clean.share, clean.remotePath, photos.pcShare, photos.pcFolder) ->
                "Photo backup uses this PC folder. Choose another one, so its originals can't be overwritten."
            else -> null
        }
        if (error != null) return
        // The first PC anyone enters becomes the saved one.
        if (!saved.isSet && !clean.ownPc) SettingsStore.update { it.copy(pc = SavedPc(clean.host, clean.username, clean.password)) }
        PairStore.upsert(clean)
        Scheduler.apply(ctx, clean)
        onDone()
    }
    fun back() { if (page != PairPage.MAIN) page = PairPage.MAIN else if (p.copy(excludeSides = initial.excludeSides) != initial) ask = "discard" else onDone() }
    BackHandler { back() }

    if (ask == "discard") ConfirmDialog("Discard changes?", "Your changes to this folder pair aren't saved.", "Discard", "Keep editing", { ask = "" }) { onDone() }
    PageSwitch(page, forward = page != PairPage.MAIN) { at ->
        when (at) {
            PairPage.EXCLUSIONS -> ExclusionsPage(p, ::back) { p = it }
            PairPage.PC -> Page("PC", ::back) {
                if (saved.isSet) Group {
                    SwitchRow("Use the saved PC", saved.name.ifEmpty { saved.host }, checked = !p.ownPc) { on ->
                        p = if (on) p.copy(ownPc = false, host = saved.host, username = saved.username, password = saved.password, share = if (p.host == saved.host) p.share else "", remotePath = if (p.host == saved.host) p.remotePath else "")
                        else p.copy(ownPc = true)
                    }
                }
                if (p.ownPc || !saved.isSet) PcRows(p) { n -> p = if (n.host != p.host) n.copy(share = "", remotePath = "") else n }
            }
            PairPage.MAIN -> PairMain(existing, p, error, wasReset, h24, ::back, ::save, { page = it }, { ask = it }) { p = it }
        }
    }

    val close = { ask = "" }
    when (ask) {
        "mode" -> ChoiceDialog("Sync direction", p.mode.ordinal, SyncMode.entries.map { it.label }, SyncMode.entries.map { it.desc }, close) {
            p = p.copy(mode = SyncMode.entries[it]); close()
        }
        "phone" -> FolderPicker(
            "Phone folder", if (p.localPath.startsWith(storageRoot.path)) p.localPath.removePrefix(storageRoot.path).trim('/') else "",
            { rel -> phoneFolders(storageRoot, rel) },
            { rel -> p = p.copy(localPath = if (rel.isEmpty()) storageRoot.path else "${storageRoot.path}/$rel"); close() }, close,
            create = { rel ->
                val d = File(storageRoot, rel)
                if (d.exists()) throw IllegalStateException("a folder with that name already exists")
                if (!d.mkdirs()) throw IllegalStateException("the phone refused (is \"All files access\" allowed?)")
            },
            other = "Type a path (SD card)" to { ask = "path" },
        )
        "path" -> TextDialog("Phone folder", "Path", p.localPath.ifBlank { storageRoot.path + "/" }, valid = { it.trim().startsWith("/") }, onDismiss = close) {
            p = p.copy(localPath = it.trimEnd('/')); close()
        }
        "pc" -> PcFolderPicker(p, { share, path -> p = p.copy(share = share, remotePath = path); close() }, close)
        "schedule" -> ScheduleDialog("Automatic sync", p, listOf(SchedType.MANUAL, SchedType.INTERVAL, SchedType.DAILY), close) { p = it; close() }
        "name" -> TextDialog("Name", "Name", p.name, "Camera photos", onDismiss = close) { p = p.copy(name = it); close() }
        "reset" -> ConfirmDialog(
            "Reset sync memory?", "The next sync compares every file as if it were the first. Files deleted on one side since the last sync come back.", "Reset", onNo = close,
        ) { PairStore.resetState(existing!!.id); wasReset = true; close() }
        "remove" -> ConfirmDialog("Remove this folder pair?", "Syncing stops. No files are deleted on the phone or the PC.", "Remove", onNo = close) {
            Scheduler.remove(ctx, existing!!.id)
            PairStore.delete(existing.id)
            onDone()
        }
    }
}

@Composable
private fun PairMain(
    existing: SyncPair?, p: SyncPair, error: String?, wasReset: Boolean, h24: Boolean, onBack: () -> Unit, onSave: () -> Unit,
    onPage: (PairPage) -> Unit, onAsk: (String) -> Unit, onChange: (SyncPair) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    Page(if (existing == null) "New folder pair" else p.name.ifBlank { "Folder pair" }, onBack, actions = { TextButton(onClick = onSave) { Text("Save") } }) {
        error?.let { Text(it, Modifier.padding(horizontal = 4.dp), color = cs.error, style = MaterialTheme.typography.bodyMedium) }
        Group {
            SettingRow("Phone", if (p.localPath.isBlank()) "Choose a folder" else phoneLabel(p.localPath), icon = Ic.phone) { onAsk("phone") }
            SettingRow(
                p.mode.label, icon = modeIcon(p.mode), iconTint = cs.onSurface,
                trailing = { Text("Change", style = MaterialTheme.typography.labelLarge, color = cs.primary) },
            ) { onAsk("mode") }
            SettingRow("PC", if (p.host.isBlank() || p.share.isBlank()) "Choose a folder" else p.remoteDisplay, icon = Ic.pc, iconTint = cs.tertiary) {
                if (p.host.isBlank()) onPage(PairPage.PC) else onAsk("pc")
            }
        }
        Header("Sync")
        Group {
            SwitchRow(
                "Sync deletions",
                when (p.mode) {
                    SyncMode.TWO_WAY -> "Delete on one side, deleted on the other"
                    SyncMode.TO_PC -> "Delete on the phone, deleted on the PC"
                    SyncMode.TO_PHONE -> "Delete on the PC, deleted on the phone"
                },
                p.syncDeletions,
            ) { onChange(p.copy(syncDeletions = it)) }
            if (p.mode == SyncMode.TWO_WAY) ChoiceRow("Changed on both sides", p.conflict.label, ConflictPolicy.entries.map { it.label }) {
                onChange(p.copy(conflict = ConflictPolicy.entries[it]))
            }
        }
        Header("Schedule")
        Group {
            SettingRow("Automatic sync", if (p.schedType == SchedType.MANUAL) "Off" else p.scheduleText(h24)) { onAsk("schedule") }
            SwitchRow("Only on Wi-Fi", checked = p.wifiOnly) { onChange(p.copy(wifiOnly = it)) }
            SwitchRow("Only while charging", checked = p.chargingOnly) { onChange(p.copy(chargingOnly = it)) }
        }
        Header("Files")
        Group {
            SettingRow("Exclusions", exclusionSummary(p)) { onPage(PairPage.EXCLUSIONS) }
            SwitchRow("Include subfolders", checked = p.subfolders) { onChange(p.copy(subfolders = it)) }
            SwitchRow("Skip hidden files", checked = p.skipHidden) { onChange(p.copy(skipHidden = it)) }
        }
        Header("More")
        Group {
            SettingRow("PC", if (p.host.isBlank()) "Not set" else if (p.ownPc) p.host else "Saved PC") { onPage(PairPage.PC) }
            SettingRow("Name", p.name.ifBlank { "Same as the phone folder" }) { onAsk("name") }
            if (existing != null) {
                SettingRow("Reset sync memory", if (wasReset) "Done. The next sync compares every file" else "The next sync compares every file again", arrow = false) { onAsk("reset") }
                SettingRow("Remove folder pair", "No files are deleted", danger = true, arrow = false) { onAsk("remove") }
            }
        }
    }
}

private const val PHONE = "phone"
private const val ON_PC = "pc"

fun exclusionSummary(p: SyncPair): String {
    val dirs = p.excludes.filter { it.startsWith("/") }
    val names = p.excludes.size - dirs.size
    val phone = dirs.count { p.excludeSides[it] == PHONE }
    val pc = dirs.count { p.excludeSides[it] == ON_PC }
    val other = dirs.size - phone - pc
    fun n(k: Int, word: String) = if (k == 0) null else plural(k, word)
    return listOfNotNull(n(phone + other, "phone folder"), n(pc, "PC folder"), n(names, "name")).joinToString(", ").ifEmpty { "None" }
}

/** What this pair leaves out, grouped by the side each folder was picked on. Both sides skip all of it. */
@Composable
private fun ExclusionsPage(p: SyncPair, onBack: () -> Unit, onChange: (SyncPair) -> Unit) {
    var ask by remember { mutableStateOf("") }
    val dirs = p.excludes.filter { it.startsWith("/") }
    val names = p.excludes.filter { !it.startsWith("/") }
    // Folders added before the side was saved: see where they exist.
    val unknown = dirs.filter { it !in p.excludeSides }
    val found by produceState<Map<String, String>>(emptyMap(), unknown, p.localPath, p.host, p.share, p.remotePath) {
        if (unknown.isEmpty()) return@produceState
        value = withContext(Dispatchers.IO) {
            val onPc = try {
                Smb(p).use { smb ->
                    smb.connect()
                    val lists = HashMap<String, Set<String>>()
                    unknown.filter { e ->
                        val rel = e.drop(1)
                        val parent = rel.substringBeforeLast('/', "")
                        rel.substringAfterLast('/').lowercase() in lists.getOrPut(parent) {
                            try { smb.list(parent).filter { it.dir }.map { it.name.lowercase() }.toSet() } catch (_: Exception) { emptySet() }
                        }
                    }.toSet()
                }
            } catch (_: Exception) {
                null
            }
            unknown.mapNotNull { e ->
                val phone = File(p.localPath + e).isDirectory
                val pc = onPc?.contains(e) ?: return@mapNotNull null // PC out of reach: can't tell
                if (phone && !pc) e to PHONE else if (pc && !phone) e to ON_PC else null
            }.toMap()
        }
    }
    // Keep what was found, so the summary and the next visit know it too.
    LaunchedEffect(found) { if (found.isNotEmpty()) onChange(p.copy(excludeSides = p.excludeSides + found)) }
    fun side(e: String) = p.excludeSides[e] ?: found[e]
    fun remove(e: String) = onChange(p.copy(excludes = p.excludes - e, excludeSides = p.excludeSides - e))
    fun add(e: String, side: String?) {
        if (e.isBlank() || e == "/" || e in p.excludes) return
        onChange(p.copy(excludes = p.excludes + e, excludeSides = if (side == null) p.excludeSides else p.excludeSides + (e to side)))
    }
    val cs = MaterialTheme.colorScheme
    fun phonePath(e: String) = phoneLabel(p.localPath) + e
    fun pcPath(e: String) = p.remoteDisplay.removePrefix("\\\\" + p.host.trim() + "\\") + e.replace('/', '\\')

    Page(
        "Exclusions", onBack,
        bottom = {
            Button(
                onClick = { ask = "add" },
                Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 12.dp).heightIn(min = 50.dp),
            ) { Text("Add exclusion") }
        },
    ) {
        Text("Left as they are on both the phone and the PC.", Modifier.padding(horizontal = 4.dp), style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant)
        val byPc = dirs.filter { side(it) == ON_PC }
        val byPhone = dirs - byPc.toSet() // also the few from before the side was saved that exist on both
        ExcludeGroup("Phone folders", byPhone, Ic.phone, cs.primary, ::phonePath, ::remove)
        ExcludeGroup("PC folders", byPc, Ic.pc, cs.tertiary, ::pcPath, ::remove)
        ExcludeGroup("Names", names, Ic.name, cs.onSurface, { "Any file or folder with this name" }, ::remove)
        if (p.excludes.isEmpty()) Text("Nothing is excluded.", Modifier.padding(horizontal = 4.dp, vertical = 12.dp), style = MaterialTheme.typography.bodyLarge)
    }
    when (ask) {
        "add" -> ModalBottomSheet(onDismissRequest = { ask = "" }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
            Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Add exclusion", Modifier.padding(start = 4.dp), style = MaterialTheme.typography.titleLarge)
                Group {
                    SettingRow("Phone folder", if (p.localPath.isBlank()) "Choose this pair's phone folder first" else "Inside ${phoneLabel(p.localPath)}", enabled = p.localPath.isNotBlank(), icon = Ic.phone) { ask = PHONE }
                    SettingRow("PC folder", if (p.share.isBlank()) "Choose this pair's PC folder first" else "Inside ${p.remoteDisplay}", enabled = p.share.isNotBlank(), icon = Ic.pc, iconTint = cs.tertiary) { ask = ON_PC }
                    SettingRow("Name or pattern", "For example *.tmp", icon = Ic.name, iconTint = cs.onSurface) { ask = "name" }
                }
            }
        }
        PHONE -> FolderPicker("Exclude a phone folder", "", { rel -> phoneFolders(File(p.localPath), rel, hidden = true) }, { add("/$it", PHONE); ask = "" }, { ask = "" }, confirmLabel = "Exclude")
        ON_PC -> FolderPicker("Exclude a PC folder", "", { rel -> pcFolders(p, rel, hidden = true) }, { add("/$it", ON_PC); ask = "" }, { ask = "" }, confirmLabel = "Exclude")
        "name" -> TextDialog(
            "Exclude by name", "Name or pattern", "", "*.tmp", "Skips every file or folder with this name. Use * for any text.", "Add",
            valid = { it.isNotBlank() && '/' !in it }, onDismiss = { ask = "" },
        ) { add(it, null); ask = "" }
    }
}

@Composable
private fun ExcludeGroup(title: String, items: List<String>, icon: ImageVector, tint: androidx.compose.ui.graphics.Color, path: (String) -> String, onRemove: (String) -> Unit) {
    if (items.isEmpty()) return
    val cs = MaterialTheme.colorScheme
    Header(title)
    Group {
        items.forEach { e ->
            val name = if (e.startsWith("/")) e.substringAfterLast('/') else e
            Row(Modifier.fillMaxWidth().background(cs.card).heightIn(min = 60.dp).padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, null, Modifier.size(24.dp), tint = tint)
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(name, style = MaterialTheme.typography.bodyLarge)
                    Text(path(e), style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant)
                }
                IconButton(onClick = { onRemove(e) }) { Icon(Ic.close, "Remove $name", Modifier.size(22.dp), tint = cs.onSurfaceVariant) }
            }
        }
    }
}

/** Automatic sync: off, repeating at any interval, or at a set time on chosen weekdays. */
@Composable
fun ScheduleEditor(p: SyncPair, types: List<SchedType>, onChange: (SyncPair) -> Unit) {
    val ctx = LocalContext.current
    val h24 = android.text.format.DateFormat.is24HourFormat(ctx)
    val small = MaterialTheme.typography.bodySmall
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    types.forEach { t -> RadioLine(t.label, selected = p.schedType == t) { onChange(p.copy(schedType = t)) } }
    when (p.schedType) {
        SchedType.MANUAL -> Text("Runs only when you start it.", style = small, color = dim)
        SchedType.NEW_PHOTOS -> Text("About a minute after your last photo or video. The app doesn't keep running for this.", style = small, color = dim)
        SchedType.INTERVAL -> {
            val units = listOf("minutes" to 1L, "hours" to 60L, "days" to 1440L)
            var unit by remember { mutableStateOf(if (p.intervalMin % 1440 == 0L) 2 else if (p.intervalMin % 60 == 0L) 1 else 0) }
            var text by remember { mutableStateOf((p.intervalMin / units[unit].second).toString()) }
            fun push() {
                val n = text.toLongOrNull() ?: return
                onChange(p.copy(intervalMin = (n * units[unit].second).coerceIn(15, 60L * 24 * 30)))
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Every")
                Spacer(Modifier.width(12.dp))
                OutlinedTextField(
                    text, { v -> text = v.filter { it.isDigit() }.take(4); push() }, Modifier.width(96.dp), singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
                Spacer(Modifier.width(12.dp))
                Box(Modifier.weight(1f)) {
                    var menu by remember { mutableStateOf(false) }
                    OutlinedButton(onClick = { menu = true }, Modifier.fillMaxWidth()) { Text(units[unit].first) }
                    DropdownMenu(menu, { menu = false }) {
                        units.forEachIndexed { i, u -> DropdownMenuItem(text = { Text(u.first) }, onClick = { menu = false; unit = i; push() }) }
                    }
                }
            }
            val asked = (text.toLongOrNull() ?: 0) * units[unit].second
            Text(
                if (asked < 15) "The shortest Android allows is 15 minutes."
                else "Android may shift it by a few minutes to save battery.",
                style = small, color = if (asked < 15) MaterialTheme.colorScheme.error else dim,
            )
        }
        SchedType.DAILY -> {
            var pickTime by remember { mutableStateOf(false) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Time")
                Spacer(Modifier.width(12.dp))
                OutlinedButton(onClick = { pickTime = true }) { Text(fmtClock(p.dailyAt, h24)) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                DAY_LETTERS.forEachIndexed { i, letter ->
                    val on = p.days and (1 shl i) != 0
                    FilterChip(
                        selected = on, onClick = { onChange(p.copy(days = p.days xor (1 shl i))) },
                        label = { Text(letter, Modifier.fillMaxWidth(), textAlign = TextAlign.Center) }, modifier = Modifier.weight(1f),
                    )
                }
            }
            Text(
                if (p.days and ALL_DAYS == 0) "Pick at least one day."
                else "If the phone can't sync at that time, it syncs as soon as it can.",
                style = small, color = if (p.days and ALL_DAYS == 0) MaterialTheme.colorScheme.error else dim,
            )
            if (pickTime) {
                val st = rememberTimePickerState(p.dailyAt / 60, p.dailyAt % 60, h24)
                AlertDialog(
                    onDismissRequest = { pickTime = false },
                    text = { TimePicker(st) },
                    confirmButton = { TextButton(onClick = { onChange(p.copy(dailyAt = st.hour * 60 + st.minute)); pickTime = false }) { Text("OK") } },
                    dismissButton = { TextButton(onClick = { pickTime = false }) { Text("Cancel") } },
                )
            }
        }
    }
}

