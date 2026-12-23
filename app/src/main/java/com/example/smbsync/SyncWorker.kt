package com.example.smbsync

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.util.Collections
import java.util.concurrent.TimeUnit

/** Live progress text per running pair, observed by the UI. */
object SyncStatus {
    val running = MutableStateFlow<Map<String, Progress>>(emptyMap())
    fun set(id: String, p: Progress) = running.update { it + (id to p) }
    fun clear(id: String) = running.update { it - id }
}

object Scheduler {
    private fun periodicName(id: String) = "periodic-$id"
    private fun manualName(id: String) = "manual-$id"

    private fun timedTag(id: String) = "timed-$id"

    private fun constraints(pair: SyncPair) = Constraints.Builder()
        .setRequiredNetworkType(if (pair.wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
        .setRequiresCharging(pair.chargingOnly)
        .build()

    /** (Re)registers or removes the background schedule for a pair. */
    fun apply(ctx: Context, pair: SyncPair) {
        val wm = WorkManager.getInstance(ctx)
        wm.cancelAllWorkByTag(timedTag(pair.id))
        when (pair.schedType) {
            SchedType.MANUAL -> wm.cancelUniqueWork(periodicName(pair.id))
            SchedType.INTERVAL -> {
                val req = PeriodicWorkRequestBuilder<SyncWorker>(maxOf(15, pair.intervalMin), TimeUnit.MINUTES)
                    .setConstraints(constraints(pair))
                    .setInputData(workDataOf("pairId" to pair.id))
                    .build()
                wm.enqueueUniquePeriodicWork(periodicName(pair.id), ExistingPeriodicWorkPolicy.UPDATE, req)
            }
            SchedType.DAILY -> {
                wm.cancelUniqueWork(periodicName(pair.id))
                scheduleNextTimed(ctx, pair)
            }
        }
    }

    /**
     * Queues one run for the pair's next set time. Each timed run queues the following one when it
     * finishes; the job name includes the target time so a run never replaces (and cancels) itself.
     */
    fun scheduleNextTimed(ctx: Context, pair: SyncPair) {
        val now = System.currentTimeMillis()
        val next = nextDailyTime(now + 60_000, pair.dailyAt, pair.days) ?: return
        val req = OneTimeWorkRequestBuilder<SyncWorker>()
            .setInitialDelay(next - now, TimeUnit.MILLISECONDS)
            .setConstraints(constraints(pair))
            .addTag(timedTag(pair.id))
            .setInputData(workDataOf("pairId" to pair.id, "timed" to true))
            .build()
        WorkManager.getInstance(ctx).enqueueUniqueWork("timed-${pair.id}-${next / 60_000}", ExistingWorkPolicy.KEEP, req)
    }

    fun remove(ctx: Context, id: String) {
        val wm = WorkManager.getInstance(ctx)
        wm.cancelUniqueWork(periodicName(id))
        wm.cancelUniqueWork(manualName(id))
        wm.cancelAllWorkByTag(timedTag(id))
    }

    /** [retry] also asks the PC to try the videos it failed on again; [restore] only restores video info. */
    fun syncNow(ctx: Context, id: String, allowDeletes: Boolean = false, retry: Boolean = false, restore: Boolean = false) {
        SyncStatus.set(id, Progress("Starting…"))
        val req = OneTimeWorkRequestBuilder<SyncWorker>()
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .setInputData(workDataOf("pairId" to id, "manual" to true, "allowDeletes" to allowDeletes, "retry" to retry, "restore" to restore))
            .build()
        WorkManager.getInstance(ctx).enqueueUniqueWork(manualName(id), ExistingWorkPolicy.REPLACE, req)
    }

    /** (Re)registers or removes the automatic photo backup. */
    fun applyPhotos(ctx: Context, ps: PhotoSettings) {
        val wm = WorkManager.getInstance(ctx)
        if (!ps.auto) {
            wm.cancelUniqueWork(periodicName(PHOTOS_ID))
            return
        }
        val req = PeriodicWorkRequestBuilder<SyncWorker>(maxOf(15, ps.intervalMin), TimeUnit.MINUTES)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(if (ps.wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
                    .setRequiresCharging(ps.chargingOnly)
                    .build()
            )
            .setInputData(workDataOf("pairId" to PHOTOS_ID))
            .build()
        wm.enqueueUniquePeriodicWork(periodicName(PHOTOS_ID), ExistingPeriodicWorkPolicy.UPDATE, req)
    }

    fun stop(ctx: Context, id: String) {
        WorkManager.getInstance(ctx).cancelUniqueWork(manualName(id))
    }
}

/** How a "Restore video info" run starts in the photo backup log. */
const val RESTORE = "Restore video info"

class SyncWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    companion object {
        private val active = Collections.synchronizedSet(HashSet<String>())
        private const val CH_PROGRESS = "progress"
        private const val CH_RESULT = "result"
    }

    private val nm get() = applicationContext.getSystemService(NotificationManager::class.java)
    private val pairId get() = inputData.getString("pairId") ?: ""
    private val notifId get() = pairId.hashCode()

    private fun channels() {
        nm.createNotificationChannel(NotificationChannel(CH_PROGRESS, "Sync in progress", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_RESULT, "Sync problems", NotificationManager.IMPORTANCE_DEFAULT))
    }

    private fun openApp() = PendingIntent.getActivity(
        applicationContext, 0, Intent(applicationContext, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
    )

    /** One notification per run, only for problems that weren't there before. */
    private fun notifyProblems(where: String, new: List<Problem>) {
        val show = new.filter { !it.ignored }
        if (show.isEmpty()) return
        val one = show.singleOrNull()
        val title = if (one != null && one.rel.isEmpty()) one.err.title else "${plural(show.size, "problem")} in $where"
        val lines = show.take(6).map {
            if (it.rel.isEmpty()) listOf(if (one == null) it.err.title + "." else "", it.err.hint, it.detail.takeIf { _ -> it.err == Err.APP_OFF } ?: "").filter { t -> t.isNotEmpty() }.joinToString(" ")
            else "${it.name}: ${it.err.title}"
        } + if (show.size > 6) listOf("${show.size - 6} more") else emptyList()
        val retry = PendingIntent.getBroadcast(
            applicationContext, notifId,
            Intent(applicationContext, RetryReceiver::class.java).putExtra("id", pairId).putExtra("notif", notifId + 1),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        try {
            nm.notify(
                notifId + 1,
                NotificationCompat.Builder(applicationContext, CH_RESULT)
                    .setSmallIcon(android.R.drawable.stat_notify_error)
                    .setContentTitle(title)
                    .setContentText(lines.first())
                    .setStyle(NotificationCompat.BigTextStyle().bigText(lines.joinToString("\n")))
                    .setAutoCancel(true)
                    .setContentIntent(openApp())
                    .addAction(0, "View", openApp())
                    .addAction(0, "Retry", retry)
                    .build()
            )
        } catch (_: Exception) {
        }
    }

    /** Saves what went wrong, tells the user about anything new, and closes the run's log. */
    private fun finishRun(log: RunLog, where: String, complete: Boolean, ok: Boolean, msg: String) {
        log.add(if (ok) LogType.END else LogType.FAILED, msg)
        log.finish()
        val new = ProblemStore.update(pairId, log.problems.values.toList(), complete)
        if (ProblemStore.of(pairId).none { !it.ignored }) nm.cancel(notifId + 1) // all solved
        else notifyProblems(where, new)
    }

    /** Logs why a run ended early. Being away from the PC is normal for scheduled runs, so that isn't a problem. */
    private fun failed(e: Exception, log: RunLog, manual: Boolean) {
        val err = runErr(e) ?: return
        if (isStopped || (err == Err.PC_UNREACHABLE && !manual)) return
        log.problem(err, "", if (e is SyncAbort) e.message ?: "" else rawError(e))
    }

    private fun progressNotification(title: String, text: String, percent: Int = -1) =
        NotificationCompat.Builder(applicationContext, CH_PROGRESS)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, maxOf(percent, 0), percent < 0)
            .setContentIntent(openApp())
            .build()

    override suspend fun getForegroundInfo(): ForegroundInfo {
        channels()
        return ForegroundInfo(
            notifId, progressNotification("Syncing", "Starting…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )
    }

    override suspend fun doWork(): Result {
        val ctx = applicationContext
        PairStore.init(ctx)
        SettingsStore.init(ctx)
        val id = pairId
        val photos = id == PHOTOS_ID
        val manual = inputData.getBoolean("manual", false)
        val pair = if (photos) null else PairStore.get(id) ?: return Result.success()
        if (photos && !manual && !SettingsStore.settings.value.photos.auto) return Result.success()
        if (!active.add(id)) return Result.success() // this pair is already syncing
        try {
            channels()
            var foreground = false
            try {
                setForeground(
                    ForegroundInfo(
                        notifId, progressNotification(if (pair == null) "Backing up photos" else "Syncing ${pair.name}", "Starting…"),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                    )
                )
                foreground = true
            } catch (_: Exception) {
                // Not allowed from the background on newer Android; the sync still runs.
            }
            withContext(Dispatchers.IO) {
                try {
                    if (pair == null && inputData.getBoolean("restore", false)) runRestore()
                    else if (pair == null) runPhotos(manual, foreground) else runSync(pair, manual, foreground)
                } finally {
                    flushScan() // so Gallery shows what changed (swapped videos, deletes, downloads)
                }
            }
        } finally {
            active.remove(id)
            SyncStatus.clear(id)
            if (inputData.getBoolean("timed", false)) {
                PairStore.get(id)?.takeIf { it.schedType == SchedType.DAILY }?.let { Scheduler.scheduleNextTimed(ctx, it) }
            }
        }
        return Result.success()
    }

    // ---- Gallery / media index: Android only learns about files written by this app if told.
    private val pendingScan = ArrayList<String>()

    private fun scan(path: String) {
        pendingScan += path
        if (pendingScan.size >= 50) flushScan()
    }

    private fun flushScan() {
        if (pendingScan.isEmpty()) return
        val paths = pendingScan.toTypedArray()
        pendingScan.clear()
        scanAndWait(paths)
        // The gallery sometimes misses a file put where another one just was (a swapped video): check, scan again.
        if (paths.size > 200) return
        val missing = paths.filter { !indexed(it) }
        if (missing.isEmpty()) return
        Thread.sleep(1500)
        scanAndWait(missing.toTypedArray())
    }

    private fun scanAndWait(paths: Array<String>) {
        val done = java.util.concurrent.CountDownLatch(paths.size)
        try {
            android.media.MediaScannerConnection.scanFile(applicationContext, paths, null) { _, _ -> done.countDown() }
            done.await(30L + paths.size / 10, TimeUnit.SECONDS)
        } catch (_: Exception) {
        }
    }

    /** True when the media index has [path] at its current size (or it isn't a file any more). */
    private fun indexed(path: String): Boolean {
        val f = java.io.File(path)
        if (!f.isFile) return true
        return try {
            applicationContext.contentResolver.query(
                android.provider.MediaStore.Files.getContentUri("external"),
                arrayOf(android.provider.MediaStore.MediaColumns.SIZE),
                "${android.provider.MediaStore.MediaColumns.DATA}=?", arrayOf(path), null,
            )?.use { c -> c.moveToFirst() && c.getLong(0) == f.length() } ?: true
        } catch (_: Exception) {
            true
        }
    }

    /** One-time pass per pair so files synced by earlier versions of the app show up in Gallery. */
    private fun rescanOnce(pair: SyncPair) {
        val prefs = applicationContext.getSharedPreferences("smbsync", Context.MODE_PRIVATE)
        val key = "rescanned_${pair.id}"
        if (prefs.getBoolean(key, false)) return
        try {
            val media = setOf("jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "dng", "bmp", "mp4", "mov", "mkv", "webm", "3gp", "avi", "mp3", "m4a", "wav", "flac", "ogg")
            java.io.File(pair.localPath).walkTopDown()
                .onEnter { !it.name.startsWith(".") }
                .filter { it.isFile && !it.name.startsWith(".") && it.extension.lowercase() in media }
                .forEach { scan(it.path) }
            flushScan()
            prefs.edit().putBoolean(key, true).apply()
        } catch (_: Exception) {
        }
    }

    /** The Restore video info button. Logged as its own entry; the backup's status and problems stay as they are. */
    private fun runRestore() {
        val settings = SettingsStore.settings.value
        val ps = settings.photos
        val log = SyncLog(PairStore.logFile(PHOTOS_ID))
        log.add(LogType.START, "$RESTORE · manual")
        try {
            if (!android.os.Environment.isExternalStorageManager()) throw SyncAbort("Storage permission needed")
            val n = Smb(ps.target(settings.pc)).use { smb ->
                VideoSwap(
                    java.io.File(ps.phoneFolder), smb, PairStore.swapLedger(), swapTrash(), log::add,
                    { p -> SyncStatus.set(PHOTOS_ID, p) }, { isStopped }, scanned = { f -> scan(f.path) },
                ).restoreInfo()
            }
            val done = if (n == 0) "No video info was missing" else "Restored info in ${plural(n, "video")}"
            log.add(LogType.END, if (isStopped) "Stopped. $done" else done)
        } catch (e: Exception) {
            log.add(LogType.FAILED, if (e is SyncAbort) e.message ?: "Stopped" else friendlyError(e))
        }
    }

    /** Photo backup: copies new camera files to the saved PC; with two-way deletes on, also mirrors deletions. */
    private fun runPhotos(manual: Boolean, foreground: Boolean) {
        val settings = SettingsStore.settings.value
        val ps = settings.photos
        val logger = RunLog(SyncLog(PairStore.logFile(PHOTOS_ID)), ProblemStore.of(PHOTOS_ID).map { it.key }.toSet(), manual)
        val retry = inputData.getBoolean("retry", false)
        var complete = false
        logger.add(LogType.START, "Photo backup · ${if (manual) "manual" else "scheduled"}")
        var lastNotify = 0L
        var ok: Boolean
        var msg: String
        try {
            if (!settings.pc.isSet || cleanShare(settings.pc.share).isEmpty()) throw SyncAbort("No PC saved – set it up in Settings")
            if (!ps.configured) throw SyncAbort("Photo backup is not set up yet")
            // Now and then compare every file with the PC again, so files removed there are copied back.
            val now = System.currentTimeMillis()
            // (Not with two-way deletes: there a file missing on the PC means "deleted", not "copy it back".)
            if (!ps.syncDeletes && ps.recheckDays > 0 && now - ps.lastRecheck >= ps.recheckDays * 86_400_000L) {
                if (ps.lastRecheck > 0) logger.add(LogType.INFO, "Rechecking every file with the PC (every ${ps.recheckDays} days)")
                PairStore.resetState(PHOTOS_ID)
                SettingsStore.update { it.copy(photos = it.photos.copy(lastRecheck = now)) }
            }
            if (!android.os.Environment.isExternalStorageManager())
                throw SyncAbort("\"All files access\" permission is not granted")
            val ledger = PairStore.swapLedger()
            val swaps = ledger.all()
            var swap: SwapResult? = null
            var dels: DeleteResult? = null
            var left: ShrinkLeft? = null
            var pcSilent = false
            val r = Smb(ps.target(settings.pc), { SettingsStore.settings.value.uploadLimitBytes }).use { smb ->
                // Two-way deletes first, so a file deleted on one side isn't copied back from the other.
                if (ps.syncDeletes) {
                    SyncStatus.set(PHOTOS_ID, Progress("Checking for deleted files…"))
                    dels = DeleteSync(
                        java.io.File(ps.phoneFolder), smb, PairStore.stateFile(PHOTOS_ID), deletedTrash(), logger::add,
                        { isStopped }, keepMs = ps.deletedKeepDays * 86_400_000L,
                        allowMany = inputData.getBoolean("allowDeletes", false),
                        swapped = { rel, size, mtime -> swaps[rel]?.let { it.copySize == size && it.copyMtime == mtime } ?: false },
                        scanned = { f -> scan(f.path) },
                    ).run()
                    SettingsStore.update { it.copy(photos = it.photos.copy(heldDeletes = dels!!.held)) }
                }
                val backup = PhotoBackup(java.io.File(ps.phoneFolder), smb, PairStore.stateFile(PHOTOS_ID), logger::add, { p ->
                    SyncStatus.set(PHOTOS_ID, p)
                    val now = System.currentTimeMillis()
                    if (foreground && now - lastNotify > 1000) {
                        lastNotify = now
                        try {
                            val pct = if (p.count > 0) (p.fraction * 100).toInt() else -1
                            val text = if (p.count > 0) "$pct% · ${p.index}/${p.count}" + (if (p.speed > 0) " · ${fmtBytes(p.speed)}/s" else "")
                            else p.phase
                            nm.notify(notifId, progressNotification("Backing up photos", text, pct))
                        } catch (_: Exception) {
                        }
                    }
                }, { isStopped }, marker = markerJson(ps), swapped = { rel, size, mtime ->
                    swaps[rel]?.let { it.copySize == size && it.copyMtime == mtime } ?: false
                }, waitForNew = manual).run()
                if (backup.sent > 0 && ps.shrinkVideos) try {
                    putArrived(smb, backup.files, System.currentTimeMillis())
                } catch (_: Exception) {
                }
                // Free up space: swap old videos for the PC's small copies (only after the user confirmed it).
                val cur = SettingsStore.settings.value.photos
                if (cur.freeSpace && cur.shrinkVideos) {
                    val swapStart = System.currentTimeMillis()
                    val swapper = VideoSwap(
                        java.io.File(cur.phoneFolder), smb, ledger, swapTrash(), logger::add,
                        { p -> SyncStatus.set(PHOTOS_ID, p) }, { isStopped }, minAgeDays = cur.swapAfterDays,
                        scanned = { f -> scan(f.path) },
                    )
                    fun stillBig() = shrinkLeft(
                        java.io.File(cur.phoneFolder), PairStore.stateFile(PHOTOS_ID), swapper.manifest(), cur.swapAfterDays, System.currentTimeMillis(),
                    )
                    // Videos the PC hasn't handled (just sent, or left from a time its app wasn't running), and with
                    // Retry the ones it failed on: ask it to shrink them and wait, so one run does both.
                    val before = swapper.manifest()
                    val todo = stillBig()
                    val again = if (retry) todo.failed else emptyList()
                    if (!cur.shrinkPaused && (todo.waiting.isNotEmpty() || again.isNotEmpty())) {
                        if (again.isNotEmpty()) putRetries(smb, again, System.currentTimeMillis())
                        askPcToShrink(settings, ps, logger)
                        pcSilent = !waitForShrinker(smb, logger)
                    }
                    // What the PC did with them since.
                    val after = swapper.manifest()
                    for (rel in todo.waiting + again) {
                        val e = after[rel]?.takeIf { it.at != before[rel]?.at } ?: continue
                        when (e.status) {
                            "shrunk" -> logger.add(LogType.SHRUNK, "$rel$SEP${e.srcSize}$SEP${e.outSize}", e.srcSize - e.outSize)
                            "keep" -> logger.add(LogType.SKIPPED, "$rel$SEP${skipReason(e.reason)}")
                        }
                    }
                    swap = swapper.run()
                    left = stillBig().also { l ->
                        l.failed.forEach { rel ->
                            val e = after[rel]
                            val err = videoErr(e?.code ?: "", e?.reason ?: "")
                            if (e?.at != before[rel]?.at) logger.problem(err, rel, e?.reason ?: "") else logger.still(err, rel, e?.reason ?: "")
                        }
                        val waiting = l.waiting.size + if (pcSilent) again.size else 0 // a Retry nobody heard
                        if (waiting > 0 && !cur.shrinkPaused && !isStopped) logger.problem(
                            if (pcSilent) Err.APP_OFF else Err.APP_SILENT, "", "${plural(waiting, "video")} waiting to shrink.",
                        )
                    }
                    // Tell the PC which copies are on the phone now, so it can delete them.
                    if (swap!!.swapped > 0) {
                        SettingsStore.update { it.copy(photos = it.photos.copy(lastSwapRun = swapStart)) }
                        val list = ledger.forPc().toByteArray()
                        smb.upload("$APP_DIR/swapped.tsv", list.inputStream(), System.currentTimeMillis(), {}, { false })
                    }
                }
                backup
            }
            // Replaced originals leave the trash after the chosen time.
            val freedTrash = swapTrash().empty(System.currentTimeMillis(), SettingsStore.settings.value.photos.trashHours * 3_600_000L)
            if (freedTrash > 0) logger.add(LogType.INFO, "Emptied ${fmtBytes(freedTrash)} from the app's trash")
            ok = r.errors.isEmpty()
            msg = r.summary() + (swap?.takeIf { it.swapped > 0 }?.let { " · " + it.summary() } ?: "") +
                (dels?.summary()?.takeIf { it.isNotEmpty() }?.let { " · $it" } ?: "")
            if ((dels?.errors?.size ?: 0) > 0) ok = false
            // New files on the PC, or copies the phone has now (the PC deletes those): tell it straight away.
            val alreadyAsked = r.sent > 0 && SettingsStore.settings.value.photos.freeSpace
            val p = SettingsStore.settings.value.photos
            val askShrink = ((r.sent > 0 && !alreadyAsked) || (swap?.swapped ?: 0) > 0) && p.shrinkVideos && !p.shrinkPaused
            // Files deleted here wait in .smbsync/deleted until the PC app moves them to its Recycle Bin.
            if (askShrink || (dels?.onPc ?: 0) > 0) askPcToShrink(settings, ps, logger)
            complete = !isStopped
        } catch (e: SyncAbort) {
            ok = false
            msg = e.message ?: "Stopped"
            failed(e, logger, manual)
        } catch (e: Exception) {
            ok = false
            msg = friendlyError(e)
            failed(e, logger, manual)
        }
        if (isStopped && !msg.startsWith("Stopped")) msg = "Stopped"
        SettingsStore.update { it.copy(photos = it.photos.copy(lastRun = System.currentTimeMillis(), lastResult = msg, lastOk = ok)) }
        finishRun(logger, "photo backup", complete, ok, msg)
    }

    private fun askPcToShrink(settings: AppSettings, ps: PhotoSettings, logger: RunLog) {
        try {
            Smb(settings.pc.asPair()).use { root ->
                root.connect()
                requestShrink(root, ps.pcFolder, System.currentTimeMillis())
            }
        } catch (e: Exception) {
            logger.add(LogType.INFO, "Couldn't ask the PC to shrink videos: ${friendlyError(e)}")
        }
    }

    /**
     * Waits until the PC video shrinker has finished with the videos just backed up, showing its progress on
     * the backup card. Gives up after 30 s if it never starts (PC app not installed or not running), if its
     * status goes quiet for a minute, or after 2 hours. False only if the PC app never answered at all.
     */
    private fun waitForShrinker(smb: Smb, logger: RunLog): Boolean {
        fun read(): ShrinkerStatus? = try {
            val buf = java.io.ByteArrayOutputStream()
            smb.download(SHRINKER_STATUS, buf, {}, { isStopped })
            ShrinkerStatus.parse(buf.toString(Charsets.UTF_8.name()))
        } catch (_: Exception) {
            null
        }
        val first = read()?.updated ?: -1L
        val start = System.currentTimeMillis()
        var seenWork = false
        var answered = false
        var lastSeen = start
        SyncStatus.set(PHOTOS_ID, Progress("Waiting for the PC to shrink the new videos…"))
        while (!isStopped) {
            Thread.sleep(2000)
            val now = System.currentTimeMillis()
            val s = read()
            if (s != null && s.updated != first) answered = true
            if (s != null && s.working) {
                if (s.updated != first) lastSeen = now
                seenWork = true
                val total = s.passTotal.coerceAtLeast(1)
                SyncStatus.set(PHOTOS_ID, Progress(
                    "PC shrinking ${(s.passDone + 1).coerceAtMost(total)} of $total  ${s.file.substringAfterLast('/')}",
                    index = s.passDone + 1, count = total,
                ))
                if (now - lastSeen > 60_000) {
                    logger.add(LogType.INFO, "The PC stopped reporting; freeing up what is ready")
                    return answered
                }
            } else if (s != null && s.state == "idle" && (seenWork || s.updated != first)) {
                return true // that pass is done
            } else if (!seenWork && now - start > 30_000) {
                logger.add(LogType.INFO, if (answered) "The PC didn't start shrinking; freeing up what is ready"
                else "The PC app isn't running: sign in to the PC, or install SMBSyncShrinker.exe on it")
                return answered
            }
            if (now - start > 2 * 3_600_000L) return answered
        }
        return true
    }

    private fun runSync(pair: SyncPair, manual: Boolean, foreground: Boolean) {
        val logger = RunLog(SyncLog(PairStore.logFile(pair.id)), ProblemStore.of(pair.id).map { it.key }.toSet(), manual)
        var complete = false
        logger.add(LogType.START, "${pair.mode.label} · ${if (manual) "manual" else "scheduled"}")
        var lastNotify = 0L
        val engine = SyncEngine(pair, Smb(pair, { SettingsStore.settings.value.uploadLimitBytes }, { SettingsStore.settings.value.downloadLimitBytes }), PairStore.stateFile(pair.id), logger::add, { p ->
            SyncStatus.set(pair.id, p)
            val now = System.currentTimeMillis()
            if (foreground && now - lastNotify > 1000) {
                lastNotify = now
                try {
                    val pct = if (p.count > 0) (p.fraction * 100).toInt() else -1
                    val text = if (p.count > 0)
                        "$pct% · ${p.index}/${p.count}" + (if (p.speed > 0) " · ${fmtBytes(p.speed)}/s" else "") + " · ${p.phase.substringAfterLast('/')}"
                    else p.phase
                    nm.notify(notifId, progressNotification("Syncing ${pair.name}", text, pct))
                } catch (_: Exception) {
                }
            }
        }, { isStopped }, { f -> scan(f.path) })

        var ok: Boolean
        var msg: String
        try {
            if (pair.host.isBlank() || pair.share.isBlank()) throw SyncAbort("Pair is not fully set up")
            if (!android.os.Environment.isExternalStorageManager())
                throw SyncAbort("\"All files access\" permission is not granted")
            val r = engine.run()
            ok = r.errors.isEmpty()
            msg = r.summary()
            complete = !r.cancelled
        } catch (e: SyncAbort) {
            ok = false
            msg = e.message ?: "Stopped"
            failed(e, logger, manual)
        } catch (e: Exception) {
            ok = false
            msg = friendlyError(e)
            failed(e, logger, manual)
        }
        if (isStopped && !msg.startsWith("Stopped")) msg = "Stopped"
        flushScan()
        rescanOnce(pair)
        PairStore.update(pair.id) { it.copy(lastSync = System.currentTimeMillis(), lastResult = msg, lastOk = ok) }
        finishRun(logger, pair.name, complete, ok, msg)
    }
}

/** The Retry button on a problem notification. */
class RetryReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val id = intent.getStringExtra("id") ?: return
        PairStore.init(ctx)
        SettingsStore.init(ctx)
        ctx.getSystemService(NotificationManager::class.java).cancel(intent.getIntExtra("notif", 0))
        Scheduler.syncNow(ctx, id, retry = true)
    }
}
