package com.example.smbsync

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files

/** The PC backup folder on disk. The swap must never write, rename or delete anything here. */
private class ReadOnlyPc(private val dir: File) : Remote {
    override var isConnected = false
    var failDownload = false
    private fun f(rel: String) = if (rel.isEmpty()) dir else File(dir, rel)
    override fun connect() { isConnected = true }
    override fun baseExists() = dir.isDirectory
    override fun list(relDir: String): List<Meta> = throw AssertionError("swap doesn't list")
    override fun stat(rel: String): Meta {
        if (!f(rel).exists()) throw java.io.FileNotFoundException(rel)
        return Meta(rel, false, f(rel).length(), f(rel).lastModified())
    }
    override fun mkdirs(relDir: String) = throw AssertionError("swap must not write to the PC")
    override fun download(rel: String, out: OutputStream, onBytes: (Long) -> Unit, stopped: () -> Boolean) {
        if (failDownload && rel.contains("1080p")) throw java.io.IOException("network gone")
        if (!f(rel).exists()) throw java.io.FileNotFoundException(rel)
        out.write(f(rel).readBytes())
    }
    override fun upload(rel: String, input: InputStream, mtime: Long, onBytes: (Long) -> Unit, stopped: () -> Boolean) =
        throw AssertionError("swap must not write to the PC")
    override fun open(rel: String): Bytes {
        if (!f(rel).exists()) throw java.io.FileNotFoundException(rel)
        return FileBytes(f(rel))
    }
    override fun deleteFile(rel: String) = throw AssertionError("swap must not delete on the PC")
    override fun deleteEmptyDir(rel: String) = throw AssertionError("swap must not delete on the PC")
    override fun close() { isConnected = false }
}

class ShrinkLeftTest {
    private val day = 86_400_000L
    private val now = 1_800_000_000_000L

    @Test
    fun findsVideosStillBigOnThePhone() {
        val t = java.nio.file.Files.createTempDirectory("shrinkleft").toFile()
        try {
            val state = java.io.File(t, "state.tsv")
            fun video(rel: String, size: Int = 100, ageDays: Int = 60, target: String = rel, onPhone: Int = size) {
                java.io.File(t, rel).apply { parentFile!!.mkdirs(); writeBytes(ByteArray(onPhone)); setLastModified(now - ageDays * day) }
                state.appendText("$rel\t$size\t1\t$target\n")
            }
            fun e(rel: String, status: String, size: Long = 100) = rel to ShrunkEntry(rel, status, size, "s", 10, "o")
            video("Camera/new.MOV")
            video("Camera/failed.MOV")
            video("Camera/slow.mp4")
            video("Camera/recent.mp4", ageDays = 2)
            video("Camera/swapped.mp4", onPhone = 10)
            video("Camera/renamed.mp4", target = "Camera/renamed (2).mp4")
            video("Camera/photo.jpg")
            video("Camera/replaced.mp4")
            state.appendText("Camera/deleted.mp4\t100\t1\tCamera/deleted.mp4\n")
            val m = mapOf(
                e("Camera/failed.MOV", "failed"), e("Camera/slow.mp4", "keep"), e("Camera/recent.mp4", "shrunk"),
                e("Camera/swapped.mp4", "shrunk"), e("Camera/replaced.mp4", "shrunk", size = 55), // about an older file by that name
            )
            val l = shrinkLeft(t, state, m, 30, now)
            assertEquals(listOf("Camera/new.MOV", "Camera/replaced.mp4"), l.waiting)
            assertEquals(listOf("Camera/failed.MOV"), l.failed)
            assertEquals(listOf("Camera/recent.mp4"), l.tooNew)
        } finally {
            t.deleteRecursively()
        }
    }
}

class VideoSwapTest {
    private lateinit var tmp: File
    private lateinit var phone: File
    private lateinit var pcDir: File
    private lateinit var pc: ReadOnlyPc
    private lateinit var ledger: SwapLedger
    private lateinit var trash: SwapTrash
    private val old = 1_700_000_000_000L
    private var clock = old + 90 * 86_400_000L

    @Before
    fun setUp() {
        tmp = Files.createTempDirectory("swap").toFile()
        phone = File(tmp, "phone").apply { mkdirs() }
        pcDir = File(tmp, "pc").apply { mkdirs() }
        pc = ReadOnlyPc(pcDir)
        ledger = SwapLedger(File(tmp, "ledger.tsv"))
        trash = SwapTrash(File(tmp, ".trash"))
    }

    @After
    fun tearDown() { tmp.deleteRecursively() }

    private fun write(f: File, text: String, mtime: Long = old) {
        f.parentFile!!.mkdirs(); f.writeText(text); f.setLastModified(mtime)
    }

