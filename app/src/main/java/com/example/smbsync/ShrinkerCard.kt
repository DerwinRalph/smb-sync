package com.example.smbsync

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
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
) {
    val working: Boolean get() = state == "encoding" || state == "checking"

    companion object {
        fun parse(text: String): ShrinkerStatus {
            val o = JSONObject(text)
            return ShrinkerStatus(
                updated = o.optLong("updated"), state = o.optString("state"), file = o.optString("file"),
                hdr = o.optBoolean("hdr"), progress = o.optDouble("progress", 0.0), etaSecs = o.optLong("eta_secs"),
                queue = o.optInt("queue"), passTotal = o.optInt("pass_total"),
            )
        }
    }
}

/**
 * Shows the video the PC is shrinking right now, and nothing otherwise. [backup] is the photo backup's PC
 * folder, where the shrinker keeps its status. Reads only while [active] (Photos tab on screen, app open):
 * every 2 s while shrinking, otherwise every 30 s to notice when it starts.
 */
@Composable
fun ShrinkerPanel(backup: SyncPair, active: Boolean) {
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
                delay(if (status?.working == true) 2000 else 30_000)
            }
        } finally {
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { smb?.close() }
        }
    }

    // The PC rewrites the file every 2 s while working; an older one means it stopped.
    val s = status ?: return
    if (!s.working || now - s.updated > 30_000) return
    val small = MaterialTheme.typography.bodySmall
    Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Text(
            "Shrinking " + s.file.substringAfterLast('/') + if (s.hdr) " · HDR" else "",
            style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.MiddleEllipsis,
        )
        Spacer(Modifier.height(4.dp))
        LinearProgressIndicator(progress = { s.progress.toFloat() }, modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(4.dp))
        val bits = mutableListOf("${(s.progress * 100).toInt()}%")
        if (s.etaSecs > 0) bits += "${fmtSecs(s.etaSecs)} left"
        if (s.passTotal > 1) bits += "${s.passTotal - s.queue + 1} of ${s.passTotal}"
        Text(bits.joinToString(" · "), style = small, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun fmtSecs(s: Long): String = when {
    s >= 3600 -> "${s / 3600} h ${s % 3600 / 60} min"
    s >= 60 -> "${s / 60} min"
    else -> "$s s"
}
