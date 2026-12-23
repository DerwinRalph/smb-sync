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

/** A PC folder on disk. Any attempt to delete, or to write over an existing file, fails the test. */
private class BackupPc(private val dir: File) : Remote {
    override var isConnected = false
    val uploads = ArrayList<String>()
    /** Called in the middle of an upload, to simulate things happening during a copy. */
    var duringUpload: (String) -> Unit = {}

    private fun f(rel: String) = if (rel.isEmpty()) dir else File(dir, rel)
    override fun connect() { isConnected = true }
    override fun baseExists() = dir.isDirectory
    override fun list(relDir: String): List<Meta> {
        val d = f(relDir)
        if (!d.isDirectory) throw java.io.FileNotFoundException(relDir)
        return d.listFiles()!!.map {
            Meta(if (relDir.isEmpty()) it.name else "$relDir/${it.name}", it.isDirectory, if (it.isDirectory) 0 else it.length(), it.lastModified())
        }
    }
    override fun stat(rel: String): Meta {
        if (!f(rel).exists()) throw java.io.FileNotFoundException(rel)
        return Meta(rel, false, f(rel).length(), f(rel).lastModified())
    }
    override fun mkdirs(relDir: String) { f(relDir).mkdirs() }
    override fun download(rel: String, out: OutputStream, onBytes: (Long) -> Unit, stopped: () -> Boolean) {
        if (!rel.startsWith(".smbsync/")) throw AssertionError("backup must never download photos")
        if (!f(rel).exists()) throw java.io.FileNotFoundException(rel)
        out.write(f(rel).readBytes())
    }
    override fun upload(rel: String, input: InputStream, mtime: Long, onBytes: (Long) -> Unit, stopped: () -> Boolean) {
        // Only the app's own files (marker, "shrink now" note) may be replaced; photos never.
        if (f(rel).exists() && !rel.startsWith(".smbsync")) throw AssertionError("backup tried to overwrite $rel on the PC")
        duringUpload(rel)
        val b = input.readBytes()
        f(rel).writeBytes(b)
        f(rel).setLastModified(mtime)
        onBytes(b.size.toLong())
        uploads += rel
    }
    override fun deleteFile(rel: String) = throw AssertionError("backup must never delete ($rel)")
    override fun deleteEmptyDir(rel: String) = throw AssertionError("backup must never delete ($rel)")
    override fun open(rel: String): Bytes = FileBytes(f(rel))
    override fun close() { isConnected = false }
}

class PhotoBackupTest {
    private lateinit var tmp: File
    private lateinit var phone: File
    private lateinit var pcDir: File
    private lateinit var pc: BackupPc
    private lateinit var state: File
    private val old = 1_700_000_000_000L
    private var clock = old + 3_600_000

    @Before
    fun setUp() {
        tmp = Files.createTempDirectory("photobackup").toFile()
        phone = File(tmp, "phone").apply { mkdirs() }
        pcDir = File(tmp, "pc").apply { mkdirs() }
        pc = BackupPc(pcDir)
        state = File(tmp, "state.tsv")
    }

    @After
    fun tearDown() { tmp.deleteRecursively() }

    private fun write(root: File, rel: String, text: String, mtime: Long = old) {
        val f = File(root, rel)
        f.parentFile!!.mkdirs()
        f.writeText(text)
        f.setLastModified(mtime)
    }

    private fun backup(stop: () -> Boolean = { false }, log: MutableList<Pair<LogType, String>>? = null) =
        PhotoBackup(phone, pc, state, { t, s, _ -> log?.add(t to s) }, {}, stop, { clock }).run()

    private fun pcFiles() = pcDir.walkTopDown().filter { it.isFile }.map { it.relativeTo(pcDir).invariantSeparatorsPath }.sorted().toList()

    @Test
    fun copiesNewFiles_keepsDates_skipsHiddenAndTemp() {
        write(phone, "Camera/IMG_1.jpg", "photo1")
        write(phone, "Camera/VID_1.mp4", "video1")
        write(phone, "Screenshots/S1.png", "shot")
        write(phone, "Camera/.temp-VID_2.mp4", "partial")
        write(phone, ".thumbnails/x.jpg", "thumb")
        write(phone, "Camera/.trashed-123-IMG_0.jpg", "trash")
        val r = backup()
        assertEquals(listOf("Camera/IMG_1.jpg", "Camera/VID_1.mp4", "Screenshots/S1.png"), pcFiles())
        assertEquals(3, r.sent)
        assertEquals(old, File(pcDir, "Camera/IMG_1.jpg").lastModified())
        assertEquals("photo1", File(pcDir, "Camera/IMG_1.jpg").readText())
    }

    @Test
    fun secondRun_copiesNothing() {
        write(phone, "Camera/IMG_1.jpg", "photo1")
        backup()
        pc.uploads.clear()
        val r = backup()
        assertEquals(0, r.sent)
        assertTrue(pc.uploads.isEmpty())
        assertEquals("Everything is backed up", r.summary())
    }