    /** A video on the phone, its original on the PC and the PC's small copy + manifest line. */
    private fun video(rel: String, original: String = "BIG ORIGINAL $rel ..........", copy: String = "small $rel", mtime: Long = old) {
        write(File(phone, rel), original, mtime)
        write(File(pcDir, rel), original, mtime)
        write(File(pcDir, ".smbsync/1080p/$rel"), copy, mtime)
        val line = """{"rel":"$rel","src_size":${original.length},"src_mtime":$mtime,"src_sha256":"${sha256(File(phone, rel))}",""" +
            """"status":"shrunk","out_size":${copy.length},"out_sha256":"${sha256(File(pcDir, ".smbsync/1080p/$rel"))}","reason":"","at":1}"""
        File(pcDir, ".smbsync/shrinker").mkdirs()
        File(pcDir, ".smbsync/shrinker/manifest.jsonl").appendText(line + "\n")
    }

    private fun swap(days: Int = 30) = VideoSwap(phone, pc, ledger, trash, now = { clock }, minAgeDays = days)
    private fun pcSnapshot() = pcDir.walkTopDown().filter { it.isFile }.associate { it.path to it.readText() }

    @Test
    fun swapsVerifiedVideos_originalToTrash_pcUntouched() {
        video("Camera/a.mp4")
        video("Camera/b.mp4")
        val before = pcSnapshot()
        val items = swap().plan()
        assertEquals(listOf("Camera/a.mp4", "Camera/b.mp4"), items.map { it.rel })
        val r = swap().run(items)
        assertEquals(2, r.swapped)
        assertEquals("small Camera/a.mp4", File(phone, "Camera/a.mp4").readText())
        assertEquals(old, File(phone, "Camera/a.mp4").lastModified()) // same date, same place in Gallery
        assertEquals(2, trash.items().size)
        assertTrue(trash.items().all { it.first.readText().startsWith("BIG ORIGINAL") })
        assertEquals(before, pcSnapshot())
        assertTrue(ledger.isSwappedCopy("Camera/a.mp4", File(phone, "Camera/a.mp4").length(), old))
        assertTrue(swap().plan().isEmpty()) // never twice
    }

    /** A tiny file laid out like a camera's: picture data first, info at the end. */
    private fun cameraVideo(name: String) = Mp4.file(Mp4.b("mdat", "picture $name".repeat(20)), Mp4.moov(listOf(Mp4.b("auth", "Galaxy S25"), Mp4.b("\u00a9xyz", "+12.9+080.1/")), Mp4.b("meta", "keys")))
    private fun smallVideo(name: String) = Mp4.file(Mp4.moov(listOf(Mp4.b("loci", "earth")), null), Mp4.b("mdat", "small $name"))

    @Test
    fun swapKeepsTheCameraInfo() {
        val rel = "Camera/v.mp4"
        val orig = cameraVideo("v"); val copy = smallVideo("v")
        video(rel, "x", "y")
        for (d in listOf(phone, pcDir)) File(d, rel).apply { writeBytes(orig); setLastModified(old) }
        File(pcDir, ".smbsync/1080p/$rel").writeBytes(copy)
        val e = "{\"rel\":\"$rel\",\"src_size\":${orig.size},\"src_sha256\":\"${sha256(File(phone, rel))}\",\"status\":\"shrunk\",\"out_size\":${copy.size},\"out_sha256\":\"${sha256(File(pcDir, ".smbsync/1080p/$rel"))}\"}\n"
        File(pcDir, ".smbsync/shrinker/manifest.jsonl").writeText(e)
        assertEquals(1, swap().run().swapped)
        val now = File(phone, rel)
        assertEquals(listOf("auth", "\u00a9xyz", "loci"), Mp4.udta(now))
        assertTrue(Mp4.text(now).contains("small v") && !Mp4.text(now).contains("picture v"))
        val s = ledger.all()[rel]!!
        assertTrue(s.info && s.copySize == now.length() && s.copyMtime == now.lastModified())
        assertEquals(0, swap().restoreInfo()) // nothing left to restore
    }

    @Test
    fun restoresInfoOfVideosSwappedBefore() {
        val rel = "Camera/old.mp4"
        File(pcDir, rel).apply { parentFile!!.mkdirs(); writeBytes(cameraVideo("o")) }
        val f = File(phone, rel).apply { parentFile!!.mkdirs(); writeBytes(smallVideo("o")); setLastModified(old) }
        ledger.add(SwapLedger.Swap(rel, f.length(), old, File(pcDir, rel).length(), 7))
        // Changed by the user since: never touched.
        val mine = File(phone, "Camera/edited.mp4").apply { writeBytes(smallVideo("edited by me")); setLastModified(old) }
        File(pcDir, "Camera/edited.mp4").writeBytes(cameraVideo("e"))
        ledger.add(SwapLedger.Swap("Camera/edited.mp4", 5, old, 9, 7))
        val before = mine.readBytes()
        val pcBefore = pcSnapshot()
        assertEquals(1, swap().restoreInfo())
        assertEquals(listOf("auth", "\u00a9xyz", "loci"), Mp4.udta(f))
        assertEquals(old, f.lastModified())
        assertTrue(ledger.isSwappedCopy(rel, f.length(), old)) // still known as ours: not backed up again
        assertEquals(7L, ledger.all()[rel]!!.at)
        assertTrue(before.contentEquals(mine.readBytes()))
        assertEquals(pcBefore, pcSnapshot())
        assertEquals(0, swap().restoreInfo())
    }

