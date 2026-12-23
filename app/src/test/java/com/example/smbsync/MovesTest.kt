package com.example.smbsync

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files

/** A PC folder on disk. */
private class DiskPc(val dir: File) : Remote {
    override var isConnected = false
    var failList: String? = null
    private fun f(rel: String) = if (rel.isEmpty()) dir else File(dir, rel)
    override fun connect() { isConnected = true }
    override fun baseExists() = dir.isDirectory
    override fun list(relDir: String): List<Meta> {
        if (relDir == failList) throw java.io.IOException("network")
        return (f(relDir).listFiles() ?: throw java.io.FileNotFoundException(relDir)).map {
            Meta(if (relDir.isEmpty()) it.name else "$relDir/${it.name}", it.isDirectory, if (it.isDirectory) 0 else it.length(), it.lastModified())
        }
    }
    override fun stat(rel: String) = f(rel).let { if (!it.exists()) throw java.io.FileNotFoundException(rel); Meta(rel, it.isDirectory, it.length(), it.lastModified()) }
    override fun mkdirs(relDir: String) { f(relDir).mkdirs() }
    override fun download(rel: String, out: OutputStream, onBytes: (Long) -> Unit, stopped: () -> Boolean) {
        if (!f(rel).exists()) throw java.io.FileNotFoundException(rel)
        out.write(f(rel).readBytes())
    }
    override fun upload(rel: String, input: InputStream, mtime: Long, onBytes: (Long) -> Unit, stopped: () -> Boolean) {
        f(rel).parentFile!!.mkdirs(); f(rel).writeBytes(input.readBytes()); f(rel).setLastModified(mtime)
    }
    override fun deleteFile(rel: String) { if (!f(rel).delete()) throw java.io.FileNotFoundException(rel) }
    override fun deleteEmptyDir(rel: String) { f(rel).delete() }
    override fun move(from: String, to: String) {
        if (f(to).exists()) throw AssertionError("move over an existing file")
        if (!f(from).renameTo(f(to))) throw java.io.IOException("move failed")
    }
    override fun close() { isConnected = false }
}

class MovesTest {
    private lateinit var tmp: File
    private lateinit var phone: File
    private lateinit var pcDir: File
    private lateinit var pc: DiskPc
    private lateinit var state: File
    private lateinit var ledger: SwapLedger
    private val t0 = 1_700_000_000_000L
    private val big = "FULL QUALITY ORIGINAL "

    @Before
    fun setUp() {
        tmp = Files.createTempDirectory("moves").toFile()
        phone = File(tmp, "phone").apply { mkdirs() }
        pcDir = File(tmp, "pc").apply { mkdirs() }
        pc = DiskPc(pcDir)
        state = File(tmp, "state.tsv")
        ledger = SwapLedger(File(tmp, "swapped.tsv"))
    }

    @After
    fun tearDown() { tmp.deleteRecursively(); phoneId = "" }

    private fun write(root: File, rel: String, text: String, at: Long = t0) = File(root, rel).apply { parentFile!!.mkdirs(); writeText(text); setLastModified(at) }
    private fun files(root: File) = root.walkTopDown().filter { it.isFile && ".smbsync" !in it.path && ".SMBSyncTrash" !in it.path }.map { it.relativeTo(root).invariantSeparatorsPath }.toSortedSet().toList()
    private fun deleted() = File(pcDir, PC_TRASH).walkTopDown().count { it.isFile }

    /** A backed-up photo, the same on both sides. */
    private fun photo(rel: String, at: Long = t0) { write(phone, rel, "photo $rel", at); write(pcDir, rel, "photo $rel", at); state.appendText("$rel\t${"photo $rel".length}\t$at\t$rel\n") }

