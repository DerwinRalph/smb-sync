package com.example.smbsync

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream

/** What the PC video shrinker reports in `.shrinker/status.json` (see tools/video-shrinker/src/live.rs). */
data class ShrinkerStatus(
    val updated: Long,
    val state: String,
    val file: String,
    val fileSize: Long,
    val hdr: Boolean,
    val progress: Double,
    val speed: Double,
    val etaSecs: Long,
    val queue: Int,
    val passTotal: Int,
    val nextScan: Long,
    val shrunk: Int,
    val kept: Int,
    val failed: Int,
    val originalBytes: Long,
    val copyBytes: Long,
    val recent: List<String>,
    val cpu: Double,
    val ramUsed: Long,
    val ramTotal: Long,
    val gpu: Double?,
    val gpuEncoder: Double?,
    val gpuMemUsed: Long?,
    val gpuMemTotal: Long?,
    val diskRead: Long,
    val diskWrite: Long,
    val diskFree: Long,
    val diskTotal: Long,
) {
    companion object {
        fun parse(text: String): ShrinkerStatus {
            val o = JSONObject(text)
            val t = o.optJSONObject("totals") ?: JSONObject()
            val pc = o.optJSONObject("pc") ?: JSONObject()
            fun JSONObject.dOrNull(k: String) = if (isNull(k) || !has(k)) null else optDouble(k)
            fun JSONObject.lOrNull(k: String) = if (isNull(k) || !has(k)) null else optLong(k)
            val recent = o.optJSONArray("recent")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList()
            return ShrinkerStatus(
                updated = o.optLong("updated"), state = o.optString("state"), file = o.optString("file"),
                fileSize = o.optLong("file_size"), hdr = o.optBoolean("hdr"), progress = o.optDouble("progress", 0.0),
                speed = o.optDouble("speed", 0.0), etaSecs = o.optLong("eta_secs"), queue = o.optInt("queue"),
                passTotal = o.optInt("pass_total"), nextScan = o.optLong("next_scan"),
                shrunk = t.optInt("shrunk"), kept = t.optInt("kept"), failed = t.optInt("failed"),
                originalBytes = t.optLong("original_bytes"), copyBytes = t.optLong("copy_bytes"), recent = recent,
                cpu = pc.optDouble("cpu", 0.0), ramUsed = pc.optLong("ram_used"), ramTotal = pc.optLong("ram_total"),
                gpu = pc.dOrNull("gpu"), gpuEncoder = pc.dOrNull("gpu_encoder"),
                gpuMemUsed = pc.lOrNull("gpu_mem_used"), gpuMemTotal = pc.lOrNull("gpu_mem_total"),
                diskRead = pc.optLong("disk_read_bps"), diskWrite = pc.optLong("disk_write_bps"),
                diskFree = pc.optLong("disk_free"), diskTotal = pc.optLong("disk_total"),
            )
        }
    }
}

/**
 * Live card for the PC video shrinker. [backup] is the photo backup's PC folder; the shrinker writes its
 * status into `.smbsync/status.json` there, so nothing has to be set up on the phone. While on screen it
 * re-reads the file every 2 s (5 s when idle) over one SMB connection, reconnecting if it drops.
 */