    @Test
    fun recentVideosStay() {
        video("Camera/new.mp4", mtime = clock - 3 * 86_400_000L)
        assertTrue(swap(30).plan().isEmpty())
        assertEquals(1, swap(0).plan().size)
    }

    @Test
    fun phoneFileDifferentFromPcOriginal_isKept() {
        video("Camera/a.mp4")
        val items = swap().plan()
        write(File(phone, "Camera/a.mp4"), "EDITED ON PHONE but same lengt") // same size, different bytes
        File(phone, "Camera/a.mp4").writeText("X".repeat(items[0].size.toInt()))
        File(phone, "Camera/a.mp4").setLastModified(old)
        val r = swap().run(items)
        assertEquals(0, r.swapped)
        assertTrue(r.skipped[0].contains("differs"))
        assertEquals("X".repeat(items[0].size.toInt()), File(phone, "Camera/a.mp4").readText())
        assertTrue(trash.items().isEmpty())
    }

    @Test
    fun originalGoneFromPc_isKept() {
        video("Camera/a.mp4")
        File(pcDir, "Camera/a.mp4").delete()
        val r = swap().run()
        assertEquals(0, r.swapped)
        assertTrue(r.skipped[0].contains("no longer on the PC"))
        assertTrue(File(phone, "Camera/a.mp4").readText().startsWith("BIG ORIGINAL"))
    }

    @Test
    fun damagedCopy_isKept_andNoLeftovers() {
        video("Camera/a.mp4")
        File(pcDir, ".smbsync/1080p/Camera/a.mp4").writeText("smalX Camera/a.mp4") // same size, wrong bytes
        val r = swap().run()
        assertEquals(0, r.swapped)
        assertTrue(r.skipped[0].contains("intact"))
        assertTrue(File(phone, "Camera/a.mp4").readText().startsWith("BIG ORIGINAL"))
        assertEquals(listOf("a.mp4"), File(phone, "Camera").list()!!.toList())
    }

    @Test
    fun networkFailure_isKept() {
        video("Camera/a.mp4")
        pc.failDownload = true
        val r = swap().run()
        assertEquals(0, r.swapped)
        assertTrue(File(phone, "Camera/a.mp4").readText().startsWith("BIG ORIGINAL"))
        assertEquals(listOf("a.mp4"), File(phone, "Camera").list()!!.toList())
    }

    @Test
    fun noCopiesYet_nothingToDo() {
        write(File(phone, "Camera/a.mp4"), "video")
        assertTrue(swap().plan().isEmpty())
    }

    @Test
    fun trashKeptForItsTime_thenEmptied() {
        video("Camera/a.mp4")
        swap().run()
        assertEquals(0L, trash.empty(clock + 60 * 60_000L, 2 * 3_600_000L)) // 1 h later: still kept
        assertEquals(1, trash.items().size)
        assertTrue(trash.empty(clock + 3 * 3_600_000L, 2 * 3_600_000L) > 0) // 3 h later: gone
        assertTrue(trash.items().isEmpty())
    }

    @Test
    fun manifestParsing_unicodeAndLatestWins() {
        val text = """{"rel":"Camera/\u00e9t\u00e9 \"1\".mp4","status":"keep","src_size":5,"src_sha256":"a","out_size":0,"out_sha256":""}
{"rel":"Camera/\u00e9t\u00e9 \"1\".mp4","status":"shrunk","src_size":5,"src_sha256":"a","out_size":2,"out_sha256":"b"}
"""
        val m = parseManifest(text)
        assertEquals(1, m.size)
        val e = m.values.first()
        assertEquals("Camera/été \"1\".mp4", e.rel)
        assertEquals("shrunk", e.status)
        assertEquals(2L, e.outSize)
    }

    @Test
    fun ledgerListForPc() {
        ledger.add(SwapLedger.Swap("Camera/a.mp4", 10, 5, 100, 1))
        assertEquals("Camera/a.mp4\t10\n", ledger.forPc())
        assertFalse(ledger.isSwappedCopy("Camera/a.mp4", 100, 5))
    }
}
