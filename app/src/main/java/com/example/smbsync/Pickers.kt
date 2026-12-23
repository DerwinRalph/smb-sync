@file:OptIn(ExperimentalMaterial3Api::class)

package com.example.smbsync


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
private fun FolderLine(name: String, icon: androidx.compose.ui.graphics.vector.ImageVector, onClick: () -> Unit) = Row(
    Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small).clickable(onClick = onClick).heightIn(min = 48.dp).padding(horizontal = 4.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    Icon(icon, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.primary)
    Spacer(Modifier.width(12.dp))
    Text(name, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
}

/**
 * Simple folder browser used for both the phone and the PC side. Paths are '/' separated and relative.
 * When [create] is given, a "New folder" option makes a subfolder of the folder being shown.
 */
@Composable
fun FolderPicker(
    title: String, initial: String, load: suspend (String) -> List<String>,
    onPick: (String) -> Unit, onDismiss: () -> Unit, pickOnTap: Boolean = false,
    create: (suspend (String) -> Unit)? = null, confirmLabel: String = "Use this folder",
    /** Another way to choose, shown as a button (for example "Type a path"). */
    other: Pair<String, () -> Unit>? = null,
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
                    Text(if (path.isEmpty()) "Top folder" else path.replace("/", " › "), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    HorizontalDivider(Modifier.padding(vertical = 6.dp))
                }
                if (other != null) TextButton(onClick = other.second) { Text(other.first) }
                if (create != null) {
                    val name = newName
                    if (name == null) {
                        TextButton(onClick = { newName = "" }) { Text("New folder") }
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
                        if (path.isNotEmpty()) item { FolderLine("Up one level", Ic.up) { path = path.substringBeforeLast('/', "") } }
                        val list = items
                        when {
                            error != null -> item { Text(error!!, Modifier.padding(12.dp), color = MaterialTheme.colorScheme.error) }
                            list == null -> item { CircularProgressIndicator(Modifier.padding(12.dp)) }
                            list.isEmpty() -> item { Text("No subfolders", Modifier.padding(12.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
                            else -> items(list) { name ->
                                FolderLine(name, Ic.folder) { if (pickOnTap) onPick(name) else path = if (path.isEmpty()) name else "$path/$name" }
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

/** Lists the shared folders on [p]'s PC; tapping one picks it. Some servers don't list them, so a name can be typed. */
@Composable
fun SharePicker(p: SyncPair, onPick: (String) -> Unit, onDismiss: () -> Unit) {
    var type by remember { mutableStateOf(false) }
    if (type) return TextDialog(
        "Shared folder", "Name", "", "Photos",
        valid = { t -> cleanShare(t).let { it.isNotEmpty() && '\\' !in it && '/' !in it } }, onDismiss = onDismiss,
    ) { onPick(cleanShare(it)) }
    FolderPicker(
        "Shared folders", "",
        { _ ->
            if (p.host.isBlank()) throw IllegalStateException("Enter the PC address first.")
            Smb(p).use { smb ->
                try {
                    smb.login()
                } catch (e: Exception) {
                    throw IllegalStateException(friendlyError(e))
                }
                val shares = try { smb.listShares() } catch (_: Exception) { throw IllegalStateException("This PC doesn't list its shared folders. Type the name instead.") }
                shares.sortedBy { it.lowercase() }.ifEmpty {
                    throw IllegalStateException("This PC has no shared folders. On the PC: right-click a folder, Properties, Sharing, Share.")
                }
            }
        },
        { share -> if (share.isNotEmpty()) onPick(share) else onDismiss() }, onDismiss, pickOnTap = true,
        other = "Type a name" to { type = true },
    )
}

/** Scans the network for computers with file sharing on and lets the user tap one. */
@Composable
fun HostPicker(onPick: (String) -> Unit, onDismiss: () -> Unit) {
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

/** Signs in and reports what was found, for the "Test connection" buttons. Call off the main thread. */
fun testConnection(p: SyncPair): Pair<Boolean, String> = try {
    Smb(p).use { smb ->
        if (cleanShare(p.share).isEmpty()) {
            smb.login()
            val n = try { smb.listShares().size } catch (_: Exception) { -1 }
            true to (if (n >= 0) "Signed in, ${plural(n, "shared folder")} found." else "Signed in.")
        } else if (run { smb.connect(); smb.baseExists() }) true to "Connected"
        else true to "Connected. The folder will be created."
    }
} catch (e: Exception) {
    false to friendlyError(e)
}


/** Lists the folders inside [rel] on the PC; [p] says which share and base folder. */
fun pcFolders(p: SyncPair, rel: String, hidden: Boolean = false): List<String> = Smb(p).use { smb ->
    try {
        smb.connect()
        smb.list(rel).filter { it.dir && (hidden || (!it.hidden && !it.name.startsWith("."))) }.map { it.name }.sortedBy { it.lowercase() }
    } catch (e: Exception) {
        throw IllegalStateException(friendlyError(e))
    }
}

fun makePcFolder(p: SyncPair, rel: String) = Smb(p).use { smb ->
    try {
        smb.connect()
        smb.mkdirs(rel)
    } catch (e: Exception) {
        throw IllegalStateException(friendlyError(e))
    }
}

fun phoneFolders(root: File, rel: String, hidden: Boolean = false): List<String> =
    (File(root, rel).listFiles() ?: throw IllegalStateException("Can't read this folder. Allow \"All files access\" first."))
        .filter { it.isDirectory && (hidden || !it.name.startsWith(".")) }.map { it.name }.sortedBy { it.lowercase() }

/** Address and sign-in of a PC, as rows. Used for the saved PC and for a folder pair's own PC. */
@Composable
fun PcRows(p: SyncPair, onChange: (SyncPair) -> Unit) {
    val scope = rememberCoroutineScope()
    var edit by remember { mutableStateOf("") }
    var testing by remember { mutableStateOf(false) }
    var result by remember(p.host, p.username, p.password) { mutableStateOf<Pair<Boolean, String>?>(null) }
    Group {
        SettingRow("PC address", p.host.ifBlank { "Not set" }, icon = Ic.pc) { edit = "host" }
        SettingRow("Sign-in", p.username.ifBlank { "Guest" }) { edit = "login" }
        SettingRow(
            "Test connection", if (testing) "Connecting…" else result?.second, enabled = p.host.isNotBlank() && !testing,
            danger = result?.first == false, arrow = false,
        ) {
            testing = true
            scope.launch {
                result = withContext(Dispatchers.IO) { testConnection(p.copy(share = "")) }
                testing = false
            }
        }
    }
    when (edit) {
        "host" -> TextDialog(
            "PC address", "Name or IP address", p.host, "192.168.1.20", extra = "Find PCs on this network" to { edit = "find" }, onDismiss = { edit = "" },
        ) { onChange(p.copy(host = it)); edit = "" }
        "find" -> HostPicker({ onChange(p.copy(host = it)); edit = "" }, { edit = "host" })
        "login" -> SignInDialog(p.username, p.password, { edit = "" }) { u, pw -> onChange(p.copy(username = u, password = pw)); edit = "" }
    }
}

/**
 * Picks a folder on [p]'s PC: first one of its shared folders, then a folder inside it. Starts inside the current
 * shared folder if there is one. Gives the shared folder and the path in it.
 */
@Composable
fun PcFolderPicker(p: SyncPair, onPick: (share: String, path: String) -> Unit, onDismiss: () -> Unit) {
    var share by remember { mutableStateOf(cleanShare(p.share)) }
    if (share.isEmpty()) SharePicker(p.copy(share = ""), { share = it }, onDismiss)
    else {
        val at = p.copy(share = share, remotePath = "")
        FolderPicker(
            "Folder in $share", if (share.equals(cleanShare(p.share), true)) cleanPath(p.remotePath) else "", { rel -> pcFolders(at, rel) },
            { rel -> onPick(share, rel) }, onDismiss, create = { rel -> makePcFolder(at, rel) },
            other = "Other shared folder" to { share = "" },
        )
    }
}

/** When something runs by itself. [types] are the choices offered; the rest of [p] is left as it is. */
@Composable
fun ScheduleDialog(title: String, p: SyncPair, types: List<SchedType>, onDismiss: () -> Unit, onDone: (SyncPair) -> Unit) {
    var edit by remember { mutableStateOf(p) }
    AlertDialog(
        onDismissRequest = onDismiss, title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) { ScheduleEditor(edit, types) { edit = it } }
        },
        confirmButton = {
            TextButton(enabled = edit.schedType != SchedType.DAILY || edit.days and ALL_DAYS != 0, onClick = { onDone(edit) }) { Text("OK") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
