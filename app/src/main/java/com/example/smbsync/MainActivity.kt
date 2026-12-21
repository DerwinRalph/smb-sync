@file:OptIn(ExperimentalMaterial3Api::class)

package com.example.smbsync

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.text.format.DateUtils
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.materialIcon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.horizontalScroll
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : ComponentActivity() {
    private var hasStorage by mutableStateOf(true)
    private var hasLan by mutableStateOf(true)

    private val askPerms = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { checkPerms() }

    /** Android 17+ blocks connections to devices on the local network until this is granted. */
    private fun checkPerms() {
        hasStorage = Environment.isExternalStorageManager()
        hasLan = android.os.Build.VERSION.SDK_INT < 37 ||
            checkSelfPermission(LAN_PERMISSION) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    private fun grantLan() {
        if (shouldShowRequestPermissionRationale(LAN_PERMISSION) || !askedLan) {
            askedLan = true
            askPerms.launch(arrayOf(LAN_PERMISSION))
        } else {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
    }

    private var askedLan = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        PairStore.init(this)
        SettingsStore.init(this)
        if (savedInstanceState == null) askPerms.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS, LAN_PERMISSION))
        setContent {
            val dark = isSystemInDarkTheme()
            val scheme = if (android.os.Build.VERSION.SDK_INT >= 31) {
                if (dark) dynamicDarkColorScheme(this) else dynamicLightColorScheme(this)
            } else if (dark) darkColorScheme() else lightColorScheme()
            MaterialTheme(colorScheme = scheme) { App(hasStorage, ::openStorageSettings, hasLan, ::grantLan) }
        }
    }

    override fun onResume() {
        super.onResume()
        checkPerms()
    }

    private fun openStorageSettings() {
        try {
            startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
        }
    }
}

private const val LAN_PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"

private sealed interface Screen {
    data object Home : Screen
    data class Edit(val id: String?) : Screen
    /** id == null shows the combined log of every pair. */
    data class Log(val id: String?) : Screen
}

private enum class Tab(val label: String, val icon: ImageVector) {
    PHOTOS("Photos", PhotoIcon),
    FOLDERS("Folders", FolderIcon),
    SETTINGS("Settings", Icons.Filled.Settings),
}

@Composable
private fun App(hasStorage: Boolean, grantStorage: () -> Unit, hasLan: Boolean, grantLan: () -> Unit) {
    // Photos opens first; the page survives opening an edit or log screen and coming back.
    var page by rememberSaveable { mutableStateOf(Tab.PHOTOS.ordinal) }
    var screen by remember { mutableStateOf<Screen>(Screen.Home) }
    BackHandler(screen != Screen.Home) { screen = Screen.Home }
    // Edit and log screens open full screen, like before; going back returns to the tab they came from.
    when (val s = screen) {
        is Screen.Edit -> return EditScreen(s.id) { screen = Screen.Home }
        is Screen.Log -> return LogScreen(s.id) { screen = Screen.Home }
        Screen.Home -> {}
    }
    val pager = androidx.compose.foundation.pager.rememberPagerState(initialPage = page) { Tab.entries.size }
    val scope = rememberCoroutineScope()
    LaunchedEffect(pager.currentPage) { page = pager.currentPage }
    // Live readings from the PC only while the app is in front.
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    val resumed = lifecycle.currentStateFlow.collectAsState().value.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
    Scaffold(
        bottomBar = {
            NavigationBar {
                Tab.entries.forEach { t ->
                    NavigationBarItem(
                        selected = pager.currentPage == t.ordinal,
                        onClick = { scope.launch { pager.animateScrollToPage(t.ordinal) } },
                        icon = { Icon(t.icon, null) }, label = { Text(t.label) },
                    )
                }
            }
        },
        contentWindowInsets = WindowInsets(0),
    ) { pad ->
        // Swipe left and right between the tabs.
        androidx.compose.foundation.pager.HorizontalPager(
            pager, Modifier.fillMaxSize().padding(pad).consumeWindowInsets(pad), beyondViewportPageCount = 1,
        ) { i ->
            when (Tab.entries[i]) {
                Tab.PHOTOS -> PhotosScreen(
                    hasStorage, grantStorage, { scope.launch { pager.animateScrollToPage(Tab.SETTINGS.ordinal) } },
                    { screen = Screen.Log(PHOTOS_ID) }, visible = resumed && pager.currentPage == Tab.PHOTOS.ordinal,
                )
                Tab.FOLDERS -> HomeScreen(hasStorage, grantStorage, hasLan, grantLan, { screen = Screen.Edit(it) }, { screen = Screen.Log(it) })
                Tab.SETTINGS -> SettingsScreen { screen = Screen.Log(null) }
            }
        }
    }
}

private fun pathIcon(name: String, d: String) = materialIcon(name) {
    addPath(addPathNodes(d), fill = SolidColor(Color.Black))
}

private val FolderIcon = pathIcon(
    "Folder", "M10,4H4c-1.1,0 -1.99,0.9 -1.99,2L2,18c0,1.1 0.9,2 2,2h16c1.1,0 2,-0.9 2,-2V8c0,-1.1 -0.9,-2 -2,-2h-8l-2,-2z",
)
private val PhotoIcon = pathIcon(
    "Photo", "M21,19V5c0,-1.1 -0.9,-2 -2,-2H5c-1.1,0 -2,0.9 -2,2v14c0,1.1 0.9,2 2,2h14c1.1,0 2,-0.9 2,-2zM8.5,13.5l2.5,3.01L14.5,12l4.5,6H5l3.5,-4.5z",
)

// ---------------------------------------------------------------- Photos

