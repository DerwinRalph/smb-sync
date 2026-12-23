package com.example.smbsync

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.size
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream

/** The part of the PC video shrinker's `.smbsync/status.json` the phone shows (see tools/video-shrinker). */
data class ShrinkerStatus(
    val updated: Long,
    val state: String,
    val file: String,
    val hdr: Boolean,
    val progress: Double,
    val etaSecs: Long,
    val queue: Int,
    val passTotal: Int,
    val shrunk: Int,
    val originalBytes: Long,
    val copyBytes: Long,
    /** Videos around the current one in this pass, and how many of the pass are finished. */
    val pass: List<PassItem>,
    val passDone: Int,
) {
    val working: Boolean get() = state == "encoding" || state == "checking"

    companion object {
        fun parse(text: String): ShrinkerStatus {
            val o = JSONObject(text)
            return ShrinkerStatus(
                updated = o.optLong("updated"), state = o.optString("state"), file = o.optString("file"),
                hdr = o.optBoolean("hdr"), progress = o.optDouble("progress", 0.0), etaSecs = o.optLong("eta_secs"),
                queue = o.optInt("queue"), passTotal = o.optInt("pass_total"),
                shrunk = o.optJSONObject("totals")?.optInt("shrunk") ?: 0,
                originalBytes = o.optJSONObject("totals")?.optLong("original_bytes") ?: 0,
                copyBytes = o.optJSONObject("totals")?.optLong("copy_bytes") ?: 0,
                pass = o.optJSONArray("pass")?.let { a ->
                    (0 until a.length()).map { a.getJSONObject(it) }.map {
                        PassItem(it.optString("file"), it.optString("state"), it.optLong("from"), it.optLong("to"), it.optString("reason"))
                    }
                } ?: emptyList(),
                passDone = o.optInt("pass_done"),
            )
        }
    }
}

/** One video in the PC's current pass: state is waiting, working, shrunk, keep, failed or later. */
data class PassItem(val file: String, val state: String, val from: Long, val to: Long, val reason: String) {
    val why: String get() = skipReason(reason)
}

/**
 * Shows the video the PC is shrinking right now; nothing otherwise. [backup] is the photo backup's PC
 * folder, where the shrinker keeps its status. Reads only while [active] (Photos tab on screen, app open):
 * every 2 s while shrinking, otherwise every 3 s so even a short pass is seen.
 */
@Composable
fun ShrinkerPanel(backup: SyncPair, active: Boolean, onStop: () -> Unit) {
    var status by remember { mutableStateOf<ShrinkerStatus?>(null) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(backup.host, backup.share, backup.remotePath, backup.username, backup.password, active) {
        if (!active) return@LaunchedEffect
        var smb: Smb? = null
        try {
            while (true) {
                status = try {
                    withContext(Dispatchers.IO) {
                        val s = smb ?: Smb(backup).also { smb = it }
                        if (!s.isConnected) s.connect()
                        val buf = ByteArrayOutputStream()
                        s.download(SHRINKER_STATUS, buf, {}, { false })
                        ShrinkerStatus.parse(buf.toString(Charsets.UTF_8.name()))
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    withContext(Dispatchers.IO) { smb?.close() }
                    smb = null
                    null
                }
                now = System.currentTimeMillis()
                // Passes can be short (seconds), so check often while the tab is on screen; it's a tiny file.
                delay(if (status?.working == true) 2000 else 3000)
            }
        } finally {
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { smb?.close() }
        }
    }

    val s = status ?: return
    val small = MaterialTheme.typography.bodyMedium
    // The PC rewrites the file every 2 s while working; an older one means it stopped.
    if (!s.working || now - s.updated > 30_000) {
        return
    }
    val cs = MaterialTheme.colorScheme
    val total = s.passTotal.coerceAtLeast(1)
    Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
        androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text(
                "Shrinking ${(s.passDone + 1).coerceAtMost(total)} of $total",
                Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
            )
            androidx.compose.material3.TextButton(onClick = onStop) { Text("Stop") }
        }
        Spacer(Modifier.height(4.dp))
        // Overall: finished videos plus the share of the current one.
        LinearProgressIndicator(
            progress = { ((s.passDone + s.progress) / total).toFloat().coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(6.dp))
        s.pass.forEach { p ->
            val name = p.file.substringAfterLast('/')
            val (icon, right, color) = when (p.state) {
                "working" -> Triple(Ic.clock, "${(s.progress * 100).toInt()}%" + if (s.etaSecs > 0) ", ${fmtSecs(s.etaSecs)} left" else "", cs.onSurface)
                "shrunk" -> Triple(Ic.check, "${fmtBytes(p.from)} to ${fmtBytes(p.to)}", cs.onSurfaceVariant)
                "keep" -> Triple(Ic.minus, p.why, cs.onSurfaceVariant)
                "failed" -> Triple(Ic.alert, videoErr("", p.reason).title, cs.error)
                "later" -> Triple(Ic.minus, "Next time", cs.onSurfaceVariant)
                else -> Triple(Ic.minus, "Waiting", cs.onSurfaceVariant)
            }
            androidx.compose.foundation.layout.Row(
                Modifier.fillMaxWidth().padding(vertical = 2.dp),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            ) {
                androidx.compose.material3.Icon(icon, null, Modifier.size(16.dp), tint = if (p.state == "shrunk") cs.primary else color)
                Spacer(Modifier.width(8.dp))
                Text(
                    name + if (p.state == "working" && s.hdr) ", HDR" else "", Modifier.weight(1f),
                    style = small, maxLines = 1, overflow = TextOverflow.MiddleEllipsis,
                    fontWeight = if (p.state == "working") androidx.compose.ui.text.font.FontWeight.Medium else null,
                )
                Spacer(Modifier.width(8.dp))
                Text(right, style = small, color = color)
            }
        }
        val hidden = total - s.pass.size
        if (hidden > 0) Text("$hidden more", style = small, color = cs.onSurfaceVariant)
    }
}

private fun fmtSecs(s: Long): String = when {
    s >= 3600 -> "${s / 3600} h ${s % 3600 / 60} min"
    s >= 60 -> "${s / 60} min"
    else -> "$s s"
}