    /** A shrunk video: original on the PC, small copy on the phone. */
    private fun video(rel: String, small: String = "small $rel", at: Long = t0, remembered: Boolean = true) {
        write(phone, rel, small, at); write(pcDir, rel, big + rel, at)
        if (remembered) state.appendText("$rel\t${(big + rel).length}\t$at\t$rel\n")
        ledger.add(SwapLedger.Swap(rel, small.length.toLong(), at, (big + rel).length.toLong(), 1))
    }

    /** One backup run as the app does it: moves, deletions, then new files. */
    private fun run(deletions: Boolean): BackupResult {
        recallSwaps(phone, pc, ledger, 9)
        val follow = FollowMoves(phone, pc, state, ledger, all = deletions)
        val m = follow.run()
        var old = m.old
        if (deletions) {
            val known = ledger.all()
            old = old + DeleteSync(
                phone, pc, state, SwapTrash(File(tmp, "trash")), unsure = m.unsure, moves = follow,
                swapped = { r, s, t -> known[r]?.let { it.copySize == s && it.copyMtime == t } ?: false },
            ).run().moved
        }
        putSwapList(pc, ledger, old, 9)
        val swaps = ledger.all()
        return PhotoBackup(phone, pc, state, swapped = { r, s, t -> swaps[r]?.let { it.copySize == s && it.copyMtime == t } ?: false }).run()
    }

    private fun mv(root: File, a: String, b: String) = File(root, b).let { it.parentFile!!.mkdirs(); assertTrue(File(root, a).renameTo(it)) }

    @Test
    fun movingAShrunkVideo_movesItsOriginal() {
        for (deletions in listOf(true, false)) {
            tearDown(); setUp()
            video("Camera/v.mp4"); photo("Camera/x.jpg")
            mv(phone, "Camera/v.mp4", "Trip 26/v.mp4")
            assertEquals(0, run(deletions).sent)
            assertEquals(listOf("Camera/x.jpg", "Trip 26/v.mp4"), files(pcDir))
            assertEquals(big + "Camera/v.mp4", File(pcDir, "Trip 26/v.mp4").readText())
            assertEquals(0, deleted())
            assertEquals("Trip 26/v.mp4\t18\n", File(pcDir, SWAP_LIST).readText()) // the PC won't shrink it again
            assertEquals(0, run(deletions).sent) // and nothing more happens
            assertEquals(listOf("Camera/x.jpg", "Trip 26/v.mp4"), files(pcDir))
        }
    }

    @Test
    fun renamingWorksToo_andStillAfterTheMemoryWasReset() {
        video("Camera/v.mp4", remembered = false); photo("Camera/x.jpg")
        run(false) // a recheck emptied the memory; this run remembers the video again
        mv(phone, "Camera/v.mp4", "Camera/Birthday.mp4")
        state.delete()
        assertEquals(0, run(false).sent)
        assertEquals(listOf("Camera/Birthday.mp4", "Camera/x.jpg"), files(pcDir))
    }

    @Test
    fun movingPhotos_followedOnlyWhenDeletionsSync() {
        photo("Camera/a.jpg"); photo("Camera/b.jpg", t0 + 60_000)
        mv(phone, "Camera/a.jpg", "Trip/a.jpg")
        assertEquals(0, run(true).sent)
        assertEquals(listOf("Camera/b.jpg", "Trip/a.jpg"), files(pcDir))
        assertEquals(0, deleted())
    }

    @Test
    fun aWholeAlbumMoved_isNotHeldAsManyDeletions() {
        for (i in 1..40) photo("Camera/$i.jpg", t0 + i * 10_000L)
        File(phone, "Camera").renameTo(File(phone, "Old camera"))
        assertEquals(0, run(true).sent)
        assertEquals(40, files(pcDir).count { it.startsWith("Old camera/") })
        assertEquals(0, deleted())
    }