    @Test
    fun onlyNewPhotosAreCopiedLater() {
        write(phone, "Camera/IMG_1.jpg", "photo1")
        backup()
        pc.uploads.clear()
        write(phone, "Camera/IMG_2.jpg", "photo2")
        backup()
        assertEquals(listOf("Camera/IMG_2.jpg"), pc.uploads)
    }

    @Test
    fun fileAlreadyOnPc_isNotCopiedAgain() {
        write(phone, "Camera/IMG_1.jpg", "same")
        write(pcDir, "Camera/IMG_1.jpg", "same")
        val r = backup()
        assertEquals(0, r.sent)
        assertEquals(1, r.alreadyThere)
        assertTrue(pc.uploads.isEmpty())
    }

    @Test
    fun differentFileWithSameName_keepsPcOriginal_andSavesPhoneCopyAlongside() {
        write(phone, "Camera/IMG_1.jpg", "phone version")
        write(pcDir, "Camera/IMG_1.jpg", "PC ORIGINAL, longer")
        write(pcDir, "Camera/IMG_1 (2).jpg", "older second copy")
        backup()
        assertEquals("PC ORIGINAL, longer", File(pcDir, "Camera/IMG_1.jpg").readText())
        assertEquals("older second copy", File(pcDir, "Camera/IMG_1 (2).jpg").readText())
        assertEquals("phone version", File(pcDir, "Camera/IMG_1 (3).jpg").readText())
    }

    @Test
    fun editedPhoto_isCopiedAsNewFile_originalBackupKept() {
        write(phone, "Camera/IMG_1.jpg", "original")
        backup()
        write(phone, "Camera/IMG_1.jpg", "edited, now longer", old + 1000)
        backup()
        assertEquals("original", File(pcDir, "Camera/IMG_1.jpg").readText())
        assertEquals("edited, now longer", File(pcDir, "Camera/IMG_1 (2).jpg").readText())
    }

    @Test
    fun deletingOnPhone_neverTouchesPc() {
        write(phone, "Camera/IMG_1.jpg", "a")
        write(phone, "Camera/IMG_2.jpg", "b")
        backup()
        File(phone, "Camera").deleteRecursively()
        val r = backup() // BackupPc throws on any delete
        assertEquals(0, r.sent)
        assertEquals(listOf("Camera/IMG_1.jpg", "Camera/IMG_2.jpg"), pcFiles())
    }

    @Test
    fun deletingOnPc_doesNotCopyAgain_orTouchPhone() {
        write(phone, "Camera/IMG_1.jpg", "a")
        backup()
        File(pcDir, "Camera/IMG_1.jpg").delete()
        backup()
        assertTrue(pcFiles().isEmpty()) // remembered as backed up; the user removed it on purpose
        assertTrue(File(phone, "Camera/IMG_1.jpg").exists())
    }

    @Test
    fun fileStillBeingWritten_waitsForNextRun() {
        write(phone, "Camera/IMG_new.jpg", "fresh", clock - 2_000)
        assertEquals(0, backup().sent)
        clock += 60_000
        assertEquals(1, backup().sent)
    }

    @Test
    fun justTakenPhoto_isWaitedForInTheSameRun() {
        write(phone, "Camera/IMG_new.jpg", "fresh", clock - 2_000)
        var slept = 0L
        val r = PhotoBackup(phone, pc, state, now = { clock }, waitForNew = true, sleep = { slept += it; clock += it }).run()
        assertEquals(1, r.sent)
        assertTrue(slept in 13_000..16_000)
    }

    @Test
    fun preview_changesNothing() {
        write(phone, "Camera/IMG_1.jpg", "photo1")
        write(phone, "Camera/IMG_2.jpg", "photo2")
        val items = PhotoBackup(phone, pc, state, now = { clock }).plan()
        assertEquals(listOf("Camera/IMG_1.jpg", "Camera/IMG_2.jpg"), items.map { it.rel })
        assertTrue(pcFiles().isEmpty())
        assertFalse(state.exists() && state.readText().isNotBlank())
    }

    @Test
    fun fileAppearingOnPcDuringRun_isNotOverwritten() {
        write(phone, "Camera/IMG_1.jpg", "a")
        write(phone, "Camera/IMG_2.jpg", "phone b")
        pc.duringUpload = { rel -> if (rel == "Camera/IMG_1.jpg") write(pcDir, "Camera/IMG_2.jpg", "someone else's file") }
        val log = ArrayList<Pair<LogType, String>>()
        val r = backup(log = log)
        assertEquals("someone else's file", File(pcDir, "Camera/IMG_2.jpg").readText())
        assertEquals(1, r.errors.size)
        assertTrue(log.any { it.first == LogType.ERROR })
        // Next run sees the clash and keeps both.
        pc.duringUpload = {}
        backup()
        assertEquals("phone b", File(pcDir, "Camera/IMG_2 (2).jpg").readText())
    }