@Composable
private fun PhotosScreen(hasStorage: Boolean, grantStorage: () -> Unit, openSettings: () -> Unit, openLog: () -> Unit, visible: Boolean) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings by SettingsStore.settings.collectAsState()
    val running by SyncStatus.running.collectAsState()
    val progress = running[PHOTOS_ID]
    val ps = settings.photos
    val pcReady = settings.pc.isSet && cleanShare(settings.pc.share).isNotEmpty()
    val on = ps.auto && ps.configured
    val target = ps.target(settings.pc)
    val storageRoot = remember { Environment.getExternalStorageDirectory().absolutePath }
    var busy by remember { mutableStateOf(false) }
    // A preview shown either before turning on for the first time (turningOn) or from the Preview button.
    var preview by remember { mutableStateOf<Result<List<BackupItem>>?>(null) }
    var turningOn by remember { mutableStateOf(false) }
    // Turning on Shrink videos the first time shows what the phone will replace and needs an OK.
    var askAllow by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<String?>(null) }
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    val small = MaterialTheme.typography.bodySmall

    fun save(f: (PhotoSettings) -> PhotoSettings) {
        SettingsStore.update { it.copy(photos = f(it.photos)) }
        Scheduler.applyPhotos(ctx, SettingsStore.settings.value.photos)
    }

    /** Lists what a backup would copy. Reads only, and uses a copy of the memory file so nothing is recorded. */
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
                            PhotoBackup(File(p.phoneFolder), smb, tmp).plan()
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
                        Smb(SettingsStore.settings.value.pc.asPair()).use { root ->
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
                    Smb(pc.asPair()).use { root -> root.connect(); requestStop(root, System.currentTimeMillis()) }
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

    Scaffold(topBar = {
        TopAppBar(title = { Text("Photos") }, actions = { TextButton(onClick = openLog) { Text("Log") } })
    }) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (!hasStorage) Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                Column(Modifier.padding(16.dp)) {
                    Text("Storage permission needed", fontWeight = FontWeight.Bold)
                    Text("Allow \"All files access\" to read your photos.")
                    Spacer(Modifier.height(8.dp))
                    Button(onClick = grantStorage) { Text("Open settings") }
                }
            }
            if (!pcReady) Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
                Column(Modifier.padding(16.dp)) {
                    Text("No PC saved", fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(8.dp))
                    Button(onClick = openSettings) { Text("Open Settings") }
                }
            }

            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Photo backup", style = MaterialTheme.typography.titleLarge)
                            Text("Full quality, to your PC", style = small, color = dim)
                        }
                        if (busy) {
                            CircularProgressIndicator(Modifier.height(20.dp).width(20.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(12.dp))
                        }
                        Switch(on, { if (it) turnOn() else turnOff() }, enabled = pcReady && hasStorage && !busy)
                    }
                    Spacer(Modifier.height(12.dp))
                    Text(
                        ps.phoneFolder.removePrefix(storageRoot).trim('/').ifEmpty { "Phone" } + "  →  " +
                            pcFolderLabel(settings.pc, ps),
                        style = small, color = dim, maxLines = 1, overflow = TextOverflow.MiddleEllipsis,
                    )

                    if (on || ps.lastRun > 0 || progress != null) {
                        HorizontalDivider(Modifier.padding(vertical = 12.dp))
                        if (progress != null) TransferStats(progress)
                        else if (ps.lastRun > 0) Text(
                            "${ps.lastResult} · ${DateUtils.getRelativeTimeSpanString(ps.lastRun)}",
                            style = small, color = if (ps.lastOk) dim else MaterialTheme.colorScheme.error,
                        )
                        else Text("Starting…", style = small, color = dim)
                        Spacer(Modifier.height(8.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (progress != null) OutlinedButton(onClick = { Scheduler.stop(ctx, PHOTOS_ID) }) { Text("Stop") }
                            else OutlinedButton(enabled = pcReady && ps.configured, onClick = { Scheduler.syncNow(ctx, PHOTOS_ID) }) { Text("Back up now") }
                            Spacer(Modifier.width(8.dp))
                            TextButton(enabled = pcReady && progress == null && !busy, onClick = { turningOn = false; runPreview { preview = it } }) { Text("Preview") }
                        }
                    }
                    note?.let { Text(it, style = small, color = MaterialTheme.colorScheme.error) }

                    if (on && pcReady) {
                        HorizontalDivider(Modifier.padding(vertical = 12.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("Shrink videos", style = MaterialTheme.typography.titleMedium)
                                Text("Old videos on this phone become 1080p copies; originals stay on the PC", style = small, color = dim)
                            }
                            Switch(ps.shrinkVideos, { v ->
                                if (v && !ps.freeSpace) askAllow = true // first time: show what will be replaced
                                else { save { it.copy(shrinkVideos = v) }; tellPc() }
                            })
                        }
                        // Shown only while the PC is shrinking; found through this backup's .smbsync folder.
                        if (ps.shrinkVideos && ps.shrinkPaused) Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("Shrinking stopped", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                            TextButton(onClick = { save { it.copy(shrinkPaused = false) }; tellPc() }) { Text("Resume") }
                        }
                        if (ps.shrinkVideos && !ps.shrinkPaused) ShrinkerPanel(target, active = visible, onStop = ::stopShrinking)
                        FreeUpSpace(ps, target, askAllow, onAsked = { askAllow = false }) {
                            save { it.copy(shrinkVideos = true, freeSpace = true) }
                            tellPc()
                            Scheduler.syncNow(ctx, PHOTOS_ID)
                        }
                    }

                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }

    preview?.let { res ->
        val items = res.getOrNull()
        val close = { preview = null; turningOn = false }
        AlertDialog(
            onDismissRequest = close,
            title = { Text(if (turningOn) "Turn on photo backup?" else "Preview") },
            text = {
                Column {
                    if (items == null) Text(friendlyError(res.exceptionOrNull()!!), color = MaterialTheme.colorScheme.error)
                    else {
                        Text(
                            if (items.isEmpty()) "Nothing new: everything in this folder is already on the PC."
                            else "${items.size} files, ${fmtBytes(items.sumOf { it.size })} will be copied to the PC. Nothing is deleted.",
                        )
                        if (turningOn) Text(
                            "Then automatically every ${fmtInterval(ps.intervalMin)}" + (if (ps.wifiOnly) ", on Wi-Fi." else ".") +
                                " Folders and timing are in Settings.",
                            style = small, color = dim,
                        )
                        val renamed = items.count { it.renamed }
                        if (renamed > 0) Text(
                            "$renamed have the same name as a different PC file and will be saved as \"name (2)\".",
                            style = small, color = MaterialTheme.colorScheme.error,
                        )
                        if (items.isNotEmpty()) {
                            Spacer(Modifier.height(8.dp))
                            LazyColumn(Modifier.height(360.dp)) {
                                items(items.take(300), key = { it.rel }) { PreviewRow(ps.phoneFolder, it) }
                                if (items.size > 300) item { Text("…and ${items.size - 300} more", style = small, color = dim) }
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

/**
 * Part of Shrink videos: what the phone has freed and its trash. When [ask] is set (Shrink videos turned on
 * for the first time) it shows exactly what would be replaced and how much it frees; [onAllow] only on OK.
 */
@Composable
private fun FreeUpSpace(ps: PhotoSettings, target: SyncPair, ask: Boolean, onAsked: () -> Unit, onAllow: () -> Unit) {
    val scope = rememberCoroutineScope()
    var plan by remember { mutableStateOf<Result<List<SwapItem>>?>(null) }
    var refresh by remember { mutableStateOf(0) }
    val swaps = remember(refresh, ps.freeSpace, ps.lastSwapRun) { PairStore.swapLedger().all().values }
    val trashBytes = remember(refresh, ps.freeSpace, ps.lastSwapRun) { swapTrash().size() }
    val small = MaterialTheme.typography.bodySmall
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
            Text("Shrinking now also frees space on this phone. Needs your OK once.", Modifier.weight(1f), style = small, color = dim)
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
    // Only the last backup's videos, so new ones are easy to spot.
    val last = swaps.filter { ps.lastSwapRun > 0 && it.at >= ps.lastSwapRun }.sortedBy { it.rel }
    if (ps.shrinkVideos && ps.freeSpace && last.isNotEmpty()) {
        var open by remember { mutableStateOf(false) }
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Last backup: ${last.size} video${if (last.size == 1) "" else "s"} shrunk · ${fmtBytes(last.sumOf { it.origSize - it.copySize })} freed",
                Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
            )
            TextButton(onClick = { open = !open }) { Text(if (open) "Hide" else "Show files") }
        }
        if (open) last.forEach { v ->
            Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                Text(v.rel.substringAfterLast('/'), Modifier.weight(1f), style = small, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                Text("${fmtBytes(v.origSize)} → ${fmtBytes(v.copySize)}", style = small, color = dim)
            }
        }
    }
    if (trashBytes > 0) Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            "Originals in trash: ${fmtBytes(trashBytes)}" + if (ps.trashHours > 0) " · deleted after ${trashLabel(ps.trashHours)}" else "",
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
                                        Text("${fmtBytes(v.size)} → ${fmtBytes(v.copySize)}", style = small, color = dim)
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

/** The PC folder as a Windows path, for the photo backup's PC side. */
private fun pcFolderLabel(pc: SavedPc, ps: PhotoSettings) =
    "\\\\" + pc.host + "\\" + cleanShare(pc.share) + (if (ps.pcFolder.isBlank()) "" else "\\" + ps.pcFolder.replace('/', '\\'))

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

    SettingsHeader("Photo backup")
    SettingRow("Phone folder", ps.phoneFolder.removePrefix(storageRoot).trim('/').ifEmpty { "whole phone" }) { pickPhone = true }
    SettingRow("PC folder", pcFolderLabel(settings.pc, ps), enabled = pcReady) { pickPc = true }
    ChoiceRow("Back up every", fmtInterval(ps.intervalMin), PHOTO_INTERVALS.map { fmtInterval(it) }) { i ->
        save { it.copy(intervalMin = PHOTO_INTERVALS[i]) }
    }
    SwitchRow("Only on Wi-Fi", checked = ps.wifiOnly) { v -> save { it.copy(wifiOnly = v) } }
    SwitchRow("Only while charging", checked = ps.chargingOnly) { v -> save { it.copy(chargingOnly = v) } }
    // With deletions synced, a file missing on the PC means "deleted", so it is never copied back.
    if (!ps.syncDeletes) {
        ChoiceRow("Recheck all files with the PC", recheckLabel(ps.recheckDays), RECHECK_DAYS.map(::recheckLabel)) { i ->
            save { it.copy(recheckDays = RECHECK_DAYS[i]) }
        }
        SettingRow("Recheck now", "Compares every file with the PC") { confirmRecheck = true }
    }
    SwitchRow("Sync deletions", "Delete on one side, deleted on the other", checked = ps.syncDeletes) { v ->
        if (v) askDeletes = true else save { it.copy(syncDeletes = false, heldDeletes = 0) }
    }
    if (ps.syncDeletes) {
        ChoiceRow("Keep files deleted on PC for", deletedKeepLabel(ps.deletedKeepDays), DELETED_KEEP_DAYS.map(::deletedKeepLabel)) { i ->
            save { it.copy(deletedKeepDays = DELETED_KEEP_DAYS[i]) }
        }
        if (ps.heldDeletes > 0) SettingRow("Delete ${ps.heldDeletes} files", "Held: too many at once. Tap to delete them") { confirmHeld = true }
    }
    if (askDeletes) AlertDialog(
        onDismissRequest = { askDeletes = false },
        title = { Text("Sync deletions?") },
        text = { Text("Deleting a photo or video on the phone deletes it on the PC, and the other way round. Files deleted on the phone go to the PC's Recycle Bin. Files deleted on the PC stay in this app's trash for ${deletedKeepLabel(ps.deletedKeepDays)}.") },
        confirmButton = { TextButton(onClick = { askDeletes = false; save { it.copy(syncDeletes = true) } }) { Text("Turn on") } },
        dismissButton = { TextButton(onClick = { askDeletes = false }) { Text("Cancel") } },
    )
    if (confirmHeld) AlertDialog(
        onDismissRequest = { confirmHeld = false },
        title = { Text("Delete ${ps.heldDeletes} files?") },
        text = { Text("These were deleted on one side. They'll be moved to the trash on the other side.") },
        confirmButton = { TextButton(onClick = { confirmHeld = false; Scheduler.syncNow(ctx, PHOTOS_ID, allowDeletes = true) }) { Text("Delete") } },
        dismissButton = { TextButton(onClick = { confirmHeld = false }) { Text("Cancel") } },
    )

    if (pickPhone) FolderPicker(
        "Back up from this phone folder",
        ps.phoneFolder.removePrefix(storageRoot).trim('/'),
        { rel ->
            (File(storageRoot, rel).listFiles() ?: throw IllegalStateException("Can't read this folder. Grant \"All files access\" first."))
                .filter { it.isDirectory && !it.name.startsWith(".") }.map { it.name }.sortedBy { it.lowercase() }
        },
        { rel -> changeFolders(phone = if (rel.isEmpty()) storageRoot else "$storageRoot/$rel"); pickPhone = false },
        { pickPhone = false },
    )
    if (pickPc) FolderPicker(
        "Back up to this PC folder",
        cleanPath(ps.pcFolder),
        { rel ->
            Smb(settings.pc.asPair()).use { smb ->
                try {
                    smb.connect()
                    smb.list(rel).filter { it.dir && !it.hidden && !it.name.startsWith(".") }.map { it.name }.sortedBy { it.lowercase() }
                } catch (e: Exception) {
                    throw IllegalStateException(friendlyError(e))
                }
            }
        },
        { rel -> changeFolders(pcFolder = rel); pickPc = false },
        { pickPc = false },
        create = { rel ->
            Smb(settings.pc.asPair()).use { smb ->
                try {
                    smb.connect()
                    smb.mkdirs(rel)
                } catch (e: Exception) {
                    throw IllegalStateException(friendlyError(e))
                }
            }
        },
    )
    if (confirmRecheck) AlertDialog(
        onDismissRequest = { confirmRecheck = false },
        title = { Text("Recheck all files now?") },
        text = { Text("Compares every file with the PC and copies anything missing there. Nothing is deleted.") },
        confirmButton = {
            TextButton(onClick = {
                PairStore.resetState(PHOTOS_ID)
                save { it.copy(lastRecheck = System.currentTimeMillis()) }
                if (ps.configured) Scheduler.syncNow(ctx, PHOTOS_ID)
                confirmRecheck = false
            }) { Text("Recheck") }
        },
        dismissButton = { TextButton(onClick = { confirmRecheck = false }) { Text("Cancel") } },
    )
}

/** "What to shrink", on the Settings tab. Each change is sent to the PC, which remakes copies to match. */
@Composable
private fun ShrinkSettingsSection() {
    val ctx = LocalContext.current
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

    SettingsHeader("Shrink videos")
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
    ChoiceRow("Keep a copy only if it saves at least", "${ps.minSavingPercent}%", savings.map { "$it%" }) { i ->
        change { it.copy(minSavingPercent = savings[i]) }
    }
}

/** Section title on the Settings tab: small, in the accent colour. */
@Composable
private fun SettingsHeader(title: String) {
    Text(
        title, Modifier.padding(start = 20.dp, end = 20.dp, top = 24.dp, bottom = 4.dp),
        style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
    )
}

/** One settings row: name, current value under it in grey, optional control on the right; the whole row taps. */
@Composable
private fun SettingRow(
    title: String, value: String? = null, enabled: Boolean = true,
    trailing: (@Composable () -> Unit)? = null, onClick: () -> Unit,
) {
    Column {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 64.dp).clickable(enabled = enabled, onClick = onClick)
                .padding(horizontal = 20.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                val alpha = if (enabled) 1f else 0.38f
                Text(title, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface.copy(alpha = alpha))
                if (value != null) Text(
                    value, style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = alpha), maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
            if (trailing != null) {
                Spacer(Modifier.width(16.dp))
                trailing()
            }
        }
        HorizontalDivider(Modifier.padding(horizontal = 20.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
    }
}

/** A row whose value is picked from a short list in a small dialog with radio buttons. */
@Composable
private fun ChoiceRow(title: String, current: String, options: List<String>, onPick: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    SettingRow(title, current) { open = true }
    if (open) AlertDialog(
        onDismissRequest = { open = false },
        title = { Text(title) },
        text = {
            Column {
                options.forEachIndexed { i, o ->
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { onPick(i); open = false },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = o == current, onClick = { onPick(i); open = false })
                        Spacer(Modifier.width(8.dp))
                        Text(o, style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = { open = false }) { Text("Cancel") } },
    )
}

/** A row with a switch; tapping anywhere on it flips the switch. */
@Composable
private fun SwitchRow(title: String, value: String? = null, checked: Boolean, onChange: (Boolean) -> Unit) {
    SettingRow(title, value, trailing = { Switch(checked, onChange) }) { onChange(!checked) }
}

/** "Free up space" settings: which videos are swapped and how long replaced originals stay in the trash. */
@Composable
private fun FreeSpaceSettings() {
    val scope = rememberCoroutineScope()
    val settings by SettingsStore.settings.collectAsState()
    val ps = settings.photos
    var confirm by remember { mutableStateOf(false) }
    var trashBytes by remember { mutableStateOf(swapTrash().size()) }
    fun set(f: (PhotoSettings) -> PhotoSettings) = SettingsStore.update { it.copy(photos = f(it.photos)) }
    ChoiceRow("Replace videos on the phone", swapAfterLabel(ps.swapAfterDays), SWAP_AFTER_DAYS.map(::swapAfterLabel)) { i -> set { it.copy(swapAfterDays = SWAP_AFTER_DAYS[i]) } }
    ChoiceRow("Keep replaced originals in trash", trashLabel(ps.trashHours), TRASH_HOURS.map(::trashLabel)) { i -> set { it.copy(trashHours = TRASH_HOURS[i]) } }
    SettingRow("Empty trash now", if (trashBytes > 0) fmtBytes(trashBytes) + " in trash" else "Trash is empty", enabled = trashBytes > 0) { confirm = true }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("Empty trash?") },
        text = { Text("Deletes the phone's replaced originals for good (${fmtBytes(trashBytes)}). The full-quality versions stay on the PC.") },
        confirmButton = {
            TextButton(onClick = {
                confirm = false
                scope.launch {
                    withContext(Dispatchers.IO) { swapTrash().empty(System.currentTimeMillis(), 0) }
                    trashBytes = swapTrash().size()
                }
            }) { Text("Empty trash") }
        },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } },
    )
}

/** "Phone folder   DCIM   Change" */
@Composable
private fun FolderLine(label: String, value: String, enabled: Boolean = true, onChange: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
        }
        TextButton(enabled = enabled, onClick = onChange) { Text("Change") }
    }
}

// ---------------------------------------------------------------- Settings

@Composable
private fun SettingsScreen(onAllLogs: () -> Unit) {
    val scope = rememberCoroutineScope()
    val settings by SettingsStore.settings.collectAsState()
    var pc by remember { mutableStateOf(settings.pc) }
    var pickHost by remember { mutableStateOf(false) }
    var pickShare by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    val dirty = pc.copy(host = pc.host.trim(), share = cleanShare(pc.share), username = pc.username.trim()) != settings.pc

    Scaffold(topBar = { TopAppBar(title = { Text("Settings") }) }) { pad ->
        Column(Modifier.fillMaxSize().padding(pad).imePadding().verticalScroll(rememberScrollState())) {
            SettingsHeader("PC")
            Column(Modifier.padding(horizontal = 20.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { Field("PC name or IP address", pc.host, "e.g. 192.168.1.20") { pc = pc.copy(host = it) } }
                Spacer(Modifier.width(8.dp))
                OutlinedButton(onClick = { pickHost = true }) { Text("Find") }
            }
            LoginFields(pc.username, pc.password) { u, pw -> pc = pc.copy(username = u, password = pw) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { Field("Share name", pc.share, "tap Browse to pick") { pc = pc.copy(share = it) } }
                Spacer(Modifier.width(8.dp))
                OutlinedButton(onClick = { pickShare = true }) { Text("Browse") }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(enabled = !testing, onClick = {
                    testing = true
                    testResult = null
                    scope.launch {
                        testResult = withContext(Dispatchers.IO) { testConnection(pc.asPair()) }
                        testing = false
                    }
                }) { Text("Test connection") }
                Spacer(Modifier.width(12.dp))
                if (testing) CircularProgressIndicator(Modifier.height(20.dp).width(20.dp), strokeWidth = 2.dp)
                testResult?.let { (ok, msg) ->
                    Text(msg, color = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(enabled = dirty, onClick = {
                    val clean = pc.copy(host = pc.host.trim(), share = cleanShare(pc.share), username = pc.username.trim())
                    // Photo backup remembers what is on the old PC; a different PC or share means checking again.
                    if (clean.host != settings.pc.host || clean.share != settings.pc.share) PairStore.resetState(PHOTOS_ID)
                    SettingsStore.update { it.copy(pc = clean) }
                    pc = clean
                }) { Text("Save PC") }
                Spacer(Modifier.width(12.dp))
                Text(
                    if (dirty) "Not saved yet" else if (settings.pc.isSet) "Saved" else "No PC saved",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            }

            PhotoBackupSettings()
            ShrinkSettingsSection()
            FreeSpaceSettings()

            SettingsHeader("Speed limit")
            ChoiceRow("Upload (to PC)", speedLimitLabel(settings.uploadLimitKb), SPEED_LIMITS_KB.map(::speedLimitLabel)) { i ->
                SettingsStore.update { it.copy(uploadLimitKb = SPEED_LIMITS_KB[i]) }
            }
            ChoiceRow("Download (from PC)", speedLimitLabel(settings.downloadLimitKb), SPEED_LIMITS_KB.map(::speedLimitLabel)) { i ->
                SettingsStore.update { it.copy(downloadLimitKb = SPEED_LIMITS_KB[i]) }
            }

            SettingsHeader("Logs")
            SettingRow("All logs", "Every folder pair and photo backup") { onAllLogs() }
            Spacer(Modifier.height(24.dp))
        }
    }
    if (pickShare) SharePicker(pc.asPair(), { share -> pc = pc.copy(share = share); testResult = null; pickShare = false }, { pickShare = false })
    if (pickHost) HostPicker({ pc = pc.copy(host = it); testResult = null; pickHost = false }, { pickHost = false })
}

/** Signs in and reports what was found, for the "Test connection" buttons. Call off the main thread. */
private fun testConnection(p: SyncPair): Pair<Boolean, String> = try {
    Smb(p).use { smb ->
        if (cleanShare(p.share).isEmpty()) {
            smb.login()
            val n = try { smb.listShares().size } catch (_: Exception) { -1 }
            true to (if (n >= 0) "Login OK – $n shared folders found." else "Login OK.") +
                " Now pick a share with Browse."
        } else if (run { smb.connect(); smb.baseExists() }) true to "Connected – ${smb.list("").size} items in folder"
        else true to "Connected – folder doesn't exist yet, it will be created"
    }
} catch (e: Exception) {
    false to friendlyError(e)
}

/**
 * Login for the PC, asked before the share because listing shares needs it. "Guest" hides and clears the
 * fields; leaving both fields blank also connects as guest.
 */
@Composable
private fun LoginFields(username: String, password: String, onChange: (String, String) -> Unit) {
    var guest by remember { mutableStateOf(username.isBlank() && password.isBlank()) }
    // Details filled in from elsewhere (e.g. "Use saved PC") switch guest off so they can be seen.
    LaunchedEffect(username, password) { if (username.isNotBlank() || password.isNotBlank()) guest = false }
    Toggle(
        "Guest (no login)",
        null,
        guest,
    ) {
        guest = it
        if (it) onChange("", "")
    }
    if (!guest) {
        Field("Username", username, "Windows account") { onChange(it, password) }
        PasswordField(password) { onChange(username, it) }
    }
}

private fun isVideoName(name: String) = name.substringAfterLast('.', "").lowercase() in
    setOf("mp4", "mov", "mkv", "webm", "3gp", "avi", "m4v")

/** One file in the backup preview: thumbnail, name, folder and size. Tapping opens it in the phone's viewer. */
@Composable
private fun PreviewRow(root: String, item: BackupItem) {
    val ctx = LocalContext.current
    val cs = MaterialTheme.colorScheme
    val file = remember(item.rel) { File(root, item.rel) }
    var thumb by remember(item.rel) { mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null) }
    LaunchedEffect(item.rel) {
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
            if (isVideoName(file.name)) Text("▶", color = Color.White, style = MaterialTheme.typography.titleMedium)
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(file.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
            val folder = item.rel.substringBeforeLast('/', "")
            Text(
                listOfNotNull(folder.ifEmpty { null }, fmtBytes(item.size)).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant,
            )
            if (item.renamed) Text(
                "Saved as ${item.target.substringAfterLast('/')}", style = MaterialTheme.typography.bodySmall, color = cs.error,
            )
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
        android.widget.Toast.makeText(ctx, "Can't open ${f.name}: ${e.message}", android.widget.Toast.LENGTH_SHORT).show()
    }
}

@Composable
private fun PasswordField(value: String, onChange: (String) -> Unit) {
    var showPw by remember { mutableStateOf(false) }
    OutlinedTextField(
        value, onChange, Modifier.fillMaxWidth(), label = { Text("Password") },
        singleLine = true,
        visualTransformation = if (showPw) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = { TextButton(onClick = { showPw = !showPw }) { Text(if (showPw) "Hide" else "Show") } },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
    )
}

/** Lists the shared folders on [p]'s PC; tapping one picks it. */
@Composable
private fun SharePicker(p: SyncPair, onPick: (String) -> Unit, onDismiss: () -> Unit) = FolderPicker(
    "Shared folders on the PC",
    "",
    { _ ->
        if (p.host.isBlank()) throw IllegalStateException("Enter the PC address first (or tap Find).")
        Smb(p).use { smb ->
            try {
                smb.login()
                smb.listShares().sortedBy { it.lowercase() }.ifEmpty {
                    throw IllegalStateException("This PC has no shared folders. On the PC: right-click a folder → Properties → Sharing → Share.")
                }
            } catch (e: IllegalStateException) {
                throw e
            } catch (e: Exception) {
                throw IllegalStateException(friendlyError(e))
            }
        }
    },
    { share -> if (share.isNotEmpty()) onPick(share) else onDismiss() },
    onDismiss,
    pickOnTap = true,
)

// ---------------------------------------------------------------- Home

@Composable
private fun HomeScreen(hasStorage: Boolean, grantStorage: () -> Unit, hasLan: Boolean, grantLan: () -> Unit, onEdit: (String?) -> Unit, onLog: (String?) -> Unit) {
    val ctx = LocalContext.current
    val pairs by PairStore.pairs.collectAsState()
    val running by SyncStatus.running.collectAsState()
    Scaffold(
        topBar = {
            TopAppBar(title = { Text("SMB Sync") }, actions = {
                if (pairs.size > 1) TextButton(onClick = { pairs.forEach { Scheduler.syncNow(ctx, it.id) } }) { Text("Sync all") }
            })
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { onEdit(null) },
                icon = { Icon(Icons.Filled.Add, null) },
                text = { Text("Add folder pair") },
            )
        },
    ) { pad ->
        LazyColumn(
            Modifier.fillMaxSize().padding(pad),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 96.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (!hasStorage) item {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                    Column(Modifier.padding(16.dp)) {
                        Text("Storage permission needed", fontWeight = FontWeight.Bold)
                        Text("To read and write your folders, allow \"All files access\" for SMB Sync.")
                        Spacer(Modifier.height(8.dp))
                        Button(onClick = grantStorage) { Text("Open settings") }
                    }
                }
            }
            if (!hasLan) item {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                    Column(Modifier.padding(16.dp)) {
                        Text("Local network permission needed", fontWeight = FontWeight.Bold)
                        Text("Android won't let SMB Sync reach your PC until you allow \"Nearby devices\". Without it every sync says \"PC not reachable\".")
                        Spacer(Modifier.height(8.dp))
                        Button(onClick = grantLan) { Text("Allow") }
                    }
                }
            }
            if (pairs.isEmpty()) item {
                Text(
                    "No folder pairs yet.\n\nShare a folder on your PC (right-click → Properties → Sharing), " +
                        "then tap \"Add folder pair\" to link it with a folder on this phone.",
                    Modifier.padding(top = 48.dp, start = 8.dp, end = 8.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            items(pairs, key = { it.id }) { p ->
                PairCard(p, running[p.id], { Scheduler.syncNow(ctx, p.id) }, { Scheduler.stop(ctx, p.id) }, { onEdit(p.id) }, { onLog(p.id) })
            }
        }
    }
}

@Composable
private fun PairCard(p: SyncPair, progress: Progress?, onSync: () -> Unit, onStop: () -> Unit, onEdit: () -> Unit, onLog: () -> Unit) {
    val h24 = android.text.format.DateFormat.is24HourFormat(LocalContext.current)
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text(p.name.ifBlank { "Unnamed pair" }, style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(6.dp))
            Text("Phone  ${p.localPath}", style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                "${p.mode.arrow}  ${p.mode.label} · ${p.scheduleText(h24)}" + if (p.syncDeletions) " · deletions on" else "",
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary,
            )
            Text("PC  ${p.remoteDisplay}", style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(10.dp))
            if (progress != null) {
                TransferStats(progress)
            } else if (p.lastSync > 0) {
                Text(
                    "${p.lastResult} · ${DateUtils.getRelativeTimeSpanString(p.lastSync)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (p.lastOk) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                )
            } else {
                Text("Never synced", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (progress != null) OutlinedButton(onClick = onStop) { Text("Stop") }
                else Button(onClick = onSync) { Text("Sync now") }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onLog) { Text("Log") }
                TextButton(onClick = onEdit) { Text("Edit") }
            }
        }
    }
}

/** Overall and per-file progress, amount transferred, speed and time left. */
@Composable
private fun TransferStats(pr: Progress) {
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
        Text("Total  $pct%", style = MaterialTheme.typography.labelLarge)
        Spacer(Modifier.weight(1f))
        Text("${pr.index} of ${pr.count} items", style = small, color = dim)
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
                (if (pr.speed > 0) "${fmtBytes(pr.speed)}/s" else "– /s") + (if (eta >= 0) " · ${fmtDuration(eta)} left" else ""),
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
            "This file  ${(pr.fileFraction * 100).toInt()}% · ${fmtBytes(pr.fileDone)} of ${fmtBytes(pr.fileSize)}",
            style = small, color = dim,
        )
    }
}

private fun fmtDuration(sec: Long): String = when {
    sec >= 3600 -> "${sec / 3600} h ${sec % 3600 / 60} min"
    sec >= 60 -> "${sec / 60} min ${sec % 60} s"
    else -> "$sec s"
}

// ---------------------------------------------------------------- Edit

@Composable
private fun EditScreen(id: String?, onDone: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val existing = remember { id?.let { PairStore.get(it) } }
    var p by remember {
        mutableStateOf(
            existing ?: SettingsStore.settings.value.pc.takeIf { it.isSet }?.asPair()
                // No saved PC: reuse the PC details from the previous pair so they don't have to be retyped.
                ?: PairStore.pairs.value.lastOrNull().let { last ->
                    SyncPair(host = last?.host ?: "", share = last?.share ?: "", username = last?.username ?: "", password = last?.password ?: "")
                }
        )
    }
    var pickLocal by remember { mutableStateOf(false) }
    var pickRemote by remember { mutableStateOf(false) }
    var pickHost by remember { mutableStateOf(false) }
    var pickShare by remember { mutableStateOf(false) }
    var excludeFrom by remember { mutableStateOf(0) } // 1 = pick on phone, 2 = pick on PC
    var excludeName by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val storageRoot = remember { Environment.getExternalStorageDirectory().absolutePath }

    fun save() {
        val clean = p.copy(
            name = p.name.trim().ifEmpty { File(p.localPath).name.ifEmpty { "Folder pair" } },
            host = p.host.trim(), share = cleanShare(p.share), remotePath = cleanPath(p.remotePath),
            localPath = p.localPath.trim().trimEnd('/'),
        )
        error = when {
            clean.host.isEmpty() -> "Enter the PC's name or IP address"
            clean.share.isEmpty() -> "Enter the share name"
            !clean.localPath.startsWith("/") -> "Choose a phone folder"
            else -> null
        }
        if (error != null) return
        PairStore.upsert(clean)
        Scheduler.apply(ctx, clean)
        onDone()
    }

    Scaffold(topBar = {
        TopAppBar(
            title = { Text(if (existing == null) "New folder pair" else "Edit folder pair") },
            navigationIcon = { IconButton(onClick = onDone) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
            actions = {
                if (existing != null) IconButton(onClick = { confirmDelete = true }) { Icon(Icons.Filled.Delete, "Delete") }
                TextButton(onClick = ::save) { Text("Save") }
            },
        )
    }) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Field("Name", p.name, "e.g. Camera photos") { p = p.copy(name = it) }

            Section("PC (SMB share)")
            val saved = SettingsStore.settings.collectAsState().value.pc
            if (saved.isSet && (saved.host != p.host || saved.share != cleanShare(p.share) || saved.username != p.username || saved.password != p.password)) {
                TextButton(onClick = {
                    p = p.copy(host = saved.host, share = saved.share, username = saved.username, password = saved.password, remotePath = "")
                    testResult = null
                }) { Text("Use saved PC (${saved.host})") }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { Field("PC name or IP address", p.host, "e.g. 192.168.1.20") { p = p.copy(host = it) } }
                Spacer(Modifier.width(8.dp))
                OutlinedButton(onClick = { pickHost = true }) { Text("Find") }
            }
            LoginFields(p.username, p.password) { u, pw -> p = p.copy(username = u, password = pw) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { Field("Share name", p.share, "tap Browse to pick") { p = p.copy(share = it) } }
                Spacer(Modifier.width(8.dp))
                OutlinedButton(onClick = { pickShare = true }) { Text("Browse") }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { Field("Folder inside the share", p.remotePath, "blank = whole share") { p = p.copy(remotePath = it) } }
                Spacer(Modifier.width(8.dp))
                OutlinedButton(onClick = { pickRemote = true }) { Text("Browse") }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(enabled = !testing, onClick = {
                    testing = true
                    testResult = null
                    scope.launch {
                        testResult = withContext(Dispatchers.IO) { testConnection(p) }
                        testing = false
                    }
                }) { Text("Test connection") }
                Spacer(Modifier.width(12.dp))
                if (testing) CircularProgressIndicator(Modifier.height(20.dp).width(20.dp), strokeWidth = 2.dp)
                testResult?.let { (ok, msg) ->
                    Text(msg, color = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }

            Section("Phone folder")
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { Field("Folder on phone", p.localPath, "$storageRoot/…") { p = p.copy(localPath = it) } }
                Spacer(Modifier.width(8.dp))
                OutlinedButton(onClick = { pickLocal = true }) { Text("Browse") }
            }

            Section("Sync direction")
            SyncMode.entries.forEach { m ->
                Row(Modifier.fillMaxWidth().clickable { p = p.copy(mode = m) }, verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = p.mode == m, onClick = { p = p.copy(mode = m) })
                    Column {
                        Text(m.label)
                        Text(m.desc, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            Toggle(
                "Sync deletions",
                when (p.mode) {
                    SyncMode.TWO_WAY -> "Deleting a file on one side deletes it on the other. Off: deleted files come back from the other side."
                    SyncMode.TO_PC -> "Deleting a file on the phone also deletes it on the PC."
                    SyncMode.TO_PHONE -> "Deleting a file on the PC also deletes it on the phone."
                },
                p.syncDeletions,
            ) { p = p.copy(syncDeletions = it) }
            if (p.mode == SyncMode.TWO_WAY) {
                Picker("If a file changed on both sides", p.conflict.label, ConflictPolicy.entries.map { it.label }) {
                    p = p.copy(conflict = ConflictPolicy.entries[it])
                }
            }

            Section("When to sync")
            ScheduleEditor(p) { p = it }
            Toggle("Only on Wi-Fi", "Skip automatic sync on mobile data.", p.wifiOnly) { p = p.copy(wifiOnly = it) }
            Toggle("Only while charging", null, p.chargingOnly) { p = p.copy(chargingOnly = it) }

            Section("Files")
            Toggle("Include subfolders", null, p.subfolders) { p = p.copy(subfolders = it) }
            Toggle("Skip hidden files", "Ignores files starting with a dot and Windows hidden files.", p.skipHidden) { p = p.copy(skipHidden = it) }

            Section("Excluded from this pair")
            Text(
                "Folders and names listed here are ignored on both sides: never copied, never deleted.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            p.excludes.forEach { e ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(if (e.startsWith("/")) e.drop(1) else e)
                        Text(
                            if (e.startsWith("/")) "Folder" else "Any file or folder with this name",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    TextButton(onClick = { p = p.copy(excludes = p.excludes - e) }) { Text("Remove") }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { excludeFrom = 1 }, modifier = Modifier.weight(1f)) { Text("+ Phone folder") }
                OutlinedButton(onClick = { excludeFrom = 2 }, modifier = Modifier.weight(1f)) { Text("+ PC folder") }
            }
            OutlinedButton(onClick = { excludeName = "" }, modifier = Modifier.fillMaxWidth()) { Text("+ Name or pattern (e.g. __Previews, *.tmp)") }

            if (existing != null) {
                TextButton(onClick = {
                    PairStore.resetState(existing.id)
                    testResult = true to "Sync memory cleared"
                }) { Text("Reset sync memory (treat next sync as the first)") }
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Button(onClick = ::save, modifier = Modifier.fillMaxWidth()) { Text("Save") }
            Spacer(Modifier.height(24.dp))
        }
    }

    if (pickLocal) FolderPicker(
        "Choose phone folder",
        p.localPath.removePrefix(storageRoot).trim('/'),
        { rel ->
            (File(storageRoot, rel).listFiles() ?: throw IllegalStateException("Can't read this folder. Grant \"All files access\" first."))
                .filter { it.isDirectory && !it.name.startsWith(".") }.map { it.name }.sortedBy { it.lowercase() }
        },
        { rel -> p = p.copy(localPath = if (rel.isEmpty()) storageRoot else "$storageRoot/$rel"); pickLocal = false },
        { pickLocal = false },
        create = { rel ->
            val d = File(storageRoot, rel)
            if (d.exists()) throw IllegalStateException("a folder with that name already exists")
            if (!d.mkdirs()) throw IllegalStateException("the phone refused (is \"All files access\" granted?)")
        },
    )
    if (pickRemote) FolderPicker(
        "Choose PC folder",
        cleanPath(p.remotePath),
        { rel ->
            Smb(p.copy(remotePath = "")).use { smb ->
                try {
                    smb.connect()
                    smb.list(rel).filter { it.dir && !it.hidden }.map { it.name }.sortedBy { it.lowercase() }
                } catch (e: Exception) {
                    throw IllegalStateException(friendlyError(e))
                }
            }
        },
        { rel -> p = p.copy(remotePath = rel); pickRemote = false },
        { pickRemote = false },
        create = { rel ->
            Smb(p.copy(remotePath = "")).use { smb ->
                try {
                    smb.connect()
                    smb.mkdirs(rel)
                } catch (e: Exception) {
                    throw IllegalStateException(friendlyError(e))
                }
            }
        },
    )
    if (pickShare) SharePicker(p, { share -> p = p.copy(share = share, remotePath = ""); testResult = null; pickShare = false }, { pickShare = false })
    fun addExclude(e: String) {
        if (e.isNotBlank() && e != "/" && e !in p.excludes) p = p.copy(excludes = p.excludes + e)
    }
    if (excludeFrom == 1) FolderPicker(
        "Exclude a phone folder",
        "",
        { rel ->
            if (!p.localPath.startsWith("/")) throw IllegalStateException("Choose the phone folder for this pair first.")
            (File(p.localPath, rel).listFiles() ?: throw IllegalStateException("Can't read this folder."))
                .filter { it.isDirectory }.map { it.name }.sortedBy { it.lowercase() }
        },
        { rel -> addExclude("/$rel"); excludeFrom = 0 },
        { excludeFrom = 0 },
        confirmLabel = "Exclude this folder",
    )
    if (excludeFrom == 2) FolderPicker(
        "Exclude a PC folder",
        "",
        { rel ->
            Smb(p).use { smb ->
                try {
                    smb.connect()
                    smb.list(rel).filter { it.dir }.map { it.name }.sortedBy { it.lowercase() }
                } catch (e: Exception) {
                    throw IllegalStateException(friendlyError(e))
                }
            }
        },
        { rel -> addExclude("/$rel"); excludeFrom = 0 },
        { excludeFrom = 0 },
        confirmLabel = "Exclude this folder",
    )
    excludeName?.let { name ->
        AlertDialog(
            onDismissRequest = { excludeName = null },
            title = { Text("Exclude by name") },
            text = {
                Column {
                    Text(
                        "Every file or folder with this name is skipped, wherever it is. Use * for \"anything\", " +
                            "for example *.tmp or Screenshot_*.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(name, { excludeName = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Name or pattern") })
                }
            },
            confirmButton = {
                TextButton(enabled = name.isNotBlank() && !name.contains('/'), onClick = { addExclude(name.trim()); excludeName = null }) { Text("Add") }
            },
            dismissButton = { TextButton(onClick = { excludeName = null }) { Text("Cancel") } },
        )
    }
    if (pickHost) HostPicker({ p = p.copy(host = it); testResult = null; pickHost = false }, { pickHost = false })
    if (confirmDelete && existing != null) AlertDialog(
        onDismissRequest = { confirmDelete = false },
        title = { Text("Remove this folder pair?") },
        text = { Text("Syncing stops. No files are deleted on the phone or the PC.") },
        confirmButton = {
            TextButton(onClick = {
                Scheduler.remove(ctx, existing.id)
                PairStore.delete(existing.id)
                onDone()
            }) { Text("Remove") }
        },
        dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
    )
}

@Composable
private fun Section(title: String) {
    Text(title, Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
}

@Composable
private fun Field(label: String, value: String, hint: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value, onChange, Modifier.fillMaxWidth(), label = { Text(label) }, placeholder = { Text(hint) }, singleLine = true,
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
    )
}

@Composable
private fun Toggle(title: String, desc: String?, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { onChange(!checked) }, verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title)
            if (desc != null) Text(desc, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked, onChange)
    }
}

/** Automatic sync: off, repeating at any interval, or at a set time on chosen weekdays. */
@Composable
private fun ScheduleEditor(p: SyncPair, onChange: (SyncPair) -> Unit) {
    val ctx = LocalContext.current
    val h24 = android.text.format.DateFormat.is24HourFormat(ctx)
    val small = MaterialTheme.typography.bodySmall
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    Picker("Automatic sync", p.schedType.label, SchedType.entries.map { it.label }) { onChange(p.copy(schedType = SchedType.entries[it])) }
    when (p.schedType) {
        SchedType.MANUAL -> Text("Syncs only when you tap Sync now.", style = small, color = dim)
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
                Box(Modifier.weight(1f)) { Picker("", units[unit].first, units.map { it.first }) { unit = it; push() } }
            }
            val asked = (text.toLongOrNull() ?: 0) * units[unit].second
            Text(
                if (asked < 15) "Android won't run background sync more often than every 15 minutes, so 15 minutes is used."
                else "Runs about every ${fmtInterval(p.intervalMin)}. Android may shift it by a few minutes to save battery.",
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
                if (p.days and ALL_DAYS == 0) "Pick at least one day, otherwise it never runs."
                else "${p.scheduleText(h24)}. If the phone is off or away from Wi-Fi at that time, it syncs as soon as it can.",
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

@Composable
private fun Picker(title: String, current: String, options: List<String>, onPick: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Column {
        if (title.isNotEmpty()) Text(title)
        Box {
            OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) { Text(current) }
            DropdownMenu(open, { open = false }) {
                options.forEachIndexed { i, o ->
                    DropdownMenuItem(text = { Text(o) }, onClick = { open = false; onPick(i) })
                }
            }
        }
    }
}

/**
 * Simple folder browser used for both the phone and the PC side. Paths are '/' separated and relative.
 * When [create] is given, a "New folder" option makes a subfolder of the folder being shown.
 */
@Composable
private fun FolderPicker(
    title: String, initial: String, load: suspend (String) -> List<String>,
    onPick: (String) -> Unit, onDismiss: () -> Unit, pickOnTap: Boolean = false,
    create: (suspend (String) -> Unit)? = null, confirmLabel: String = "Use this folder",
) {
    val scope = rememberCoroutineScope()
    var path by remember { mutableStateOf(initial) }
    var items by remember { mutableStateOf<List<String>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var newName by remember { mutableStateOf<String?>(null) }
    var creating by remember { mutableStateOf(false) }
    LaunchedEffect(path) {
        items = null
        error = null
        try {
            items = withContext(Dispatchers.IO) { load(path) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: e.toString()
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                if (!pickOnTap) {
                    Text("/$path", style = MaterialTheme.typography.labelLarge)
                    HorizontalDivider(Modifier.padding(vertical = 6.dp))
                }
                if (create != null) {
                    val name = newName
                    if (name == null) {
                        TextButton(onClick = { newName = "" }) { Text("+  New folder here") }
                    } else {
                        val valid = name.isNotBlank() && name.none { it in "/\\:*?\"<>|" } && name.trim() != "." && name.trim() != ".."
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(
                                name, { newName = it }, Modifier.weight(1f), label = { Text("New folder name") },
                                singleLine = true, isError = name.isNotEmpty() && !valid,
                            )
                            TextButton(enabled = valid && !creating, onClick = {
                                val target = if (path.isEmpty()) name.trim() else "$path/${name.trim()}"
                                creating = true
                                scope.launch {
                                    try {
                                        withContext(Dispatchers.IO) { create(target) }
                                        newName = null
                                        path = target
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        error = "Couldn't create the folder: " + (e.message ?: e.toString())
                                    }
                                    creating = false
                                }
                            }) { Text("Create") }
                        }
                    }
                }
                Box(Modifier.height(320.dp).fillMaxWidth()) {
                    LazyColumn(Modifier.fillMaxSize()) {
                        if (path.isNotEmpty()) item {
                            Text("↑  Up one level", Modifier.fillMaxWidth().clickable { path = path.substringBeforeLast('/', "") }.padding(12.dp))
                        }
                        val list = items
                        when {
                            error != null -> item { Text(error!!, Modifier.padding(12.dp), color = MaterialTheme.colorScheme.error) }
                            list == null -> item { CircularProgressIndicator(Modifier.padding(12.dp)) }
                            list.isEmpty() -> item { Text("No subfolders", Modifier.padding(12.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
                            else -> items(list) { name ->
                                Text(name, Modifier.fillMaxWidth().clickable { if (pickOnTap) onPick(name) else path = if (path.isEmpty()) name else "$path/$name" }.padding(12.dp))
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { if (!pickOnTap) TextButton(onClick = { onPick(path) }) { Text(confirmLabel) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Scans the network for computers with file sharing on and lets the user tap one. */
@Composable
private fun HostPicker(onPick: (String) -> Unit, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    var round by remember { mutableStateOf(0) }
    var hosts by remember { mutableStateOf<List<FoundHost>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(round) {
        hosts = null
        error = null
        try {
            hosts = Discovery.scan(ctx).sortedBy { it.ip.substringAfterLast('.').toInt() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: e.toString()
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("PCs with file sharing") },
        text = {
            Column(Modifier.fillMaxWidth()) {
                val list = hosts
                when {
                    error != null -> Text(error!!, color = MaterialTheme.colorScheme.error)
                    list == null -> Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.height(20.dp).width(20.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(12.dp))
                        Text("Scanning your network…")
                    }
                    list.isEmpty() -> Text(
                        "Nothing found. Make sure the PC is on, on the same Wi-Fi, its network is set to Private, " +
                            "and file sharing is turned on. \"Nearby devices\" must also be allowed for this app."
                    )
                    else -> list.forEach { h ->
                        Column(Modifier.fillMaxWidth().clickable { onPick(h.ip) }.padding(vertical = 10.dp)) {
                            Text(h.name ?: h.ip, style = MaterialTheme.typography.titleMedium)
                            if (h.name != null) Text(h.ip, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(enabled = hosts != null || error != null, onClick = { round++ }) { Text("Scan again") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

// ---------------------------------------------------------------- Log

private fun logName(id: String) = if (id == PHOTOS_ID) "Photo backup" else PairStore.get(id)?.name ?: ""

private class LogRun(
    val start: LogEntry?, val end: LogEntry?, val rows: List<LogEntry>,
    val pairId: String, val pairName: String,
) {
    val id: Long get() = (start ?: rows.firstOrNull() ?: end)?.time ?: 0
    val time: Long get() = id
    val key: String get() = "$pairId-$id"
    val failed: Boolean get() = end?.type == LogType.FAILED
    fun count(vararg t: LogType) = rows.count { it.type in t }
    val bytes: Long get() = rows.filter { it.type == LogType.UP || it.type == LogType.DOWN || it.type == LogType.CONFLICT }.sumOf { it.size }
    /** A finished run in which nothing was copied, deleted or went wrong. */
    val quiet: Boolean get() = end != null && !failed && rows.none { it.type != LogType.INFO && it.type != LogType.SCAN }
}

/** Splits one pair's flat log into sync runs, oldest first. */
private fun groupRuns(entries: List<LogEntry>, pairId: String, pairName: String): List<LogRun> {
    val runs = ArrayList<LogRun>()
    var start: LogEntry? = null
    var rows = ArrayList<LogEntry>()
    fun close(end: LogEntry?) {
        if (start != null || rows.isNotEmpty() || end != null) runs += LogRun(start, end, rows, pairId, pairName)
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

private val SUMMARY_SHAPE =
    Regex("""^(Stopped – )?(\d+ (sent to PC|received|deleted|conflicts?|errors?)(, )?)+( \(.*\))?$""")

private enum class LogFilter(val label: String, val types: Set<LogType>) {
    ALL("All", emptySet()),
    CHANGES("With changes", emptySet()),
    SENT("Sent", setOf(LogType.UP)),
    RECEIVED("Received", setOf(LogType.DOWN)),
    DELETED("Deleted", setOf(LogType.DEL_PHONE, LogType.DEL_PC)),
    PROBLEMS("Problems", setOf(LogType.ERROR, LogType.CONFLICT, LogType.FAILED)),
}

private fun dayLabel(time: Long): String {
    val clock = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date(time))
    val day = when {
        DateUtils.isToday(time) -> "Today"
        DateUtils.isToday(time + DateUtils.DAY_IN_MILLIS) -> "Yesterday"
        else -> java.text.SimpleDateFormat("EEE d MMM", java.util.Locale.getDefault()).format(java.util.Date(time))
    }
    return "$day, $clock"
}

/** One pair's log, or with [id] == null every pair's runs merged newest first. */
@Composable
private fun LogScreen(id: String?, onDone: () -> Unit) {
    val running by SyncStatus.running.collectAsState()
    var runs by remember { mutableStateOf<List<LogRun>?>(null) }
    var version by remember { mutableStateOf(0) }
    var filter by remember { mutableStateOf(LogFilter.ALL) }
    val isRunning = if (id == null) running.isNotEmpty() else running[id] != null
    LaunchedEffect(isRunning, version) {
        do {
            runs = withContext(Dispatchers.IO) {
                val ids = if (id == null) PairStore.pairs.value.map { it.id } +
                    listOf(PHOTOS_ID).filter { PairStore.logFile(it).exists() } else listOf(id)
                ids.flatMap { pid ->
                    groupRuns(SyncLog(PairStore.logFile(pid)).read(), pid, logName(pid))
                }.sortedByDescending { it.time }
            }
            if (isRunning) kotlinx.coroutines.delay(1500)
        } while (isRunning)
    }
    Scaffold(topBar = {
        TopAppBar(
            title = {
                Text(
                    if (id == null) "All logs" else "Log – ${logName(id)}",
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            },
            navigationIcon = { IconButton(onClick = onDone) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
            actions = {
                if (id != null) {
                    TextButton(enabled = !isRunning, onClick = { SyncLog(PairStore.logFile(id)).clear(); version++ }) { Text("Clear") }
                }
            },
        )
    }) { pad ->
        Column(Modifier.fillMaxSize().padding(pad)) {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                LogFilter.entries.forEach { f ->
                    FilterChip(selected = filter == f, onClick = { filter = f }, label = { Text(f.label) })
                }
            }
            val shown = (runs ?: emptyList()).filter { run ->
                when (filter) {
                    LogFilter.ALL -> true
                    LogFilter.CHANGES -> !run.quiet
                    LogFilter.PROBLEMS -> run.failed || run.rows.any { it.type in filter.types }
                    else -> run.rows.any { it.type in filter.types }
                }
            }
            LazyColumn(
                Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (runs != null && shown.isEmpty()) item {
                    Text(
                        if (filter == LogFilter.ALL) "Nothing logged yet." else "Nothing in this category.",
                        Modifier.padding(12.dp), color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                itemsIndexed(shown, key = { _, r -> r.key }) { index, run ->
                    RunCard(run, filter, startExpanded = index == 0, showPair = id == null)
                }
            }
        }
    }
}

/** One coloured count such as "↑ 8 sent"; hidden when the count is zero. */
@Composable
private fun CountPill(symbol: String, n: Int, word: String, color: androidx.compose.ui.graphics.Color) {
    if (n == 0) return
    Surface(color = color.copy(alpha = 0.14f), shape = MaterialTheme.shapes.small) {
        Text("$symbol $n $word", Modifier.padding(horizontal = 8.dp, vertical = 4.dp), color = color, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
private fun RunCard(run: LogRun, filter: LogFilter, startExpanded: Boolean, showPair: Boolean) {
    val cs = MaterialTheme.colorScheme
    var expanded by remember { mutableStateOf(startExpanded || (filter != LogFilter.ALL && filter != LogFilter.CHANGES)) }
    val problems = run.rows.filter { it.type == LogType.ERROR || (it.type == LogType.CONFLICT && it.size == 0L) }
    // Files are what people look for; "folder created" rows and the plan line are bookkeeping.
    val files = run.rows.filter {
        it.type in setOf(LogType.UP, LogType.DOWN, LogType.DEL_PHONE, LogType.DEL_PC) || (it.type == LogType.CONFLICT && it.size > 0)
    }.filter { filter.types.isEmpty() || it.type in filter.types }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp)) {
            if (showPair) {
                Text(
                    run.pairName.ifBlank { "Unnamed pair" }, style = MaterialTheme.typography.labelLarge,
                    color = cs.primary, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(dayLabel(run.time), style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.weight(1f))
                val bits = ArrayList<String>()
                run.start?.text?.substringAfterLast(" · ", "")?.takeIf { it.isNotEmpty() }?.let { bits += it }
                if (run.start != null && run.end != null) bits += fmtDuration(maxOf(0, (run.end.time - run.start.time) / 1000))
                Text(bits.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
            }
            Spacer(Modifier.height(8.dp))
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                CountPill("↑", run.count(LogType.UP), "sent", cs.primary)
                CountPill("↓", run.count(LogType.DOWN), "received", cs.tertiary)
                CountPill("✕", run.count(LogType.DEL_PHONE, LogType.DEL_PC), "deleted", cs.error)
                CountPill("≠", run.count(LogType.CONFLICT), "conflict", cs.error)
                CountPill("!", run.count(LogType.ERROR), "failed", cs.error)
                if (run.quiet) {
                    Surface(color = cs.onSurfaceVariant.copy(alpha = 0.12f), shape = MaterialTheme.shapes.small) {
                        Text(
                            "✓ Nothing to sync", Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            color = cs.onSurfaceVariant, style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
            }
            val sub = ArrayList<String>()
            run.rows.lastOrNull { it.type == LogType.SCAN }?.let { sub += it.text }
            if (run.bytes > 0) sub += fmtBytes(run.bytes)
            val folders = run.count(LogType.FOLDER)
            if (folders > 0) sub += if (folders == 1) "1 folder created" else "$folders folders created"
            if (run.end == null) sub += "in progress…"
            if (sub.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Text(sub.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
            }
            // A run that merely had failed files is already described by the counts above;
            // only whole-run failures ("PC not reachable", "Safety stop…") need their message shown.
            if (run.failed && !SUMMARY_SHAPE.matches(run.end!!.text)) {
                Spacer(Modifier.height(8.dp))
                Text(run.end!!.text, color = cs.error, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            }
            // Problems are always visible, never hidden behind "show files".
            problems.forEach { e ->
                Spacer(Modifier.height(6.dp))
                Text((if (e.type == LogType.ERROR) "!  " else "≠  ") + e.text, color = cs.error, style = MaterialTheme.typography.bodySmall)
            }
            if (files.isNotEmpty()) {
                TextButton(onClick = { expanded = !expanded }, contentPadding = PaddingValues(0.dp)) {
                    Text(if (expanded) "Hide files" else "Show ${files.size} file" + if (files.size == 1) "" else "s")
                }
                if (expanded) {
                    val limit = 200
                    files.take(limit).groupBy { it.text.trimEnd('/').substringBeforeLast('/', "") }.forEach { (folder, list) ->
                        Text(
                            if (folder.isEmpty()) "(top folder)" else folder.replace("/", " › "),
                            Modifier.padding(top = 8.dp, bottom = 2.dp),
                            style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        )
                        list.forEach { FileLine(it) }
                    }
                    if (files.size > limit) Text("…and ${files.size - limit} more", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                }
            }
        }
    }
}

/** One file on one line: direction, name, size. */
@Composable
private fun FileLine(e: LogEntry) {
    val cs = MaterialTheme.colorScheme
    val (symbol, color) = when (e.type) {
        LogType.UP -> "↑" to cs.primary
        LogType.DOWN -> "↓" to cs.tertiary
        LogType.CONFLICT -> "≠" to cs.error
        else -> "✕" to cs.error
    }
    val where = when (e.type) {
        LogType.DEL_PHONE -> "from phone"
        LogType.DEL_PC -> "from PC"
        LogType.CONFLICT -> "kept both"
        else -> if (e.size > 0) fmtBytes(e.size) else ""
    }
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(symbol, Modifier.width(22.dp), color = color, fontWeight = FontWeight.Bold)
        Text(
            e.text.trimEnd('/').substringAfterLast('/'), Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.MiddleEllipsis,
        )
        Spacer(Modifier.width(8.dp))
        Text(where, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
    }
}