    @Test
    fun aRealDeleteIsStillADelete() {
        video("Camera/v.mp4"); photo("Camera/x.jpg"); photo("Camera/y.jpg")
        File(phone, "Camera/v.mp4").delete()
        run(true)
        assertEquals(listOf("Camera/x.jpg", "Camera/y.jpg"), files(pcDir))
        assertEquals(1, deleted())
    }

    @Test
    fun whenSeveralFilesFit_theOriginalIsLeftAlone() {
        video("Camera/v.mp4", small = "same size!"); photo("Camera/x.jpg")
        File(phone, "Camera/v.mp4").delete()
        write(phone, "Trip/one.mp4", "same size1"); write(phone, "Trip/two.mp4", "same size2")
        run(true)
        assertTrue(File(pcDir, "Camera/v.mp4").exists())
        assertEquals(0, deleted())
    }

    @Test
    fun aFileAlreadyThereIsNeverOverwritten() {
        video("Camera/v.mp4"); write(pcDir, "Trip/v.mp4", "something else on the PC")
        mv(phone, "Camera/v.mp4", "Trip/v.mp4")
        run(true)
        assertEquals("something else on the PC", File(pcDir, "Trip/v.mp4").readText())
        assertEquals(big + "Camera/v.mp4", File(pcDir, "Trip/v (2).mp4").readText())
    }

    @Test
    fun movedOnThePc_thePhoneFollows() {
        video("Camera/v.mp4"); photo("Camera/x.jpg"); photo("Camera/y.jpg", t0 + 60_000)
        mv(pcDir, "Camera/v.mp4", "Sorted/v.mp4"); mv(pcDir, "Camera/x.jpg", "Sorted/holiday.jpg")
        assertEquals(0, run(true).sent)
        assertEquals(listOf("Camera/y.jpg", "Sorted/holiday.jpg", "Sorted/v.mp4"), files(phone))
        assertEquals("small Camera/v.mp4", File(phone, "Sorted/v.mp4").readText())
        assertEquals(0, run(true).sent)
        assertEquals(files(phone), files(pcDir))
    }

    @Test
    fun ifPartOfThePcCantBeRead_nothingCountsAsDeleted() {
        photo("Camera/x.jpg"); photo("Camera/y.jpg", t0 + 60_000); write(pcDir, "Sorted/z.jpg", "z")
        mv(pcDir, "Camera/x.jpg", "Sorted/x.jpg")
        pc.failList = "Sorted"
        run(true)
        assertTrue(File(phone, "Camera/x.jpg").exists())
    }

    @Test
    fun afterAReinstall_smallCopiesAreRecognised() {
        video("Camera/v.mp4"); video("Camera/w.mp4", at = t0 + 60_000); photo("Camera/x.jpg")
        run(false)
        // Reinstalled: the app's own files are gone.
        state.delete(); File(tmp, "swapped.tsv").delete()
        assertEquals(0, run(false).sent)
        assertEquals(listOf("Camera/v.mp4", "Camera/w.mp4", "Camera/x.jpg"), files(pcDir))
        assertEquals(2, ledger.all().size)
        // A later swap adds to the PC's list instead of replacing it.
        assertEquals(2, File(pcDir, SWAP_LIST).readLines().size)
    }

    @Test
    fun swapListKeepsLinesOfVideosNotOnThisPhone() {
        write(pcDir, SWAP_LIST, "Camera/old.mp4\t5\nCamera/v.mp4\t9\n")
        ledger.add(SwapLedger.Swap("Camera/v.mp4", 18, t0, 40, 1))
        assertTrue(putSwapList(pc, ledger, emptySet(), 9))
        assertEquals("Camera/old.mp4\t5\nCamera/v.mp4\t18\n", File(pcDir, SWAP_LIST).readText())
        assertFalse(putSwapList(pc, ledger, emptySet(), 9))
    }