    @Test
    fun stop_haltsBeforeNextFile() {
        for (i in 1..5) write(phone, "Camera/IMG_$i.jpg", "p$i")
        var stop = false
        pc.duringUpload = { stop = true }
        try {
            backup(stop = { stop })
        } catch (e: SyncAbort) {
            assertTrue(e.message!!.startsWith("Stopped"))
        }
        assertTrue(pc.uploads.size < 5)
        stop = false
        pc.duringUpload = {}
        backup()
        assertEquals(5, pcFiles().size)
    }

    @Test
    fun marker_writtenOnce_updatedOnlyWhenSwitchChanges_notByPreview() {
        write(phone, "Camera/IMG_1.jpg", "photo1")
        val on1 = """{"app":"SMB Sync","enabled": true, "n": 1}"""
        val on2 = """{"app":"SMB Sync","enabled": true, "n": 2}"""
        val off = """{"app":"SMB Sync","enabled": false}"""
        PhotoBackup(phone, pc, state, now = { clock }, marker = on1).plan() // preview
        assertFalse(File(pcDir, ".smbsync/backup.json").exists())
        PhotoBackup(phone, pc, state, now = { clock }, marker = on1).run()
        assertEquals(on1, File(pcDir, ".smbsync/backup.json").readText())
        PhotoBackup(phone, pc, state, now = { clock }, marker = on2).run() // same switch: left alone
        assertEquals(on1, File(pcDir, ".smbsync/backup.json").readText())
        assertTrue(putMarker(pc, off, clock)) // switched off on the phone
        assertEquals(off, File(pcDir, ".smbsync/backup.json").readText())
        assertFalse(markerEnabled(File(pcDir, ".smbsync/backup.json").readText()))
        assertTrue(markerEnabled("""{"app":"SMB Sync"}""")) // older marker without the switch counts as on
        assertFalse(markerEnabled("""{"enabled": true, "shrinkVideos": false}""")) // backup on, shrinking off
        assertTrue(markerEnabled("""{"enabled": true, "shrinkVideos": true}"""))
        assertFalse(markerEnabled("""{"enabled": true, "shrinkVideos": true, "paused": true}""")) // Stop tapped
        assertEquals(listOf(".smbsync/backup.json", "Camera/IMG_1.jpg"), pcFiles())
    }

    @Test
    fun shrinkRequest_namesTheBackupFolder_atTheTopOfTheShare() {
        requestShrink(pc, "Phone backup/S25/", 1234)
        assertEquals("Phone backup/S25\n1234\n", File(pcDir, ".smbsync-request").readText())
        requestShrink(pc, "", 5678) // the share itself; replacing the note is fine
        assertEquals("\n5678\n", File(pcDir, ".smbsync-request").readText())
    }

    @Test
    fun marker_rewrittenWhenShrinkSettingsChange() {
        val a = """{"enabled": true, "shrink": {"target": 1080, "hdr": "keep"}, "updated": 1}"""
        val sameButNewer = """{"enabled": true, "shrink": {"target": 1080,  "hdr": "keep"}, "updated": 2}"""
        val b = """{"enabled": true, "shrink": {"target": 720, "hdr": "keep"}, "updated": 3}"""
        assertTrue(putMarker(pc, a, 1))
        assertFalse(putMarker(pc, sameButNewer, 2)) // only the time differs
        assertTrue(putMarker(pc, b, 3))
        assertEquals(b, File(pcDir, ".smbsync/backup.json").readText())
    }

    @Test
    fun swappedSmallCopy_isNotUploadedAgain_evenAfterRecheck() {
        write(phone, "Camera/VID.mp4", "BIG ORIGINAL")
        backup()
        write(phone, "Camera/VID.mp4", "small", old) // the phone swapped in the 1080p copy
        state.delete() // a recheck forgets the backup memory
        val swapped = { rel: String, size: Long, _: Long -> rel == "Camera/VID.mp4" && size == 5L }
        val r = PhotoBackup(phone, pc, state, now = { clock }, swapped = swapped).run()
        assertEquals(0, r.sent)
        assertEquals(listOf("Camera/VID.mp4"), pcFiles())
        assertEquals("BIG ORIGINAL", File(pcDir, "Camera/VID.mp4").readText())
    }

    @Test
    fun appFolderOnPc_isNotTreatedAsPhotos() {
        write(pcDir, ".smbsync/1080p/Camera/VID.mp4", "copy made by the PC")
        write(phone, "Camera/VID.mp4", "original")
        PhotoBackup(phone, pc, state, now = { clock }, marker = "m").run()
        assertEquals("original", File(pcDir, "Camera/VID.mp4").readText())
        assertEquals("copy made by the PC", File(pcDir, ".smbsync/1080p/Camera/VID.mp4").readText())
    }

    @Test
    fun missingPhoneFolder_stopsWithClearMessage() {
        phone.deleteRecursively()
        try {
            backup()
            throw AssertionError("expected SyncAbort")
        } catch (e: SyncAbort) {
            assertTrue(e.message!!.startsWith("Phone folder not found"))
        }
    }
}
