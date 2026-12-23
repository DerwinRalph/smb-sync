package com.example.smbsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ProblemsTest {
    private fun p(err: Err, rel: String = "", first: Long = 0, ignored: Boolean = false) = Problem(err, rel, "d", first, first, ignored)

    @Test
    fun errorLineRoundTrips() {
        val l = errLine(Err.COPY, "Camera/a b.jpg", "IOException: x | y")
        val q = Problem.parse(l, 5)!!
        assertEquals(listOf(Err.COPY, "Camera/a b.jpg", "IOException: x | y", 5L), listOf(q.err, q.rel, q.detail, q.first))
        assertNull(Problem.parse("a.jpg: old style message"))
    }

    @Test
    fun codesAreUnique() = assertEquals(Err.entries.size, Err.entries.map { it.code }.toSet().size)

    @Test
    fun fixedProblemsDisappearAndOthersKeepTheirHistory() {
        val old = listOf(p(Err.COPY, "a", 10), p(Err.VID_AUDIO, "b", 20, ignored = true))
        val (now, new) = mergeProblems(old, listOf(p(Err.VID_AUDIO, "b"), p(Err.APP_OFF)), true, 99)
        assertEquals(listOf("VID-01|b", "PC-03|"), now.map { it.key })
        assertEquals(20L, now[0].first)
        assertEquals(99L, now[0].last)
        assertTrue(now[0].ignored)
        assertEquals(listOf("PC-03|"), new.map { it.key }) // only this one deserves a notification
    }

    @Test
    fun aRunCutShortKeepsFileProblemsItNeverChecked() {
        val old = listOf(p(Err.COPY, "a", 10), p(Err.APP_OFF, first = 10))
        val (now, _) = mergeProblems(old, listOf(p(Err.PC_UNREACHABLE)), false, 99)
        assertEquals(setOf("PC-01|", "FILE-01|a"), now.map { it.key }.toSet())
    }

    @Test
    fun runErrors() {
        assertNull(runErr(SyncAbort("Stopped – 2 sent to PC")))
        assertEquals(Err.PC_UNREACHABLE, runErr(SyncAbort("PC not reachable")))
        assertEquals(Err.PC_UNREACHABLE, runErr(RuntimeException("x", java.net.ConnectException("refused"))))
        assertEquals(Err.SIGN_IN, runErr(RuntimeException("STATUS_LOGON_FAILURE (0xc000006d)")))
        assertEquals(Err.SHARE, runErr(RuntimeException("STATUS_BAD_NETWORK_NAME")))
        assertEquals(Err.SAFETY, runErr(SyncAbort("Safety stop: PC folder looks empty but 9 files were synced before. Nothing was deleted.")))
        assertEquals(Err.PERMISSION, runErr(SyncAbort("\"All files access\" permission is not granted")))
        assertEquals(Err.PC_FULL, fileErr(RuntimeException("STATUS_DISK_FULL"), Err.COPY))
        assertEquals(Err.COPY, fileErr(RuntimeException("other"), Err.COPY))
    }

    @Test
    fun videoErrorsWithAndWithoutCode() {
        assertEquals(Err.VID_SPACE, videoErr("VID-04", "anything"))
        assertEquals(Err.VID_FAILED, videoErr("", "ffmpeg: Nothing was written into output file"))
        assertEquals(Err.VID_AUDIO, videoErr("", "its sound (apple_apac) can't be copied"))
        assertEquals("Little to save", skipReason("1080p copy would only save -12%"))
    }

    private val photo = PhotoSettings(shrinkVideos = true, freeSpace = true)

    private fun run(vararg rows: Pair<LogType, String>, size: Long = 100, end: LogType = LogType.END): LogRun {
        var t = 1000L
        val l = listOf(LogEntry(t, LogType.START, 0, "Photo backup · manual")) + rows.map { LogEntry(++t, it.first, size, it.second) } + LogEntry(++t, end, 0, "PC not reachable")
        return groupRuns(l, PHOTOS_ID).single()
    }

    @Test
    fun stepsOfABackupWithProblems() {
        val r = run(
            LogType.UP to "Camera/1.jpg", LogType.UP to "Camera/2.mp4", LogType.ERROR to errLine(Err.COPY, "Camera/3.mp4", "x"),
            LogType.SHRUNK to "Camera/2.mp4${SEP}400${SEP}300", LogType.ERROR to errLine(Err.VID_AUDIO, "Camera/4.MOV", "y"),
            LogType.REPLACED to "Camera/2.mp4${SEP}400${SEP}300",
        )
        assertEquals("2 problems" to true, runResult(r))
        val s = backupSteps(r, photo)
        assertEquals(listOf("2 of 3 sent, 200 B", "1 of 2 videos, 100 B saved", "1 video, 100 B freed"), s.map { it.text })
        assertEquals(listOf(StepState.BAD, StepState.BAD, StepState.OK), s.map { it.state })
        assertEquals("400 B to 300 B", logGroups(r).first { it.title == "Replace" }.lines.single().right)
    }

    @Test
    fun lastBackupSkipsRunsWithNothingNew() {
        fun e(t: Long, type: LogType, text: String, size: Long = 0) = LogEntry(t, type, size, text)
        val runs = groupRuns(listOf(
            e(1, LogType.START, "s"), e(2, LogType.UP, "Camera/older.jpg", 5), e(3, LogType.END, ""),
            e(10, LogType.START, "s"), e(11, LogType.UP, "Camera/a.MOV", 400), e(12, LogType.CONFLICT, "Camera/b.jpg → Camera/b (2).jpg (PC has a different file with that name)", 9), e(13, LogType.END, ""),
            e(20, LogType.START, "s"), e(21, LogType.REPLACED, "Camera/a.MOV${SEP}400${SEP}40", 360), e(22, LogType.END, ""),
            e(30, LogType.START, "s"), e(31, LogType.END, "Everything is backed up"),
        ), PHOTOS_ID)
        val b = lastBackup(runs)!!
        assertEquals(10L, b.time)
        assertEquals(listOf(Triple("Camera/a.MOV", 400L, 40L), Triple("Camera/b.jpg", 9L, null)), b.files.map { Triple(it.rel, it.size, it.now) })
        assertNull(lastBackup(runs.takeLast(1)))
    }

    @Test
    fun stepsWhenThePcAppIsOff() {
        val r = run(LogType.UP to "Camera/1.mp4", LogType.ERROR to errLine(Err.APP_OFF, "", "3 videos waiting to shrink."))
        assertEquals("PC app not running" to true, runResult(r))
        assertEquals("Waiting for PC, 3 videos", backupSteps(r, photo)[1].text)
    }

    @Test
    fun quietAndUnreachableRuns() {
        assertEquals("Nothing new" to false, runResult(run(LogType.INFO to "x")))
        val cut = groupRuns(listOf(LogEntry(1, LogType.START, 0, "Photo backup · manual")), PHOTOS_ID).single()
        assertEquals("In progress", runResult(cut, running = true).first)
        assertEquals("Interrupted", runResult(cut).first)
        val restore = groupRuns(listOf(LogEntry(1, LogType.START, 0, "$RESTORE · manual"), LogEntry(2, LogType.END, 0, "Restored info in 3 videos")), PHOTOS_ID).single()
        assertEquals("Restored info in 3 videos" to false, runResult(restore))
        val away = run(end = LogType.FAILED)
        assertEquals("PC not reachable" to false, runResult(away)) // scheduled run away from home: said, not alarmed about
        assertEquals(listOf(StepState.NONE), backupSteps(away, photo).map { it.state })
    }

    @Test
    fun knownProblemsAreCountedNotRepeatedByScheduledRuns() {
        val f = File(Files.createTempDirectory("runlog").toFile(), "log.txt")
        val log = RunLog(SyncLog(f), setOf("FILE-01|a"), manual = false)
        log.problem(Err.COPY, "a", "x")
        log.problem(Err.COPY, "b", "x")
        log.finish()
        assertEquals(2, log.problems.size)
        val e = SyncLog(f).read()
        assertEquals(listOf(LogType.ERROR, LogType.INFO), e.map { it.type })
        assertEquals("1 earlier problem not solved yet", e[1].text)
    }

    @Test
    fun logKeepsThirtyDays() {
        val f = File(Files.createTempDirectory("trim").toFile(), "log.txt")
        val now = 100L * 86_400_000
        f.writeText("${now - 40L * 86_400_000}\tINFO\t0\told\n${now - 5}\tINFO\t0\tnew\n")
        SyncLog(f).trim(now = now)
        assertEquals(listOf("new"), SyncLog(f).read().map { it.text })
        assertFalse(f.readText().contains("old"))
    }

    @Test
    fun exclusionSummaries() {
        val p = SyncPair(excludes = listOf("/A", "/B", "/C", "*.tmp"), excludeSides = mapOf("/A" to "phone", "/B" to "pc"))
        assertEquals("1 phone folder, 1 PC folder, 1 folder, 1 name", exclusionSummary(p))
        assertEquals("None", exclusionSummary(SyncPair()))
    }
}