    @Test
    fun anotherPhonesFolderIsNoticed_andCanBeTakenOver() {
        phoneId = "aaa"
        val mine = markerJson(PhotoSettings(auto = true))
        assertNull(otherPhone(pc))
        putMarker(pc, mine, 1)
        assertNull(otherPhone(pc))
        phoneId = "bbb"
        val theirs = markerJson(PhotoSettings(auto = true))
        assertTrue(otherPhone(pc) != null)
        assertFalse(putMarker(pc, theirs, 1))
        assertTrue(putMarker(pc, theirs, 1, takeOver = true))
        assertNull(otherPhone(pc))
    }

    @Test
    fun overlappingFolders() {
        assertTrue(sameOrInside("Backup", "", "backup", ""))
        assertTrue(sameOrInside("Backup", "Camera", "Backup", ""))
        assertTrue(sameOrInside("Media", "", "Media", "Photos/Backup"))
        assertFalse(sameOrInside("Media", "Photos", "Media", "Photos 2"))
        assertFalse(sameOrInside("College", "", "Backup", ""))
        write(pcDir, "Photos/$MARKER", "{}")
        assertTrue(insidePhotoBackup(pc, "Photos/Camera"))
        assertFalse(insidePhotoBackup(pc, "Photos")) // the folder itself is caught by the sync
        assertFalse(insidePhotoBackup(pc, "Other/Camera"))
    }

    @Test
    fun aFolderPairNeverSyncsOverThePhotoBackup() {
        write(pcDir, "Backup/$MARKER", "{}"); write(pcDir, "Backup/Camera/v.mp4", "$big v"); write(pcDir, "Notes/n.txt", "n")
        write(phone, "Backup/Camera/v.mp4", "small", t0 + 999_999)
        val log = ArrayList<String>()
        fun sync(base: File) = SyncEngine(SyncPair(localPath = phone.path, syncDeletions = true, conflict = ConflictPolicy.PHONE_WINS), DiskPc(base), File(tmp, "pair.tsv"), { t, s, _ -> if (t == LogType.ERROR) log += s }, {}, { false }).run()
        sync(pcDir) // it is one folder of what this pair syncs: left out, the rest syncs
        assertEquals("$big v", File(pcDir, "Backup/Camera/v.mp4").readText())
        assertEquals("small", File(phone, "Backup/Camera/v.mp4").readText())
        assertTrue(File(phone, "Notes/n.txt").exists())
        assertEquals(Err.OVERLAP, Problem.parse(log.single())!!.err)
        val e = runCatching { sync(File(pcDir, "Backup")) }.exceptionOrNull()!! // or the whole pair is it
        assertEquals(Err.OVERLAP, runErr(e))
        assertEquals("$big v", File(pcDir, "Backup/Camera/v.mp4").readText())
    }

    @Test
    fun fullPhone_keepsTheOriginalAndSaysSo() {
        val rel = "Camera/v.mp4"
        write(phone, rel, "$big v"); write(pcDir, rel, "$big v"); val copy = write(pcDir, ".smbsync/1080p/$rel", "small")
        write(pcDir, SHRINKER_MANIFEST, "{\"rel\":\"$rel\",\"src_size\":${"$big v".length},\"src_sha256\":\"${sha256(File(phone, rel))}\",\"status\":\"shrunk\",\"out_size\":5,\"out_sha256\":\"${sha256(copy)}\"}\n")
        val log = ArrayList<String>(); var free = 1000L; var emptied = 0
        fun swap(onFull: () -> Unit) = VideoSwap(phone, pc, ledger, SwapTrash(File(tmp, "trash")), { t, s, _ -> if (t == LogType.ERROR) log += s }, minAgeDays = 0, freeSpace = { free }, makeSpace = onFull).run()
        assertEquals(0, swap { emptied++ }.swapped)
        assertEquals("$big v", File(phone, rel).readText())
        assertEquals(Err.PHONE_FULL, Problem.parse(log.single())!!.err)
        assertEquals(1, swap { free = 1L shl 40 }.swapped) // emptying the trash made room
    }
}