@Composable
fun ShrinkerPanel(backup: SyncPair) {
    var status by remember { mutableStateOf<ShrinkerStatus?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var missing by remember { mutableStateOf(false) }
    var details by remember { mutableStateOf(false) }
    LaunchedEffect(backup.host, backup.share, backup.remotePath, backup.username, backup.password) {
        status = null
        error = null
        var smb: Smb? = null
        try {
            while (true) {
                try {
                    val text = withContext(Dispatchers.IO) {
                        val s = smb ?: Smb(backup).also { smb = it }
                        if (!s.isConnected) s.connect()
                        val buf = ByteArrayOutputStream()
                        s.download(SHRINKER_STATUS, buf, {}, { false })
                        buf.toString(Charsets.UTF_8.name())
                    }
                    status = ShrinkerStatus.parse(text)
                    error = null
                    missing = false
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val msg = friendlyError(e)
                    missing = msg == "Folder not found on the PC"
                    error = msg
                    withContext(Dispatchers.IO) { smb?.close() }
                    smb = null
                }
                now = System.currentTimeMillis()
                delay(if (status?.state == "idle" || error != null) 5000 else 2000)
            }
        } finally {
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { smb?.close() }
        }
    }

    val cs = MaterialTheme.colorScheme
    val small = MaterialTheme.typography.bodySmall
    run {
        Column {
            val s = status
            // The PC writes at least every 10 s; much older than that means the program isn't running.
            val stale = s != null && now - s.updated > 45_000
            val (label, color) = when {
                s == null && missing -> "Not installed" to cs.onSurfaceVariant
                s == null && error != null -> "Can't reach" to cs.error
                s == null -> "Connecting…" to cs.onSurfaceVariant
                stale -> "Not running" to cs.error
                s.state == "encoding" -> "Shrinking" to Color(0xFF2E7D32)
                s.state == "checking" || s.state == "scanning" || s.state == "starting" -> "Checking" to cs.primary
                else -> "Idle" to cs.onSurfaceVariant
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Small video copies (on the PC)", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                Surface(color = color.copy(alpha = 0.15f), shape = MaterialTheme.shapes.small) {
                    Text("● $label", Modifier.padding(horizontal = 8.dp, vertical = 3.dp), color = color, style = MaterialTheme.typography.labelLarge)
                }
            }
            if (s == null) {
                Spacer(Modifier.height(6.dp))
                Text(
                    when {
                        missing -> "One-time step on the PC: download SMBSyncShrinker.exe and double-click it. " +
                            "It finds this backup by itself and makes 1080p copies of your videos."
                        else -> error ?: "Reading status from the PC…"
                    },
                    style = small, color = if (error != null && !missing) cs.error else cs.onSurfaceVariant,
                )
                return@Column
            }
            if (stale) {
                Spacer(Modifier.height(6.dp))
                Text(
                    "Last heard from ${android.text.format.DateUtils.getRelativeTimeSpanString(s.updated)}. " +
                        "Is the PC on and the shrinker started?",
                    style = small, color = cs.error,
                )
            } else if (s.state == "encoding" || s.state == "checking") {
                Spacer(Modifier.height(8.dp))
                Text(
                    s.file.substringAfterLast('/') + if (s.hdr) "  · HDR" else "",
                    style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.MiddleEllipsis,
                )
                Spacer(Modifier.height(4.dp))
                LinearProgressIndicator(progress = { s.progress.toFloat() }, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(4.dp))
                val bits = mutableListOf("${(s.progress * 100).toInt()}%")
                if (s.speed > 0) bits += String.format(java.util.Locale.US, "%.1f× real time", s.speed)
                if (s.etaSecs > 0) bits += "${fmtSecs(s.etaSecs)} left"
                if (s.passTotal > 0) bits += "${s.queue} of ${s.passTotal} to go"
                Text(bits.joinToString(" · "), style = small, color = cs.onSurfaceVariant)
            } else if (!stale) {
                Spacer(Modifier.height(6.dp))
                val next = if (s.nextScan > now) "Next check in ${fmtSecs((s.nextScan - now) / 1000)}." else ""
                Text("Nothing to shrink right now. $next".trim(), style = small, color = cs.onSurfaceVariant)
            }

            if (s.shrunk > 0) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "${s.shrunk} videos shrunk: ${fmtBytes(s.originalBytes)} → ${fmtBytes(s.copyBytes)} " +
                        "(saves ${fmtBytes(s.originalBytes - s.copyBytes)})" +
                        (if (s.kept > 0) " · ${s.kept} kept as is" else "") +
                        (if (s.failed > 0) " · ${s.failed} failed" else ""),
                    style = small,
                )
            }

            if (!stale) {
                androidx.compose.material3.TextButton(onClick = { details = !details }, contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp)) {
                    Text(if (details) "Hide PC details" else "PC details")
                }
            }
            if (!stale && details) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Meter("CPU", s.cpu / 100, "${s.cpu.toInt()}%")
                    Meter("RAM", if (s.ramTotal > 0) s.ramUsed.toDouble() / s.ramTotal else 0.0, "${fmtGb(s.ramUsed)} of ${fmtGb(s.ramTotal)}")
                    s.gpu?.let { g ->
                        Meter("GPU", g / 100, "${g.toInt()}%" + (s.gpuEncoder?.let { " · encoder ${it.toInt()}%" } ?: ""))
                    }
                    if (s.gpuMemTotal != null && s.gpuMemUsed != null && s.gpuMemTotal > 0) {
                        Meter("VRAM", s.gpuMemUsed.toDouble() / s.gpuMemTotal, "${fmtGb(s.gpuMemUsed)} of ${fmtGb(s.gpuMemTotal)}")
                    }
                    if (s.diskTotal > 0) {
                        Meter("Disk", 1 - s.diskFree.toDouble() / s.diskTotal, "${fmtBytes(s.diskFree)} free of ${fmtBytes(s.diskTotal)}")
                        Text(
                            "Disk activity: read ${fmtBytes(s.diskRead)}/s · write ${fmtBytes(s.diskWrite)}/s",
                            style = small, color = cs.onSurfaceVariant,
                        )
                    }
                }
            }
            if (details && s.recent.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                s.recent.takeLast(3).forEach {
                    Text(it, style = small, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                }
            }
            if (error != null) {
                Spacer(Modifier.height(4.dp))
                Text("Lost connection: $error", style = small, color = cs.error)
            }
        }
    }
}

/** One labelled bar: "CPU ▓▓░░ 35%". */
@Composable
private fun Meter(label: String, fraction: Double, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.width(44.dp), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Medium)
        LinearProgressIndicator(
            progress = { fraction.toFloat().coerceIn(0f, 1f) },
            modifier = Modifier.width(72.dp),
            color = if (fraction > 0.9) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
        )
        Spacer(Modifier.width(8.dp))
        Text(text, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

private fun fmtGb(b: Long) = String.format(java.util.Locale.US, "%.1f GB", b / 1073741824.0)

private fun fmtSecs(s: Long): String = when {
    s >= 3600 -> "${s / 3600} h ${s % 3600 / 60} min"
    s >= 60 -> "${s / 60} min"
    else -> "$s s"
}
