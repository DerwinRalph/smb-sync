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

/** Every folder pair, with its problems shown on its own card. */
@Composable
fun FoldersScreen(hasStorage: Boolean, grantStorage: () -> Unit, hasLan: Boolean, grantLan: () -> Unit, onEdit: (String?) -> Unit, onLog: (String?) -> Unit) {
    val ctx = LocalContext.current
    val pairs by PairStore.pairs.collectAsState()
    val running by SyncStatus.running.collectAsState()
    val problems by ProblemStore.all.collectAsState()
    var open by remember { mutableStateOf<Pair<String, Problem>?>(null) }
    Scaffold(
        topBar = {
            TopAppBar(title = { Text("Folders") }, actions = {
                if (pairs.size > 1) TextButton(onClick = { pairs.forEach { Scheduler.syncNow(ctx, it.id) } }) { Text("Sync all") }
                if (pairs.isNotEmpty()) TextButton(onClick = { onLog(null) }) { Text("Log") }
            })
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(onClick = { onEdit(null) }, icon = { Icon(Icons.Filled.Add, "Add folder pair") }, text = { Text("Add folder pair") })
        },
    ) { pad ->
        LazyColumn(
            Modifier.fillMaxSize().padding(pad), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 96.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (!hasStorage) item { Notice("Storage permission needed", "Allow \"All files access\" to sync your folders.", "Open settings", grantStorage) }
            if (!hasLan) item { Notice("Network permission needed", "Allow \"Nearby devices\" so the app can reach your PC.", "Allow", grantLan) }
            if (pairs.isEmpty()) item {
                CardBox {
                    Column(Modifier.padding(16.dp)) {
                        Text("No folder pairs yet", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "A folder pair keeps one phone folder and one shared PC folder in sync.",
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            items(pairs, key = { it.id }) { p ->
                PairCard(
                    p, running[p.id], problems[p.id].orEmpty().filter { !it.ignored }, { open = p.id to it },
                    { Scheduler.syncNow(ctx, p.id) }, { Scheduler.stop(ctx, p.id) }, { onEdit(p.id) }, { onLog(p.id) },
                )
            }
        }
    }
    open?.let { (id, pr) ->
        val pair = pairs.firstOrNull { it.id == id }
        val fix = problemFix(ctx, id, pr)
        if (pair == null) open = null
        else ProblemSheet(
            pr, pair.localPath, pair.name, { open = null },
            onRetry = when {
                pr.err == Err.PERMISSION -> grantStorage
                pr.err == Err.OVERLAP -> ({ onEdit(id) })
                running[id] != null -> null
                else -> fix?.second ?: { Scheduler.syncNow(ctx, id) }
            },
            onIgnore = if (pr.rel.isEmpty()) null else ({ ProblemStore.ignore(id, pr.key) }),
            retryLabel = if (pr.err == Err.PERMISSION) "Open settings" else if (pr.err == Err.OVERLAP) "Edit pair" else fix?.first ?: "Retry",
        )
    }
}

/** A phone path without the storage prefix: "Documents/College". */
fun phoneLabel(path: String): String {
    val root = Environment.getExternalStorageDirectory().absolutePath
    return if (path == root) "Whole phone" else path.removePrefix("$root/")
}

@Composable
private fun PairCard(
    p: SyncPair, progress: Progress?, problems: List<Problem>, onProblem: (Problem) -> Unit,
    onSync: () -> Unit, onStop: () -> Unit, onEdit: () -> Unit, onLog: () -> Unit,
) {
    val ctx = LocalContext.current
    val h24 = android.text.format.DateFormat.is24HourFormat(ctx)
    val cs = MaterialTheme.colorScheme
    val mid = MaterialTheme.typography.bodyMedium
    CardBox {
        Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(p.name.ifBlank { "Folder pair" }, style = MaterialTheme.typography.titleMedium)
            PathLine(Ic.phone, cs.primary, phoneLabel(p.localPath))
            PathLine(modeIcon(p.mode), cs.onSurfaceVariant, "${p.mode.label}, ${p.scheduleText(h24).replaceFirstChar { it.lowercase() }}")
            PathLine(Ic.pc, cs.tertiary, p.remoteDisplay)
            if (progress != null) {
                Spacer(Modifier.height(4.dp))
                TransferStats(progress)
            }
        }
        ProblemRows(problems, onProblem)
        HorizontalDivider(color = cs.line)
        Row(Modifier.padding(start = 16.dp, end = 4.dp).heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                when {
                    progress != null -> "Syncing"
                    p.lastSync == 0L -> "Never synced"
                    problems.isNotEmpty() -> "${plural(problems.size, "problem")}, ${dayLabel(ctx, p.lastSync)}"
                    else -> "${p.lastResult}, ${dayLabel(ctx, p.lastSync)}"
                },
                Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            val tight = PaddingValues(horizontal = 10.dp)
            TextButton(onClick = onLog, contentPadding = tight) { Text("Log") }
            TextButton(onClick = onEdit, contentPadding = tight) { Text("Edit") }
            if (progress != null) TextButton(onClick = onStop, contentPadding = tight) { Text("Stop") }
            else TextButton(onClick = onSync, contentPadding = tight) { Text("Sync now") }
        }
    }
}

@Composable
private fun PathLine(icon: ImageVector, tint: androidx.compose.ui.graphics.Color, text: String) = Row(verticalAlignment = Alignment.CenterVertically) {
    Icon(icon, null, Modifier.size(18.dp), tint = tint)
    Spacer(Modifier.width(10.dp))
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
}
